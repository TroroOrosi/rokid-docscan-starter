package dev.rokid.docscanrelay;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.PowerManager;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.IOException;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

import dev.rokid.docscanglass.input.GlassesInputAction;
import dev.rokid.docscanglass.input.GlassesInputNormalizer;
import dev.rokid.docscanrelay.study.StudyReview;

/** Serial state machine for capture -> OCR -> upload -> solve -> HUD review. */
public final class DocScanController implements AutoCloseable {
    public interface Listener {
        void onUpdate(RelayState state, List<String> hudLines, String diagnostic);

        default void onCaptureReview(CaptureReviewStore.Pending pending) {
        }

        default void onCaptureReviewCleared() {
        }

        default void onAutoCaptureChanged(boolean running) {
        }

        default void onConfigurationRejected(String message) {
        }

        /** Persist accepted settings before changing the active destination. Never log the key. */
        default void persistConfiguration(String server, String key) throws IOException { }

        default void onListeningReady(File directory, long documentId, boolean resume) { }

        /**
         * The capture had ended and goes on: the phone found these pages (numbers from 1) not whole, and they are
         * taken again in place before the booklet goes out. The display and the camera come back for it.
         */
        default void onRetakeRequested(List<Integer> pageNumbers) { }

        /**
         * The retake the wearer began from the answers was left by a double tap before any page of it was taken:
         * nothing changed, and that double tap ends the writing.
         */
        default void onRetakeLeft() { }
    }

    private static final String PREFS = "docscan_relay";
    private static final String KEY_SERVER = "server";
    private static final String KEY_DOCUMENT = "document_id";
    private static final String KEY_NEXT_PAGE = "next_page";
    private static final String KEY_SESSION = "session_id";
    private static final String KEY_LOCAL_SESSION = "local_session";
    private static final String KEY_LEGACY_TARGET = "legacy_target_percent";
    private static final String KEY_LEGACY_REVIEW_TARGET = "legacy_review_target_percent";
    private static final String KEY_COMMITTED_PAGE = "committed_page_index";
    private static final String KEY_COMMITTED_JPEG_SHA256 = "committed_jpeg_sha256";
    private static final int NO_COMMITTED_PAGE = -1;
    private static final long CAPTURE_TIMEOUT_SECONDS = 30;
    /**
     * A recorded page is up to ten seconds of recording and then its file written out (36 MB at about 9 MB a
     * second, more for a clip that ran long), behind the wait for the light: it can take over half a minute to
     * arrive where a still takes two seconds.
     */
    private static final long CLIP_TIMEOUT_SECONDS = 60;

    static long captureTimeoutSeconds(boolean clips) { return clips ? CLIP_TIMEOUT_SECONDS : CAPTURE_TIMEOUT_SECONDS; }

    private static final String LOG = "DocScanRelay";
    /** The upload keeps the processor for two minutes at a time, and for a call that may run longer, that call's limit. */
    private static final long TRANSFER_LOCK_MILLIS = 120_000;
    private static final long FINALIZE_LOCK_MARGIN_MILLIS = 30_000;

    /**
     * How long the processor is kept for one call of the upload. Two minutes were taken before each clip, though a
     * clip's call may run ten, and the same two had to last through the finalization, which the server holds while it
     * gathers the clips and the client reads for four: whether the processor slept inside such a call was never seen.
     */
    static long transferLockMillis(String kind) {
        if ("clip".equals(kind)) return DocScanApi.CLIP_CALL_TIMEOUT_MILLIS;
        if ("finalize".equals(kind)) return DocScanApi.READ_TIMEOUT_MILLIS + FINALIZE_LOCK_MARGIN_MILLIS;
        return TRANSFER_LOCK_MILLIS;
    }
    private static final long SHUTTER_STABILIZATION_MILLIS = 1500;
    private static final long CUSTOM_VIEW_ACK_TIMEOUT_MILLIS = 3000;
    // This firmware delivers one tap and nothing else, and the tap is already
    // the retake. Registration therefore has to be the outcome of doing
    // nothing, or it is unreachable from the glasses. A page the framing check
    // passed commits quickly; anything it could not vouch for waits long
    // enough to be tapped away.
    private static final long AUTO_COMMIT_COMPLETE_MILLIS = 4000;
    private static final long AUTO_COMMIT_UNVERIFIED_MILLIS = 12000;
    private static final String KEY_PHOTO_WIDTH = "photo_width";
    private static final String KEY_PHOTO_HEIGHT = "photo_height";
    private static final String KEY_PHOTO_QUALITY = "photo_quality";

    private final CaptureSurface link;
    private final ClientIdentity client;
    private final JapaneseOcr ocr;
    private final Listener listener;
    private final SharedPreferences preferences;
    private final ExecutorService serial = Executors.newSingleThreadExecutor();
    private final ScheduledExecutorService watchdog =
            Executors.newSingleThreadScheduledExecutor();
    private final CaptureLease captureLease = new CaptureLease();
    private final CaptureReviewStore captureReview = new CaptureReviewStore();
    private CaptureReviewPersistence captureReviewPersistence;
    private final File localRoot;
    private volatile LocalCaptureSession localSession;
    private String localRestoreError;
    private final ExecutorService localNetwork = Executors.newSingleThreadExecutor();
    private final ExecutorService nativeQuality = Executors.newSingleThreadExecutor();
    private final java.util.concurrent.atomic.AtomicBoolean nativeQualityBusy = new java.util.concurrent.atomic.AtomicBoolean();
    private boolean localNetworkBusy;
    private boolean localUploadBlocked;
    private volatile boolean closed;
    private final RetryCursor retryCursor = new RetryCursor();
    /**
     * The saved pages (indexes) still to be taken again, in order, because the phone found them not whole when the
     * capture had ended (queueLocalUpload, the server's capture-check): a clip that could not be gathered, or one
     * gathered from too few frames. Each is taken in place, under its own number; with the last one saved the
     * booklet goes out by itself, and a double tap sends it as it is. The serial thread only.
     */
    private final java.util.ArrayDeque<Integer> retakeQueue = new java.util.ArrayDeque<>();
    private volatile boolean retaking;
    /** A page asked for again has been saved since the retake began. */
    private boolean retakeTouched;
    /** The retake in hand was begun by the wearer from the answers (retakeAnswered), not by the phone's check. */
    private boolean retakeFromAnswers;
    private volatile java.util.function.Supplier<CaptureInspectionOrigin.Context> inspectionContext = () -> null;
    private volatile ClipInbox clipInbox;
    // Metadata only: one selected local session, at most its 1000 pages and two future candidates.
    private final java.util.concurrent.ConcurrentHashMap<String, InspectionCapture> inspectionCaptures =
            new java.util.concurrent.ConcurrentHashMap<>();
    private InspectionRequest inspectionRequest;
    // latest native feedback is metadata-only, separate from the upload/answer worker.
    private final CaptureInspectionFeedback inspectionFeedback = new CaptureInspectionFeedback();
    private final java.util.concurrent.atomic.AtomicLong inspectionEpoch = new java.util.concurrent.atomic.AtomicLong();
    private record InspectionRequest(CaptureInspectionOrigin.Context context, LocalCaptureSession saved,
                                     DocScanApi target, long document, int page, long feedbackEpoch) { }
    private record InspectionCapture(InspectionRequest request, CaptureProvenance source) { }

    private volatile RelayState state = RelayState.DISCONNECTED;
    private volatile PhotoCaptureSettings photoSettings = PhotoCaptureSettings.DEFAULT;
    private volatile long photoRequestedAtMillis;
    private volatile String lastOcrQuality = "";
    private volatile DocScanApi api;
    private String configuredServer = "";
    // Deliberately process-local, as on the phone relay.
    private String configuredKey = "";
    private int imageRotation;
    private boolean linkReady;
    private volatile long documentId;
    private volatile boolean listeningMode;
    private volatile boolean mixedMode;
    /**
     * Every photo is an explicit tap. The automatic burst decides what to keep
     * and what to skip from the recogniser's reading of the page, and on the 22
     * real captures measured 2026-09-29 that reading was not dependable: 7 read
     * no characters at all and 3 frames with no paper in them were judged
     * complete. A page that is not a clean exam sheet is exactly that case.
     */
    private volatile boolean manualOnly;
    private final Context context;
    private boolean listeningComplete;
    private boolean listeningFailed;
    private int nextPageIndex;
    private int captureTargetPageIndex = -1;
    private CaptureReviewStore.Pending committedPendingLocked;
    private boolean committedRecoveryBlocked;
    private int armedPageIndex = -1;
    private boolean armedReplacingPending;
    private long aimingGeneration;
    private long captureGuideViewGeneration =
            CaptureSurface.NO_VIEW_GENERATION;
    private boolean captureGuideAcknowledged;
    private boolean stabilizationTimerScheduled;
    private volatile long reviewGeneration;
    private record ReviewWindow(long generation, long shownAtMillis, long deadlineMillis, int pageIndex) { }
    private record ReviewGesture(long startedAtMillis, ReviewWindow window) {
        boolean isInReview() {
            return window != null && startedAtMillis >= window.shownAtMillis
                    && startedAtMillis < window.deadlineMillis;
        }
    }
    private volatile ReviewWindow reviewWindow;
    private volatile ReviewGesture pendingGlassesGesture;
    private volatile ReviewGesture queuedRetake;
    private long reviewViewGeneration = CaptureSurface.NO_VIEW_GENERATION;
    private boolean autoCommitArmed;
    private boolean autoCommitScheduled;
    private long reviewDeadlineMillis;
    private boolean autoCaptureEnabled;
    private boolean manualCaptureRequested;
    private boolean ocrInFlight;
    private volatile boolean finishCaptureRequested;
    private long autoRunGeneration;
    private long futureCaptureEpoch;
    private boolean futureWatching;
    /** The wearer's pause: no camera, no page observation and an empty display until the next tap. */
    private volatile boolean capturePaused;
    private volatile boolean futureStopping;
    private boolean reacquiringCaptureGap;
    private volatile boolean localCameraUnknown;
    private static final long LOCAL_REVIEW_MILLIS = 3000;
    // For the use log, the controller's thread: when the end was asked for, and where the time of the review now
    // being shown went (-1: this showing did not save the photo again).
    private long endRequestedAtMillis;
    private long reviewPendingMillis = -1, reviewDecodeMillis = -1, reviewAskedAtMillis;
    private final UploadLog uploadLog = new UploadLog();
    private static final String UPLOAD_STOPPED = "保存・送信処理を停止しました。原本は保持しています";
    private volatile long sessionId;
    private int reviewIndex;
    private int reviewViewPage;
    private int reviewProblemCount;
    private int reviewViewPageCount;
    private List<String> currentHudLines =
            List.of("DocScan", "接続を待っています", "");

    public DocScanController(
            Context context,
            CaptureSurface link,
            JapaneseOcr ocr,
            Listener listener,
            ClientIdentity client
    ) {
        this.link = link;
        this.ocr = ocr;
        this.listener = listener;
        this.client = client;
        this.context = context.getApplicationContext();
        preferences = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        localRoot = new File(context.getFilesDir(), "local-scans");
        String localId = preferences.getString(KEY_LOCAL_SESSION, "");
        if (link.supportsLocalCaptureReview() && !localId.isEmpty()) {
            try { localSession = LocalCaptureSession.load(localRoot, localId); freeUnwatchedGap(localSession); }
            catch (IOException error) { localRestoreError = "保存した読取記録を復元できません"; }
        }
        if (link.supportsLocalCaptureReview()) {
            // Readings past use are cleared away at each start: finished ones, and ones left unfinished for over a day.
            // The one in hand stays, and so does every unfinished one that can still be taken up again.
            int retired = LocalCaptureSession.retirePast(localRoot, localId, System.currentTimeMillis());
            File files = context.getFilesDir();
            Thread sweep = new Thread(() -> {
                LocalCaptureSession.sweepRetired(localRoot);
                // Names and sizes only: what the glasses hold for this app, so that a full store is seen in the log.
                StringBuilder line = new StringBuilder("storage retired=" + retired);
                File[] kept = files.listFiles();
                if (kept != null) for (File entry : kept) {
                    long[] held = LocalCaptureSession.held(entry);
                    if (held[1] >= 1024 * 1024) line.append(' ').append(entry.getName()).append('=').append(held[1] / (1024 * 1024)).append("MB/").append(held[0]);
                }
                UseLog.i(LOG, line.toString());
            }, "local-scans-sweep");
            sweep.setDaemon(true);
            sweep.start();
        }
        captureReviewPersistence = new CaptureReviewPersistence(
                localSession == null ? new File(context.getFilesDir(), "pending-capture-v1.bin")
                        : new File(localSession.directory(), "pending.bin"));
        configuredServer = preferences.getString(KEY_SERVER, "");
        photoSettings = PhotoCaptureSettings.ofOrDefault(
                preferences.getInt(KEY_PHOTO_WIDTH, PhotoCaptureSettings.DEFAULT.width),
                preferences.getInt(KEY_PHOTO_HEIGHT, PhotoCaptureSettings.DEFAULT.height),
                preferences.getInt(KEY_PHOTO_QUALITY, PhotoCaptureSettings.DEFAULT.quality));
        documentId = preferences.getLong(KEY_DOCUMENT, 0);
        nextPageIndex = preferences.getInt(KEY_NEXT_PAGE, 0);
        sessionId = preferences.getLong(KEY_SESSION, 0);
        FallbackCommitMarker fallbackCommitMarker = localSession == null ? loadFallbackCommitMarker() : null;
        CaptureReviewStore.Pending restored = null;
        if (localSession != null) {
            documentId = localSession.documentId();
            nextPageIndex = localSession.pageCount();
            sessionId = localSession.sessionId();
            listeningMode = localSession.listening();
            mixedMode = localSession.mixed();
            listeningComplete = localSession.audioComplete();
            try {
                localSession.reconcileCandidates();
                if (new File(localSession.directory(), "pending.bin").exists()) {
                    restored = captureReviewPersistence.readPending();
                    if (localSession.contains(restored)) {
                        restored = null; // Commit reached disk before pending-file cleanup was interrupted.
                        captureReviewPersistence.clearAfterCommit();
                    }
                }
            } catch (IOException error) { localRestoreError = "保存写真を復元できません。原本は保持しています"; }
        } else if (localRestoreError == null) restored = captureReviewPersistence.loadOrNull();
        int recoveredCommittedPageIndex =
                captureReviewPersistence.consumeRecoveredCommittedPageIndex();
        boolean fallbackMatchesPending = false;
        if (fallbackCommitMarker != null) {
            committedRecoveryBlocked = true;
            recoveredCommittedPageIndex = Math.max(
                    recoveredCommittedPageIndex,
                    fallbackCommitMarker.pageIndex);
            if (restored == null || fallbackCommitMarker.matches(restored)) {
                fallbackMatchesPending = true;
                committedPendingLocked = restored;
            }
        }
        if (recoveredCommittedPageIndex >= 0) {
            committedRecoveryBlocked = true;
            nextPageIndex = Math.max(
                    nextPageIndex,
                    recoveredCommittedPageIndex + 1);
            boolean workflowPersisted = persistWorkflowSynchronously();
            if (workflowPersisted) {
                boolean recoveryCleaned =
                        fallbackCommitMarker != null && !fallbackMatchesPending;
                if (fallbackCommitMarker == null || fallbackMatchesPending) {
                    try {
                        captureReviewPersistence.clearAfterCommit();
                        recoveryCleaned = true;
                    } catch (IOException ignored) {
                        // Keep the fallback marker so another restart remains fail-closed.
                    }
                }
                boolean fallbackCleaned = clearFallbackOnlyAfterRecovery(
                        recoveryCleaned,
                        fallbackCommitMarker != null,
                        this::clearFallbackCommitMarkerSynchronously);
                if (recoveryCleaned && fallbackCleaned) {
                    if (fallbackMatchesPending) {
                        restored = null;
                    }
                    committedPendingLocked = null;
                    committedRecoveryBlocked = false;
                }
            }
        }
        if (restored != null) {
            captureReview.stage(restored);
            captureTargetPageIndex = restored.pageIndex;
            imageRotation = restored.rotationDegrees;
        }
    }

    public RelayState getState() {
        return state;
    }

    /** The finalized exam session, or 0 before one exists. */
    public long sessionId() {
        return sessionId;
    }

    /** The configured client, so a caller never builds an unconfigured one. */
    public DocScanApi api() {
        return api;
    }

    /**
     * Hands the task the client that every configuration queued so far has left: null when no server was accepted.
     * A configuration is applied on this controller's own thread, so {@link #api()} read right after one was asked
     * for is still the old client. The task runs on that thread too and must give long work to another.
     */
    public void afterConfiguration(java.util.function.Consumer<DocScanApi> task) {
        try {
            serial.execute(() -> task.accept(api));
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    /** Optional current-run diagnostic context; legacy/restored images do not gain an invented origin. */
    /** Where the camera leaves the clip of each frame it hands over as a photo; null for a camera that takes stills. */
    public void setClipInbox(ClipInbox inbox) {
        clipInbox = inbox;
    }

    public void setCaptureInspectionContextProvider(
            java.util.function.Supplier<CaptureInspectionOrigin.Context> provider) {
        inspectionContext = provider == null ? () -> null : provider;
    }

    private CaptureInspectionOrigin.Context inspectionContext() {
        try { return closed ? null : inspectionContext.get(); }
        catch (RuntimeException unavailable) { return null; }
    }

    private InspectionRequest inspectionRequest(LocalCaptureSession saved, int page) {
        long feedbackEpoch = invalidateInspectionFeedback();
        CaptureInspectionOrigin.Context run = inspectionContext();
        DocScanApi target = api;
        if (run == null || saved == null || saved != localSession || target == null) return null;
        synchronized (saved) {
            return saved.phase() != LocalCaptureSession.Phase.CAPTURE || !saved.server().equals(target.serverUrl())
                    ? null : new InspectionRequest(run, saved, target, saved.documentId(), page, feedbackEpoch);
        }
    }

    private void rememberInspection(InspectionRequest request, CaptureProvenance source) {
        if (request == null || source == null || closed || localCameraUnknown
                || request.saved != localSession || request.target != api || (request.page >= 0 && request.page != source.pageIndex)
                || !request.saved.id().equals(source.localSessionId) || !request.context.equals(inspectionContext())) return;
        // Retakes replace only the optional run association, never an original or its upload cursor.
        inspectionCaptures.entrySet().removeIf(entry -> entry.getValue().request.saved == request.saved
                && entry.getValue().source.pageIndex == source.pageIndex);
        inspectionCaptures.put(source.captureId, new InspectionCapture(request, source));
    }

    private CaptureInspectionOrigin inspectionOrigin(LocalCaptureSession saved, DocScanApi target,
                                                     CaptureProvenance source) {
        if (source == null) return null;
        InspectionCapture capture = inspectionCaptures.get(source.captureId);
        if (capture == null || closed || localCameraUnknown || !capture.source.equals(source)) return null;
        InspectionRequest request = capture.request;
        long document = saved.documentId();
        if (request.saved != saved || saved != localSession || request.target != target || target != api
                || !request.context.equals(inspectionContext()) || document <= 0 || document > Integer.MAX_VALUE
                || (request.document != 0 && request.document != document)) return null;
        return new CaptureInspectionOrigin(request.context, source, document);
    }

    private long invalidateInspectionFeedback() {
        long epoch = inspectionEpoch.incrementAndGet();
        inspectionFeedback.clear();
        if (link.supportsLocalCaptureReview()) link.showCaptureInspectionFeedback(null, () -> false);
        return epoch;
    }

    private boolean inspectionFeedbackCurrent(InspectionCapture capture, LocalCaptureSession.Page page) {
        if (capture == null || closed || localCameraUnknown || finishCaptureRequested) return false;
        InspectionRequest request = capture.request;
        if (request.feedbackEpoch != inspectionEpoch.get() || request.saved != localSession || request.target != api
                || !request.context.equals(inspectionContext())) return false;
        if (state != RelayState.READING && state != RelayState.AIMING && state != RelayState.STABILIZING
                && state != RelayState.CAPTURING && state != RelayState.CAPTURE_REVIEW) return false;
        synchronized (request.saved) {
            try {
                return request.saved.phase() == LocalCaptureSession.Phase.CAPTURE && !request.saved.captureGap()
                        && page.fileName.equals(request.saved.page(page.index).fileName);
            } catch (IOException unavailable) { return false; }
        }
    }

    private void startInspectionFeedback(InspectionCapture capture, LocalCaptureSession.Page page, JSONObject receipt) {
        if (!inspectionFeedbackCurrent(capture, page)) return;
        try {
            InspectionRequest request = capture.request;
            CaptureInspectionFeedback.Binding binding = CaptureInspectionFeedback.Binding.fromReceipt(
                    request.context, capture.source, request.saved.documentId(), receipt);
            if (binding == null) return;
            java.util.function.BooleanSupplier current = () -> inspectionFeedbackCurrent(capture, page);
            inspectionFeedback.start(binding, request.target::captureInspection, current,
                    notice -> link.showCaptureInspectionFeedback(notice, current));
        } catch (org.json.JSONException | RuntimeException unavailable) {
            // Optional diagnosis is independent of the already persisted image ACK.
        }
    }

    /**
     * Routes one deduplicated glasses gesture on the controller's serial
     * queue. Reading the state and applying the resulting command in the same
     * task prevents a queued action from being applied to a stale state.
     */
    public void onGlassesGesture(PressGestureInterpreter.Action gesture) {
        if (gesture == null) {
            return;
        }
        try {
            serial.execute(() -> handleGlassesGestureNow(gesture));
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    private void handleGlassesGestureNow(PressGestureInterpreter.Action gesture) {
        applyGlassesCommandNow(CaptureActionRouter.route(state, gesture));
    }

    /** Records the physical prefix before firmware classifies a tap. */
    public void onGlassesGestureStarted(long elapsedMillis) {
        if (link.supportsLocalCaptureReview()) {
            pendingGlassesGesture = new ReviewGesture(elapsedMillis, reviewForInput(elapsedMillis));
        }
    }

    private ReviewWindow reviewForInput(long elapsedMillis) {
        ReviewWindow window = reviewWindow;
        return window != null && (state == RelayState.CAPTURE_REVIEW || elapsedMillis < window.deadlineMillis)
                ? window : null;
    }

    public void onGlassesAction(GlassesInputAction action, long elapsedMillis) {
        ReviewGesture gesture = pendingGlassesGesture;
        if (gesture == null || elapsedMillis < gesture.startedAtMillis
                || elapsedMillis - gesture.startedAtMillis > GlassesInputNormalizer.MEASURED_CORRELATION_MILLIS) {
            gesture = new ReviewGesture(elapsedMillis, reviewForInput(elapsedMillis));
        }
        // Publish before queueing: a timer already ahead of this action must wait for it.
        if (action == GlassesInputAction.SHORT_TAP && gesture.isInReview()) queuedRetake = gesture;
        enqueueGlassesAction(action, gesture);
    }

    /** Routes local, normalized input against the state at execution time. */
    public void onGlassesAction(GlassesInputAction action) {
        enqueueGlassesAction(action, null);
    }

    private void enqueueGlassesAction(GlassesInputAction action, ReviewGesture gesture) {
        if (action == null) {
            return;
        }
        try {
            serial.execute(() -> {
                if (retaking && !retakeFromAnswers) awaitRetake(); // a gesture: the wearer is there
                if (link.supportsLocalCaptureReview() && state != RelayState.REVIEW) {
                    if (action == GlassesInputAction.BACK) {
                        finishLocalCaptureNow();
                    } else if (action == GlassesInputAction.SHORT_TAP) {
                        try {
                            if (gesture != null && gesture.window != null
                                    && (!gesture.isInReview() || gesture.window.generation != reviewGeneration)) {
                                listener.onUpdate(state, currentHudLines,
                                        "Late review tap ignored for page index " + gesture.window.pageIndex);
                                return;
                            }
                            manualCaptureNow();
                        } finally {
                            if (queuedRetake == gesture) queuedRetake = null;
                        }
                    }
                    return;
                }
                applyGlassesCommandNow(CaptureActionRouter.route(state, action));
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    private void applyGlassesCommandNow(CaptureActionRouter.Command command) {
        switch (command) {
            case ARM_NEXT:
                captureNextPageNow();
                break;
            case ARM_PREVIOUS:
                recapturePreviousPageNow();
                break;
            case ARM_RETAKE:
                retakePendingCaptureNow(null);
                break;
            case TAKE_PHOTO:
                triggerArmedCaptureNow();
                break;
            case CANCEL_AIMING:
                cancelAimingNow();
                break;
            case FINISH_READING:
                finishReadingNow();
                break;
            case CONFIRM_CAPTURE:
                confirmPendingCaptureNow();
                break;
            case NEXT_REVIEW:
                nextReviewItemNow();
                break;
            case PREVIOUS_REVIEW:
                previousReviewItemNow();
                break;
            case START_NEW_DOCUMENT:
                startNewDocumentNow();
                break;
            default:
                break;
        }
    }

    public long documentId() { return documentId; }

    /** The startup screen can offer recovery without making an HTTP request. */
    public boolean hasLocalSession() { return localSession != null || localRestoreError != null; }

    public Integer studyTargetFor(long serverSessionId) {
        LocalCaptureSession saved = localSession;
        if (serverSessionId <= 0) return null;
        if (saved != null) return saved.sessionId() == serverSessionId ? saved.reviewTargetPercent() : null;
        return serverSessionId == sessionId ? legacyTarget(KEY_LEGACY_REVIEW_TARGET) : null;
    }

    private Integer legacyTarget(String key) {
        return preferences.contains(key) ? preferences.getInt(key, 100) : null;
    }
    public boolean hasSavedWorkflow() { return !savedCaptures().isEmpty(); }
    public boolean isListeningMode() { return listeningMode; }
    public boolean isMixedMode() { return mixedMode; }

    /** Media shares the local UUID and its validated origin, never just an HTTP document number. */
    public File localCaptureDirectory() throws IOException {
        LocalCaptureSession saved = localSession;
        if (saved == null || !saved.server().equals(configuredServer)) throw new IOException("録音の読取記録と接続先を確認してください");
        return saved.directory();
    }

    /** Read-only durable binding; comparison media never creates or changes server IDs. */
    public static final class LocalCaptureBinding {
        public final String localId, server;
        public final long documentId, sessionId;
        public final DocScanApi api;
        private LocalCaptureBinding(LocalCaptureSession saved, DocScanApi api) {
            localId=saved.id(); server=saved.server(); documentId=saved.documentId(); sessionId=saved.sessionId(); this.api=api;
        }
    }
    public LocalCaptureBinding localCaptureBinding() {
        LocalCaptureSession saved=localSession; DocScanApi target=api;
        if (closed || saved == null || target == null) return null;
        synchronized (saved) {
            if (saved.phase() == LocalCaptureSession.Phase.CLOSED || !saved.server().equals(target.serverUrl())) return null;
            LocalCaptureBinding binding=new LocalCaptureBinding(saved,target);
            return closed || saved != localSession || target != api ? null : binding;
        }
    }

    public static final class SavedCapture {
        public final String id;
        public final String label;
        public final boolean listening;
        public final boolean mixed;
        private SavedCapture(String id, String label, boolean listening) { this(id, label, listening, false); }
        private SavedCapture(String id, String label, boolean listening, boolean mixed) {
            this.id = id; this.label = label; this.listening = listening; this.mixed = mixed;
        }
    }

    /** Only unfinished records; starting a new scan never hides an earlier one. */
    public List<SavedCapture> savedCaptures() {
        List<SavedCapture> result = new ArrayList<>();
        File[] directories = LocalCaptureSession.folders(localRoot);
        {
            for (File directory : directories) {
                try {
                    LocalCaptureSession saved = LocalCaptureSession.load(localRoot, directory.getName());
                    if (!saved.unfinished()) continue;
                    String date = new SimpleDateFormat("M/d HH:mm", Locale.JAPAN)
                            .format(new Date(new File(directory, "state.properties").lastModified()));
                    result.add(new SavedCapture(saved.id(), date + (saved.mixed() ? " 合同英語 " : saved.listening() ? " 音声 " : " 通常 ")
                            + saved.pageCount() + "枚" + (saved.answersPending() ? " 答え待ち" : ""), saved.listening(), saved.mixed()));
                } catch (IOException error) {
                    result.add(new SavedCapture(directory.getName(), "保存記録の復旧が必要", false));
                }
            }
        }
        if (localSession == null && localRestoreError == null && (captureReview.hasPending() || documentId > 0)) {
            result.add(new SavedCapture("", "以前の読取", listeningMode));
        }
        return result;
    }

    /**
     * The answers of this server session are saved on the glasses: its reading no longer waits for them and leaves
     * the list of readings to go back to (LocalCaptureSession.answersPending).
     */
    public void answersSaved(long session) {
        try {
            serial.execute(() -> {
                if (session <= 0) return;
                try {
                    if (localSession != null && localSession.sessionId() == session) { localSession.answersArrived(); return; }
                    for (File directory : LocalCaptureSession.folders(localRoot)) {
                        LocalCaptureSession saved = LocalCaptureSession.load(localRoot, directory.getName());
                        if (saved.sessionId() == session) { saved.answersArrived(); return; }
                    }
                } catch (IOException | RuntimeException unreadable) {
                    // The entry stays listed; taking it up again fetches the same answers and settles it then.
                }
            });
        } catch (RejectedExecutionException ignored) { /* The activity is closing. */ }
    }

    /** Persist the operator's explicit exit before the Activity disappears. */
    public boolean closeLocalSession() {
        try {
            if (localSession != null) localSession.close();
            closed = true;
            if (api != null && link.supportsLocalCaptureReview()) api.cancelRequests();
            return true;
        } catch (IOException error) { return false; }
    }

    public void configureForLocalStart(String server, String key, int rotation) {
        configureAsync(server, key, rotation, false);
    }

    public void startLocalSession(boolean listening) {
        startLocalSession(listening, accepted -> { });
    }

    public void startLocalSession(boolean listening, java.util.function.Consumer<Boolean> selection) {
        startLocalSession(listening ? "listening" : "written", selection);
    }

    public void startLocalSession(String examType, java.util.function.Consumer<Boolean> selection) {
        startLocalSession(examType, 100, selection);
    }

    public void startLocalSession(String examType, int targetScorePercent, java.util.function.Consumer<Boolean> selection) {
        serial.execute(() -> {
            if (!link.supportsLocalCaptureReview() || !requireApi() || captureLease.isUnresolved()
                    || state.isCaptureInProgress() || state == RelayState.AIMING || state == RelayState.FINALIZING
                    || localNetworkBusy || futureWatching || futureStopping || closed) { selection.accept(false); return; }
            boolean accepted = false;
            try {
                LocalCaptureSession next = LocalCaptureSession.create(localRoot, configuredServer, examType, targetScorePercent);
                if (!preferences.edit().putString(KEY_LOCAL_SESSION, next.id()).remove(KEY_DOCUMENT)
                        .remove(KEY_NEXT_PAGE).remove(KEY_SESSION).remove(KEY_LEGACY_TARGET).remove(KEY_LEGACY_REVIEW_TARGET)
                        .remove(KEY_COMMITTED_PAGE)
                        .remove(KEY_COMMITTED_JPEG_SHA256).commit()) throw new IOException("読取記録を選択できません");
                // The previous session and its pending file stay in their original directory.
                localSession = next;
                inspectionCaptures.clear();
                invalidateInspectionFeedback();
                localRestoreError = null;
                localUploadBlocked = false;
                captureReviewPersistence = new CaptureReviewPersistence(new File(next.directory(), "pending.bin"));
                captureReview.clear();
                committedPendingLocked = null;
                committedRecoveryBlocked = false;
                documentId = sessionId = 0;
                nextPageIndex = 0;
                captureTargetPageIndex = -1;
                retryCursor.clear();
                autoCaptureEnabled = false;

                listeningMode = next.listening();
                mixedMode = next.mixed();
                listeningComplete = listeningFailed = finishCaptureRequested = false;
                listener.onCaptureReviewCleared();
                accepted = true;
                selection.accept(true);
                publish(RelayState.READY, List.of("読取を開始", "用紙全体を入れてください", ""), "Started local capture session");
                // A clip that a reading before this one left behind (up to 156 MB) stayed until this one's first
                // review. Here, before the camera is asked for anything; a reading taken up again keeps the inbox,
                // as its page under review may still wait for its clip there.
                ClipInbox inbox = clipInbox;
                if (inbox != null) inbox.discardExcept(java.util.Set.of());
                startLocalCapture(false);
            } catch (Exception error) { fail("読取を開始できません", error); if (!accepted) selection.accept(false); }
        });
    }

    public void resumeLocalSession() {
        resumeLocalSession(localSession == null ? "" : localSession.id());
    }

    public void resumeLocalSession(String id) {
        resumeLocalSession(id, accepted -> { });
    }

    public void resumeLocalSession(String id, java.util.function.Consumer<Boolean> selection) {
        resumeLocalSession(id, null, selection);
    }

    public void resumeLocalSession(String id, Integer selectedTarget, java.util.function.Consumer<Boolean> selection) {
        serial.execute(() -> {
            if (closed || localNetworkBusy || futureWatching || futureStopping || captureLease.isUnresolved() || state.isCaptureInProgress()
                    || state == RelayState.AIMING || state == RelayState.FINALIZING || !requireApi()) {
                selection.accept(false); return;
            }
            boolean accepted = false;
            try {
                if (id.isEmpty()) {
                    if (localRestoreError != null) { fail(localRestoreError, null); selection.accept(false); return; }
                    if (selectedTarget != null && !listeningMode && link.supportsLocalCaptureReview()) {
                        if (!StudyReview.supportsTarget(selectedTarget)) throw new IOException("目標得点率が不正です");
                        preferences.edit().putInt(KEY_LEGACY_TARGET, selectedTarget).apply();
                    }
                    accepted = true;
                    selection.accept(true);
                    resumeNow(); return;
                }
                LocalCaptureSession saved = LocalCaptureSession.load(localRoot, id);
                saved.reconcileCandidates();
                freeUnwatchedGap(saved);
                if (!saved.server().equals(configuredServer)) {
                    fail("中断資料と接続先が異なります", null); selection.accept(false); return;
                }
                File pendingFile = new File(saved.directory(), "pending.bin");
                CaptureReviewPersistence persistence = new CaptureReviewPersistence(pendingFile);
                CaptureReviewStore.Pending pending = pendingFile.exists() ? persistence.readPending() : null;
                if (pending != null && saved.contains(pending)) pending = null;
                if (!preferences.edit().putString(KEY_LOCAL_SESSION, saved.id()).commit()) {
                    throw new IOException("読取記録を選択できません");
                }
                if (selectedTarget != null && (!saved.listening() || saved.sessionId() == 0)) saved.setTargetScorePercent(selectedTarget);
                saved.resume();
                localSession = saved;
                inspectionCaptures.clear();
                invalidateInspectionFeedback();
                localRestoreError = null;
                localUploadBlocked = false;
                captureReviewPersistence = persistence;
                captureReview.clear();
                if (pending != null) captureReview.stage(pending);
                captureTargetPageIndex = pending == null ? -1 : pending.pageIndex;
                if (pending != null) imageRotation = pending.rotationDegrees;
                documentId = saved.documentId();
                sessionId = saved.sessionId();
                nextPageIndex = saved.pageCount();
                committedPendingLocked = null;
                committedRecoveryBlocked = false;
                retryCursor.clear();
                listeningComplete = listeningFailed = finishCaptureRequested = false;
                listeningMode = saved.listening();
                mixedMode = saved.mixed();
                listeningComplete = saved.audioComplete();
                accepted = true;
                selection.accept(true);
                if (saved.phase() == LocalCaptureSession.Phase.REVIEW) {
                    if (mixedMode) startLocalCapture(true);
                    publish(RelayState.REVIEW, List.of("答案を再開", "", ""), "Resumed saved answer session");
                    queueLocalUpload();
                    return;
                }
                if (saved.phase() == LocalCaptureSession.Phase.ANALYSIS) {
                    if (mixedMode) listener.onListeningReady(saved.directory(), saved.documentId(), true);
                    finishCaptureRequested = true;
                    publish(RelayState.FINALIZING, List.of("解析を再開", "資料は保存済み", ""), "Resumed saved analysis");
                } else if (captureReview.hasPending()) {
                    publishCaptureReview(captureReview.peek(), "Resumed local pending photo", true);
                    if (listeningMode) startLocalCapture(true); else lookForPagesAfterThisReview();
                } else if (promoteFutureCandidate()) {
                    if (listeningMode) startLocalCapture(true); else lookForPagesAfterThisReview();
                } else {
                    publish(RelayState.READING, List.of("読取を再開", nextPageIndex + "枚保存済み", ""), "Resumed local capture");
                    startLocalCapture(true);
                }
                queueLocalUpload();
            } catch (Exception error) { fail("読取を復元できません", error); if (!accepted) selection.accept(false); }
        });
    }

    public void setListeningMode(boolean enabled) { listeningMode = enabled && link.supportsLocalCaptureReview(); mixedMode = false; }

    public void setManualCapture(boolean enabled) { manualOnly = enabled; }

    public boolean isManualCapture() { return manualOnly; }

    public void completeListening() {
        serial.execute(() -> {
            if (listeningFailed) return;
            listeningComplete = true;
            if (mixedMode && localSession != null) {
                try { localSession.completeAudio(); queueLocalUpload(); }
                catch (IOException error) { fail("原音完成を保存できません", error); }
            } else finishReadingNow();
        });
    }

    public void onListeningError() {
        try { serial.execute(() -> {
            listeningFailed = true;
            if (mixedMode) {
                publish(state, List.of("録音を確認してください", "紙の読取は継続", "原音は削除しません"),
                        "Mixed recording stopped; paper capture continues; original audio retained");
                return;
            }
            autoCaptureEnabled = false;
            autoRunGeneration++;
            link.pausePreview();
            listener.onAutoCaptureChanged(false);
            reviewGeneration++;
            autoCommitArmed = false;
            publish(RelayState.ERROR, List.of("録音が中断されました", "原音は保存済み", "終了して録音を確認"),
                    "Listening stopped; original audio retained");
        }); } catch (RejectedExecutionException ignored) { }
    }

    /**
     * A reading taken up again at a page under review: once that page is saved, pages are looked for as in a
     * capture just started. The start itself cannot be made behind a review, and without this the reading saved
     * that one page and took no other.
     */
    private void lookForPagesAfterThisReview() {
        if (manualOnly || autoCaptureEnabled) return;
        autoCaptureEnabled = true;
        listener.onAutoCaptureChanged(true);
    }

    private void startLocalCapture(boolean resume) throws Exception {
        if (!link.supportsLocalCaptureReview()) return;
        if (listeningMode) {
            listener.onListeningReady(localCaptureDirectory(), documentId, resume);
            queueLocalUpload();
        }
        if (!listeningMode || (mixedMode && localSession.phase() == LocalCaptureSession.Phase.CAPTURE)) startAutoCaptureNow();
    }

    private void manualCaptureNow() {
        if (localCameraUnknown || futureStopping || (finishCaptureRequested && state != RelayState.CAPTURE_REVIEW) || captureLease.isTimedOut()
                || state == RelayState.FINALIZING || state == RelayState.UPLOADING) return;
        // An end asked for stays asked for: the retake of the last page is saved and the capture ends then. It used
        // to be dropped here, and the wearer waited for answers while the camera went on taking pages.
        manualCaptureRequested = true;
        autoRunGeneration++;
        autoCommitArmed = false;
        reviewGeneration++;
        reviewWindow = null;
        // A tap never starts a second photo while the current lease is unresolved.
        if (state == RelayState.CAPTURING || ocrInFlight) return;

        if (state == RelayState.CAPTURE_REVIEW) {
            retakePendingCaptureNow(null);
        } else if (state != RelayState.AIMING && state != RelayState.STABILIZING) {
            if (futureWatching) {
                // An issued future original owns the camera until the idle
                // acknowledgement. Review it first instead of shooting the same
                // page index again for this tap.
                stopFutureObservation(() -> {
                    if (localCameraUnknown || finishCaptureRequested || state != RelayState.READING) return;
                    if (promoteFutureCandidate()) return;
                    reacquiringCaptureGap = localSession != null && localSession.captureGap()
                            && localSession.candidateCount() == 0;
                    captureNextPageNow();
                });
                return;
            }
            reacquiringCaptureGap = localSession != null && localSession.captureGap()
                    && localSession.candidateCount() == 0;
            captureNextPageNow();
        } else if (state == RelayState.AIMING && captureGuideAcknowledged) {
            triggerArmedCaptureNow();
        }
    }

    /**
     * One tap during local capture (operator, 2026-11-12): the display clears and the camera stops; the next
     * tap brings both back. The same page is not taken again on return; a different one is.
     *
     * <p>The tap counts in the turn it is made in. Until 2026-11-16 it only booked the pause for after the page
     * in hand, which on the clip route is up to 13 s away: worn, the display stayed on, the wearer tapped again,
     * and those taps were read as the double tap that ends the capture (register 1-16). So the flag is set here,
     * on the caller's thread: the display follows at once, and the caller, which sees the flag before its next
     * gesture, passes no double tap on as an end while it is set. Nothing is saved while it is set either; a
     * page the tap interrupts is kept and gets its own review on return.</p>
     */
    public void toggleCapturePause() {
        if (!pauseApplies()) return;
        capturePaused = !capturePaused;
        try {
            serial.execute(() -> {
                if (!pauseApplies()) {
                    // The capture ended or failed while the tap was on its way: no pause is left behind it, and
                    // the display, which may have cleared for the tap, hears of it.
                    capturePaused = false;
                    listener.onUpdate(state, currentHudLines, "Tap dropped: the capture is no longer running");
                } else if (capturePaused) pauseCaptureNow();
                else resumeCaptureNow();
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    public boolean isCapturePaused() { return capturePaused; }

    /** Local capture that has neither ended nor failed. Also read on the caller's thread: every field is volatile. */
    private boolean pauseApplies() {
        return !closed && link.supportsLocalCaptureReview() && !localCameraUnknown && !finishCaptureRequested
                && state != RelayState.FINALIZING && state != RelayState.UPLOADING
                && state != RelayState.REVIEW && state != RelayState.ERROR;
    }

    private void pauseCaptureNow() {
        autoRunGeneration++; // a page-ready callback already on its way must not arm a photo
        // The review's countdown from before the pause is dead, whenever it falls due. It used to be stopped only by
        // the pause flag, which the tap that brings the wearer back takes off on its own thread: a countdown that fell
        // due behind the cleared display, while this thread was busy, then saved the page before the return was
        // worked off, without the review a return gives it (found by CaptureInvariantsTest, 2026-11-18).
        // Unarmed with it: the return and the end both show an unarmed review afresh with its three seconds. Left
        // armed, an end that overtook the return waited for the countdown that had just been retired.
        reviewGeneration++;
        autoCommitArmed = false;
        if (state == RelayState.AIMING || state == RelayState.STABILIZING) {
            // Nothing has been asked of the camera yet: the page stays untaken and is looked for again on return.
            clearArmedCapture();
            state = captureReview.hasPending() ? RelayState.CAPTURE_REVIEW
                    : documentId > 0 ? RelayState.READING : RelayState.READY;
        }
        stopFutureObservation(() -> {
            if (!pauseApplies()) return;
            // The wearer came back before the camera had stopped. A page seen meanwhile was not taken and its
            // one notice is spent, so the return is gone through again now that a page can be asked for.
            if (!capturePaused) { resumeCaptureNow(); return; }
            if (captureLease.isUnresolved()) {
                // A clip being recorded ends here and what it has is the page. A still the camera has been asked
                // for cannot be cut short: it lands first, and handlePhoto closes its camera. Either page waits,
                // unseen, for the return. A still that was only being prepared (up to ten seconds of waiting for
                // a still head) is given up by the camera, which answers through onPhotoNotStarted; so is a clip
                // that has not yet the still frames of a page (2026-11-19): it is recorded again on return.
                link.pauseForReturn();
                listener.onUpdate(state, currentHudLines, "Capture paused by the wearer; the page in hand is kept");
                return;
            }
            link.pausePreview();
            // The photo under review, or one saved while the camera was stopping, is held for the return too.
            if (captureReview.hasPending() || promoteFutureCandidate()) {
                listener.onUpdate(state, currentHudLines, "Capture paused by the wearer; a page waits for its review");
                return;
            }
            publish(documentId > 0 ? RelayState.READING : RelayState.READY, List.of("", "", ""),
                    "Capture paused by the wearer");
        });
    }

    private void resumeCaptureNow() {
        CaptureReviewStore.Pending held = captureReview.peek();
        if (state == RelayState.CAPTURE_REVIEW && held != null) {
            // Shown afresh: whatever it had of its three seconds ran out behind a cleared display.
            // Always with its three seconds: a retake asked for and then paused had taken them away for good.
            publishCaptureReview(held, "Capture resumed by the wearer; the held page gets its own review", true);
        } else if (state == RelayState.READY || state == RelayState.READING) {
            publishAutoWaiting("撮影を再開しました", "", "Capture resumed by the wearer");
            waitForNextPage();
        } else {
            listener.onUpdate(state, currentHudLines, "Capture resumed by the wearer");
        }
    }

    /** Whether pages the phone asked for are still to be taken again: their numbers stay on the display meanwhile. */
    public boolean isRetaking() { return retaking; }

    /**
     * How long pages the phone asked for are waited for while nothing is taken and no gesture is made. The phone asks
     * once the clips are gathered, a minute or more after the end (83 s on 2026-11-20), when the display is dark and
     * the wearer waits for answers: nobody may be looking. Then the booklet goes out as it is, and the answers list
     * those captures to take again.
     */
    static final long RETAKE_WAIT_MILLIS = 60_000;
    private long retakeWait;

    /** The minute begins anew: when the pages are asked for, with every gesture and with every page taken again. */
    private void awaitRetake() {
        long token = ++retakeWait;
        watchdog.schedule(() -> {
            try { serial.execute(() -> retakeWaitedOut(token)); } catch (RejectedExecutionException ignored) { }
        }, RETAKE_WAIT_MILLIS, TimeUnit.MILLISECONDS);
    }

    private void retakeWaitedOut(long token) {
        if (token != retakeWait || closed || !retaking || retakeFromAnswers) return;
        if (capturePaused || state.isCaptureInProgress() || state == RelayState.AIMING || state == RelayState.STABILIZING
                || captureReview.hasPending() || captureLease.isUnresolved()) {
            awaitRetake(); // the wearer is at it, or has cleared the display on purpose
            return;
        }
        UseLog.i(LOG, "retake_unanswered pages=" + retakeNumbers());
        finishLocalCaptureNow();
    }

    /**
     * An ordinary written reading that holds no page, with none under review and none being taken: there is nothing
     * to end, so the display lets a double tap leave it. Read from the display's thread.
     */
    public boolean nothingTakenYet() {
        LocalCaptureSession saved = localSession;
        RelayState now = state;
        return !closed && saved != null && !listeningMode && !mixedMode && !retaking && saved.pageCount() == 0
                && (now == RelayState.READY || now == RelayState.READING || now == RelayState.AIMING
                        || now == RelayState.STABILIZING)
                && !captureReview.hasPending() && !captureLease.isUnresolved();
    }

    /** The pages (indexes) the phone found not whole are taken again in place; see {@link #retakeQueue}. */
    void retakePages(List<Integer> pageIndexes) {
        List<Integer> asked = new ArrayList<>(pageIndexes);
        try { serial.execute(() -> retakePagesNow(asked)); } catch (RejectedExecutionException ignored) { }
    }

    private void retakePagesNow(List<Integer> asked) {
        LocalCaptureSession saved = localSession;
        if (closed || saved == null || !link.supportsLocalCaptureReview() || state == RelayState.ERROR) return;
        retakeQueue.clear();
        for (int index : asked) if (index >= 0 && index < saved.pageCount() && !retakeQueue.contains(index)) retakeQueue.add(index);
        if (retakeQueue.isEmpty()) {
            // Nothing this reading holds was asked for: the booklet goes out (the check is not made twice).
            if (saved.phase() == LocalCaptureSession.Phase.ANALYSIS) queueLocalUpload();
            return;
        }
        try { saved.setPhase(LocalCaptureSession.Phase.CAPTURE); }
        catch (IOException error) { retakeQueue.clear(); fail("撮り直しを保存できません", null); return; }
        retaking = true;
        finishCaptureRequested = false;
        capturePaused = false;
        manualCaptureRequested = false;
        List<Integer> numbers = retakeNumbers();
        UseLog.i(LOG, "retake_asked pages=" + numbers);
        listener.onRetakeRequested(numbers);
        publish(RelayState.READING, List.of(retakeLine(numbers), "", ""), "The phone asked for pages to be taken again");
        // The camera watches again. What is in view at this moment is not the page: the wearer has only just been
        // told and has not opened it (on the desk, 2026-11-19, the view in hand was recorded 0.7 s after the numbers
        // came up). The page is the next view that differs from it and lies still; a forward swipe takes what is in
        // view.
        link.resetPageDetection();
        link.passOverViewInHand();
        if (autoCaptureEnabled) { autoRunGeneration++; waitForNextPage(); }
        else startAutoCaptureNow();
        if (!retakeFromAnswers) awaitRetake();
    }

    /**
     * Whether pages of the reading in hand can be taken again now that its answers are being read (the last net:
     * what only the reading could tell, the answer bundle's {@code retake}). Read from the display's thread.
     */
    public boolean canRetakeAnswered(List<Integer> pageIndexes) {
        LocalCaptureSession saved = localSession;
        if (closed || saved == null || state != RelayState.REVIEW || saved.sessionId() == 0
                || saved.phase() != LocalCaptureSession.Phase.REVIEW || !link.supportsLocalCaptureReview()) return false;
        for (int index : pageIndexes) if (index >= 0 && index < saved.pageCount()) return true;
        return false;
    }

    /**
     * The wearer takes these pages (indexes) again after reading the answers. They are taken in place like the pages
     * the phone asks for before anything is sent; before the first of them is sent the phone is told that the
     * booklet takes pages again (queueLocalUpload), and after the end the booklet is read again with them.
     */
    public void retakeAnswered(List<Integer> pageIndexes) {
        retakeAnswered(pageIndexes, null);
    }

    public void retakeAnswered(List<Integer> pageIndexes, Integer selectedTarget) {
        List<Integer> asked = new ArrayList<>(pageIndexes);
        try { serial.execute(() -> {
            LocalCaptureSession saved = localSession;
            if (!canRetakeAnswered(asked)) return;
            try {
                if (selectedTarget != null && !saved.listening()) saved.setTargetScorePercent(selectedTarget);
                saved.setRetakeReopen(true);
            } catch (IOException error) { fail("撮り直しを保存できません", null); return; }
            retakeTouched = false;
            retakeFromAnswers = true;
            retakePagesNow(asked);
        }); } catch (RejectedExecutionException ignored) { }
    }

    /**
     * The wearer double-taps in the retake begun from the answers before any page of it is taken or being taken: the
     * retake is left. The reading is as it was while its answers were read, nothing is sent or read again, and the
     * display is told ({@link Listener#onRetakeLeft}), which ends the writing as the double tap on the answers did
     * before pages were listed there. True when the retake was left.
     */
    private boolean leaveUntouchedRetakeNow() {
        LocalCaptureSession saved = localSession;
        if (closed || saved == null || !retaking || !retakeFromAnswers || retakeTouched || state.isCaptureInProgress()
                || captureReview.hasPending() || captureLease.isUnresolved()) return false;
        UseLog.i(LOG, "retake_left pages=" + retakeNumbers() + " untouched");
        retakeQueue.clear();
        retaking = false;
        retakeFromAnswers = false;
        finishCaptureRequested = true;
        autoRunGeneration++;
        clearArmedCapture();
        link.pausePreview();
        try {
            saved.setRetakeReopen(false);
            saved.setPhase(LocalCaptureSession.Phase.REVIEW);
            saved.answersArrived(); // they are saved on the glasses already: nothing is waited for
        } catch (IOException error) { fail("撮り直しの取消を保存できません", null); return true; }
        state = RelayState.REVIEW; // no update of its own: the display ends the writing
        listener.onRetakeLeft();
        return true;
    }

    private List<Integer> retakeNumbers() {
        List<Integer> numbers = new ArrayList<>();
        for (int index : retakeQueue) numbers.add(index + 1);
        return numbers;
    }

    private static String retakeLine(List<Integer> numbers) {
        StringBuilder line = new StringBuilder("再撮影 ");
        for (int place = 0; place < numbers.size(); place++) line.append(place == 0 ? "" : "・").append(numbers.get(place));
        return line.toString();
    }

    /** The page the next capture is: the first one still asked for again, else the next new page. */
    private int nextCaptureIndex() {
        Integer again = retakeQueue.peekFirst();
        return again != null ? again : nextPageIndex;
    }

    private void finishLocalCaptureNow() {
        if (leaveUntouchedRetakeNow()) return;
        invalidateInspectionFeedback();
        capturePaused = false;
        retakeFromAnswers = false;
        if (retaking) UseLog.i(LOG, "retake_left pages=" + retakeNumbers());
        retakeQueue.clear(); // the wearer ends it: the booklet goes out as it is
        retaking = false;
        if (!finishCaptureRequested) {
            endRequestedAtMillis = android.os.SystemClock.elapsedRealtime();
            UseLog.i(LOG, "end_requested state=" + state);
        }
        finishCaptureRequested = true;
        autoRunGeneration++;
        stopFutureObservation(this::finishLocalCaptureWhenCameraIdle);
    }

    private void finishLocalCaptureWhenCameraIdle() {
        link.pausePreview();
        if (captureLease.isUnresolved() || ocrInFlight
                || state == RelayState.UPLOADING || state == RelayState.FINALIZING) return;
        CaptureReviewStore.Pending held = captureReview.peek();
        if (held != null && held.needsSceneRecapture() && dropPageThatCanOnlyBeRetaken(held)) state = RelayState.READING;
        if (state == RelayState.CAPTURE_REVIEW) {
            if (!autoCommitArmed) publishCaptureReview(captureReview.peek(), "Retry retained photo after operator action", true);
            return; // keep the last full review window
        }
        clearArmedCapture();

        if (captureReview.peek() != null) {
            publishCaptureReview(captureReview.peek(), "Review last photo before finishing", true);
            return;
        }
        state = RelayState.READING;
        finishReadingNow();
    }

    /**
     * The end was asked for over a page that can never be saved: its capture result did not match what was asked of
     * the sensor, and only a retake settles that. It leaves the review unsaved, and its original stays in the
     * reading's folder. Left under review it was shown again, without its three seconds, at every double tap: the
     * capture could be ended only by retaking that page first. False when the original could not be moved: the page
     * then stays under review as before.
     */
    private boolean dropPageThatCanOnlyBeRetaken(CaptureReviewStore.Pending held) {
        if (localSession == null) return false;
        try {
            localSession.setAsidePending();
            // The mark such a photo leaves (a scene seen and not taken) goes with it: left standing, it refused this
            // very end, or, with no page saved, stopped the capture that then goes on (CaptureInvariantsTest).
            freeUnwatchedGap(localSession);
            captureReviewPersistence.clear();
        } catch (IOException kept) {
            return false;
        }
        captureReview.clear(held);
        captureTargetPageIndex = -1;
        autoCommitArmed = false;
        reviewGeneration++;
        reviewWindow = null;
        manualCaptureRequested = false;
        listener.onCaptureReviewCleared();
        listener.onUpdate(state, currentHudLines, "Page index " + held.pageIndex
                + " left the review unsaved at the end: it could only be retaken; its original is kept");
        return true;
    }

    /** A hidden/covered still must receive a fresh uninterrupted review window. */
    public void onCaptureReviewHidden(long generation) {
        try { serial.execute(() -> {
            if (generation == reviewViewGeneration && state == RelayState.CAPTURE_REVIEW) {
                reviewGeneration++;
                autoCommitScheduled = false;
                reviewDeadlineMillis = 0;
            }
        }); } catch (RejectedExecutionException ignored) { /* Activity is closing. */ }
    }

    /**
     * Re-presents the current workflow view after the glasses' system
     * double-tap exits a CustomView to the default menu. This does not advance
     * state, register a photo, or request a photo.
     */
    public void restoreGlassesViewAfterMenuExit() {
        try {
            serial.execute(this::restoreGlassesViewAfterMenuExitNow);
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    private void restoreGlassesViewAfterMenuExitNow() {
        if (!linkReady || state == RelayState.DISCONNECTED) {
            return;
        }
        // Deliberately not consulting isCustomViewOpened() here. This runs only
        // when an AI-exit arrived and no open callback followed within 650 ms,
        // so our own bookkeeping already proves the view is not confirmed open.
        // The service disagrees: every close callback on this firmware reports
        // remoteStillOpen=true, including the ones the user caused by leaving
        // for the default screen. Trusting it stranded the operator on the home
        // screen, because recovery skipped itself every single time.
        long restoredGeneration;
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (state == RelayState.CAPTURE_REVIEW && pending != null) {
            publishCaptureReview(
                    pending,
                    "Re-presented pending review after a lifecycle close; no operator action inferred");
            return;
        }
        if ((state == RelayState.AIMING || state == RelayState.STABILIZING)
                && armedPageIndex >= 0) {
            if (state == RelayState.STABILIZING) {
                // A system-menu exit pauses the shutter countdown. Invalidate
                // any previously scheduled takePhoto and start a fresh delay
                // only after the restored guide is acknowledged by the glass.
                aimingGeneration++;
                stabilizationTimerScheduled = false;
            }
            restoredGeneration = link.showCaptureAiming(
                    armedPageIndex + 1,
                    armedReplacingPending,
                    state == RelayState.STABILIZING);
            if (restoredGeneration != CaptureSurface.NO_VIEW_GENERATION) {
                trackCaptureGuideOpen(restoredGeneration);
            }
        } else {
            restoredGeneration = link.showHud(currentHudLines);
        }
        boolean restored =
                restoredGeneration != CaptureSurface.NO_VIEW_GENERATION;
        if (!restored
                && (state == RelayState.AIMING || state == RelayState.STABILIZING)) {
            rollbackCaptureGuideFailure(
                    "System-menu recovery failed; armed capture cancelled safely");
            return;
        }
        listener.onUpdate(
                state,
                currentHudLines,
                restored
                        ? "Restored DocScan glasses view after system-menu exit"
                        : "System-menu recovery could not reopen the glasses view");
    }

    public boolean isCaptureReconnectRequired() {
        return localCameraUnknown || captureLease.isTimedOut();
    }

    public boolean hasPendingCaptureReview() {
        return captureReview.hasPending();
    }

    public void onCustomViewAvailable(long generation, String purpose) {
        try {
            serial.execute(() -> onCustomViewAvailableNow(generation, purpose));
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    private void onCustomViewAvailableNow(long generation, String purpose) {
        if (state == RelayState.CAPTURE_REVIEW) {
            scheduleAutoCommitOnAck(generation, purpose);
            return;
        }
        if (generation != captureGuideViewGeneration
                || (state != RelayState.AIMING
                && state != RelayState.STABILIZING)) {
            return;
        }
        captureGuideAcknowledged = true;
        if (state == RelayState.AIMING && link.supportsLocalCaptureReview()
                && (autoCaptureEnabled || manualCaptureRequested)) {
            triggerArmedCaptureNow();
            return;
        }
        if (state != RelayState.STABILIZING
                || stabilizationTimerScheduled) {
            return;
        }
        stabilizationTimerScheduled = true;
        final long generationAtSchedule = aimingGeneration;
        watchdog.schedule(
                () -> enqueueStabilizedCapture(generationAtSchedule),
                SHUTTER_STABILIZATION_MILLIS,
                TimeUnit.MILLISECONDS);
        listener.onUpdate(
                state,
                currentHudLines,
                "Stabilization countdown started after glasses view acknowledgement"
                        + " generation=" + generation
                        + " purpose=" + purpose);
    }

    public void onCustomViewFailed(
            long generation,
            String purpose,
            String message,
            Throwable cause
    ) {
        try {
            serial.execute(() -> {
                if (generation != captureGuideViewGeneration
                        || (state != RelayState.AIMING
                        && state != RelayState.STABILIZING)) {
                    return;
                }
                String detail = message
                        + " generation=" + generation
                        + " purpose=" + purpose;
                if (cause != null && cause.getMessage() != null) {
                    detail += ": " + cause.getMessage();
                }
                rollbackCaptureGuideFailure(
                        detail + "; armed capture cancelled before takePhoto");
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    public void showPendingCaptureReview() {
        serial.execute(() -> {
            CaptureReviewStore.Pending pending = captureReview.peek();
            if (pending == null) {
                return;
            }
            listener.onCaptureReview(pending);
            publishCaptureReview(
                    pending,
                    "Recovered unregistered photo after app restart",
                    true);
        });
    }

    /**
     * Starts/reconfigures an in-process surface. Configuration precedes link
     * readiness and restoration in one task; no intermediate READY can hide
     * the saved workflow. Null overrides preserve the available configuration.
     */
    public void configureAndResume(String serverOverride, String keyOverride, int rotationDegrees) {
        configureAsync(serverOverride, keyOverride, rotationDegrees, true);
    }

    private void configureAsync(String serverOverride, String keyOverride, int rotationDegrees, boolean resume) {
        try {
            serial.execute(() -> {
                String server = serverOverride == null ? configuredServer : serverOverride;
                String normalizedServer = server.trim().replaceAll("/+$", "");
                String key = keyOverride == null
                        ? (normalizedServer.equals(configuredServer) ? configuredKey : "")
                        : keyOverride;
                try {
                    configure(server, key, rotationDegrees, !resume && link.supportsLocalCaptureReview());
                } catch (RuntimeException error) {
                    if (api == null) {
                        fail("サーバ設定を確認してください", error);
                    } else {
                        // A rejected Intent cannot cancel a live capture or
                        // hide its pending photo. Report outside the workflow.
                        listener.onConfigurationRejected(error.getMessage());
                    }
                    return;
                }
                linkReady = true;
                if (!resume) return;
                if (!captureReview.hasPending() && documentId == 0 && sessionId == 0) {
                    try {
                        if (!"ok".equalsIgnoreCase(api.health().optString("status", ""))) {
                            throw new IllegalStateException("health status is not ok");
                        }
                        api.settings();
                    } catch (Exception error) {
                        fail("サーバへ接続できません", error);
                        return;
                    }
                }
                resumeNow();
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    public void configure(String serverUrl, String apiKey, int rotationDegrees) {
        configure(serverUrl, apiKey, rotationDegrees, false);
    }

    private void configure(String serverUrl, String apiKey, int rotationDegrees, boolean localStartup) {
        boolean beforeSelection = localStartup && (state == RelayState.DISCONNECTED || state == RelayState.ERROR);
        if (committedRecoveryBlocked && !retryCommittedRecoverySynchronously()) {
            throw new IllegalStateException(
                    "登録済み写真のローカル復旧が完了するまで設定を変更できません");
        }
        if (captureLease.isUnresolved()
                || state.isCaptureInProgress()
                || state == RelayState.AIMING
                || state == RelayState.FINALIZING) {
            throw new IllegalStateException(
                    "写真の確認または撮影処理中です。登録か撮り直しを選んでください");
        }
        DocScanApi candidate = new DocScanApi(serverUrl, apiKey, client, context);
        String previousServer = preferences.getString(KEY_SERVER, "");
        String normalizedServer = serverUrl.trim().replaceAll("/+$", "");
        if (localStartup && localSession == null && !normalizedServer.equals(previousServer)
                && (captureReview.hasPending() || documentId > 0 || sessionId > 0)) {
            throw new IllegalStateException("以前の読取の接続先を維持して復元してください");
        }
        if (!beforeSelection && captureReview.hasPending()
                && !normalizedServer.equals(previousServer)) {
            throw new IllegalStateException(
                    "未登録写真の送信先は変更できません。先に登録または破棄してください");
        }
        if (!beforeSelection && localSession != null && !localSession.server().equals(normalizedServer)) {
            throw new IllegalStateException("保存資料の接続先を変更できません。別の読取記録として設定してください");
        }
        try {
            listener.persistConfiguration(normalizedServer, apiKey);
        } catch (IOException error) {
            throw new IllegalStateException("接続設定を保存できません");
        }
        configuredServer = normalizedServer;
        configuredKey = apiKey == null ? "" : apiKey.trim();
        imageRotation = JapaneseOcr.normalizeRotation(rotationDegrees);
        invalidateInspectionFeedback();
        api = candidate;
        if (!beforeSelection && !captureReview.hasPending()
                && !previousServer.isEmpty()
                && !previousServer.equals(configuredServer)) {
            clearWorkflow();
        }
        preferences.edit().putString(KEY_SERVER, configuredServer).apply();
    }

    public PhotoCaptureSettings captureSettings() {
        return photoSettings;
    }

    /**
     * Changes the {@code takePhoto} arguments used by the next capture.
     *
     * <p>The usable capture size depends on the glasses firmware and can only
     * be found by probing on the device, so this is adjustable at runtime: a
     * rebuild between probes would cost a reinstall and a Hi Rokid
     * re-authorization for every step of the sweep.</p>
     */
    public void applyCaptureSettings(PhotoCaptureSettings settings) {
        if (settings == null) {
            throw new IllegalArgumentException("撮影設定が指定されていません");
        }
        if (captureLease.isUnresolved() || state.isCaptureInProgress()) {
            throw new IllegalStateException(
                    "撮影処理中です。完了してから撮影設定を変更してください");
        }
        photoSettings = settings;
        preferences.edit()
                .putInt(KEY_PHOTO_WIDTH, settings.width)
                .putInt(KEY_PHOTO_HEIGHT, settings.height)
                .putInt(KEY_PHOTO_QUALITY, settings.quality)
                .apply();
        listener.onUpdate(state, currentHudLines, "撮影設定 " + settings.describe());
    }

    /** Advances the capture sweep by one probe without needing a rebuild. */
    public PhotoCaptureSettings applyNextCapturePreset() {
        PhotoCaptureSettings next = PhotoCaptureSettings.nextPreset(photoSettings);
        applyCaptureSettings(next);
        return next;
    }

    public void verifyServer() {
        serial.execute(() -> {
            if (!requireApi()) {
                return;
            }
            CaptureReviewStore.Pending pending = captureReview.peek();
            if (pending != null) {
                listener.onCaptureReview(pending);
                publishCaptureReview(
                        pending,
                        "Recovered unregistered photo review",
                        true);
                return;
            }
            try {
                JSONObject health = api.health();
                JSONObject settings = api.settings();
                String status = health.optString("status", "");
                if (!"ok".equalsIgnoreCase(status)) {
                    throw new IllegalStateException("health.status=" + status);
                }
                int maxLines = settings.optJSONObject("hud") == null
                        ? -1
                        : settings.optJSONObject("hud").optInt("max_lines", -1);
                publish(
                        linkReady ? RelayState.READY : RelayState.DISCONNECTED,
                        List.of("サーバ接続 OK", "HUD " + maxLines + "行契約", "Hi Rokidを認可"),
                        "Server verified: " + configuredServer);
            } catch (Exception error) {
                fail("サーバへ接続できません", error);
            }
        });
    }

    public void onCaptureLinkStateChanged(boolean ready, CaptureLinkEvent event) {
        try {
            serial.execute(() -> {
                linkReady = ready;
                if (!ready) {
                    clearArmedCapture();
                    event.resetCaptureIfSafe(captureLease::resetAfterBindingReset);
                    publish(
                            RelayState.DISCONNECTED,
                            List.of("Hi Rokid未接続", "ペアリングを確認", ""),
                            event.resetsCapture()
                                    ? "Rokid service binding reset; capture lease released"
                                    : "Rokid glasses unavailable; capture lease retained");
                    return;
                }
                if (captureLease.isUnresolved()) {
                    if (captureLease.isTimedOut()) {
                        publish(
                                RelayState.ERROR,
                                List.of(
                                        "撮影終了が未確認",
                                        "Hi Rokid認可・再接続",
                                        "追加処理を安全停止"),
                                "Duplicate connected callback ignored while "
                                        + "the capture lease is unresolved");
                    }
                    return;
                }
                CaptureReviewStore.Pending pending = captureReview.peek();
                if (pending != null) {
                    listener.onCaptureReview(pending);
                    publishCaptureReview(
                            pending,
                            "Rokid AIDL connected; restored pending photo review");
                    return;
                }
                // resume() publishes the one view that matches the durable
                // workflow. Avoid opening an intermediate READY HUD whose
                // delayed callbacks could race the real restored view.
                resumeNow();
            });
        } catch (RejectedExecutionException ignored) {
            // The activity is already closing.
        }
    }

    public void resume() {
        serial.execute(this::resumeNow);
    }

    private void resumeNow() {
        if (!linkReady) {
            return;
        }
        if (committedRecoveryBlocked && !retryCommittedRecoverySynchronously()) {
            publishCommittedPendingLocked(
                    captureReview.peek(),
                    "Resume blocked until committed-photo recovery completes");
            return;
        }
        if (captureLease.isUnresolved()) {
            if (captureLease.isTimedOut()) {
                publish(
                        RelayState.ERROR,
                        List.of(
                                "復旧処理を保留",
                                "撮影終了が未確認",
                                "Hi Rokid認可・再接続"),
                        "Resume rejected while a CXR-L photo lease is unresolved");
            }
            return;
        }
        if (!requireApi()) {
            return;
        }
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null) {
            listener.onCaptureReview(pending);
            publishCaptureReview(
                    pending,
                    "Recovered unregistered photo review",
                    true);
            return;
        }
        try {
            if (sessionId > 0) {
                handleFinalizedSession(
                        resumeAnalysis(),
                        "Recovered exam session " + sessionId);
                return;
            }
            if (documentId > 0) {
                JSONObject status = api.scanStatus(documentId);
                JSONArray indexes = status.optJSONArray("page_indexes");
                int max = -1;
                if (indexes != null) {
                    for (int i = 0; i < indexes.length(); i++) {
                        max = Math.max(max, indexes.optInt(i, -1));
                    }
                }
                nextPageIndex = max + 1;
                persistWorkflow();
                if ("ready".equals(status.optString("status"))) {
                    sessionId = api.createExamSession(documentId, listeningMode ? "listening" : "written", restoredWrittenTarget())
                            .getLong("session_id");
                    persistWorkflow();
                    handleFinalizedSession(
                            resumeAnalysis(),
                            "Recovered finalized document " + documentId);
                    return;
                }
                publish(
                        RelayState.READING,
                        List.of(
                                "読取を再開",
                                nextPageIndex + "ページ登録済",
                                "撮影準備はスマホ"),
                        "Recovered document " + documentId);
                startLocalCapture(true);
                return;
            }
            publish(
                    RelayState.READY,
                    List.of("準備完了", "撮影準備はスマホ", "読取完了はスマホ"),
                    "Ready for a new document");
            startLocalCapture(true);
        } catch (Exception error) {
            fail("前回状態を復元できません", error);
        }
    }

    private JSONObject resumeAnalysis() throws Exception {
        if (listeningMode) api.attachDocumentAudio(sessionId);
        publish(RelayState.FINALIZING, List.of("解析を再開", "カメラ停止", ""), "Resuming analysis");
        return finalizeRestoredReading();
    }

    private Integer restoredWrittenTarget() {
        if (listeningMode || !link.supportsLocalCaptureReview()) return null;
        LocalCaptureSession saved = localSession;
        return saved == null ? legacyTarget(KEY_LEGACY_TARGET) : Integer.valueOf(saved.targetScorePercent());
    }

    private JSONObject finalizeRestoredReading() throws Exception {
        if (!link.supportsLocalCaptureReview()) return api.finalizeReading(sessionId);
        Integer target = restoredWrittenTarget();
        Long mark = target == null ? null : studyRetakeMark(api, sessionId, localSession);
        JSONObject result = api.finalizeReadingLocal(sessionId, target, mark);
        Integer accepted = acceptedStudyTarget(result, target);
        if (localSession == null && accepted != null && !"reading".equals(result.optString("status")))
            preferences.edit().putInt(KEY_LEGACY_REVIEW_TARGET, accepted).apply();
        return result;
    }

    /** An idempotent retry may return the target of a solve that was already running. */
    private static Integer acceptedStudyTarget(JSONObject result, Integer requested) {
        Object accepted = result.opt("target_score_percent");
        if (requested != null && accepted instanceof Integer && StudyReview.supportsTarget((Integer)accepted)) return (Integer)accepted;
        return requested;
    }

    private static Long retakeMark(JSONObject response) {
        Object mark = response.opt("retake_mark");
        if (!(mark instanceof Integer || mark instanceof Long) || ((Number)mark).longValue() < 0) return null;
        return ((Number)mark).longValue();
    }

    /** Only pre-upgrade records and servers lacking a retake receipt need a lookup. Never replace a known mark. */
    private static Long studyRetakeMark(DocScanApi destination, long sessionId, LocalCaptureSession saved) throws Exception {
        Long known = saved == null ? null : saved.retakeMark();
        if (known != null) return known;
        Long mark;
        try {
            mark = retakeMark(destination.examSession(sessionId));
        } catch (DocScanApi.ApiException unsupported) {
            if (unsupported.getStatusCode() == 404 || unsupported.getStatusCode() == 405) return null;
            throw unsupported;
        }
        if (mark != null && saved != null) saved.setRetakeMark(mark);
        return mark;
    }

    public void captureNextPage() {
        serial.execute(this::captureNextPageNow);
    }

    private void captureNextPageNow() {
        armCaptureAt(
                captureTargetPageIndex >= 0
                        ? captureTargetPageIndex
                        : retryCursor.nextOr(nextCaptureIndex()),
                false);
    }

    public void recapturePreviousPage() {
        serial.execute(this::recapturePreviousPageNow);
    }

    private void recapturePreviousPageNow() {
        int pageIndex = captureTargetPageIndex >= 0
                ? captureTargetPageIndex
                : retryCursor.previousOr(nextPageIndex);
        if (pageIndex < 0) {
            publish(
                    RelayState.READING,
                    List.of("再撮影対象なし", "撮影準備はスマホ", ""),
                    "No previous page");
            return;
        }
        armCaptureAt(pageIndex, false);
    }

    private void armCaptureAt(int pageIndex, boolean replacingPending) {
        if (localCameraUnknown || futureWatching || futureStopping) return;
        invalidateInspectionFeedback();
        if (committedRecoveryBlocked && !retryCommittedRecoverySynchronously()) {
            publishCommittedPendingLocked(
                    captureReview.peek(),
                    "Capture preparation blocked until committed-photo recovery completes");
            return;
        }
        if (!requireLink()) {
            return;
        }
        if (captureLease.isUnresolved()) {
            String reason = captureLease.isTimedOut()
                    ? "前回撮影の終了未確認。Hi Rokidを再接続"
                    : "前回撮影の結果を待っています";
            publish(
                    RelayState.ERROR,
                    List.of("撮影を安全停止", reason, "重複撮影は禁止"),
                    "Capture rejected while a CXR-L photo lease is unresolved");
            return;
        }
        if (state.isCaptureInProgress()
                || state == RelayState.FINALIZING) {
            publish(
                    state,
                    List.of("処理中", "完了まで待機", ""),
                    "Ignored capture preparation while processing");
            return;
        }
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null
                && (!replacingPending || pending.pageIndex != pageIndex)) {
            publishCaptureReview(
                    pending,
                    "Capture rejected until the pending photo is registered or retaken");
            return;
        }
        captureTargetPageIndex = pageIndex;
        armedPageIndex = pageIndex;
        armedReplacingPending = replacingPending;
        aimingGeneration++;
        if (!publishCaptureAiming(
                RelayState.AIMING,
                pageIndex,
                replacingPending,
                false,
                "Manual shutter armed for page index " + pageIndex)) {
            rollbackCaptureGuideFailure(
                    "Capture preparation rolled back because its glasses guide did not open");
        }
    }

    public void triggerArmedCapture() {
        serial.execute(this::triggerArmedCaptureNow);
    }

    private void triggerArmedCaptureNow() {
        if (state == RelayState.CAPTURE_REVIEW && captureReview.peek() != null) {
            // Pressing the shutter while looking at a photo can only mean
            // "take another one". Answering "撮影準備なし" was a dead end that
            // made the operator hunt for the right button.
            retakePendingCaptureNow(null);
            return;
        }
        if (state != RelayState.AIMING || armedPageIndex < 0) {
            publish(
                    state,
                    List.of("撮影準備なし", "先に撮影準備を選択", ""),
                    "Manual shutter ignored without an armed page");
            return;
        }
        if (!publishCaptureAiming(
                RelayState.STABILIZING,
                armedPageIndex,
                armedReplacingPending,
                true,
                "Manual shutter accepted; waiting "
                        + SHUTTER_STABILIZATION_MILLIS
                        + "ms before takePhoto")) {
            rollbackCaptureGuideFailure(
                    "Manual shutter cancelled because the stabilization guide did not open");
        }
    }

    public void cancelAiming() {
        serial.execute(this::cancelAimingNow);
    }

    private void cancelAimingNow() {
        if (state != RelayState.AIMING && state != RelayState.STABILIZING) {
            return;
        }
        clearArmedCapture();
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null) {
            listener.onCaptureReview(pending);
            publishCaptureReview(pending, "Manual retake preparation cancelled");
            return;
        }
        publish(
                documentId > 0 ? RelayState.READING : RelayState.READY,
                List.of("撮影を取消", "撮影準備はスマホ", "読取完了はスマホ"),
                "Manual capture preparation/stabilization cancelled");
    }

    private void enqueueStabilizedCapture(long generation) {
        try {
            serial.execute(() -> {
                if (state != RelayState.STABILIZING
                        || generation != aimingGeneration
                        || !captureGuideAcknowledged
                        || !stabilizationTimerScheduled
                        || armedPageIndex < 0) {
                    return;
                }
                stabilizationTimerScheduled = false;
                captureGuideViewGeneration =
                        CaptureSurface.NO_VIEW_GENERATION;
                captureGuideAcknowledged = false;
                int pageIndex = armedPageIndex;
                boolean replacingPending = armedReplacingPending;
                armedPageIndex = -1;
                armedReplacingPending = false;
                requestPhotoAt(pageIndex, replacingPending);
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed during the stabilization delay.
        }
    }

    private boolean publishCaptureAiming(
            RelayState next,
            int pageIndex,
            boolean replacingPending,
            boolean stabilizing,
            String diagnostic
    ) {
        List<String> lines = stabilizing
                ? List.of(
                        "P" + (pageIndex + 1) + " シャッター受付",
                        "確認画面まで静止",
                        "約5秒 動かない")
                : List.of(
                        "P" + (pageIndex + 1)
                                + (replacingPending ? " 撮り直し準備" : " 撮影準備"),
                        "無理のない姿勢で合わせる",
                        "シャッターはスマホ");
        // A page the reading already holds is being taken again: the display says so beside its number.
        long viewGeneration = link.showCaptureAiming(pageIndex + 1,
                replacingPending || (localSession != null && pageIndex < localSession.pageCount()), stabilizing);
        if (viewGeneration == CaptureSurface.NO_VIEW_GENERATION) {
            listener.onUpdate(
                    state,
                    List.of("グラス表示を復元できません", "撮影は開始していません", ""),
                    diagnostic + "; openCustomView was not accepted");
            return false;
        }
        state = next;
        currentHudLines = lines;
        trackCaptureGuideOpen(viewGeneration);
        listener.onUpdate(next, lines, diagnostic);
        return true;
    }

    private void trackCaptureGuideOpen(long viewGeneration) {
        captureGuideViewGeneration = viewGeneration;
        captureGuideAcknowledged = false;
        stabilizationTimerScheduled = false;
        final long aimingGenerationAtRequest = aimingGeneration;
        watchdog.schedule(
                () -> enqueueCaptureGuideAckTimeout(
                        viewGeneration,
                        aimingGenerationAtRequest),
                CUSTOM_VIEW_ACK_TIMEOUT_MILLIS,
                TimeUnit.MILLISECONDS);
    }

    private void enqueueCaptureGuideAckTimeout(
            long viewGeneration,
            long aimingGenerationAtRequest
    ) {
        try {
            serial.execute(() -> {
                if (viewGeneration != captureGuideViewGeneration
                        || aimingGenerationAtRequest != aimingGeneration
                        || captureGuideAcknowledged
                        || (state != RelayState.AIMING
                        && state != RelayState.STABILIZING)) {
                    return;
                }
                link.fenceCustomViewEpoch(
                        viewGeneration,
                        "撮影ガイドの表示確認がタイムアウトしたため操作を安全停止しました");
                rollbackCaptureGuideFailure(
                        "Glasses capture guide acknowledgement timed out; "
                                + "takePhoto was not requested");
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the acknowledgement watchdog waited.
        }
    }

    private void rollbackCaptureGuideFailure(String diagnostic) {
        clearArmedCapture();
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null) {
            listener.onCaptureReview(pending);
            publishCaptureReview(pending, diagnostic + "; previous photo retained", link.supportsLocalCaptureReview());
            return;
        }
        if (link.supportsLocalCaptureReview()) {
            // The glasses' own display was late (writing a clip out stalls it for seconds, M-30): nothing was asked
            // of the camera, and the page is looked for again. Left as it was, automatic capture stayed on in name
            // and took no further page.
            publishAutoWaiting("もう一度撮ります", "", diagnostic);
            waitForNextPage();
            return;
        }
        publish(
                documentId > 0 ? RelayState.READING : RelayState.READY,
                List.of(
                        "撮影準備を取消",
                        "グラス表示を再度開いてください",
                        "写真は未登録"),
                diagnostic);
    }

    private void clearArmedCapture() {
        aimingGeneration++;
        armedPageIndex = -1;
        armedReplacingPending = false;
        captureGuideViewGeneration = CaptureSurface.NO_VIEW_GENERATION;
        captureGuideAcknowledged = false;
        stabilizationTimerScheduled = false;
    }

    private void requestPhotoAt(int pageIndex, boolean replacingPending) {
        if (state != RelayState.STABILIZING) {
            return;
        }
        if (!requireLink()) {
            return;
        }
        CaptureReviewStore.Pending pending = captureReview.peek();
        long attempt = CaptureLease.NO_TOKEN;
        boolean photoRequestMayBeActive = false;
        try {
            if (documentId == 0 && localSession == null) {
                String stamp = new SimpleDateFormat(
                        "yyyy-MM-dd HH:mm:ss", Locale.JAPAN).format(new Date());
                documentId = api.createDocument("Rokid scan " + stamp)
                        .getLong("document_id");
                nextPageIndex = 0;
                persistWorkflow();
            }
            attempt = captureLease.begin(pageIndex);
            if (attempt == CaptureLease.NO_TOKEN) {
                throw new IllegalStateException("another photo request is still unresolved");
            }
            PhotoCaptureSettings settings = photoSettings;
            publish(
                    RelayState.CAPTURING,
                    List.of("撮影中", "", ""),
                    "Requesting glasses photo for page index " + pageIndex
                            + " (" + settings.describe() + ")");
            photoRequestedAtMillis = System.currentTimeMillis();
            inspectionRequest = inspectionRequest(localSession, pageIndex);
            CaptureSurface.PhotoStartResult startResult =
                    link.takePhoto(settings.width, settings.height, settings.quality);
            if (startResult == CaptureSurface.PhotoStartResult.REJECTED) {
                throw new IllegalStateException("takePhoto returned false");
            }
            photoRequestMayBeActive = true;
            if (startResult == CaptureSurface.PhotoStartResult.UNKNOWN) {
                throw new IllegalStateException(
                        "takePhoto acceptance is unknown after an IPC failure");
            }
            final long scheduledAttempt = attempt;
            watchdog.schedule(
                    () -> enqueueCaptureTimeout(scheduledAttempt),
                    captureTimeoutSeconds(clipInbox != null),
                    TimeUnit.SECONDS);
        } catch (Exception error) {
            inspectionRequest = null;
            if (attempt != CaptureLease.NO_TOKEN) {
                if (photoRequestMayBeActive) {
                    captureLease.markStartUnknown(attempt);
                } else {
                    captureLease.abortBeforeStart(attempt);
                }
            }
            if (pending != null && !photoRequestMayBeActive) {
                publishCaptureReview(
                        pending,
                        "Retake did not start; previous review photo retained: "
                                + error.getMessage(),
                        // On the glasses the photo that stands gets its three seconds again: shown without them
                        // it stayed for good and no page was looked for (the frozen review of 2026-11-17).
                        link.supportsLocalCaptureReview());
            } else {
                fail(
                        photoRequestMayBeActive
                                ? "撮影開始結果を確認できません。Hi Rokidを再接続してください"
                                : "撮影開始に失敗しました",
                        error);
            }
        }
    }

    public void onPhoto(byte[] jpeg) {
        onPhoto(jpeg, null);
    }

    public void onPhoto(byte[] jpeg, CaptureProvenance provenance) {
        onPhoto(jpeg, provenance, true);
    }

    public void onPhoto(byte[] jpeg, CaptureProvenance provenance, boolean associationResolved) {
        try {
            serial.execute(() -> handlePhoto(jpeg, provenance, associationResolved));
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the Binder callback was arriving.
        }
    }

    private void handlePhoto(byte[] jpeg, CaptureProvenance provenance, boolean associationResolved) {
        if (link.supportsLocalCaptureReview() && captureLease.isTimedOut()) return;
        CaptureLease.Completion completion = captureLease.complete();
        InspectionRequest issuedInspection = inspectionRequest;
        inspectionRequest = null;
        if (listeningFailed && !mixedMode) return;
        if (completion == null) {
            return;
        }
        // The wearer paused while this page was being taken: it has landed, and the camera stops now.
        if (capturePaused) link.pausePreview();
        if (completion.lateAfterTimeout) {
            CaptureReviewStore.Pending pending = captureReview.peek();
            if (pending != null) {
                publishCaptureReview(
                        pending,
                        "Late photo callback discarded; previous review photo retained");
            } else {
                publish(
                        RelayState.READING,
                        List.of("遅延写真を破棄", "撮影終了を確認", "再撮影できます"),
                        "Late photo callback discarded after timeout; capture lease released");
            }
            return;
        }
        if (jpeg == null || jpeg.length == 0) {
            listener.onUpdate(
                    state,
                    currentHudLines,
                    CaptureDiagnostics.photoReceived(photoSettings, 0, captureElapsedMillis()));
            CaptureReviewStore.Pending pending = captureReview.peek();
            if (pending != null) {
                publishCaptureReview(
                        pending,
                        "Retake returned an empty photo; previous review photo retained");
            } else {
                fail("グラスから空の写真が返されました", null);
            }
            return;
        }
        final int uploadIndex = completion.pageIndex;
        final int uploadRotation = imageRotation;
        if (link.supportsLocalCaptureReview()) {
            try {
                CaptureProvenance source = provenance == null || localSession == null ? provenance
                        : provenance.bind(localSession.id(), uploadIndex, uploadRotation);
                stageCaptureReview(new CaptureReviewStore.Pending(uploadIndex, jpeg, "", uploadRotation,
                        associationResolved ? "" : CaptureReviewStore.Pending.CAPTURE_METADATA_UNRESOLVED,
                        PageFraming.UNKNOWN, photoRequestedAtMillis, source), null);
                if (associationResolved) rememberInspection(issuedInspection, source);
                if (!associationResolved && localSession != null) {
                    try { localSession.markCaptureGap(); }
                    catch (IOException error) { fail("撮影の対応を安全保存できません", error); }
                }
            } catch (IllegalArgumentException invalid) {
                CaptureReviewStore.Pending previous = captureReview.peek();
                if (previous != null) publishCaptureReview(previous, "Native capture association rejected; previous review retained");
                else fail("撮影元を確認できません", invalid);
            }
            return;
        }
        publish(
                RelayState.OCR,
                List.of("文字認識中", "P" + (uploadIndex + 1), ""),
                CaptureDiagnostics.photoReceived(
                        photoSettings, jpeg.length, captureElapsedMillis()));
        ocrInFlight = true;
        ocr.recognize(jpeg, uploadRotation, new JapaneseOcr.Callback() {
            @Override
            public void onResult(String text, OcrQuality quality, PageFraming framing) {
                lastOcrQuality = quality == null ? "" : quality.describe();
                serial.execute(
                        () -> stageCaptureReview(
                                uploadIndex, jpeg, text, uploadRotation, "", framing, quality));
            }

            @Override
            public void onError(Throwable error) {
                lastOcrQuality = "";
                String detail = error == null || error.getMessage() == null
                        ? "unknown OCR error"
                        : error.getMessage();
                serial.execute(
                        () -> stageCaptureReview(
                                uploadIndex,
                                jpeg,
                                "",
                                uploadRotation,
                                detail,
                                PageFraming.UNKNOWN,
                                null));
            }
        });
    }

    public void onPhotoError(String message, Throwable cause) {
        try {
            serial.execute(() -> {
                if (link.supportsLocalCaptureReview()) {
                    inspectionRequest = null;
                    localCameraUnknown = true;
                    captureLease.markUnknown();
                    autoCaptureEnabled = false;
                    autoRunGeneration++;
                    link.pausePreview();
                    listener.onAutoCaptureChanged(false);
                    fail("カメラ状態が不明です。アプリを終了して再起動してください", null);
                    return;
                }
                CaptureLease.Completion completion = captureLease.complete();
                if (completion == null) {
                    return;
                }
                Throwable detail = cause;
                if (detail == null && message != null && !message.trim().isEmpty()) {
                    detail = new IllegalStateException(message);
                }
                String userMessage = completion.lateAfterTimeout
                        ? "撮影終了を確認しました。短押しで再撮影できます"
                        : "撮影に失敗しました。短押しで再撮影できます";
                CaptureReviewStore.Pending pending = captureReview.peek();
                if (pending != null) {
                    publishCaptureReview(
                            pending,
                            userMessage + (detail == null ? "" : ": " + detail.getMessage()));
                } else {
                    fail(userMessage, detail, !linkReady ? RelayState.DISCONNECTED
                            : documentId > 0 ? RelayState.READING : RelayState.READY);
                }
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the Binder callback was arriving.
        }
    }

    /**
     * The local camera stopped preparing before it asked for a photo: the wearer
     * kept moving, or exposure did not settle. Nothing is in flight, so the
     * session continues and the same page is observed again. A failure after
     * the camera request still arrives through onPhotoError and stays unknown.
     */
    public void onPhotoNotStarted() {
        try {
            serial.execute(() -> {
                if (!link.supportsLocalCaptureReview() || localCameraUnknown
                        || !captureLease.abortNotStarted()) {
                    return;
                }
                inspectionRequest = null;
                if (finishCaptureRequested) {
                    // The wearer ended the capture while this page was being asked for, and nothing was taken:
                    // the end goes on. Left here, the camera stayed closed under "hold still" until a second end.
                    finishLocalCaptureWhenCameraIdle();
                    return;
                }
                // A failure stopped the capture while this page was being asked for (fail() stops the camera, and a
                // photo it was only preparing is given up at once): the failure stays in view. "Hold still" in its
                // place read as a capture going on, with no page looked for.
                if (state == RelayState.ERROR) return;
                CaptureReviewStore.Pending pending = captureReview.peek();
                if (pending != null) {
                    // With its three seconds: on the glasses a review is the photo alone, and shown without them
                    // it stood frozen, saved by nothing but the double tap that also sends the booklet.
                    publishCaptureReview(
                            pending,
                            "Retake did not start; previous review photo retained: camera not still", true);
                    return;
                }
                publishAutoWaiting(
                        "静止すると撮影します", "",
                        "Local preparation expired before any camera request");
                waitForNextPage();
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the camera callback was arriving.
        }
    }

    private void enqueueCaptureTimeout(long attempt) {
        try {
            serial.execute(() -> {
                if (!captureLease.markTimedOut(attempt)) {
                    return;
                }
                inspectionRequest = null;
                // The request that produced no callback is the measurement the
                // capture sweep is after, so it has to survive the failure.
                fail(
                        "写真が返りませんでした。安全のためHi Rokidを再接続してください",
                        new IllegalStateException(CaptureDiagnostics.photoNoCallback(
                                photoSettings, captureElapsedMillis())));
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the watchdog was expiring.
        }
    }

    private void stageCaptureReview(
            int pageIndex,
            byte[] jpeg,
            String ocrText,
            int rotationDegrees,
            String ocrFailure,
            PageFraming framing,
            OcrQuality quality
    ) {
        stageCaptureReview(new CaptureReviewStore.Pending(pageIndex, jpeg, ocrText,
                rotationDegrees, ocrFailure, framing, photoRequestedAtMillis), quality);
    }

    private void stageCaptureReview(CaptureReviewStore.Pending candidate, OcrQuality quality) {
        ocrInFlight = false;
        if ((listeningFailed && !mixedMode) || closed) return;
        // Only the photo now under review can still be accepted: the clip of any photo before it is waste.
        if (clipInbox != null) clipInbox.discardExcept(candidate.provenance == null
                ? java.util.Set.of() : java.util.Set.of(candidate.provenance.captureId));
        int pageIndex = candidate.pageIndex;
        CaptureReviewStore.Pending previous = captureReview.peek();
        CaptureReviewStore.Pending pending;
        long saving = android.os.SystemClock.elapsedRealtime();
        try {
            pending = CaptureReviewTransaction.replace(
                    captureReview,
                    candidate,
                    captureReviewPersistence::save);
            reviewPendingMillis = android.os.SystemClock.elapsedRealtime() - saving;
        } catch (IOException error) {
            if (previous != null) {
                listener.onCaptureReview(previous);
                publishCaptureReview(
                        previous,
                        "Replacement photo could not be saved; previous review retained: "
                                + error.getMessage());
            } else {
                captureTargetPageIndex = pageIndex;
                publish(
                        RelayState.ERROR,
                        List.of(
                                "写真を安全保存できません",
                                "再撮影はスマホ",
                                "登録はしていません"),
                        "Initial review photo rejected because durable save failed: "
                                + error.getMessage());
            }
            return;
        }
        listener.onCaptureReview(pending);
        String diagnostic = "Photo awaiting confirmation: page " + pageIndex
                + ", " + photoSettings.describe()
                + ", framing: " + pending.framing
                + ", OCR characters: " + pending.ocrCharacters();
        if (!lastOcrQuality.isEmpty()) {
            diagnostic += " (" + lastOcrQuality + ")";
        }
        if (pending.hasOcrFailure()) {
            diagnostic += ", OCR error: " + pending.ocrFailure;
        }
        publishCaptureReview(pending, diagnostic, true);
    }

    public void confirmPendingCapture() {
        serial.execute(this::confirmPendingCaptureNow);
    }

    private void confirmPendingCaptureNow() {
        if (closed) return;
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (committedRecoveryBlocked) {
            publishCommittedPendingLocked(
                    pending,
                    "Duplicate upload blocked while committed-photo recovery is incomplete");
            return;
        }
        if (pending == null) {
            publish(
                    RelayState.READING,
                    List.of("確認写真なし", "撮影準備はスマホ", ""),
                    "No pending photo to register");
            return;
        }
        if (pending == committedPendingLocked) {
            publishCommittedPendingLocked(
                    pending,
                    "Duplicate upload blocked after the server accepted this photo");
            return;
        }
        // Registration is destructive from the user's perspective. A command
        // routed before a nearby retake/cancel transition must never register
        // the photo after the controller has left the review state.
        if (state != RelayState.CAPTURE_REVIEW
                || captureLease.isUnresolved()
                || state.isCaptureInProgress()) {
            listener.onUpdate(
                    state,
                    List.of("登録を保留", "現在のグラス画面を優先", ""),
                    "Stale pending-photo confirmation ignored in state " + state);
            return;
        }
        // Behind a display the wearer cleared nothing is saved: the page is shown afresh on return.
        if (link.supportsLocalCaptureReview() && (capturePaused || reviewDeadlineMillis == 0
                || android.os.SystemClock.elapsedRealtime() < reviewDeadlineMillis
                || reviewGestureBlocksCommit(reviewGeneration)
                || !reviewShownOrUndrawable())) return;
        if (pending.needsSceneRecapture()) return;
        if (api == null) {
            publishCaptureReview(
                    pending,
                    "Server configuration is required before this photo can be registered");
            return;
        }
        CaptureReviewStore.Confirmation confirmation = captureReview.confirm();
        if (confirmation == null) {
            return;
        }
        if (localSession != null) commitLocalPhoto(confirmation);
        else uploadCapturedPage(confirmation);
    }

    private void commitLocalPhoto(CaptureReviewStore.Confirmation confirmation) {
        CaptureReviewStore.Pending pending = confirmation.pending();
        long began = android.os.SystemClock.elapsedRealtime(), recorded = began;
        try {
            localSession.commit(pending);
            recorded = android.os.SystemClock.elapsedRealtime();
            localSession.attachClip(pending.pageIndex, pending.provenance == null ? null : pending.provenance.captureId, clipInbox);
            if (reacquiringCaptureGap) {
                localSession.resolveCaptureGap();
                reacquiringCaptureGap = false;
            }
        } catch (IOException error) {
            publishCaptureReview(pending, "Local photo save failed; previous revision retained");
            return;
        }
        nextPageIndex = localSession.pageCount();
        retryCursor.onUploaded(pending.pageIndex);
        captureReview.clear(confirmation);
        captureTargetPageIndex = -1;
        autoCommitArmed = false;
        reviewGeneration++;
        try { captureReviewPersistence.clearAfterCommit(); }
        catch (IOException ignored) { /* Recovery compares the retained pending file with the committed revision. */ }
        UseLog.i(LOG, "page_saved index=" + pending.pageIndex + " record_ms=" + (recorded - began)
                + " hash_ms=" + localSession.lastClipHashMillis()
                + " total_ms=" + (android.os.SystemClock.elapsedRealtime() - began));

        manualCaptureRequested = false;
        listener.onCaptureReviewCleared();
        Integer asked = retakeQueue.peekFirst();
        if (asked != null && asked == pending.pageIndex) {
            retakeQueue.pollFirst();
            retakeTouched = true;
            UseLog.i(LOG, "retake_saved index=" + pending.pageIndex + " left=" + retakeQueue.size());
            if (!retakeFromAnswers && !retakeQueue.isEmpty()) awaitRetake();
            if (retakeQueue.isEmpty()) {
                // The last page asked for is in: the booklet goes out, as after the wearer's own double tap.
                retaking = false;
                finishCaptureRequested = true;
                endRequestedAtMillis = android.os.SystemClock.elapsedRealtime();
                UseLog.i(LOG, "end_requested state=" + state + " by=retake");
                autoRunGeneration++;
                link.pausePreview();
            }
        }
        publish(RelayState.READING, retaking ? List.of(retakeLine(retakeNumbers()), "", "")
                        : List.of(nextPageIndex + "枚保存済み", "次のページへ", "ダブルタップで撮影終了"),
                "Photo committed locally; network upload queued");
        queueLocalUpload();
        if (promoteFutureCandidate()) { observeFutureCandidates(); return; }
        if (futureStopping) return;
        if (localSession.captureGap()) { publishCaptureGap(); return; }
        if (finishCaptureRequested) finishReadingNow();
        // The sending had stopped while this page was being taken, and its review took the failure's place: said
        // again, or "saved" stood there with nothing sent any more and the capture not looking for a page.
        else if (localUploadBlocked) fail(UPLOAD_STOPPED, null);
        else if (autoCaptureEnabled) waitForNextPage();
    }

    private boolean promoteFutureCandidate() {
        if (closed || localSession == null || captureReview.hasPending() || localSession.candidateCount() == 0
                || captureLease.isUnresolved() || state == RelayState.ERROR) return false;
        try {
            CaptureReviewStore.Pending pending = localSession.promoteCandidate();
            if (pending == null) return false;
            captureReview.stage(pending);
            captureTargetPageIndex = pending.pageIndex;
            imageRotation = pending.rotationDegrees;
            listener.onCaptureReview(pending);
            publishCaptureReview(pending, "Preserved native candidate awaiting its own visible review", !pending.hasOcrFailure());
            return true;
        } catch (IOException error) {
            fail("撮影候補を復元できません。原本は保持しています", null);
            return true;
        }
    }

    private void observeFutureCandidates() {
        LocalCaptureSession saved = localSession;
        if (!link.supportsFuturePages() || saved == null || closed || !autoCaptureEnabled || finishCaptureRequested
                || futureStopping || captureLease.isUnresolved() || saved.captureGap()
                || saved.phase() != LocalCaptureSession.Phase.CAPTURE
                || (state != RelayState.CAPTURE_REVIEW && state != RelayState.READING)) return;
        if (!futureWatching && !link.isCaptureReviewVisible(reviewViewGeneration)) return;
        try { saved.beginCandidateObservation(); }
        catch (IOException error) { onPhotoError("future observation could not be saved", null); return; }
        futureWatching = true;
        long epoch = futureCaptureEpoch;
        int rotation = imageRotation;
        link.observeFuturePages(2 - saved.candidateCount(), new CaptureSurface.FuturePageListener() {
            private InspectionRequest issuedInspection;
            @Override public boolean onCaptureStarting() {
                try {
                    // The existing candidate store assigns its page after capture; do not reread a full pending image here.
                    InspectionRequest before = inspectionRequest(saved, -1);
                    saved.beginCandidate();
                    issuedInspection = before;
                    return true;
                }
                catch (IOException error) { return false; }
            }
            @Override public void onCandidate(byte[] jpeg, CaptureProvenance source, boolean sceneMatched) {
                InspectionRequest issued = issuedInspection;
                issuedInspection = null;
                boolean stored = false;
                try {
                    // Persist before queueing UI work: close/shutdown must not lose an issued original.
                    synchronized (saved) {
                        int index = saved.nextCandidatePageIndex();
                        CaptureProvenance associated = source == null ? null : source.bind(saved.id(), index, rotation);
                        saved.retainCandidate(new CaptureReviewStore.Pending(index, jpeg, "", rotation,
                                sceneMatched ? "" : CaptureReviewStore.Pending.SCENE_TIMESTAMP_UNRESOLVED, PageFraming.UNKNOWN,
                                System.currentTimeMillis(), associated));
                        if (sceneMatched && epoch == futureCaptureEpoch) rememberInspection(issued, associated);
                        stored = true;
                    }
                } catch (IOException | IllegalArgumentException error) {
                    try { saved.markCaptureGap(); } catch (IOException ignored) { }
                }
                boolean persisted = stored;
                try { serial.execute(() -> {
                    if (closed || localSession != saved) return;
                    if (!persisted) {
                        stopFutureObservation(() -> fail("撮影候補を安全保存できません", null));
                        return;
                    }
                    if (epoch != futureCaptureEpoch || futureStopping || captureLease.isUnresolved()
                            || state == RelayState.ERROR) return;
                    if (!captureReview.hasPending()) promoteFutureCandidate();
                    if (!sceneMatched) stopFutureObservation(() -> { });
                    else observeFutureCandidates();
                }); } catch (RejectedExecutionException ignored) { /* Original remains in its own session. */ }
            }
            @Override public void onPageMissed() {
                try { saved.markCaptureGap(); }
                catch (IOException error) { onPhotoError("candidate gap could not be saved", null); return; }
                try { serial.execute(() -> {
                    if (closed || localSession != saved || epoch != futureCaptureEpoch) return;
                    autoCaptureEnabled = false;
                    listener.onAutoCaptureChanged(false);
                    stopFutureObservation(() -> {
                        if (!captureReview.hasPending() && !promoteFutureCandidate()) publishCaptureGap();
                    });
                }); } catch (RejectedExecutionException ignored) { }
            }
        });
    }

    private void stopFutureObservation(Runnable idle) {
        if (!link.supportsFuturePages()) { idle.run(); return; }
        LocalCaptureSession saved = localSession;
        long epoch = ++futureCaptureEpoch;
        futureWatching = false;
        futureStopping = true;
        link.stopFuturePages(() -> {
            try { serial.execute(() -> {
                if (closed || localSession != saved || epoch != futureCaptureEpoch) return;
                if (saved != null) {
                    try {
                        if (localCameraUnknown || captureLease.isUnresolved()) saved.markCaptureGap();
                        else saved.finishCandidateObservation();
                    } catch (IOException error) {
                        onPhotoError("future observation stop could not be saved", null);
                        return;
                    }
                }
                futureStopping = false;
                idle.run();
            }); } catch (RejectedExecutionException ignored) { }
        });
    }

    /**
     * A surface that watches no page during a review can neither count one as missed there nor settle one counted
     * earlier: a reading that still carries such a mark could take no further page by itself and could not be ended
     * (worn, 2026-11-17). The mark is taken off when the reading is loaded; its preserved originals stay.
     */
    private void freeUnwatchedGap(LocalCaptureSession saved) throws IOException {
        if (!link.supportsFuturePages() && saved.captureGap()) saved.resolveCaptureGap();
    }

    private void publishCaptureGap() {
        finishCaptureRequested = false;
        publish(RelayState.READING, List.of("撮り逃しの確認", "未撮影の頁へ戻して前スワイプ", ""),
                "Observed scene was not captured; preserved originals are not proof of complete coverage");
    }

    private void queueLocalUpload() {
        if (localNetworkBusy || localUploadBlocked || localSession == null || closed) return;
        LocalCaptureSession saved = localSession;
        DocScanApi destination = api;
        if (destination == null || !saved.server().equals(configuredServer)) return;
        localNetworkBusy = true;
        localNetwork.execute(() -> {
            // The photo is already durable. Keep only the transfer alive, never analysis waiting.
            PowerManager power = (PowerManager)context.getSystemService(Context.POWER_SERVICE);
            PowerManager.WakeLock transferLock = power == null ? null
                    : power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "docscan:photo-transfer");
            if (transferLock != null) transferLock.setReferenceCounted(false); // taken anew before a call with a longer limit
            UploadLog calls = uploadLog.of(saved);
            boolean failed = false;
            boolean analysisStarted = false;
            boolean httpInProgress = false;
            boolean audioAttachInProgress = false;
            boolean retryable = false;
            JSONObject finished = null;
            final List<Integer> again = new ArrayList<>(); // the pages (indexes) the phone asks to be taken again
            try {
                if (transferLock != null) transferLock.acquire(TRANSFER_LOCK_MILLIS);
                LocalCaptureSession.Page page = saved.nextUnsent();
                if (page != null && saved.retakeReopen() && saved.sessionId() != 0) {
                    // Pages are taken again after the answers were read: the phone opens the booklet and the
                    // reading again before the first of them arrives (it refuses a page of a finished reading).
                    // Asked twice it changes nothing, so a lost answer to this call is tried again like a page.
                    httpInProgress = true;
                    calls.begin("retake", -1, -1);
                    Long previousMark = saved.listening() ? null : studyRetakeMark(destination, saved.sessionId(), saved);
                    JSONObject reopened = destination.retakeSession(saved.sessionId(), previousMark);
                    calls.end("ok", false);
                    httpInProgress = false;
                    saved.acknowledgeRetake(retakeMark(reopened));
                }
                if ((page != null || saved.listening()) && saved.documentId() == 0) {
                    // An ambiguous create can leave an empty server document; images only use the durably bound ID.
                    httpInProgress = true;
                    calls.begin("document", -1, -1);
                    JSONObject created = destination.createDocument("Rokid scan");
                    calls.end("ok", false);
                    httpInProgress = false;
                    saved.bindDocument(created.getLong("document_id"));
                    if (saved.listening()) serial.execute(() -> {
                        if (closed || localSession != saved) return;
                        documentId = saved.documentId();
                        persistWorkflow();
                        listener.onListeningReady(saved.directory(), documentId, false);
                    });
                }
                while (!closed && page != null) {
                    CaptureReviewStore.Pending photo = saved.read(page);
                    httpInProgress = true;
                    InspectionCapture diagnostic = photo.provenance == null ? null : inspectionCaptures.get(photo.provenance.captureId);
                    CaptureInspectionOrigin origin = inspectionOrigin(saved, destination, photo.provenance);
                    calls.begin("page", photo.pageIndex, photo.jpeg.length);
                    JSONObject receipt = destination.uploadPage(saved.documentId(), photo.pageIndex, photo.jpeg, photo.ocrText,
                            photo.rotationDegrees, photo.capturedAtMillis, photo.provenance, origin);
                    calls.end("ok", false);
                    httpInProgress = false;
                    saved.acknowledge(page);
                    if (origin != null) startInspectionFeedback(diagnostic, page, receipt);
                    if (photo.provenance != null) inspectionCaptures.remove(photo.provenance.captureId);
                    page = saved.nextUnsent();
                }
                // Each page's clip follows it, and all of them before the booklet is finalized: the server
                // gathers a clip into its page and holds the finalization for the clips it has.
                LocalCaptureSession.Clip clip = saved.nextUnsentClip();
                while (!closed && clip != null) {
                    if (transferLock != null) transferLock.acquire(transferLockMillis("clip"));
                    httpInProgress = true;
                    calls.begin("clip", clip.index, clip.file.length());
                    try {
                        destination.uploadPageClip(saved.documentId(), clip.index, clip.captureId, clip.sha256, clip.file, clip.record);
                        calls.end("ok", false);
                    } catch (DocScanApi.ApiException refused) {
                        // 409: the page is another capture's now. 400, 404, 413, 422: the server cannot take this
                        // clip at all. Either way the page itself is held and the server names it as left
                        // ungathered, so the clip is let go and the booklet goes on. Anything else is a failed
                        // transfer and is handled as one.
                        int status = refused.getStatusCode();
                        if (status != 409 && status != 400 && status != 404 && status != 413 && status != 422) throw refused;
                        calls.end("http_" + status, false);
                    }
                    httpInProgress = false;
                    saved.acknowledgeClip(clip);
                    clip = saved.nextUnsentClip();
                }
                // A page saved while the clips above were on their way is still unsent here, and so is its clip: the
                // booklet is finalized only when nothing is left, on a later pass.
                boolean ended = !closed && saved.phase() == LocalCaptureSession.Phase.ANALYSIS && saved.documentId() > 0
                        && saved.nextUnsent() == null && saved.nextUnsentClip() == null;
                if (ended && !saved.captureChecked() && !saved.listening()) {
                    // Once a reading, before anything is finalized or asked of a model: the phone says which
                    // recorded pages are not whole (a clip it could not gather, or one gathered from too few
                    // frames), and those are taken again in place. The call waits for the clips, as the finalize
                    // call did until now, so the booklet goes out no later for it.
                    httpInProgress = true;
                    if (transferLock != null) transferLock.acquire(transferLockMillis("finalize"));
                    calls.begin("check", -1, -1);
                    try {
                        org.json.JSONArray asked = destination.captureCheck(saved.documentId()).optJSONArray("retake");
                        for (int place = 0; asked != null && place < asked.length(); place++) again.add(asked.optInt(place, 0) - 1);
                        calls.end("ok", false);
                        UseLog.i(LOG, "capture_check retake=" + again.size());
                    } catch (DocScanApi.ApiException refused) {
                        // A server that has no such check (before 2026-11-19), or refuses it: the booklet goes out
                        // as it always did. A failed transfer is tried again like every other call here.
                        int status = refused.getStatusCode();
                        if (status == 408 || status == 429 || status >= 500) throw refused;
                        calls.end("http_" + status, false);
                    }
                    if (transferLock != null) transferLock.acquire(TRANSFER_LOCK_MILLIS);
                    httpInProgress = false;
                    saved.setCaptureChecked();
                }
                if (ended && again.isEmpty()) {
                    analysisStarted = true;
                    // Finalizing the document and finalizing the reading can be repeated: the server skips pages it
                    // has analysed, claims the reading once and does not start a batch beside one that runs
                    // (app/main.py, read 2026-11-18). A connection lost in either, or a 408, 429 or 5xx, is therefore
                    // tried again like a page upload; the first is held by the server for up to 150 s of gathering.
                    // Making the session is not repeated: each call makes a new one, so a failure there stops as
                    // before. Until 2026-11-18 any failure from here on stopped for good (register 3-4).
                    // ponytail: tried again every five seconds without a limit, as page uploads are. A server that
                    // answers 5xx for good shows "接続を待っています" until the wearer leaves; count the tries if met.
                    httpInProgress = true;
                    if (transferLock != null) transferLock.acquire(transferLockMillis("finalize"));
                    calls.begin("finalize", -1, -1);
                    destination.finalizeDocument(saved.documentId());
                    calls.end("ok", false);
                    if (transferLock != null) transferLock.acquire(TRANSFER_LOCK_MILLIS); // the calls that follow, as before
                    httpInProgress = false;
                    if (saved.sessionId() == 0) {
                        calls.begin("exam", -1, -1);
                        JSONObject made = destination.createExamSession(saved.documentId(), saved.examType(), saved.targetScorePercent());
                        calls.end("ok", false);
                        saved.bindSession(made.getLong("session_id"));
                    }
                    serial.execute(() -> {
                        if (closed || localSession != saved) return;
                        sessionId = saved.sessionId();
                        persistWorkflow();
                        publish(RelayState.FINALIZING, List.of("解析中", "資料は保存済み", "カメラ停止"), "Local analysis session bound");
                    });
                    if (saved.listening() && !saved.mixed()) destination.attachDocumentAudio(saved.sessionId());
                    httpInProgress = true;
                    calls.begin("finalize_reading", -1, -1);
                    Integer requestedTarget = saved.listening() ? null : saved.targetScorePercent();
                    Long mark = requestedTarget == null ? null : studyRetakeMark(destination, saved.sessionId(), saved);
                    finished = destination.finalizeReadingLocal(saved.sessionId(), requestedTarget, mark);
                    calls.end("ok", false);
                    httpInProgress = false;
                    if (!closed) saved.setPhase("reading".equals(finished.optString("status"))
                            ? LocalCaptureSession.Phase.CAPTURE : LocalCaptureSession.Phase.REVIEW,
                            acceptedStudyTarget(finished, requestedTarget));
                }
                if (!closed && saved.audioAttachPending()) {
                    // This binds the saved original idempotently; it never repeats stage-one submission.
                    audioAttachInProgress = true;
                    destination.attachDocumentAudio(saved.sessionId());
                    audioAttachInProgress = false;
                    saved.acknowledgeAudio();
                }
            } catch (Exception error) {
                calls.end(UseLog.failure(error), true); // writes nothing when no call was in hand
                failed = true;
                // httpInProgress: only around calls that can be repeated; local saves and the making of a session are not.
                retryable = error instanceof IOException && (audioAttachInProgress || httpInProgress);
                if (error instanceof DocScanApi.ApiException) {
                    int status = ((DocScanApi.ApiException) error).getStatusCode();
                    retryable &= status == 408 || status == 429 || status >= 500;
                }
            } finally {
                if (transferLock != null && transferLock.isHeld()) transferLock.release();
            }
            final boolean retry = retryable;
            final boolean stopped = failed && !retryable;
            final boolean analysisFailed = failed && analysisStarted && !audioAttachInProgress;
            final JSONObject result = finished;
            try { serial.execute(() -> {
                localNetworkBusy = false;
                if (closed || localSession != saved) return;
                documentId = saved.documentId();
                sessionId = saved.sessionId();
                persistWorkflow();
                if (stopped) {
                    localUploadBlocked = true;
                    fail(analysisFailed ? "解析を停止しました。資料は保存済みです" : UPLOAD_STOPPED, null);
                } else {
                    if (!again.isEmpty()) retakePagesNow(again);
                    if (result != null) handleFinalizedSession(result, "Local session analysis finished");
                    if (retry) {
                        listener.onUpdate(state, currentHudLines, "Network work paused; local images retained for retry");
                        if (state == RelayState.FINALIZING) publish(state,
                                List.of("接続を待っています", "資料は保存済み", "ダブルタップ2回で終了"), "Waiting to retry saved session");
                        watchdog.schedule(() -> {
                            try { serial.execute(this::queueLocalUpload); } catch (RejectedExecutionException ignored) { }
                        }, 5, TimeUnit.SECONDS);
                    } else if (result == null) {
                        try {
                            if (saved.nextUnsent() != null || saved.nextUnsentClip() != null
                                    || saved.phase() == LocalCaptureSession.Phase.ANALYSIS || saved.audioAttachPending()) queueLocalUpload();
                        } catch (IOException error) { fail("保存ページを読み出せません", null); }
                    }
                }
            }); } catch (RejectedExecutionException ignored) { }
        });
    }

    /**
     * The use log's lines for the calls of the upload pass: what was sent, how long it took and how it ended, in
     * names and numbers alone. The upload's own thread only.
     */
    private final class UploadLog {
        private final java.util.Map<String, Integer> failed = new java.util.HashMap<>();
        private LocalCaptureSession reading;
        private String kind;
        private int index;
        private long began;

        UploadLog of(LocalCaptureSession saved) {
            if (reading != saved) failed.clear(); // another reading's page 0 is not this one's tried again
            reading = saved;
            kind = null;
            return this;
        }

        void begin(String kind, int index, long bytes) {
            this.kind = kind;
            this.index = index;
            Integer before = failed.get(kind + ":" + index);
            if (before != null) UseLog.i(LOG, "upload_retry kind=" + kind + " index=" + index + " try=" + (before + 1));
            UseLog.i(LOG, "upload_begin kind=" + kind + " index=" + index + " bytes=" + bytes + " state=" + state);
            began = android.os.SystemClock.elapsedRealtime();
        }

        /** {@code again}: the call failed and may be made once more; a call that went through or was let go is not. */
        void end(String result, boolean again) {
            if (kind == null) return;
            UseLog.i(LOG, "upload_end kind=" + kind + " index=" + index
                    + " ms=" + (android.os.SystemClock.elapsedRealtime() - began) + " result=" + result);
            if (again) failed.merge(kind + ":" + index, 1, Integer::sum);
            else failed.remove(kind + ":" + index);
            kind = null;
        }
    }

    public void retakePendingCapture() {
        enqueuePendingRetake(null);
    }

    public void retakePendingCapture(int rotationDegrees) {
        enqueuePendingRetake(JapaneseOcr.normalizeRotation(rotationDegrees));
    }

    private void enqueuePendingRetake(Integer replacementRotation) {
        serial.execute(() -> retakePendingCaptureNow(replacementRotation));
    }

    private void retakePendingCaptureNow(Integer replacementRotation) {
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (committedRecoveryBlocked) {
            publishCommittedPendingLocked(
                    pending,
                    "Retake blocked while committed-photo recovery is incomplete");
            return;
        }
        if (pending == null) {
            publish(
                    RelayState.READING,
                    List.of("確認写真なし", "撮影準備はスマホ", ""),
                    "No pending photo to retake");
            return;
        }
        if (pending == committedPendingLocked) {
            publishCommittedPendingLocked(
                    pending,
                    "Retake blocked because this photo was already accepted by the server");
            return;
        }
        if (state != RelayState.CAPTURE_REVIEW
                || captureLease.isUnresolved()
                || state.isCaptureInProgress()) {
            listener.onUpdate(
                    state,
                    List.of("再撮影準備を保留", "現在のグラス画面を優先", ""),
                    "Stale pending-photo retake ignored in state " + state);
            return;
        }
        if (replacementRotation != null) {
            imageRotation = replacementRotation;
        }
        // A retake of the retake still closes the gap the first photo left: asked only of the photo now under review,
        // the second retake forgot it, the save kept the gap, automatic capture stopped and the end was refused
        // although every page was saved (found by CaptureInvariantsTest, 2026-11-18).
        reacquiringCaptureGap = localSession != null && localSession.captureGap()
                && (reacquiringCaptureGap || pending.hasOcrFailure());
        stopFutureObservation(() -> {
            if (!captureLease.isUnresolved() && state == RelayState.CAPTURE_REVIEW
                    && captureReview.peek() == pending) armCaptureAt(pending.pageIndex, true);
        });
    }

    private void uploadCapturedPage(CaptureReviewStore.Confirmation confirmation) {
        CaptureReviewStore.Pending pending = confirmation.pending();
        JSONObject response;
        try {
            publish(
                    RelayState.UPLOADING,
                    List.of("登録中", "P" + (pending.pageIndex + 1), ""),
                    "Confirmed photo upload; OCR characters: " + pending.ocrCharacters());
            response = api.uploadPage(
                    documentId,
                    pending.pageIndex,
                    pending.jpeg,
                    pending.ocrText,
                    pending.rotationDegrees,
                    pending.capturedAtMillis,
                    pending.provenance);
        } catch (Exception error) {
            publishCaptureReview(
                    pending,
                    "Confirmed photo upload failed; retained for retry: " + error.getMessage());
            return;
        }

        // The server has committed this page. Persist that fact before
        // clearing the in-memory review so a failed delete or process death
        // can never resurrect it as an unregistered photo. SharedPreferences
        // is a separate synchronous fallback for storage-specific file errors.
        committedPendingLocked = pending;
        committedRecoveryBlocked = true;
        boolean fileCommitMarkerPersisted = false;
        String fileCommitMarkerError = "";
        try {
            captureReviewPersistence.markCommitted(pending);
            fileCommitMarkerPersisted = true;
        } catch (IOException markerError) {
            fileCommitMarkerError = markerError.getMessage();
        }
        boolean replaced = response.optBoolean("replaced", false);
        if (!replaced) {
            nextPageIndex = Math.max(nextPageIndex, pending.pageIndex + 1);
        } else if (pending.pageIndex >= nextPageIndex) {
            nextPageIndex = pending.pageIndex + 1;
        }
        retryCursor.onUploaded(pending.pageIndex);
        boolean fallbackPreferenceMarkerPersisted = false;
        boolean workflowPersisted;
        if (fileCommitMarkerPersisted) {
            workflowPersisted = persistWorkflowSynchronously();
        } else {
            workflowPersisted =
                    persistWorkflowAndFallbackMarkerSynchronously(pending);
            fallbackPreferenceMarkerPersisted = workflowPersisted;
            if (!fallbackPreferenceMarkerPersisted) {
                // If the combined write failed before reaching disk, a marker-
                // only retry still makes the pending photo restart-safe.
                fallbackPreferenceMarkerPersisted =
                        persistFallbackCommitMarkerSynchronously(pending);
            }
        }
        boolean durableCommitMarkerPersisted =
                fileCommitMarkerPersisted || fallbackPreferenceMarkerPersisted;
        List<String> lines = RelayMessages.forAiKeyScanAck(
                extractLines(response.optJSONObject("scan_ack")));
        if (pending.ocrText.trim().isEmpty()) {
            lines = List.of(
                    "写真を登録しました",
                    "端末OCRは空",
                    "撮影準備はスマホ");
        }
        String persistenceWarning = workflowPersisted
                ? ""
                : "; workflow cursor write failed; commit marker retained for restart recovery";
        boolean pendingCleared = false;
        if (workflowPersisted) {
            try {
                captureReviewPersistence.clearAfterCommit();
                pendingCleared = true;
            } catch (IOException error) {
                persistenceWarning =
                        "; committed restart-recovery marker retained after cleanup failure: "
                                + error.getMessage();
            }
        }
        if (workflowPersisted && pendingCleared) {
            boolean fallbackCleaned = !fallbackPreferenceMarkerPersisted
                    || clearFallbackCommitMarkerSynchronously();
            if (!fallbackCleaned) {
                persistenceWarning =
                        "; stale fallback commit marker could not be cleared after cleanup";
            } else {
                captureReview.clear(confirmation);
                captureTargetPageIndex = -1;
                committedPendingLocked = null;
                committedRecoveryBlocked = false;
                listener.onCaptureReviewCleared();
                publish(
                        RelayState.READING,
                        lines,
                        "Uploaded confirmed page " + pending.pageIndex
                                + (replaced ? " (replaced)" : "")
                                + persistenceWarning);

                manualCaptureRequested = false;
                if (link.supportsLocalCaptureReview() && finishCaptureRequested) {
                    finishReadingNow();
                } else if (autoCaptureEnabled) {
                    waitForNextPage();
                }
                return;
            }
        }
        String markerWarning = durableCommitMarkerPersisted
                ? "durable commit marker retained"
                : "neither commit marker could be saved"
                        + (fileCommitMarkerError.isEmpty()
                        ? ""
                        : ": " + fileCommitMarkerError);
        publishCommittedPendingLocked(
                pending,
                "Server accepted page " + pending.pageIndex
                        + " but local recovery is incomplete; "
                        + markerWarning
                        + persistenceWarning);
    }

    public void discardPendingCapture() {
        serial.execute(() -> {
            CaptureReviewStore.Pending pending = captureReview.peek();
            if (committedRecoveryBlocked) {
                publishCommittedPendingLocked(
                        pending,
                        "Discard blocked while committed-photo recovery is incomplete");
                return;
            }
            if (pending == null) {
                publish(
                        RelayState.READING,
                        List.of("確認写真なし", "撮影準備はスマホ", ""),
                        "No pending photo to discard");
                return;
            }
            if (pending == committedPendingLocked) {
                publishCommittedPendingLocked(
                        pending,
                        "Discard blocked because this photo was already accepted by the server");
                return;
            }
            if (captureLease.isUnresolved()
                    || state.isCaptureInProgress()
                    || state == RelayState.AIMING) {
                publish(
                        state,
                        List.of("処理中", "写真到着まで待機", "まだ破棄しません"),
                        "Pending photo discard ignored while capture is active");
                return;
            }
            try {
                captureReviewPersistence.clear();
            } catch (IOException error) {
                publishCaptureReview(
                        pending,
                        "Discard failed because restart recovery could not be cleared: "
                                + error.getMessage());
                return;
            }
            if (!captureReview.clear(pending)) {
                return;
            }
            captureTargetPageIndex = -1;
            listener.onCaptureReviewCleared();
            publish(
                    RelayState.READING,
                    List.of("写真を破棄しました", "撮影準備はスマホ", "読取完了はスマホ"),
                    "Discarded unregistered photo for page " + pending.pageIndex);
        });
    }

    private void publishCaptureReview(
            CaptureReviewStore.Pending pending,
            String diagnostic
    ) {
        publishCaptureReview(pending, diagnostic, false);
    }

    /**
     * Shows the unregistered photo.
     *
     * <p>Local glasses require a visible still before their three-second timer.
     * The frozen phone relay keeps explicit confirmation.</p>
     */
    private void publishCaptureReview(
            CaptureReviewStore.Pending pending,
            String diagnostic,
            boolean armAutoCommit
    ) {
        if (committedRecoveryBlocked || pending == committedPendingLocked) {
            publishCommittedPendingLocked(pending, diagnostic);
            return;
        }
        clearArmedCapture();
        // Any earlier countdown belongs to a view that is being replaced.
        reviewGeneration++;
        autoCommitScheduled = false;
        reviewDeadlineMillis = 0;
        reviewWindow = null;
        autoCommitArmed = link.supportsLocalCaptureReview() && armAutoCommit && !pending.needsSceneRecapture();
        reviewViewGeneration = CaptureSurface.NO_VIEW_GENERATION;
        // The operator cannot see the camera's field of view, so the framing
        // verdict leads: a page that ran outside the frame must read as a
        // failure, not as a photo that is merely waiting to be registered.
        String page = "P" + (pending.pageIndex + 1);
        String ocrLine = "OCR " + pending.ocrCharacters() + "文字";
        List<String> lines = pending.isFramingFailing()
                ? List.of(
                        reviewHeadline(pending.pageIndex + 1, pending.framing),
                        "撮り直しはスマホ",
                        ocrLine)
                : List.of(
                        reviewHeadline(pending.pageIndex + 1, pending.framing),
                        ocrLine + "・確認はスマホ",
                        "登録はスマホのボタン");
        if (link.supportsLocalCaptureReview()) {
            lines = armAutoCommit
                    ? List.of(page + " 撮影確認", "3秒以内の前スワイプで撮り直し",
                            pending.isFramingFailing() ? "範囲を確認してください" : "無操作で確定")
                    : List.of(page + " 写真を保全しています", "ダブルタップで保存して終了", "前スワイプで撮り直し");
        }
        state = RelayState.CAPTURE_REVIEW;
        currentHudLines = lines;
        long showing = android.os.SystemClock.elapsedRealtime();
        long viewGeneration = link.showCaptureReview(
                pending.jpeg,
                pending.rotationDegrees,
                lines);
        reviewAskedAtMillis = android.os.SystemClock.elapsedRealtime();
        reviewDecodeMillis = reviewAskedAtMillis - showing; // a local surface makes the review's picture inside that call
        reviewViewGeneration = viewGeneration;
        if (pending.needsSceneRecapture()) link.showCaptureReviewNotice("前スワイプで撮り直し");
        listener.onUpdate(RelayState.CAPTURE_REVIEW, lines, diagnostic);
        // The glasses could not make this photo's picture (no memory for it, or a JPEG they cannot decode), so no
        // view will ever be reported as shown. The photo itself is whole and kept, and the wearer can do nothing
        // about a picture that will not draw: its three seconds start here. Left waiting for the view, the page
        // was never saved and every double tap was answered with the same review.
        if (viewGeneration == CaptureSurface.NO_VIEW_GENERATION && autoCommitArmed && !capturePaused)
            startReviewCountdown("without a view: the picture could not be drawn");
    }

    /** The review is on the display, or the local surface could make no picture of it at all. */
    private boolean reviewShownOrUndrawable() {
        return reviewViewGeneration == CaptureSurface.NO_VIEW_GENERATION
                ? link.supportsLocalCaptureReview() : link.isCaptureReviewVisible(reviewViewGeneration);
    }

    // ---- hands-free automatic reading -------------------------------------

    public void startAutoCapture() {
        serial.execute(this::startAutoCaptureNow);
    }

    public void stopAutoCapture() {
        serial.execute(() -> stopAutoCaptureNow("Automatic reading stopped by the operator"));
    }

    public boolean isAutoCaptureEnabled() {
        return autoCaptureEnabled;
    }

    private void startAutoCaptureNow() {
        if (!link.supportsLocalCaptureReview()) {
            publish(state, currentHudLines, "Automatic capture is disabled; use explicit phone controls");
            return;
        }
        // Here, not at each caller: the listening recorder starts capture too.
        if (manualOnly) {
            publishAutoWaiting("手動撮影", "1タップ＝1枚",
                    "Manual capture: the automatic loop is disabled for this session");
            return;
        }
        if (localCameraUnknown || autoCaptureEnabled || captureLease.isUnresolved()
                || (state != RelayState.READY && state != RelayState.READING)) return;
        finishCaptureRequested = false;
        manualCaptureRequested = false;
        autoCaptureEnabled = true;
        autoRunGeneration++;
        listener.onAutoCaptureChanged(true);
        link.resetPageDetection();
        waitForNextPage();
    }

    private void stopAutoCaptureNow(String reason) {
        invalidateInspectionFeedback();
        if (!autoCaptureEnabled) {
            return;
        }
        autoCaptureEnabled = false;
        autoRunGeneration++;

        link.pausePreview();
        listener.onAutoCaptureChanged(false);
        publish(
                documentId > 0 ? RelayState.READING : RelayState.READY,
                List.of("自動読取を停止", "読取完了はスマホ", ""),
                reason);
    }

    private void waitForNextPage() {
        if (capturePaused && !finishCaptureRequested && !captureLease.isUnresolved()) { pauseCaptureNow(); return; }
        if (!autoCaptureEnabled || finishCaptureRequested || captureLease.isUnresolved()) return;
        // Keep observing throughout capture; only an explicit stop or a fault
        // ends the wait. An unchanged page does not require a resume gesture.
        long run = autoRunGeneration;
        if (futureWatching) observeFutureCandidates();
        else link.awaitNextPage(() -> {
            try { serial.execute(() -> {
                if (run != autoRunGeneration || !autoCaptureEnabled || finishCaptureRequested
                        || (state != RelayState.READY && state != RelayState.READING)) return;
                armCaptureAt(nextCaptureIndex(), false);
            }); } catch (RejectedExecutionException ignored) { }
        });
    }

    private void publishAutoWaiting(String first, String second, String diagnostic) {
        publish(
                documentId > 0 ? RelayState.READING : RelayState.READY,
                List.of(first, second, link.supportsLocalCaptureReview()
                        ? "タップ休止・ダブルタップ終了" : "停止はスマホ"),
                diagnostic);
    }

    /** OCR bounds can warn about clipping but never certify the whole page. */
    static String reviewHeadline(int pageNumber, PageFraming framing) {
        return "P" + pageNumber + " " + (framing.isFailing() ? "不合格 " : "") + framing.describe();
    }

    static long autoCommitDelayMillis(CaptureReviewStore.Pending pending) {
        return pending.framing.verdict() == PageFraming.Verdict.TEXT_BOUNDS_ONLY
                ? AUTO_COMMIT_COMPLETE_MILLIS
                : AUTO_COMMIT_UNVERIFIED_MILLIS;
    }

    /**
     * Whether a countdown that has just expired may still register its photo.
     *
     * <p>A tap leaves {@code CAPTURE_REVIEW}, and any newer review view bumps
     * the generation, so both are enough to retire a timer that is already in
     * flight. Kept static so the arithmetic is covered without a Context.</p>
     */
    static boolean shouldAutoCommit(
            RelayState state,
            long generationAtSchedule,
            long currentGeneration,
            boolean armed
    ) {
        return state == RelayState.CAPTURE_REVIEW && armed
                && generationAtSchedule == currentGeneration;
    }

    /**
     * Starts the registration countdown once the glasses confirm the review
     * view is on screen. Without that acknowledgement nothing is uploaded; the
     * one exception is a photo whose picture the local surface could not make
     * at all (publishCaptureReview).
     */
    private void scheduleAutoCommitOnAck(long generation, String purpose) {
        // capturePaused: a view reported just as the wearer cleared the display starts neither the three seconds
        // nor the watch for the next page, which would open the camera again.
        if (!link.supportsLocalCaptureReview() || !"capture-review".equals(purpose)
                || !link.isCaptureReviewVisible(generation) || !autoCommitArmed
                || autoCommitScheduled || capturePaused
                || generation != reviewViewGeneration) {
            return;
        }
        CaptureReviewStore.Pending pending = startReviewCountdown(
                "after review view acknowledgement generation=" + generation + " purpose=" + purpose);
        if (pending == null) return;
        observeFutureCandidates();
        requestNativeSelection(pending);
    }

    /** The three seconds of the photo under review, from now; null when there is none. */
    private CaptureReviewStore.Pending startReviewCountdown(String cause) {
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending == null) {
            autoCommitArmed = false;
            return null;
        }
        autoCommitScheduled = true;
        long delayMillis = LOCAL_REVIEW_MILLIS;
        UseLog.i(LOG, "review_shown index=" + pending.pageIndex + " pending_ms=" + reviewPendingMillis
                + " decode_ms=" + reviewDecodeMillis
                + " drawn_ms=" + (android.os.SystemClock.elapsedRealtime() - reviewAskedAtMillis));
        reviewPendingMillis = -1;
        reviewDeadlineMillis = android.os.SystemClock.elapsedRealtime() + delayMillis;
        reviewWindow = new ReviewWindow(reviewGeneration, reviewDeadlineMillis - delayMillis,
                reviewDeadlineMillis, pending.pageIndex);
        final long generationAtSchedule = reviewGeneration;
        watchdog.schedule(
                () -> enqueueAutoCommit(generationAtSchedule),
                delayMillis,
                TimeUnit.MILLISECONDS);
        listener.onUpdate(
                state,
                currentHudLines,
                "Auto-registration countdown started " + cause
                        + " delay=" + delayMillis + "ms"
                        + " framing=" + pending.framing);
        return pending;
    }

    /** A is already visible and durable; neither its timer nor next-page observation waits for optional B. */
    private void requestNativeSelection(CaptureReviewStore.Pending a) {
        LocalCaptureSession saved = localSession;
        CaptureInspectionOrigin.Context run = inspectionContext();
        CaptureSurface.NativeScene scene = a.provenance == null ? null : link.nativeSelectionScene(a.provenance);
        long review = reviewGeneration;
        if (saved == null || run == null || scene == null || !qualityCurrent(saved, a, review, run, scene)) return;
        if (!nativeQualityBusy.compareAndSet(false, true)) return;
        try { nativeQuality.execute(() -> prepareNativeSelection(saved, a, review, run, scene)); }
        catch (RejectedExecutionException stopped) { nativeQualityBusy.set(false); }
    }

    /** One optional analysis at a time, independent of camera, visible-review timer and answer/network work. */
    private void prepareNativeSelection(LocalCaptureSession saved, CaptureReviewStore.Pending a, long review,
                                        CaptureInspectionOrigin.Context run, CaptureSurface.NativeScene scene) {
        boolean requested = false;
        try {
            if (!qualityCurrent(saved, a, review, run, scene)) return;
            final NativeImageQuality.Sample first;
            if (!saved.beginQualitySelection(a, scene, run.generation)) return;
            first = link.sampleNativeImage(a.jpeg, a.provenance);
            if (first == null || !qualityCurrent(saved, a, review, run, scene)) return;
            java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean();
            java.util.concurrent.atomic.AtomicBoolean delivered = new java.util.concurrent.atomic.AtomicBoolean();
            link.requestNativeAlternative(scene, new CaptureSurface.NativeAlternative() {
                @Override public boolean onStarting() {
                    return started.compareAndSet(false, true) && qualityCurrent(saved, a, review, run, scene);
                }
                @Override public void onSkipped() { nativeQualityBusy.set(false); }
                @Override public void onOriginal(byte[] jpeg, CaptureProvenance source, boolean sameScene) {
                    if (!delivered.compareAndSet(false, true)) return;
                    CaptureProvenance bound = null;
                    try { if (source != null) bound = source.bind(saved.id(), a.pageIndex, a.rotationDegrees); }
                    catch (IllegalArgumentException invalid) { sameScene = false; }
                    boolean matched = sameScene && started.get() && bound != null
                            && bound.resultTimestampNanos != null && bound.matches(jpeg, a.pageIndex, a.rotationDegrees);
                    CaptureReviewStore.Pending b = new CaptureReviewStore.Pending(a.pageIndex, jpeg, "", a.rotationDegrees,
                            matched ? "" : CaptureReviewStore.Pending.SCENE_TIMESTAMP_UNRESOLVED,
                            PageFraming.UNKNOWN, System.currentTimeMillis(), bound);
                    try { saved.retainQualityAlternative(a, b); }
                    catch (IOException | RuntimeException failure) {
                        try { saved.markCaptureGap(); } catch (IOException ignored) { }
                        onPhotoError("optional native original persistence unresolved", null);
                        nativeQualityBusy.set(false);
                        return;
                    }
                    try { nativeQuality.execute(() -> rankNativeAlternative(saved, a, b, review, run, scene, first, matched)); }
                    catch (RejectedExecutionException ignored) { nativeQualityBusy.set(false); }
                }
            });
            requested = true;
        } catch (IOException | RuntimeException unavailable) { /* No replacement; reservation remains consumed. */ }
        finally { if (!requested) nativeQualityBusy.set(false); }
    }

    private void rankNativeAlternative(LocalCaptureSession saved, CaptureReviewStore.Pending a, CaptureReviewStore.Pending b,
                                       long review, CaptureInspectionOrigin.Context run, CaptureSurface.NativeScene scene,
                                       NativeImageQuality.Sample first, boolean matched) {
        try {
            // Late originals remain in q-* even when their page, run or camera scene has retired.
            if (!matched || !qualityCurrent(saved, a, review, run, scene)) return;
            NativeImageQuality.Decision measured = NativeImageQuality.choose(first, link.sampleNativeImage(b.jpeg, b.provenance));
            serial.execute(() -> {
                try {
                    if (!qualityCurrent(saved, a, review, run, scene)) return;
                    CaptureReviewStore.Pending selected = saved.qualityDecision(a, measured);
                    if (measured != NativeImageQuality.Decision.SELECT_B || !qualityCurrent(saved, a, review, run, scene)) return;
                    InspectionCapture capture = inspectionCaptures.get(a.provenance.captureId);
                    stageCaptureReview(selected, null); // A new visible ACK and full ordinary 3-second review are required.
                    if (captureReview.peek() == selected && capture != null) rememberInspection(capture.request, selected.provenance);
                } catch (IOException | RuntimeException unavailable) { /* A is never silently displaced. */ }
            });
        } catch (RuntimeException unavailable) { /* Both originals remain UNKNOWN. */ }
        finally { nativeQualityBusy.set(false); }
    }

    private boolean qualityCurrent(LocalCaptureSession saved, CaptureReviewStore.Pending a, long review,
                                   CaptureInspectionOrigin.Context run, CaptureSurface.NativeScene scene) {
        return !closed && !localCameraUnknown && !finishCaptureRequested && !futureStopping
                && localSession == saved && saved.phase() == LocalCaptureSession.Phase.CAPTURE && !saved.captureGap()
                && review == reviewGeneration && state == RelayState.CAPTURE_REVIEW && captureReview.peek() == a
                && reviewDeadlineMillis > 0 && android.os.SystemClock.elapsedRealtime() < reviewDeadlineMillis
                && !captureLease.isUnresolved() && run.equals(inspectionContext())
                && link.isNativeSelectionSceneCurrent(scene);
    }

    private void enqueueAutoCommit(long generationAtSchedule) {
        try {
            serial.execute(() -> {
                // Paused: the page stays armed as it was, for the review it gets on return.
                if (capturePaused || !reviewShownOrUndrawable() || !shouldAutoCommit(
                        state,
                        generationAtSchedule,
                        reviewGeneration,
                        autoCommitArmed)) {
                    return;
                }
                if (link.supportsLocalCaptureReview() && (reviewDeadlineMillis == 0
                        || android.os.SystemClock.elapsedRealtime() < reviewDeadlineMillis)) return;
                if (reviewGestureBlocksCommit(generationAtSchedule)) {
                    // Only an actual in-window prefix earns classification time. No-input stays 3s.
                    watchdog.schedule(() -> enqueueAutoCommit(generationAtSchedule),
                            GlassesInputNormalizer.MEASURED_CORRELATION_MILLIS + 1, TimeUnit.MILLISECONDS);
                    return;
                }
                autoCommitArmed = false;
                confirmPendingCaptureNow();
            });
        } catch (RejectedExecutionException ignored) {
            // The activity closed while the countdown was running.
        }
    }

    private boolean reviewGestureBlocksCommit(long generation) {
        ReviewGesture queued = queuedRetake;
        if (queued != null && queued.isInReview() && queued.window.generation == generation) return true;
        ReviewGesture pending = pendingGlassesGesture;
        long now = android.os.SystemClock.elapsedRealtime();
        return pending != null && pending.isInReview() && pending.window.generation == generation
                && now - pending.startedAtMillis <= GlassesInputNormalizer.MEASURED_CORRELATION_MILLIS;
    }

    private void publishCommittedPendingLocked(
            CaptureReviewStore.Pending pending,
            String diagnostic
    ) {
        clearArmedCapture();
        String firstLine = pending == null
                ? "写真は登録済み"
                : "P" + (pending.pageIndex + 1) + " は登録済み";
        publish(
                RelayState.ERROR,
                List.of(
                        firstLine,
                        "二重登録を防止中",
                        "短押し: 復旧して次へ"),
                diagnostic + "; committed capture remains locked");
    }

    public void finishReading() {
        serial.execute(this::finishReadingNow);
    }

    private void finishReadingNow() {
        invalidateInspectionFeedback();
        if (link.supportsFuturePages() && (futureWatching || futureStopping)) {
            finishLocalCaptureNow();
            return;
        }
        if (link.supportsLocalCaptureReview()) {
            autoCaptureEnabled = false;
            autoRunGeneration++;
        }
        if (committedRecoveryBlocked) {
            publishCommittedPendingLocked(
                    captureReview.peek(),
                    "Finish blocked until committed-photo recovery completes");
            return;
        }
        if (!requireApi()) {
            return;
        }
        if (captureLease.isUnresolved()) {
            publish(
                    RelayState.ERROR,
                    List.of("読取完了を保留", "撮影終了が未確認", "Hi Rokidを再接続"),
                    "Finish rejected while a CXR-L photo lease is unresolved");
            return;
        }
        if (state.isCaptureInProgress() || state == RelayState.AIMING) {
            publish(
                    state,
                    List.of("処理中", "写真の登録完了まで待機", ""),
                    "Finish ignored while capture pipeline is active");
            return;
        }
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null) {
            publishCaptureReview(
                    pending,
                    "Finish rejected until the pending photo is registered or retaken");
            return;
        }
        if (localSession != null && localSession.candidateCount() > 0) {
            promoteFutureCandidate();
            return;
        }
        if (localSession != null && localSession.captureGap()) { publishCaptureGap(); return; }
        if (nextPageIndex == 0 && localSession != null && link.supportsLocalCaptureReview() && (!listeningMode || mixedMode)) {
            // Nothing to send, so the end is not taken and the capture goes on. Left requested, it stopped the
            // camera and refused the tap, the swipe and every later double tap with nothing drawn (2026-11-17).
            finishCaptureRequested = false;
            publishAutoWaiting("まだ1枚もありません", "", "Finish not taken: no page yet; the capture goes on");
            startAutoCaptureNow();
            return;
        }
        if ((documentId == 0 && localSession == null) || nextPageIndex == 0) {
            publish(
                    RelayState.READING,
                    List.of("ページがありません", "撮影準備はスマホ", ""),
                    "Finish rejected: empty document");
            return;
        }
        if (listeningMode && !mixedMode && !listeningComplete) {
            if (localSession != null) {
                try { localSession.setPhase(LocalCaptureSession.Phase.LISTENING); }
                catch (IOException error) { fail("録音状態を保存できません", null); return; }
            }
            publish(RelayState.LISTENING, List.of("撮影完了・録音継続", "音声終了後ダブルタップ", "カメラ停止"),
                    "Waiting for complete listening recording");
            return;
        }
        if (localSession != null) {
            try {
                localSession.setPhase(LocalCaptureSession.Phase.ANALYSIS);
                publish(RelayState.FINALIZING, List.of("解析中", "資料は保存済み", "カメラ停止"), "Local capture finished; analysis queued");
                // A sending that had stopped is tried again at the end: it goes on, or stops again and says so.
                // Left stopped, "解析中" stood here for good with nothing sent.
                localUploadBlocked = false;
                queueLocalUpload();
            } catch (IOException error) { fail("解析開始を保存できません", null); }
            return;
        }
        try {
            publish(
                    RelayState.FINALIZING,
                    List.of("読取完了処理", "カメラ停止", "解析中"),
                    "Finalizing document " + documentId);
            api.scanStatus(documentId);
            api.finalizeDocument(documentId);
            if (sessionId == 0) {
                sessionId = api.createExamSession(documentId, listeningMode ? "listening" : "written", restoredWrittenTarget()).getLong("session_id");
                persistWorkflow();
            }
            if (listeningMode) api.attachDocumentAudio(sessionId);
            JSONObject finished = finalizeRestoredReading();
            handleFinalizedSession(
                    finished,
                    "Finalized exam session " + sessionId);
        } catch (Exception error) {
            fail("読取完了処理に失敗しました", error);
        }
    }

    private void handleFinalizedSession(JSONObject finished, String diagnostic) {
        if ("reading".equals(finished.optString("status"))) {
            retryCursor.begin(nextPageIndex);
            publish(
                    RelayState.READING,
                    extractLines(finished.optJSONObject("reading_ack")),
                    diagnostic + "; no problems detected, retry starts at page 0");
            return;
        }
        retryCursor.clear();
        reviewIndex = 0;
        reviewViewPage = 0;
        if (localSession != null) {
            // -1: the end was asked for before this start of the app.
            UseLog.i(LOG, "finalize_done ms=" + (endRequestedAtMillis == 0 ? -1
                    : android.os.SystemClock.elapsedRealtime() - endRequestedAtMillis));
            endRequestedAtMillis = 0;
            publish(RelayState.REVIEW, List.of("答案を取得", "", ""), diagnostic);
            return;
        }
        loadReview();
    }

    public void nextReviewItem() {
        serial.execute(this::nextReviewItemNow);
    }

    private void nextReviewItemNow() {
        if (state != RelayState.REVIEW) {
            return;
        }
        if (reviewViewPage + 1 < reviewViewPageCount) {
            reviewViewPage++;
        } else if (reviewIndex + 1 < reviewProblemCount) {
            reviewIndex++;
            reviewViewPage = 0;
        }
        loadReview();
    }

    public void previousReviewItem() {
        serial.execute(this::previousReviewItemNow);
    }

    private void previousReviewItemNow() {
        if (state != RelayState.REVIEW) {
            return;
        }
        if (reviewViewPage > 0) {
            reviewViewPage--;
        } else if (reviewIndex > 0) {
            reviewIndex--;
            reviewViewPage = 0;
        }
        loadReview();
    }

    private void loadReview() {
        try {
            JSONObject response = api.review(sessionId, reviewIndex, reviewViewPage);
            JSONObject view = response.getJSONObject("glasses_view");
            reviewIndex = response.optInt("index", reviewIndex);
            reviewProblemCount = response.optInt("problem_count", 1);
            reviewViewPage = view.optInt("view_page", reviewViewPage);
            reviewViewPageCount = view.optInt("total_view_pages", 1);
            publish(
                    RelayState.REVIEW,
                    extractLines(view),
                    "Review " + (reviewIndex + 1) + "/" + reviewProblemCount
                            + ", page " + (reviewViewPage + 1) + "/" + reviewViewPageCount);
        } catch (Exception error) {
            fail("解答表示を取得できません", error);
        }
    }

    public void startNewDocument() {
        serial.execute(this::startNewDocumentNow);
    }

    private void startNewDocumentNow() {
        if (committedRecoveryBlocked) {
            publishCommittedPendingLocked(
                    captureReview.peek(),
                    "Workflow reset blocked until committed-photo recovery completes");
            return;
        }
        if (captureLease.isUnresolved()) {
            publish(
                    RelayState.ERROR,
                    List.of("新規読取を保留", "撮影終了が未確認", "Hi Rokidを再接続"),
                    "Workflow reset rejected while a photo lease is unresolved");
            return;
        }
        if (state.isCaptureInProgress()
                || state == RelayState.AIMING
                || state == RelayState.FINALIZING) {
            publish(
                    state,
                    List.of("処理中", "完了まで待機", ""),
                    "Workflow reset rejected while processing is active");
            return;
        }
        CaptureReviewStore.Pending pending = captureReview.peek();
        if (pending != null) {
            publishCaptureReview(
                    pending,
                    "Workflow reset rejected until the pending photo is decided");
            return;
        }
        clearWorkflow();
        publish(
                linkReady ? RelayState.READY : RelayState.DISCONNECTED,
                List.of("新規読取", "撮影準備はスマホ", "完了はスマホ"),
                "Workflow cleared");
        if (linkReady && link.supportsLocalCaptureReview()) {
            try { startLocalCapture(false); }
            catch (Exception error) { fail("新規読取を開始できません", error); }
        }
    }

    private boolean requireApi() {
        if (api != null) {
            return true;
        }
        fail("先にサーバURLを設定してください", null);
        return false;
    }

    /**
     * Reports why a command cannot run instead of returning in silence.
     *
     * <p>The old {@code !linkReady || !requireApi()} short-circuited before
     * {@code requireApi} could speak, so with the glasses disconnected every
     * phone button did nothing and said nothing. That is what "the manual
     * buttons do not work" turned out to be.</p>
     */
    private boolean requireLink() {
        if (!linkReady) {
            publish(
                    RelayState.DISCONNECTED,
                    List.of("グラス未接続", "Hi Rokid認可・再接続", ""),
                    "Command ignored because the glasses link is not ready");
            return false;
        }
        return requireApi();
    }

    private long captureElapsedMillis() {
        long requestedAt = photoRequestedAtMillis;
        return requestedAt == 0 ? 0 : System.currentTimeMillis() - requestedAt;
    }

    private void publish(RelayState next, List<String> lines, String diagnostic) {
        if (closed) return;
        if (next != RelayState.READY && next != RelayState.READING && next != RelayState.AIMING
                && next != RelayState.STABILIZING && next != RelayState.CAPTURING && next != RelayState.CAPTURE_REVIEW)
            invalidateInspectionFeedback();
        state = next;
        List<String> safeLines = lines == null || lines.isEmpty()
                ? List.of(next.name(), "", "")
                : lines;
        currentHudLines = safeLines;
        link.showHud(safeLines);
        listener.onUpdate(next, safeLines, diagnostic);
    }

    private void fail(String userMessage, Throwable error) {
        fail(userMessage, error, RelayState.ERROR);
    }

    private void fail(String userMessage, Throwable error, RelayState next) {
        String detail = error == null ? userMessage : userMessage + ": " + error.getMessage();
        capturePaused = false; // a failure is shown, also on a display the wearer had cleared
        // A hands-free cycle must not keep shooting into a fault; the operator
        // is not watching the phone and would never see it.
        if (autoCaptureEnabled) {
            autoCaptureEnabled = false;
            link.pausePreview();
            listener.onAutoCaptureChanged(false);
        }
        publish(
                next,
                List.of("エラー", userMessage,
                        next == RelayState.READY || next == RelayState.READING
                                ? "撮影準備はスマホ" : "スマホ画面を確認"),
                detail);
    }

    private static List<String> extractLines(JSONObject payload) {
        if (payload == null) {
            return List.of("処理完了", "", "");
        }
        JSONArray array = payload.optJSONArray("lines");
        if (array == null) {
            return List.of("処理完了", "", "");
        }
        List<String> lines = new ArrayList<>(3);
        for (int i = 0; i < Math.min(3, array.length()); i++) {
            lines.add(array.optString(i, ""));
        }
        return lines;
    }

    private void persistWorkflow() {
        preferences.edit()
                .putLong(KEY_DOCUMENT, documentId)
                .putInt(KEY_NEXT_PAGE, nextPageIndex)
                .putLong(KEY_SESSION, sessionId)
                .apply();
    }

    private boolean persistWorkflowSynchronously() {
        return preferences.edit()
                .putLong(KEY_DOCUMENT, documentId)
                .putInt(KEY_NEXT_PAGE, nextPageIndex)
                .putLong(KEY_SESSION, sessionId)
                .commit();
    }

    private boolean persistWorkflowAndFallbackMarkerSynchronously(
            CaptureReviewStore.Pending pending
    ) {
        FallbackCommitMarker marker = FallbackCommitMarker.fromPendingOrNull(pending);
        if (marker == null) {
            return false;
        }
        try {
            return preferences.edit()
                    .putLong(KEY_DOCUMENT, documentId)
                    .putInt(KEY_NEXT_PAGE, nextPageIndex)
                    .putLong(KEY_SESSION, sessionId)
                    .putInt(KEY_COMMITTED_PAGE, marker.pageIndex)
                    .putString(KEY_COMMITTED_JPEG_SHA256, marker.jpegSha256)
                    .commit();
        } catch (RuntimeException writeFailure) {
            return false;
        }
    }

    static boolean clearFallbackOnlyAfterRecovery(
            boolean recoveryCleaned,
            boolean fallbackExists,
            BooleanSupplier clearFallback
    ) {
        if (!recoveryCleaned) {
            return false;
        }
        return !fallbackExists || clearFallback.getAsBoolean();
    }

    /**
     * Completes cleanup for a page the server already accepted. A mismatched
     * pending photo is preserved; only the stale fallback marker is removed.
     */
    private boolean retryCommittedRecoverySynchronously() {
        if (!committedRecoveryBlocked || !persistWorkflowSynchronously()) {
            return !committedRecoveryBlocked;
        }
        CaptureReviewStore.Pending locked = committedPendingLocked;
        boolean unrelatedPendingExists =
                locked == null && captureReview.hasPending();
        if (!unrelatedPendingExists) {
            try {
                captureReviewPersistence.clearAfterCommit();
            } catch (IOException cleanupFailure) {
                return false;
            }
        }
        boolean fallbackExists =
                preferences.contains(KEY_COMMITTED_PAGE)
                        || preferences.contains(KEY_COMMITTED_JPEG_SHA256);
        if (fallbackExists && !clearFallbackCommitMarkerSynchronously()) {
            return false;
        }
        if (locked != null && captureReview.clear(locked)) {
            captureTargetPageIndex = -1;
            listener.onCaptureReviewCleared();
        }
        committedPendingLocked = null;
        committedRecoveryBlocked = false;
        return true;
    }

    private FallbackCommitMarker loadFallbackCommitMarker() {
        boolean hasPage = preferences.contains(KEY_COMMITTED_PAGE);
        boolean hasHash = preferences.contains(KEY_COMMITTED_JPEG_SHA256);
        if (!hasPage && !hasHash) {
            return null;
        }
        FallbackCommitMarker marker;
        try {
            marker = FallbackCommitMarker.restoreOrNull(
                    preferences.getInt(KEY_COMMITTED_PAGE, NO_COMMITTED_PAGE),
                    preferences.getString(KEY_COMMITTED_JPEG_SHA256, ""));
        } catch (RuntimeException invalidPreference) {
            marker = null;
        }
        if (marker == null) {
            clearFallbackCommitMarkerSynchronously();
        }
        return marker;
    }

    private boolean persistFallbackCommitMarkerSynchronously(
            CaptureReviewStore.Pending pending
    ) {
        FallbackCommitMarker marker = FallbackCommitMarker.fromPendingOrNull(pending);
        if (marker == null) {
            return false;
        }
        try {
            return preferences.edit()
                    .putInt(KEY_COMMITTED_PAGE, marker.pageIndex)
                    .putString(KEY_COMMITTED_JPEG_SHA256, marker.jpegSha256)
                    .commit();
        } catch (RuntimeException writeFailure) {
            return false;
        }
    }

    private boolean clearFallbackCommitMarkerSynchronously() {
        try {
            return preferences.edit()
                    .remove(KEY_COMMITTED_PAGE)
                    .remove(KEY_COMMITTED_JPEG_SHA256)
                    .commit();
        } catch (RuntimeException writeFailure) {
            return false;
        }
    }

    private void clearWorkflow() {
        manualCaptureRequested = false;
        finishCaptureRequested = false;
        listeningComplete = false;
        listeningFailed = false;
        autoCaptureEnabled = false;
        autoRunGeneration++;
        documentId = 0;
        nextPageIndex = 0;
        sessionId = 0;
        reviewIndex = 0;
        reviewViewPage = 0;
        reviewProblemCount = 0;
        reviewViewPageCount = 0;
        captureTargetPageIndex = -1;
        clearArmedCapture();
        retryCursor.clear();
        captureReview.clear();
        try {
            captureReviewPersistence.clear();
        } catch (IOException ignored) {
            // The pending photo is never auto-uploaded even if cleanup later retries.
        }
        listener.onCaptureReviewCleared();
        preferences.edit()
                .remove(KEY_DOCUMENT)
                .remove(KEY_NEXT_PAGE)
                .remove(KEY_SESSION)
                .remove(KEY_LEGACY_TARGET)
                .remove(KEY_LEGACY_REVIEW_TARGET)
                .apply();
    }

    @Override
    public void close() {
        closed = true;
        inspectionFeedback.close();
        invalidateInspectionFeedback();
        link.pausePreview();
        if (link.supportsLocalCaptureReview() && api != null) api.cancelRequests();
        clearArmedCapture();
        captureLease.resetAfterBindingReset();
        watchdog.shutdownNow();
        serial.shutdownNow();
        localNetwork.shutdownNow();
        nativeQuality.shutdownNow();
    }

    static final class FallbackCommitMarker {
        private static final int SHA_256_HEX_LENGTH = 64;
        private static final char[] HEX = "0123456789abcdef".toCharArray();

        final int pageIndex;
        final String jpegSha256;

        private FallbackCommitMarker(int pageIndex, String jpegSha256) {
            this.pageIndex = pageIndex;
            this.jpegSha256 = jpegSha256;
        }

        static FallbackCommitMarker fromPendingOrNull(
                CaptureReviewStore.Pending pending
        ) {
            if (pending == null
                    || pending.pageIndex < 0
                    || pending.jpeg == null
                    || pending.jpeg.length == 0) {
                return null;
            }
            return new FallbackCommitMarker(
                    pending.pageIndex,
                    sha256Hex(pending.jpeg));
        }

        static FallbackCommitMarker restoreOrNull(
                int pageIndex,
                String jpegSha256
        ) {
            if (pageIndex < 0
                    || jpegSha256 == null
                    || jpegSha256.length() != SHA_256_HEX_LENGTH) {
                return null;
            }
            for (int i = 0; i < jpegSha256.length(); i++) {
                char character = jpegSha256.charAt(i);
                boolean hexadecimal = (character >= '0' && character <= '9')
                        || (character >= 'a' && character <= 'f')
                        || (character >= 'A' && character <= 'F');
                if (!hexadecimal) {
                    return null;
                }
            }
            return new FallbackCommitMarker(
                    pageIndex,
                    jpegSha256.toLowerCase(Locale.ROOT));
        }

        boolean matches(CaptureReviewStore.Pending pending) {
            return pending != null
                    && pageIndex == pending.pageIndex
                    && jpegSha256.equals(sha256Hex(pending.jpeg));
        }

        private static String sha256Hex(byte[] jpeg) {
            byte[] digest;
            try {
                digest = MessageDigest.getInstance("SHA-256").digest(jpeg);
            } catch (NoSuchAlgorithmException error) {
                throw new IllegalStateException("SHA-256 is unavailable", error);
            }
            char[] encoded = new char[digest.length * 2];
            for (int i = 0; i < digest.length; i++) {
                int value = digest[i] & 0xff;
                encoded[i * 2] = HEX[value >>> 4];
                encoded[i * 2 + 1] = HEX[value & 0x0f];
            }
            return new String(encoded);
        }
    }
}
