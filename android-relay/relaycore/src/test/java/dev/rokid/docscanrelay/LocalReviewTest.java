package dev.rokid.docscanrelay;

import static org.junit.Assert.*;
import android.content.Context;
import dev.rokid.docscanglass.input.GlassesInputAction;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.RecordedRequest;
import okhttp3.mockwebserver.Dispatcher;
import java.util.concurrent.CountDownLatch;
import java.io.File;
import java.nio.charset.StandardCharsets;
import org.json.JSONObject;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** Exercises the real controller: no unseen photo, no stale timer after a retake. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 32, manifest = Config.NONE)
public class LocalReviewTest {
    @Test public void optionalNativeAnalysisCannotBlockTheOrdinaryAReviewCommitOrStartAfterItsDeadline() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.futureEnabled = true; surface.qualityEnabled = true;
        surface.qualitySampling = new CountDownLatch(1); surface.qualityRelease = new CountDownLatch(1);
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses",42));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] a = {1,2,3};
                issueInspectionPhoto(controller,0,false); controller.onPhoto(a,nativeSource(a,100)); barrier(controller);
                surface.visible = true; controller.onCustomViewAvailable(1,"capture-review"); barrier(controller);
                assertTrue(surface.qualitySampling.await(5,TimeUnit.SECONDS));
                commitVisible(controller,surface);
                var saved = (LocalCaptureSession)get(controller,"localSession");
                assertArrayEquals(a,saved.read(saved.page(0)).jpeg);
                assertFalse("normal commit must complete while optional analysis is still waiting",surface.qualityWaitExpired);
                assertEquals(1,surface.qualityRelease.getCount()); assertNotNull(surface.future);
                surface.qualityRelease.countDown(); qualityBarrier(controller);
                assertEquals(0,surface.alternatives);
            } finally { surface.qualityRelease.countDown(); controller.close(); }
        }
    }

    @Test public void selectedNativeBPassesItsOwnReviewAndTheRealLocalUploadWithExactProvenance() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.futureEnabled = true; surface.qualityEnabled = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 42));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] a = {1,2,3}, b = {4,5,6};
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(a, nativeSource(a, 100)); barrier(controller);
                assertArrayEquals(a, ((CaptureReviewStore)get(controller,"captureReview")).peek().jpeg);
                surface.visible = true; controller.onCustomViewAvailable(1,"capture-review"); barrier(controller);
                qualityBarrier(controller);
                assertEquals(1, surface.alternatives); assertTrue(surface.futureObservedBeforeAlternative);
                long oldReview = (long)get(controller,"reviewGeneration");
                long oldView = (long)get(controller,"reviewViewGeneration");
                assertTrue(surface.alternative.onStarting());
                surface.alternative.onOriginal(b, nativeSource(b, 200), true); barrier(controller);
                qualityBarrier(controller);
                var saved = (LocalCaptureSession)get(controller,"localSession");
                var selected = ((CaptureReviewStore)get(controller,"captureReview")).peek();
                assertArrayEquals(b, selected.jpeg); assertEquals(0, saved.pageCount());
                assertArrayEquals(a, saved.qualityOriginal(0,false).jpeg);
                assertArrayEquals(b, saved.qualityOriginal(0,true).jpeg);
                assertNotEquals(oldView, (long)get(controller,"reviewViewGeneration"));
                controller.onCustomViewAvailable(oldView,"capture-review"); barrier(controller);
                assertFalse("A's visible ACK cannot schedule B", (boolean)get(controller,"autoCommitScheduled"));
                assertEquals(0L, (long)get(controller,"reviewDeadlineMillis"));
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
                call(controller,"enqueueAutoCommit",new Class<?>[]{long.class},oldReview); barrier(controller);
                assertEquals("A timer cannot commit unacknowledged B",0,saved.pageCount());
                commitVisible(controller,surface);
                var uploads = uploadInspectionPages(controller,server); assertEquals(1, uploads.size());
                assertArrayEquals(b, uploadPart(uploads.get(0),"image"));
                JSONObject provenance = new JSONObject(new String(uploadPart(uploads.get(0),"capture_provenance"),StandardCharsets.UTF_8));
                assertEquals(16, provenance.length()); assertEquals(selected.provenance.jpegSha256,provenance.getString("jpeg_sha256"));
                assertEquals(selected.provenance.captureId,provenance.getString("capture_id")); assertNull(saved.nextUnsent());
                JSONObject origin = new JSONObject(new String(uploadPart(uploads.get(0),"inspection_origin"),StandardCharsets.UTF_8));
                assertEquals(selected.provenance.captureId,origin.getString("capture_id"));
                assertEquals(42,origin.getLong("generation"));
                assertEquals(1,surface.alternatives);
            } finally { controller.close(); }
        }
    }

    @Test public void lateAlternativeAfterTurnGenerationEndOrCommitRemainsAnUnselectedOriginal() throws Exception {
        for (String change : List.of("turn_return", "generation", "end", "commit", "unknown", "deadline")) {
            Surface surface = new Surface(); surface.holdForPage = true; surface.qualityEnabled = true;
            var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses",42));
            try (MockWebServer server = inspectionServer()) {
                DocScanController controller = inspectionController(server,surface,run);
                try {
                    byte[] a={1,2,3}, b={4,5,6};
                    issueInspectionPhoto(controller,0,false); controller.onPhoto(a,nativeSource(a,100)); barrier(controller);
                    surface.visible=true; controller.onCustomViewAvailable(1,"capture-review"); barrier(controller);
                    qualityBarrier(controller);
                    assertNotNull(surface.alternative); assertTrue(surface.alternative.onStarting());
                    if (change.equals("turn_return")) surface.sceneCurrent=false; // same-looking A cannot restore a monotonic token.
                    if (change.equals("generation")) run.set(new CaptureInspectionOrigin.Context("glasses",43));
                    if (change.equals("end")) set(controller,"finishCaptureRequested",true);
                    if (change.equals("commit")) commitVisible(controller,surface);
                    if (change.equals("deadline")) org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(3001));
                    surface.alternative.onOriginal(b,nativeSource(b,200),!change.equals("unknown")); barrier(controller);
                    qualityBarrier(controller);
                    var saved=(LocalCaptureSession)get(controller,"localSession");
                    assertArrayEquals(b,saved.qualityOriginal(0,true).jpeg);
                    if (change.equals("commit")) assertArrayEquals(a,saved.read(saved.page(0)).jpeg);
                    else assertArrayEquals(a,((CaptureReviewStore)get(controller,"captureReview")).peek().jpeg);
                    assertEquals(1,surface.alternatives);
                } finally { controller.close(); }
            }
        }
    }
    private static void qualityBarrier(DocScanController controller) throws Exception {
        ((ExecutorService)get(controller,"nativeQuality")).submit(() -> { }).get(5,TimeUnit.SECONDS);
        barrier(controller);
    }
    @Test public void nativeInspectionOriginBindsTheIssuedRunAndTheActualLateDocumentId() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses:one", 42));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] jpeg = {1, 2, 3}; CaptureProvenance source = nativeSource(jpeg, 100);
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(jpeg, source); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
                assertEquals("server document is not guessed at capture", 0, saved.documentId());
                commitVisible(controller, surface);
                List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                assertEquals(1, pages.size());
                JSONObject origin = new JSONObject(new String(uploadPart(pages.get(0), "inspection_origin"), StandardCharsets.UTF_8));
                assertEquals(6, origin.length()); assertEquals(17, origin.getLong("document_id"));
                assertEquals("glasses:one", origin.getString("device_id")); assertEquals(42, origin.getLong("generation"));
                assertEquals(saved.id(), origin.getString("local_session_id"));
                assertEquals(source.captureId, origin.getString("capture_id"));
                assertArrayEquals(jpeg, uploadPart(pages.get(0), "image")); assertNull(saved.nextUnsent());
            } finally { controller.close(); }
        }
    }

    @Test public void changingTheDeviceOrGenerationCannotRelabelAnIssuedOriginal() throws Exception {
        for (boolean changeBeforeCallback : new boolean[]{true, false}) {
            Surface surface = new Surface(); surface.holdForPage = true;
            var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses:one", 42));
            try (MockWebServer server = inspectionServer()) {
                DocScanController controller = inspectionController(server, surface, run);
                try {
                    byte[] jpeg = {1, 2, 3}; issueInspectionPhoto(controller, 0, false);
                    if (changeBeforeCallback) run.set(new CaptureInspectionOrigin.Context("glasses:two", 42));
                    controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller);
                    if (!changeBeforeCallback) run.set(new CaptureInspectionOrigin.Context("glasses:one", 43));
                    commitVisible(controller, surface);
                    List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                    assertEquals(1, pages.size());
                    assertFalse(pages.get(0).getBody().clone().readUtf8().contains("name=\"inspection_origin\""));
                    assertArrayEquals(jpeg, uploadPart(pages.get(0), "image"));
                    assertNull(((LocalCaptureSession)get(controller, "localSession")).nextUnsent());
                } finally { controller.close(); }
            }
        }
    }

    @Test public void retakeInspectionUsesOnlyTheNewCaptureAndItsOwnPreRequestRun() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] first = {1, 2, 3}, second = {4, 5, 6};
                CaptureProvenance discarded = nativeSource(first, 100), kept = nativeSource(second, 200);
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(first, discarded); barrier(controller);
                run.set(new CaptureInspectionOrigin.Context("glasses", 2));
                issueInspectionPhoto(controller, 0, true); controller.onPhoto(second, kept); barrier(controller);
                commitVisible(controller, surface);
                List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                assertEquals(1, pages.size());
                JSONObject origin = new JSONObject(new String(uploadPart(pages.get(0), "inspection_origin"), StandardCharsets.UTF_8));
                assertEquals(kept.captureId, origin.getString("capture_id"));
                assertNotEquals(discarded.captureId, origin.getString("capture_id")); assertEquals(2, origin.getLong("generation"));
                assertArrayEquals(second, uploadPart(pages.get(0), "image"));
            } finally { controller.close(); }
        }
    }

    @Test public void futureInspectionRequiresItsOwnNativeStartAndStillCurrentRun() throws Exception {
        for (boolean changeAfterStart : new boolean[]{false, true}) {
            Surface surface = new Surface(); surface.holdForPage = true; surface.futureEnabled = true;
            var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
            try (MockWebServer server = inspectionServer()) {
                DocScanController controller = inspectionController(server, surface, run);
                try {
                    byte[] first = {1, 2, 3}, second = {4, 5, 6};
                    issueInspectionPhoto(controller, 0, false); controller.onPhoto(first, nativeSource(first, 100)); barrier(controller);
                    surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
                    assertNotNull(surface.future); assertTrue(surface.future.onCaptureStarting());
                    if (changeAfterStart) run.set(new CaptureInspectionOrigin.Context("glasses", 2));
                    CaptureProvenance kept = nativeSource(second, 200);
                    surface.future.onCandidate(second, kept, true); barrier(controller);
                    commitVisible(controller, surface); commitVisible(controller, surface);
                    List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                    assertEquals(2, pages.size());
                    assertArrayEquals(second, uploadPart(pages.get(1), "image"));
                    String body = pages.get(1).getBody().clone().readUtf8();
                    if (changeAfterStart) assertFalse(body.contains("name=\"inspection_origin\""));
                    else {
                        JSONObject origin = new JSONObject(new String(uploadPart(pages.get(1), "inspection_origin"), StandardCharsets.UTF_8));
                        assertEquals(kept.captureId, origin.getString("capture_id")); assertEquals(1, origin.getLong("generation"));
                    }
                } finally { controller.close(); }
            }
        }
    }

    @Test public void timedOutNativeCallbackCannotPublishAnInspectionOrUpload() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                issueInspectionPhoto(controller, 0, false);
                call(controller, "enqueueCaptureTimeout", new Class<?>[]{long.class}, 1L); barrier(controller);
                controller.onPhoto(new byte[]{1, 2, 3}, nativeSource(new byte[]{1, 2, 3}, 100)); barrier(controller);
                assertEquals(RelayState.ERROR, controller.getState());
                assertNull(((CaptureReviewStore)get(controller, "captureReview")).peek());
                assertNull(((LocalCaptureSession)get(controller, "localSession")).nextUnsent());
                assertEquals(0, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void aFutureOriginalWithoutItsOwnNativeStartCannotBorrowTheReviewOrigin() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.futureEnabled = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] first = {1, 2, 3}, second = {4, 5, 6};
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(first, nativeSource(first, 100)); barrier(controller);
                surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
                surface.future.onCandidate(second, nativeSource(second, 200), true); barrier(controller);
                commitVisible(controller, surface); commitVisible(controller, surface);
                List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                assertEquals(2, pages.size());
                assertTrue(pages.get(0).getBody().clone().readUtf8().contains("name=\"inspection_origin\""));
                assertFalse(pages.get(1).getBody().clone().readUtf8().contains("name=\"inspection_origin\""));
                assertArrayEquals(second, uploadPart(pages.get(1), "image"));
            } finally { controller.close(); }
        }
    }

    @Test public void anUnavailableOptionalContextCannotFailOrdinaryNativeUpload() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                controller.setCaptureInspectionContextProvider(() -> { throw new IllegalStateException("context unavailable"); });
                byte[] jpeg = {1, 2, 3}; issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller); commitVisible(controller, surface);
                List<RecordedRequest> pages = uploadInspectionPages(controller, server);
                assertEquals(1, pages.size());
                assertFalse(pages.get(0).getBody().clone().readUtf8().contains("name=\"inspection_origin\""));
                assertArrayEquals(jpeg, uploadPart(pages.get(0), "image"));
                assertNull(((LocalCaptureSession)get(controller, "localSession")).nextUnsent());
            } finally { controller.close(); }
        }
    }

    @Test public void aClipGoesToTheServerAfterItsPageAndARetakeTakesItsOwnClip() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] first = {1, 2, 3}, second = {4, 5, 6};
                CaptureProvenance firstSource = clipSource(inbox, first, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(first, firstSource); barrier(controller);
                assertTrue("the clip of the photo under review is kept", inbox.has(firstSource.captureId));
                issueInspectionPhoto(controller, 0, true); // a retake of the same page
                CaptureProvenance secondSource = clipSource(inbox, second, 200); // the camera offers a clip just before its photo
                controller.onPhoto(second, secondSource); barrier(controller);
                assertFalse("the clip of the replaced photo is gone", inbox.has(firstSource.captureId));
                commitVisible(controller, surface);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertFalse("the accepted clip moved into the session", inbox.has(secondSource.captureId));
                assertNull(saved.nextUnsentClip());

                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);
                List<String> paths = new java.util.ArrayList<>();
                RecordedRequest request, clip = null;
                while ((request = server.takeRequest(50, TimeUnit.MILLISECONDS)) != null) {
                    paths.add(request.getPath());
                    if (request.getPath().endsWith("/clip")) clip = request;
                }
                assertEquals(List.of("/v1/documents", "/v1/documents/17/pages", "/v1/documents/17/pages/0/clip"), paths);
                assertEquals(secondSource.captureId, new String(uploadPart(clip, "capture_id"), StandardCharsets.UTF_8));
                assertArrayEquals(new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', 4}, uploadPart(clip, "clip"));
                assertNull(saved.nextUnsent());
                assertNull(saved.nextUnsentClip());
            } finally { controller.close(); }
        }
    }

    @Test public void aClipTheServerRefusesAsStaleIsDroppedAndTheUploadGoesOn() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        clipStatus = 409;
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller); commitVisible(controller, surface);
                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertNull("the refused clip is not offered again", saved.nextUnsentClip());
                assertFalse("a stale clip does not stop the session", (boolean) get(controller, "localUploadBlocked"));
                assertNotEquals(RelayState.ERROR, controller.getState());
            } finally { controller.close(); }
        } finally { clipStatus = 201; }
    }

    @Test public void aPageSavedWhileClipsWereBeingSentIsSentBeforeTheBookletIsFinalized() throws Exception {
        // A clip takes seconds to send (36 MB), a backlog of clips minutes. A page saved meanwhile was left out when
        // the wearer ended the capture: the booklet was finalized as soon as the clips were through, and the last
        // pages were missing from the answers without a word.
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller); commitVisible(controller, surface);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                byte[] next = {4, 5, 6};
                CaptureProvenance nextSource = nativeSource(next, 200).bind(saved.id(), 1, 270);
                whileClipIsSent = () -> {
                    try {
                        saved.commit(new CaptureReviewStore.Pending(1, next, "", 270, "", PageFraming.UNKNOWN, 2000L, nextSource));
                        saved.setPhase(LocalCaptureSession.Phase.ANALYSIS);
                    } catch (java.io.IOException error) { throw new IllegalStateException(error); }
                };
                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{});
                waitForUpload(controller); waitForUpload(controller);
                List<String> paths = new java.util.ArrayList<>();
                RecordedRequest request;
                while ((request = server.takeRequest(200, TimeUnit.MILLISECONDS)) != null) paths.add(request.getPath());
                int finalized = paths.indexOf("/v1/documents/17/finalize");
                assertTrue(paths.toString(), finalized > 0);
                assertEquals("both pages went before the booklet was finalized: " + paths, 2,
                        java.util.Collections.frequency(paths.subList(0, finalized), "/v1/documents/17/pages"));
            } finally { controller.close(); whileClipIsSent = null; }
        }
    }

    @Test public void aClipTheServerCannotTakeIsDroppedAndTheUploadGoesOn() throws Exception {
        // The page is held and the server names it as left ungathered: one bad clip must not stop the booklet.
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        clipStatus = 400;
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller); commitVisible(controller, surface);
                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertNull("the refused clip is not offered again", saved.nextUnsentClip());
                assertFalse((boolean) get(controller, "localUploadBlocked"));
                assertNotEquals(RelayState.ERROR, controller.getState());
            } finally { controller.close(); }
        } finally { clipStatus = 201; }
    }

    @Test public void endingWhileAPageWasAskedForAndNothingWasTakenEndsTheCapture() throws Exception {
        // The clip camera answers a pause that comes before anything was recorded with "nothing was taken". The end
        // the wearer had asked for was then left hanging: camera closed, "hold still" shown, and every touch ignored
        // except a second double tap.
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] jpeg = {1, 2, 3};
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller); commitVisible(controller, surface);
                issueInspectionPhoto(controller, 1, false);
                controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
                assertTrue("the page that was asked for is still awaited", ((CaptureLease) get(controller, "captureLease")).isUnresolved());
                controller.onPhotoNotStarted(); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertEquals("the capture is over and its pages go on", LocalCaptureSession.Phase.ANALYSIS, saved.phase());
            } finally { controller.close(); }
        }
    }

    @Test public void aRecordedPageHasLongerToArriveThanAStill() {
        assertEquals(30, DocScanController.captureTimeoutSeconds(false));
        assertEquals("up to ten seconds of recording, and then its file is written out", 60, DocScanController.captureTimeoutSeconds(true));
    }

    // ---- the use log: what a use leaves behind to be read afterwards -------

    /** The controller's lines for the use log that begin with this word, as logcat holds them too. */
    private static List<String> useLog(String word) {
        List<String> lines = new java.util.ArrayList<>();
        for (org.robolectric.shadows.ShadowLog.LogItem item
                : new java.util.ArrayList<>(org.robolectric.shadows.ShadowLog.getLogsForTag("DocScanRelay"))) {
            if (item.msg.equals(word) || item.msg.startsWith(word + " ")) lines.add(item.msg);
        }
        return lines;
    }

    private static void assertLine(String pattern, String line) {
        assertTrue(line + " is not " + pattern, line.matches(pattern));
    }

    @Test public void everyCallOfTheUploadIsWrittenWithWhatItSentHowLongItTookAndHowItEnded() throws Exception {
        // Until 2026-11-19 a use left no line about any upload: where its time went could not be told afterwards.
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        clipStatus = 409;
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller); commitVisible(controller, surface);
                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);

                List<String> begun = useLog("upload_begin"), ended = useLog("upload_end");
                assertEquals(begun.toString(), 3, begun.size());
                assertEquals(ended.toString(), 3, ended.size());
                assertLine("upload_begin kind=document index=-1 bytes=-1 state=[A-Z_]+", begun.get(0));
                assertLine("upload_end kind=document index=-1 ms=\\d+ result=ok", ended.get(0));
                assertLine("upload_begin kind=page index=0 bytes=3 state=[A-Z_]+", begun.get(1));
                assertLine("upload_end kind=page index=0 ms=\\d+ result=ok", ended.get(1));
                assertLine("upload_begin kind=clip index=0 bytes=9 state=[A-Z_]+", begun.get(2));
                assertLine("a refusal is named by its status alone", "upload_end kind=clip index=0 ms=\\d+ result=http_409", ended.get(2));
                assertEquals("a clip that was let go is not tried again", List.of(), useLog("upload_retry"));
                for (org.robolectric.shadows.ShadowLog.LogItem item : org.robolectric.shadows.ShadowLog.getLogsForTag("DocScanRelay")) {
                    assertFalse("no line names the server or quotes its reply: " + item.msg,
                            item.msg.contains(server.getHostName()) || item.msg.contains("://") || item.msg.contains("stale"));
                }
            } finally { controller.close(); }
        } finally { clipStatus = 201; }
    }

    private static void assertLine(String message, String pattern, String line) {
        assertTrue(message + ": " + line, line.matches(pattern));
    }

    @Test public void aReviewAndASaveAreWrittenWithWhereTheirTimeWent() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller);
                assertEquals("not before the review is on the display", List.of(), useLog("review_shown"));
                commitVisible(controller, surface);
                assertEquals(1, useLog("review_shown").size());
                assertLine("review_shown index=0 pending_ms=\\d+ decode_ms=\\d+ drawn_ms=\\d+", useLog("review_shown").get(0));
                assertEquals(1, useLog("page_saved").size());
                assertLine("the clip was hashed", "page_saved index=0 record_ms=\\d+ hash_ms=\\d+ total_ms=\\d+", useLog("page_saved").get(0));

                byte[] still = {4, 5, 6}; // a page without a clip: nothing to hash
                issueInspectionPhoto(controller, 1, false);
                controller.onPhoto(still, nativeSource(still, 200)); barrier(controller); commitVisible(controller, surface);
                assertLine("page_saved index=1 record_ms=\\d+ hash_ms=-1 total_ms=\\d+", useLog("page_saved").get(1));
            } finally { controller.close(); }
        }
    }

    @Test public void theEndIsWrittenWhenItIsAskedForAndWhenTheBookletHasBeenHandedOver() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        CountDownLatch finalRequest = new CountDownLatch(1);
        CountDownLatch releaseReceipt = new CountDownLatch(1);
        CountDownLatch handedOver = new CountDownLatch(1);
        try (MockWebServer server = refusingServer(new java.util.concurrent.atomic.AtomicBoolean(false))) {
            Dispatcher replies = server.getDispatcher();
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().contains("/finalize-reading")) {
                        finalRequest.countDown();
                        if (!releaseReceipt.await(5, TimeUnit.SECONDS)) return new MockResponse().setResponseCode(503);
                    }
                    return replies.dispatch(request);
                }
            });
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> { if (state == RelayState.REVIEW) handedOver.countDown(); },
                    new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false); barrier(controller);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(new byte[]{1, 2, 3}); barrier(controller);
                assertEquals(List.of(), useLog("end_requested"));
                controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
                controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller); // made again while the page is reviewed
                assertEquals("one end, however often it is asked for", 1, useLog("end_requested").size());
                assertLine("end_requested state=CAPTURE_REVIEW", useLog("end_requested").get(0));
                commitVisible(controller, surface);
                assertTrue("the handset has the final request", finalRequest.await(5, TimeUnit.SECONDS));
                assertEquals("a request in flight has no completion yet", List.of(), useLog("finalize_done"));
                releaseReceipt.countDown();
                assertTrue("the controller accepted the handset's receipt", handedOver.await(5, TimeUnit.SECONDS));
                waitForUpload(controller);
                assertEquals(RelayState.REVIEW, controller.getState());
                assertEquals("one handover for these six HTTP calls", 6, server.getRequestCount());
                List<String> completions = useLog("finalize_done");
                assertEquals(completions.toString(), 1, completions.size());
                assertLine("finalize_done ms=\\d+", completions.get(0));
                List<String> kinds = new java.util.ArrayList<>();
                for (String line : useLog("upload_begin")) kinds.add(line.split(" ")[1]);
                // "check": the phone is asked which pages to take again before the booklet is finalized (2026-11-19).
                assertEquals(List.of("kind=document", "kind=page", "kind=check", "kind=finalize", "kind=exam", "kind=finalize_reading"), kinds);
            } finally { releaseReceipt.countDown(); controller.close(); }
        }
    }

    @Test public void aClipLeftInTheInboxIsDiscardedWhenANewReadingStartsAndKeptWhenOneIsTakenUpAgain() throws Exception {
        // A clip of up to 156 MB could outlive its reading: nothing removed it before the next reading's first review.
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        try {
            ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
            controller.setClipInbox(inbox);
            CaptureProvenance left = clipSource(inbox, new byte[]{1, 2, 3}, 100);
            controller.startLocalSession(false); barrier(controller);
            assertFalse("a reading before this one left it", inbox.has(left.captureId));

            CaptureProvenance waiting = clipSource(inbox, new byte[]{4, 5, 6}, 200);
            controller.resumeLocalSession(((LocalCaptureSession) get(controller, "localSession")).id()); barrier(controller);
            assertTrue("a page of a reading taken up again may still wait for its clip", inbox.has(waiting.captureId));
        } finally { controller.close(); }
    }

    @Test public void aClipKeepsTheProcessorForAsLongAsItsOwnCallMayRun() throws Exception {
        // Two minutes were taken before each clip, and one clip's call may run ten.
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        CountDownLatch sending = new CountDownLatch(1), release = new CountDownLatch(1);
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clipSource(inbox, jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, source); barrier(controller); commitVisible(controller, surface);
                whileClipIsSent = () -> {
                    sending.countDown();
                    try { release.await(10, TimeUnit.SECONDS); } catch (InterruptedException ignored) { }
                };
                set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{});
                assertTrue(sending.await(5, TimeUnit.SECONDS));
                android.os.PowerManager.WakeLock transferLock = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock();
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121));
                assertTrue("past the two minutes of a page", transferLock.isHeld());
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(480));
                assertFalse("and not past the ten minutes of its call", transferLock.isHeld());
            } finally { release.countDown(); waitForUpload(controller); controller.close(); whileClipIsSent = null; }
        }
    }

    @Test public void handingTheBookletOverKeepsTheProcessorForAsLongAsTheServerMayHoldTheCall() throws Exception {
        // The server holds this call while it gathers the clips; the client reads for four minutes.
        CountDownLatch finalizing = new CountDownLatch(1), release = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if ("/v1/documents/17/finalize".equals(request.getPath())) { finalizing.countDown(); release.await(10, TimeUnit.SECONDS); }
                    if ("/v1/exam-sessions".equals(request.getPath())) return new MockResponse().setBody("{\"session_id\":7}");
                    if (request.getPath().contains("finalize-reading")) return new MockResponse().setBody("{\"status\":\"solving\",\"review_total\":1}");
                    return new MockResponse().setBody("{}");
                }
            });
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                String id = handedOver(controller, server);
                controller.resumeLocalSession(id); barrier(controller);
                assertTrue(finalizing.await(5, TimeUnit.SECONDS));
                android.os.PowerManager.WakeLock transferLock = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock();
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121));
                assertTrue("past the two minutes of a page", transferLock.isHeld());
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(150));
                assertFalse("and not past the four minutes it is read for and a margin", transferLock.isHeld());
            } finally { release.countDown(); waitForUpload(controller); controller.close(); }
        }
    }

    @Test public void theProcessorIsKeptForACallsOwnLimit() {
        assertEquals("a page, as before", 120_000, DocScanController.transferLockMillis("page"));
        assertEquals("a clip's whole call", 600_000, DocScanController.transferLockMillis("clip"));
        assertEquals("the four minutes the finalization is read for, and half a minute",
                270_000, DocScanController.transferLockMillis("finalize"));
    }

    private static volatile Runnable whileClipIsSent;
    private static volatile int clipStatus = 201;

    private static CaptureProvenance clipSource(ClipInbox inbox, byte[] jpeg, long timestamp) throws Exception {
        CaptureProvenance source = CaptureProvenance.clipFrame(jpeg, 2016, 1512, timestamp, timestamp, timestamp, 30_000_000L, 800, 0, 2);
        java.nio.file.Files.write(inbox.reserve(source.captureId).toPath(), new byte[]{0, 0, 0, 24, 'f', 't', 'y', 'p', jpeg[0]});
        inbox.offer(source.captureId, "{\"schema\":1}".getBytes(StandardCharsets.UTF_8));
        return source;
    }

    private static MockWebServer inspectionServer() throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                try {
                    if ("/v1/documents".equals(request.getPath())) return new MockResponse().setBody("{\"document_id\":17}");
                    if (request.getPath().matches("/v1/documents/17/pages/[0-9]+/clip")) {
                        Runnable meanwhile = whileClipIsSent;
                        whileClipIsSent = null;
                        if (meanwhile != null) meanwhile.run();
                    }
                    if (request.getPath().matches("/v1/documents/17/pages/[0-9]+/clip")) return new MockResponse().setResponseCode(clipStatus).setBody("{\"status\":\"stored\",\"detail\":\"stale\"}");
                    if ("/v1/documents/17/pages".equals(request.getPath())) {
                        JSONObject metadata = new JSONObject(new String(uploadPart(request, "capture_provenance"), StandardCharsets.UTF_8));
                        return new MockResponse().setBody(new JSONObject().put("document_id", 17)
                                .put("page_index", metadata.getInt("page_index")).put("capture_provenance", metadata)
                                .put("canonical_image_sha256", "c".repeat(64)).toString());
                    }
                    return new MockResponse().setResponseCode(404);
                } catch (Exception error) { return new MockResponse().setResponseCode(500); }
            }
        });
        server.start(); return server;
    }

    private static DocScanController inspectionController(MockWebServer server, Surface surface,
            java.util.concurrent.atomic.AtomicReference<CaptureInspectionOrigin.Context> run) throws Exception {
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        controller.setCaptureInspectionContextProvider(run::get);
        controller.configureForLocalStart(server.url("/").toString(), "", 270);
        controller.startLocalSession(false); barrier(controller);
        set(controller, "localNetworkBusy", true); return controller;
    }

    private static void issueInspectionPhoto(DocScanController controller, int page, boolean retake) throws Exception {
        set(controller, "state", RelayState.STABILIZING);
        call(controller, "requestPhotoAt", new Class<?>[]{int.class, boolean.class}, page, retake); barrier(controller);
        assertEquals(RelayState.CAPTURING, controller.getState());
    }

    private static List<RecordedRequest> uploadInspectionPages(DocScanController controller, MockWebServer server) throws Exception {
        set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);
        List<RecordedRequest> pages = new java.util.ArrayList<>();
        RecordedRequest request;
        while ((request = server.takeRequest(50, TimeUnit.MILLISECONDS)) != null)
            if ("/v1/documents/17/pages".equals(request.getPath())) pages.add(request);
        return pages;
    }

    @Test public void mismatchedZslJpegIsPreservedUnresolvedAndCannotUploadAfterRestart() throws Exception {
        unresolvedNativeOriginal(false);
    }

    @Test public void unresolvedNativeExposureRetainsItsOriginalAndMetadataWithoutUploadingAfterRestart() throws Exception {
        unresolvedNativeOriginal(true);
    }

    private void unresolvedNativeOriginal(boolean metadataPresent) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = localWithOriginal(context, surface);
        byte[] jpeg = {7, 8, 9}; String sessionId;
        CaptureProvenance source = metadataPresent ? nativeSource(jpeg, 100) : null;
        try {
            sessionId = ((LocalCaptureSession)get(controller, "localSession")).id();
            ((CaptureLease)get(controller, "captureLease")).begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhoto(jpeg, source, false); barrier(controller);
            CaptureReviewStore.Pending held = ((CaptureReviewStore)get(controller, "captureReview")).peek();
            assertArrayEquals(jpeg, held.jpeg); assertTrue(held.needsSceneRecapture());
            assertEquals(CaptureReviewStore.Pending.CAPTURE_METADATA_UNRESOLVED, held.ocrFailure);
            assertEquals(metadataPresent, held.provenance != null);
            if (source != null) assertEquals(source.captureId, held.provenance.captureId);
            // The end over such a page is aDoubleTapOverAPageThatCanOnlyBeRetaken...: it drops the page from the review.
            commitVisible(controller, surface);
            controller.confirmPendingCapture(); barrier(controller);
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(0, saved.pageCount()); assertNull(saved.nextUnsent()); assertTrue(saved.captureGap());
        } finally { controller.close(); }
        Surface restoredSurface = new Surface(); restoredSurface.holdForPage = true;
        DocScanController restored = new DocScanController(context, restoredSurface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            restored.configureForLocalStart("http://phone:8000", "", 270); barrier(restored);
            set(restored, "localNetworkBusy", true);
            restored.showPendingCaptureReview(); barrier(restored);
            CaptureReviewStore.Pending held = ((CaptureReviewStore)get(restored, "captureReview")).peek();
            assertArrayEquals(jpeg, held.jpeg); assertTrue(held.needsSceneRecapture());
            assertEquals(CaptureReviewStore.Pending.CAPTURE_METADATA_UNRESOLVED, held.ocrFailure);
            assertEquals(metadataPresent, held.provenance != null);
            if (source != null) assertEquals(source.captureId, held.provenance.captureId);
            commitVisible(restored, restoredSurface); restored.confirmPendingCapture(); barrier(restored);
            LocalCaptureSession saved = (LocalCaptureSession)get(restored, "localSession");
            assertEquals(sessionId, saved.id()); assertEquals(0, saved.pageCount()); assertNull(saved.nextUnsent());
        } finally { restored.close(); }
    }

    @Test public void reviewKeepsTwoUnseenOriginalsAndEachGetsItsOwnVisibleThreeSecondsAfterRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(context, surface);
        String id = ((LocalCaptureSession)get(controller, "localSession")).id();
        byte[] second = {4, 5, 6}, third = {7, 8, 9};
        CaptureProvenance b = nativeSource(second, 200), c = nativeSource(third, 300);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            assertNotNull("review ACK starts native future observation", surface.future);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(second, b, true); barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(third, c, true); barrier(controller);
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(2, saved.candidateCount()); assertEquals(0, saved.pageCount());
            assertArrayEquals(new byte[]{1, 2, 3}, ((CaptureReviewStore)get(controller, "captureReview")).peek().jpeg);
            assertNull(saved.nextUnsent());
            // A newly loaded session cannot assume the still-running observer stopped without a missed scene.
            assertTrue(LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), id).captureGap());
            commitVisible(controller, surface);
            assertEquals(1, saved.pageCount());
            assertArrayEquals(second, ((CaptureReviewStore)get(controller, "captureReview")).peek().jpeg);
            assertEquals(1, saved.candidateCount());
        } finally { controller.close(); }
        Surface restoredSurface = new Surface(); restoredSurface.futureEnabled = true; restoredSurface.holdForPage = true;
        DocScanController restored = new DocScanController(context, restoredSurface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            restored.configureForLocalStart("http://phone:8000", "", 270); barrier(restored);
            set(restored, "localNetworkBusy", true);
            restored.showPendingCaptureReview(); barrier(restored);
            LocalCaptureSession saved = (LocalCaptureSession)get(restored, "localSession");
            assertEquals(id, saved.id());
            CaptureReviewStore.Pending pending = ((CaptureReviewStore)get(restored, "captureReview")).peek();
            assertEquals(b.captureId, pending.provenance.captureId);
            assertEquals(b.jpegSha256, pending.provenance.jpegSha256);
            assertEquals(b.imageTimestampNanos, pending.provenance.imageTimestampNanos);
            restored.confirmPendingCapture(); barrier(restored);
            assertEquals(1, saved.pageCount());
            commitVisible(restored, restoredSurface);
            assertEquals(2, saved.pageCount());
            assertEquals(c.captureId, ((CaptureReviewStore)get(restored, "captureReview")).peek().provenance.captureId);
            assertEquals("C is still unregistered", 2, saved.pageCount());
            commitVisible(restored, restoredSurface); assertEquals(3, saved.pageCount());
            assertArrayEquals(third, saved.read(saved.page(2)).jpeg);
        } finally { restored.close(); }
    }

    @Test public void overflowAndOldSceneCannotSilentlyFinishOrReplaceTheTwoPreservedCandidates() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(new byte[]{4, 5, 6}, nativeSource(new byte[]{4, 5, 6}, 200), true);
            barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(new byte[]{7, 8, 9}, nativeSource(new byte[]{7, 8, 9}, 300), true);
            barrier(controller); surface.future.onPageMissed(); barrier(controller);
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertTrue(saved.captureGap()); assertEquals(2, saved.candidateCount());
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
            commitVisible(controller, surface); commitVisible(controller, surface); commitVisible(controller, surface);
            assertEquals(3, saved.pageCount());
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
            assertEquals(RelayState.READING, controller.getState());
            assertTrue(saved.captureGap());
            controller.finishReading(); barrier(controller);
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
            assertEquals(0, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void aRetakeWaitsForTheNativeCandidateAndFailureFencesLateDeliveryWithoutErasingIt() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            CaptureSurface.FuturePageListener future = surface.future;
            assertTrue(future.onCaptureStarting());
            surface.deferFutureStop = true;
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller);
            assertEquals("retake cannot overlap an already-issued future still", RelayState.CAPTURE_REVIEW, controller.getState());
            future.onCandidate(new byte[]{4, 5, 6}, nativeSource(new byte[]{4, 5, 6}, 200), true);
            barrier(controller); surface.futureStopped.run(); barrier(controller);
            assertEquals(RelayState.AIMING, controller.getState());
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(1, saved.candidateCount()); assertEquals(0, saved.pageCount());
            controller.onPhotoError("native failure", null); barrier(controller);
            future.onCandidate(new byte[]{7, 8, 9}, nativeSource(new byte[]{7, 8, 9}, 300), true);
            barrier(controller);
            assertEquals(RelayState.ERROR, controller.getState()); assertEquals(2, saved.candidateCount());
            assertTrue(controller.isCaptureReconnectRequired());
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller);
            assertEquals(0, surface.photos); assertEquals(0, saved.pageCount());
        } finally { controller.close(); }
    }

    @Test public void anUnresolvedSceneOriginalIsVisibleButNeitherItsAckNorEndMayRegisterIt() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(new byte[]{4, 5, 6}, nativeSource(new byte[]{4, 5, 6}, 101), false);
            barrier(controller); commitVisible(controller, surface);
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(1, saved.pageCount()); assertTrue(saved.captureGap());
            CaptureReviewStore.Pending held = ((CaptureReviewStore)get(controller, "captureReview")).peek();
            assertArrayEquals(new byte[]{4, 5, 6}, held.jpeg);
            commitVisible(controller, surface); controller.confirmPendingCapture(); barrier(controller);
            assertEquals("its own review cannot turn an unverified scene association into acceptance", 1, saved.pageCount());
            assertSame(held, ((CaptureReviewStore)get(controller, "captureReview")).peek());
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
            commitVisible(controller, surface); controller.confirmPendingCapture(); barrier(controller);
            assertEquals("finish cannot turn an unverified scene association into acceptance", 1, saved.pageCount());
            // From 2026-11-18 the end takes such a page out of the review instead of showing it again for ever; here
            // the page that was missed still holds the end back, and the wearer is told to go back to it.
            assertNull(((CaptureReviewStore)get(controller, "captureReview")).peek());
            assertEquals(1, saved.directory().listFiles((directory, name) -> name.startsWith("unresolved-")).length);
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
        } finally { controller.close(); }
    }

    @Test public void manualTapAfterCommitWaitsForIssuedFutureThenReviewsItsOriginal() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            CaptureSurface.FuturePageListener future = surface.future;
            assertTrue(future.onCaptureStarting());
            surface.deferFutureStop = true;
            commitVisible(controller, surface);
            assertEquals(RelayState.READING, controller.getState());
            controller.captureNextPage(); barrier(controller);
            assertEquals("public capture cannot overlap the issued future still", RelayState.READING, controller.getState());
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller);
            assertEquals(RelayState.READING, controller.getState());
            assertNotNull(surface.futureStopped);
            Runnable stopped = surface.futureStopped;
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller);
            assertSame("repeated tap does not replace the first stop barrier", stopped, surface.futureStopped);
            byte[] second = {4, 5, 6};
            CaptureProvenance source = nativeSource(second, 200);
            future.onCandidate(second, source, true); barrier(controller);
            stopped.run(); barrier(controller);
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            CaptureReviewStore.Pending pending = ((CaptureReviewStore)get(controller, "captureReview")).peek();
            assertEquals(source.captureId, pending.provenance.captureId);
            assertArrayEquals(second, pending.jpeg);
            assertEquals(1, pending.pageIndex);
            assertEquals(0, surface.photos);
            assertFalse(((CaptureLease)get(controller, "captureLease")).isUnresolved());
            commitVisible(controller, surface);
            assertEquals(2, ((LocalCaptureSession)get(controller, "localSession")).pageCount());
        } finally { controller.close(); }
    }

    @Test public void manualTapWhileFutureObserverIsIdleStillArmsOneVisibleShot() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            commitVisible(controller, surface);
            assertTrue((boolean)get(controller, "futureWatching"));
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller);
            assertEquals(RelayState.AIMING, controller.getState());
            assertFalse((boolean)get(controller, "futureWatching"));
            assertFalse((boolean)get(controller, "futureStopping"));
            assertEquals(0, surface.photos); // The new guide must become visible first.
        } finally { controller.close(); }
    }

    private static CaptureProvenance nativeSource(byte[] jpeg, long timestamp) {
        return CaptureProvenance.nativeStill(jpeg, 4032, 3024, timestamp, timestamp, timestamp,
                10_000_000L, 100, 0, 2);
    }

    private static DocScanController localWithOriginal(Context context, Surface surface) throws Exception {
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        controller.configureForLocalStart("http://phone:8000", "", 270);
        controller.startLocalSession(false); barrier(controller);
        set(controller, "localNetworkBusy", true);
        ((CaptureLease)get(controller, "captureLease")).begin(0);
        set(controller, "state", RelayState.CAPTURING);
        controller.onPhoto(new byte[]{1, 2, 3}, nativeSource(new byte[]{1, 2, 3}, 100)); barrier(controller);
        return controller;
    }

    private static void commitVisible(DocScanController controller, Surface surface) throws Exception {
        surface.visible = true; controller.onCustomViewAvailable((long)get(controller,"reviewViewGeneration"), "capture-review"); barrier(controller);
        org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
        call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, (long)get(controller, "reviewGeneration"));
        barrier(controller);
    }

    @Test public void nativePhotoIdentitySurvivesRetakeVisibleReviewCommitAndRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        surface.holdForPage = true;
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false);
            barrier(controller);
            set(controller, "localNetworkBusy", true); // Test local persistence without a transfer.
            LocalCaptureSession session = (LocalCaptureSession)get(controller, "localSession");
            CaptureLease lease = (CaptureLease)get(controller, "captureLease");
            byte[] jpeg = {1, 2, 3}, retake = {4, 5, 6};
            CaptureProvenance first = CaptureProvenance.nativeStill(jpeg, 4032, 3024,
                    10L, 10L, 5L, 25_000_000L, 400, 0, 2);
            lease.begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhoto(jpeg, first);
            barrier(controller);
            CaptureReviewStore store = (CaptureReviewStore)get(controller, "captureReview");
            CaptureProvenance associatedFirst = store.peek().provenance;
            assertEquals(session.id(), associatedFirst.localSessionId);
            assertEquals(first.captureId, associatedFirst.captureId);
            assertEquals(0, associatedFirst.pageIndex);
            assertEquals(270, associatedFirst.rotationDegrees);
            long firstReview = (long)get(controller, "reviewGeneration");

            CaptureProvenance second = CaptureProvenance.nativeStill(retake, 4032, 3024,
                    20L, null, null, null, null, null, null);
            lease.begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhoto(retake, second);
            barrier(controller);
            CaptureReviewStore.Pending selected = store.peek();
            assertEquals(second.captureId, selected.provenance.captureId);
            assertNull(selected.provenance.exposureNanos);
            controller.onPhoto(jpeg, first); // Duplicate after completion has no capture lease.
            barrier(controller);
            assertSame(selected, store.peek());
            call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, firstReview);
            assertEquals(0, session.pageCount());
            assertEquals(selected.provenance, new CaptureReviewPersistence(
                    new File(session.directory(), "pending.bin")).readPending().provenance);

            surface.visible = true;
            controller.onCustomViewAvailable(1, "capture-review");
            barrier(controller);
            controller.confirmPendingCapture();
            barrier(controller);
            assertEquals("the existing visible 3s review still applies", 0, session.pageCount());
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
            call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, (long)get(controller, "reviewGeneration"));
            barrier(controller);
            LocalCaptureSession restarted = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), session.id());
            assertEquals(1, restarted.pageCount());
            CaptureReviewStore.Pending restored = restarted.read(restarted.nextUnsent());
            assertArrayEquals(retake, restored.jpeg);
            assertEquals(selected.provenance, restored.provenance);
            assertNotEquals(associatedFirst.captureId, restored.provenance.captureId);
        } finally { controller.close(); }
    }

    @Test public void aBoundWrittenReadingUsesTheNextSelectionAndKeepsTheAcceptedTargetWhenReopened() throws Exception {
        // New solve, already accepted solve after a lost receipt, and a server without a target in its receipt.
        for (Integer echoedTarget : java.util.Arrays.asList(70, 90, null)) {
            Context context = RuntimeEnvironment.getApplication();
            File root = new File(context.getFilesDir(), "local-scans");
            List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
            try (MockWebServer server = new MockWebServer()) {
                String address = server.url("/").toString().replaceAll("/+$", "");
                boolean preUpgrade = Integer.valueOf(90).equals(echoedTarget);
                server.setDispatcher(new Dispatcher() {
                    @Override public MockResponse dispatch(RecordedRequest request) {
                        requests.add(request.getPath());
                        if ("/v1/exam-sessions/7".equals(request.getPath())) return new MockResponse().setBody("{\"retake_mark\":31}");
                        if (request.getPath().contains("finalize-reading")) {
                            String echo = echoedTarget == null ? "" : ",\"target_score_percent\":" + echoedTarget;
                            return new MockResponse().setBody("{\"status\":\"reviewing\"" + echo + "}");
                        }
                        return new MockResponse().setBody("{}");
                    }
                });
                LocalCaptureSession saved = LocalCaptureSession.create(root, address, "written", 100);
                saved.commit(new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, ""));
                saved.acknowledge(saved.page(0));
                saved.bindDocument(17);
                saved.bindSession(7);
                saved.setCaptureChecked();
                saved.setPhase(LocalCaptureSession.Phase.ANALYSIS);
                if (preUpgrade) {
                    File file = new File(saved.directory(), "state.properties");
                    java.util.Properties old = new java.util.Properties();
                    try (var input = new java.io.FileInputStream(file)) { old.load(input); }
                    old.remove("retake_mark");
                    try (var out = new java.io.FileOutputStream(file)) { old.store(out, "pre-upgrade reading"); }
                }
                int accepted = echoedTarget == null ? 70 : echoedTarget;
                long mark = preUpgrade ? 31L : 0L;
                String finalize = "/v1/exam-sessions/7/finalize-reading?solve=background&target_score_percent=70&retake_mark=" + mark;
                for (int selected : List.of(70, 100)) {
                    Surface surface = new Surface();
                    DocScanController controller = new DocScanController(context, surface, null,
                            (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
                    try {
                        controller.configureForLocalStart(address, "", 270);
                        barrier(controller);
                        controller.resumeLocalSession(saved.id(), selected, ok -> assertTrue(ok));
                        waitForUpload(controller);
                        LocalCaptureSession restored = LocalCaptureSession.load(root, saved.id());
                        assertEquals(LocalCaptureSession.Phase.REVIEW, restored.phase());
                        assertEquals(selected, restored.targetScorePercent());
                        assertEquals(Integer.valueOf(accepted), controller.studyTargetFor(7));
                        assertEquals(accepted, restored.reviewTargetPercent());
                        assertEquals(Long.valueOf(mark), restored.retakeMark());
                        assertEquals("reopening the review with a different selection never resubmits it",
                                preUpgrade ? List.of("/v1/documents/17/finalize", "/v1/exam-sessions/7", finalize)
                                        : List.of("/v1/documents/17/finalize", finalize), requests);
                    } finally { controller.close(); }
                }
            }
        }
    }

    @Test public void aRetakeReceiptStaysWithTheReplacementPagesAcrossRestartAndAStaleMarkIsNeverRebound() throws Exception {
        for (Long receipt : java.util.Arrays.asList(47L, 2147483657L, null)) {
            boolean stale = Long.valueOf(2147483657L).equals(receipt);
            boolean retryReopen = Long.valueOf(47L).equals(receipt);
            var loseFirstReceipt = new java.util.concurrent.atomic.AtomicBoolean(retryReopen);
            Context context = RuntimeEnvironment.getApplication();
            File root = new File(context.getFilesDir(), "local-scans");
            List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
            try (MockWebServer server = new MockWebServer()) {
                String address = server.url("/").toString().replaceAll("/+$", "");
                server.setDispatcher(new Dispatcher() {
                    @Override public MockResponse dispatch(RecordedRequest request) {
                        String path = request.getPath();
                        requests.add(path);
                        if (path.contains("/retake") && loseFirstReceipt.getAndSet(false))
                            return new MockResponse().setResponseCode(503).setBody("{}");
                        if (path.contains("/retake")) return new MockResponse().setBody(receipt == null
                                ? "{}" : "{\"retake_mark\":" + receipt + "}");
                        if (path.equals("/v1/exam-sessions/7")) return new MockResponse().setResponseCode(404).setBody("{}");
                        if (path.contains("/finalize-reading")) return new MockResponse().setResponseCode(stale ? 409 : 200)
                                .setBody(stale ? "{\"detail\":\"stale retake\"}" : "{\"status\":\"reviewing\"}");
                        return new MockResponse().setBody("{}");
                    }
                });
                LocalCaptureSession saved = LocalCaptureSession.create(root, address, "written", 100);
                saved.bindDocument(17);
                saved.bindSession(7);
                long previousMark = receipt == null ? 0L : receipt - 1L;
                if (receipt == null) saved.acknowledgeRetake(null); // A previous, older server supplied no mark.
                else saved.setRetakeMark(previousMark);
                String reopen = "/v1/exam-sessions/7/retake" + (receipt == null ? "" : "?retake_mark=" + previousMark);
                List<String> opened = new java.util.ArrayList<>();
                if (retryReopen) opened.add(reopen);
                if (receipt == null) opened.add("/v1/exam-sessions/7");
                opened.add(reopen);
                opened.add("/v1/documents/17/pages");
                saved.setRetakeReopen(true);
                saved.commit(new CaptureReviewStore.Pending(0, new byte[]{4, 5, 6}, "", 270, ""));
                saved.setCaptureChecked();
                for (int run = retryReopen ? -1 : 0; run < 2; run++) {
                    Surface surface = new Surface(); surface.holdForPage = true;
                    DocScanController controller = new DocScanController(context, surface, null,
                            (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
                    try {
                        controller.configureForLocalStart(address, "", 270);
                        barrier(controller);
                        controller.resumeLocalSession(saved.id(), 70, ok -> assertTrue(ok));
                        waitForUpload(controller);
                        LocalCaptureSession restored = LocalCaptureSession.load(root, saved.id());
                        if (run < 0) {
                            assertTrue(restored.retakeReopen());
                            assertEquals(Long.valueOf(previousMark), restored.retakeMark());
                            assertEquals(List.of(reopen), requests);
                            continue;
                        }
                        assertFalse(restored.retakeReopen());
                        assertEquals(receipt, restored.retakeMark());
                        assertEquals(opened, requests);
                        if (run == 1) {
                            controller.finishReading();
                            waitForUpload(controller);
                            String finalize = "/v1/exam-sessions/7/finalize-reading?solve=background&target_score_percent=70";
                            List<String> expected = new java.util.ArrayList<>(opened);
                            expected.add("/v1/documents/17/finalize");
                            if (receipt == null) expected.add("/v1/exam-sessions/7");
                            expected.add(receipt == null ? finalize : finalize + "&retake_mark=" + receipt);
                            assertEquals(expected, requests);
                            assertEquals(stale ? RelayState.ERROR : RelayState.REVIEW, controller.getState());
                            assertEquals(Integer.valueOf(stale ? 100 : 70), controller.studyTargetFor(7));
                        }
                    } finally { controller.close(); }
                }
            }
        }
    }

    @Test public void aPreLocalWrittenSessionResumedFromTheChooserPassesItsExplicitTarget() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        try (MockWebServer server = new MockWebServer()) {
            String address = server.url("/").toString().replaceAll("/+$", "");
            context.getSharedPreferences("docscan_relay", Context.MODE_PRIVATE).edit()
                    .putString("server", address).putLong("document_id", 17).putLong("session_id", 7).apply();
            server.enqueue(new MockResponse().setBody("{\"retake_mark\":9}"));
            server.enqueue(new MockResponse().setBody("{\"status\":\"reviewing\",\"target_score_percent\":90}"));
            server.enqueue(new MockResponse().setBody("{\"glasses_view\":{}}"));
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 270);
                barrier(controller);
                controller.resumeLocalSession("", 70, ok -> assertTrue(ok));
                barrier(controller);
                assertEquals("/v1/exam-sessions/7", server.takeRequest().getPath());
                RecordedRequest finish = server.takeRequest(3, TimeUnit.SECONDS);
                assertNotNull(finish);
                assertEquals("/v1/exam-sessions/7/finalize-reading?solve=background&target_score_percent=70&retake_mark=9", finish.getPath());
                assertEquals(Integer.valueOf(90), controller.studyTargetFor(7));
                assertTrue(server.takeRequest().getPath().startsWith("/v1/exam-sessions/7/review?"));
                assertEquals(3, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void earlyMixedAudioCompletionDoesNotEndCaptureAndSurvivesRestartUntilImagesAreSubmitted() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        var submitted = new java.util.concurrent.atomic.AtomicReference<String>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    requests.add(request.getPath());
                    if ("/v1/documents".equals(request.getPath())) return new MockResponse().setBody("{\"document_id\":17}");
                    if ("/v1/exam-sessions".equals(request.getPath())) {
                        submitted.set(request.getBody().readUtf8());
                        return new MockResponse().setBody("{\"session_id\":7}");
                    }
                    return new MockResponse().setBody("{\"status\":\"reviewing\"}");
                }
            });
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(new File(context.getFilesDir(), "local-scans"), address, "mixed", 90);
            saved.commit(new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, ""));
            for (int run = 0; run < 2; run++) {
                Surface surface = new Surface(); surface.holdForPage = true;
                DocScanController controller = new DocScanController(context, surface, null,
                        (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
                try {
                    controller.configureForLocalStart(address, "", 270); barrier(controller);
                    if (run == 0) controller.resumeLocalSession(saved.id(), 70, accepted -> assertTrue(accepted));
                    else controller.resumeLocalSession(saved.id());
                    barrier(controller);
                    if (run == 0) {
                        controller.completeListening(); barrier(controller);
                        ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                        barrier(controller);
                        LocalCaptureSession restored = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id());
                        assertTrue(restored.audioComplete());
                        assertEquals(70, restored.targetScorePercent());
                        assertEquals(LocalCaptureSession.Phase.CAPTURE, restored.phase());
                        assertTrue(controller.isAutoCaptureEnabled());
                        assertFalse(requests.stream().anyMatch(path -> path.contains("finalize-reading") || path.contains("document-audio")));
                    } else {
                        controller.finishReading(); barrier(controller);
                        ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                        barrier(controller);
                        assertEquals(1, java.util.Collections.frequency(requests, "/v1/exam-sessions/7/finalize-reading?solve=background"));
                        assertEquals(1, java.util.Collections.frequency(requests, "/v1/exam-sessions/7/document-audio"));
                        assertEquals(70, new org.json.JSONObject(submitted.get()).getInt("target_score_percent"));
                    }
                } finally { controller.close(); }
            }
        }
    }

    @Test public void aMixedRecordingFailureKeepsPaperCaptureReviewAndStageOneUsableWithoutAttachingBrokenAudio() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.holdForPage = true;
        CountDownLatch handedOver = new CountDownLatch(1);
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    requests.add(request.getPath());
                    if ("/v1/documents".equals(request.getPath())) return new MockResponse().setBody("{\"document_id\":17}");
                    if ("/v1/exam-sessions".equals(request.getPath())) return new MockResponse().setBody("{\"session_id\":7}");
                    return new MockResponse().setBody("{\"status\":\"reviewing\"}");
                }
            });
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> { if (state == RelayState.REVIEW) handedOver.countDown(); },
                    new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession("mixed", accepted -> assertTrue(accepted));
                barrier(controller);
                controller.onListeningError(); barrier(controller);
                assertTrue("a recording failure cannot stop the independent paper capture", controller.isAutoCaptureEnabled());
                CaptureReviewStore.Pending photo = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, "");
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
                surface.visible = true;
                controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
                controller.onGlassesAction(GlassesInputAction.BACK, android.os.SystemClock.elapsedRealtime()); barrier(controller);
                long generation = (long)get(controller, "reviewGeneration");
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, generation);
                barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                controller.completeListening();
                assertTrue("the paper submission's receipt must be handled before closing this controller",
                        handedOver.await(5, TimeUnit.SECONDS));
                waitForUpload(controller);
                assertTrue(requests.contains("/v1/exam-sessions/7/finalize-reading?solve=background"));
                assertFalse(requests.contains("/v1/exam-sessions/7/document-audio"));
                assertTrue(((LocalCaptureSession)get(controller, "localSession")).contains(photo));
                assertFalse(((LocalCaptureSession)get(controller, "localSession")).audioComplete());
            } finally { controller.close(); }
        }
    }

    @Test public void mixedImagesFinalizeBeforeAudioAndCompletedAudioAttachesOnce() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        surface.holdForPage = true;
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    requests.add(request.getPath());
                    if ("/v1/documents".equals(request.getPath())) return new MockResponse().setBody("{\"document_id\":17}");
                    if ("/v1/exam-sessions".equals(request.getPath())) {
                        assertTrue(request.getBody().readUtf8().contains("\"exam_type\":\"mixed\""));
                        return new MockResponse().setBody("{\"session_id\":7}");
                    }
                    return new MockResponse().setBody("{\"status\":\"reviewing\"}");
                }
            });
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(new File(context.getFilesDir(), "local-scans"), address, true);
            File file = new File(saved.directory(), "state.properties");
            java.util.Properties properties = new java.util.Properties();
            try (java.io.InputStream input = new java.io.FileInputStream(file)) { properties.load(input); }
            properties.setProperty("exam_type", "mixed");
            try (java.io.OutputStream output = new java.io.FileOutputStream(file)) { properties.store(output, "mixed test"); }
            saved = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id());
            CaptureReviewStore.Pending photo = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, "");
            saved.commit(photo);
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 270);
                barrier(controller);
                controller.resumeLocalSession(saved.id());
                barrier(controller);
                assertTrue("mixed capture begins without waiting for microphone samples", controller.isAutoCaptureEnabled());
                controller.finishReading();
                barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                assertTrue(requests.contains("/v1/exam-sessions/7/finalize-reading?solve=background"));
                assertFalse(requests.contains("/v1/exam-sessions/7/document-audio"));
                assertEquals(7, controller.sessionId());
                controller.completeListening();
                barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                controller.completeListening();
                barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                assertEquals(1, java.util.Collections.frequency(requests, "/v1/exam-sessions/7/document-audio"));
                assertEquals(1, java.util.Collections.frequency(requests, "/v1/exam-sessions/7/finalize-reading?solve=background"));
                assertTrue(LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id()).contains(photo));
            } finally { controller.close(); }
        }
    }

    @Test public void earlyCompletedMixedAudioRetriesAfterTransientFailureWithoutRepeatingReadingAnalysis() throws Exception {
        assertMixedAudioRetriesAfterTransientFailure(true);
    }

    @Test public void lateCompletedMixedAudioRetriesAfterTransientFailureWithoutRepeatingReadingAnalysis() throws Exception {
        assertMixedAudioRetriesAfterTransientFailure(false);
    }

    private void assertMixedAudioRetriesAfterTransientFailure(boolean early) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        CountDownLatch retried = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                private int attachments;
                @Override public MockResponse dispatch(RecordedRequest request) {
                    requests.add(request.getPath());
                    if ("/v1/exam-sessions/7/document-audio".equals(request.getPath())) {
                        if (++attachments == 1) return new MockResponse().setResponseCode(503).setBody("{}");
                        retried.countDown();
                    }
                    return new MockResponse().setBody("{\"status\":\"reviewing\"}");
                }
            });
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(root, address, "mixed");
            CaptureReviewStore.Pending photo = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, "");
            saved.commit(photo);
            saved.acknowledge(saved.page(0));
            saved.bindDocument(17);
            saved.bindSession(7);
            saved.setPhase(early ? LocalCaptureSession.Phase.ANALYSIS : LocalCaptureSession.Phase.REVIEW);
            byte[] originalAudio = {4, 5, 6, 7};
            File audio = new File(saved.directory(), "original-audio-test.pcm");
            java.nio.file.Files.write(audio.toPath(), originalAudio);
            if (early) saved.completeAudio();
            Surface surface = new Surface(); surface.holdForPage = true;
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 270); barrier(controller);
                controller.resumeLocalSession(saved.id()); barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                if (!early) {
                    controller.completeListening(); barrier(controller);
                    ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                    barrier(controller);
                }
                LocalCaptureSession retained = LocalCaptureSession.load(root, saved.id());
                assertTrue(retained.audioAttachPending());
                assertArrayEquals(originalAudio, java.nio.file.Files.readAllBytes(audio.toPath()));
                assertFalse("only the idempotent audio attach may be retried after a transient failure",
                        (boolean)get(controller, "localUploadBlocked"));
                assertEquals("reading stays available during an audio retry", RelayState.REVIEW, controller.getState());
                assertTrue("the existing five-second retry tick must resume the saved audio", retried.await(8, TimeUnit.SECONDS));
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                retained = LocalCaptureSession.load(root, saved.id());
                assertFalse(retained.audioAttachPending());
                assertTrue(retained.contains(photo));
                assertArrayEquals(originalAudio, java.nio.file.Files.readAllBytes(audio.toPath()));
                controller.completeListening(); barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
            } finally { controller.close(); }

            DocScanController restarted = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                restarted.setCaptureInspectionContextProvider(() -> new CaptureInspectionOrigin.Context("new-run", 999));
                restarted.configureForLocalStart(address, "", 270); barrier(restarted);
                restarted.resumeLocalSession(saved.id()); barrier(restarted);
                ((ExecutorService)get(restarted, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(restarted);
                assertEquals("one failed attach and one success; receipt persists across restart", 2,
                        java.util.Collections.frequency(requests, "/v1/exam-sessions/7/document-audio"));
                assertEquals("audio retry must never repeat stage one", early ? 1 : 0,
                        java.util.Collections.frequency(requests, "/v1/exam-sessions/7/finalize-reading?solve=background"));
                assertEquals(0, java.util.Collections.frequency(requests, "/v1/exam-sessions"));
            } finally { restarted.close(); }
        }
    }

    @Test public void tapStartedBeforeDeadlineRetakesSamePageAfterFirmwareClassification() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);

                // A real pending page, including local persistence and the visible ACK.
                CaptureReviewStore.Pending photo = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "page", 270, "");
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                surface.visible = true;
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                long generation = (long)get(controller, "reviewGeneration");
                long start = android.os.SystemClock.elapsedRealtime();
                // Measured: NOTIFICATION at 2485ms, ENTER at 3003ms.
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(2485));
                controller.onGlassesGestureStarted(start + 2485);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(518));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, generation);
                barrier(controller);
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP, start + 3003);
                barrier(controller);
                assertEquals("Retake must still target P1", 0, (int)get(controller, "armedPageIndex"));
                assertEquals("The tap must prevent the original commit", 0,
                        ((LocalCaptureSession)get(controller, "localSession")).pageCount());
                assertEquals(0, server.getRequestCount());

                // An early retake retires the old deadline before a fresh shutter gesture.
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                start = android.os.SystemClock.elapsedRealtime();
                controller.onGlassesGestureStarted(start + 500);
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP, start + 1000);
                barrier(controller);
                assertEquals(RelayState.AIMING, controller.getState());
                set(controller, "captureGuideAcknowledged", true);
                controller.onGlassesGestureStarted(start + 1200);
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP, start + 1700);
                barrier(controller);
                assertEquals("Fresh shutter must not inherit the retired review", RelayState.STABILIZING, controller.getState());
                assertEquals(0, (int)get(controller, "armedPageIndex"));

                // An action queued before processing still wins when the timer is ahead of it.
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                generation = (long)get(controller, "reviewGeneration");
                start = android.os.SystemClock.elapsedRealtime();
                controller.onGlassesGestureStarted(start + 2999);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(4500));
                CountDownLatch blocked = new CountDownLatch(1), release = new CountDownLatch(1);
                ((ExecutorService)get(controller, "serial")).execute(() -> {
                    blocked.countDown();
                    try { release.await(2, TimeUnit.SECONDS); } catch (InterruptedException error) { Thread.currentThread().interrupt(); }
                });
                assertTrue(blocked.await(1, TimeUnit.SECONDS));
                try {
                    Method timer = DocScanController.class.getDeclaredMethod("enqueueAutoCommit", long.class);
                    timer.setAccessible(true);
                    timer.invoke(controller, generation);
                    controller.onGlassesAction(GlassesInputAction.SHORT_TAP, start + 3500);
                } finally { release.countDown(); }
                barrier(controller);
                assertEquals(0, (int)get(controller, "armedPageIndex"));
                assertEquals(0, ((LocalCaptureSession)get(controller, "localSession")).pageCount());

                // A fresh tap that starts at the deadline cannot retake or become P2.
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                start = android.os.SystemClock.elapsedRealtime();
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(3000));
                controller.onGlassesGestureStarted(start + 3000);
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP, start + 3500);
                barrier(controller);
                assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
                assertEquals(-1, (int)get(controller, "armedPageIndex"));

                // An incomplete gesture cannot hold the page forever.
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                generation = (long)get(controller, "reviewGeneration");
                start = android.os.SystemClock.elapsedRealtime();
                controller.onGlassesGestureStarted(start + 2999);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(3970));
                assertEquals(false, invoke(controller, "reviewGestureBlocksCommit", new Class<?>[]{long.class}, generation));
            } finally { controller.close(); }
        }
    }

    @Test public void upgradedLegacyWorkflowCannotLoseItsOriginalServer() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        android.content.SharedPreferences prefs = context.getSharedPreferences("docscan_relay", Context.MODE_PRIVATE);
        prefs.edit().putString("server", "http://original.test").putLong("document_id", 17).commit();
        DocScanController controller = new DocScanController(context, new Surface(), null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://new.test", "", 180);
            barrier(controller);
            assertEquals("http://original.test", prefs.getString("server", ""));
            assertEquals(17, controller.documentId());
            assertNull(controller.api());
            assertEquals(RelayState.ERROR, controller.getState());
        } finally { controller.close(); }
    }

    @Test public void audioDirectoryUsesLocalIdentityAndRejectsAnotherOriginWithTheSameDocumentId() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        try (MockWebServer server = new MockWebServer()) {
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession old = LocalCaptureSession.create(root, "http://previous.invalid", true);
            LocalCaptureSession current = LocalCaptureSession.create(root, address, true);
            old.bindDocument(17); current.bindDocument(17);
            File original = new File(old.directory(), "original-audio");
            java.nio.file.Files.write(original.toPath(), new byte[]{1, 2, 3});
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 180);
                barrier(controller);
                set(controller, "localSession", old);
                org.junit.Assert.assertThrows(java.io.IOException.class, controller::localCaptureDirectory);
                set(controller, "localSession", current);
                assertEquals(current.directory(), controller.localCaptureDirectory());
                assertFalse(old.directory().equals(controller.localCaptureDirectory()));
                assertArrayEquals(new byte[]{1, 2, 3}, java.nio.file.Files.readAllBytes(original.toPath()));
                assertEquals(0, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void comparisonBindingReadsOnlyTheCurrentDurableLocalIdentityWithoutCreatingServerIds() throws Exception {
        Context context=RuntimeEnvironment.getApplication();
        File root=new File(context.getFilesDir(),"local-scans");
        try (MockWebServer server=new MockWebServer()) {
            String address=server.url("/").toString().replaceAll("/+$","");
            LocalCaptureSession saved=LocalCaptureSession.create(root,address,false);
            DocScanController controller=new DocScanController(context,new Surface(),null,
                    (state,lines,diagnostic) -> {},new ClientIdentity("test","test","test"));
            try {
                controller.configureForLocalStart(address,"",270); barrier(controller);
                set(controller,"localSession",saved);
                var first=controller.localCaptureBinding(); assertNotNull(first);
                assertEquals(saved.id(),first.localId); assertEquals(0,first.documentId); assertEquals(0,first.sessionId);
                saved.bindDocument(9); saved.bindSession(7);
                var bound=controller.localCaptureBinding(); assertEquals(first.localId,bound.localId);
                assertEquals(9,bound.documentId); assertEquals(7,bound.sessionId); assertSame(controller.api(),bound.api);
                assertEquals(0,first.documentId); // immutable snapshot, no invented first binding
                set(controller,"localSession",LocalCaptureSession.create(root,"http://other.invalid",false));
                assertNull(controller.localCaptureBinding());
                set(controller,"localSession",saved); saved.close();
                assertNull(controller.localCaptureBinding()); assertEquals(0,server.getRequestCount());
            } finally { controller.close(); }
            assertNull(controller.localCaptureBinding());
        }
    }

    @Test public void listeningSelectionHandsOffLocalRecordingBeforeAnyHttpResponse() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch selected = new CountDownLatch(1), response = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    response.await(5, TimeUnit.SECONDS);
                    return new MockResponse().setBody(request.getPath().equals("/v1/listening-ready")
                            ? "{\"ready\":true}" : "{\"document_id\":17}");
                }
            });
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    new DocScanController.Listener() {
                        public void onUpdate(RelayState state, List<String> lines, String diagnostic) { }
                        @Override public void onListeningReady(File directory, long documentId, boolean resume) {
                            if (documentId == 0 && !resume && directory.isDirectory()) selected.countDown();
                        }
                    }, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 180);
                controller.startLocalSession(true);
                assertTrue("Audio must be handed off locally before the server answers", selected.await(1, TimeUnit.SECONDS));
            } finally { response.countDown(); controller.close(); }
        }
    }

    @Test public void resumingPendingListeningPhotoAlsoRestoresItsAudioWithoutStartingANewRecording() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        CountDownLatch restored = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(root, address, true);
            saved.bindDocument(17);
            CaptureReviewStore.Pending pending = new CaptureReviewStore.Pending(0, new byte[]{1, 2}, "前の資料", 180, "");
            new CaptureReviewPersistence(new File(saved.directory(), "pending.bin")).save(pending);
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    new DocScanController.Listener() {
                        public void onUpdate(RelayState state, List<String> lines, String diagnostic) { }
                        @Override public void onListeningReady(File directory, long documentId, boolean resume) {
                            if (directory.equals(saved.directory()) && documentId == 17 && resume) restored.countDown();
                        }
                    }, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 180);
                controller.resumeLocalSession(saved.id());
                assertTrue(restored.await(2, TimeUnit.SECONDS));
                barrier(controller);
                assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
                assertArrayEquals(pending.jpeg, ((CaptureReviewStore) get(controller, "captureReview")).peek().jpeg);
                assertEquals(0, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void olderInterruptedScanRemainsSelectableAfterStartingAnother() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession old = LocalCaptureSession.create(root, address, false);
            CaptureReviewStore.Pending pending = new CaptureReviewStore.Pending(0, new byte[]{1, 2}, "前の資料", 180, "");
            new CaptureReviewPersistence(new File(old.directory(), "pending.bin")).save(pending);
            old.close();
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 180);
                controller.startLocalSession(false);
                barrier(controller);
                assertEquals(2, controller.savedCaptures().size());
            } finally { controller.close(); }
            DocScanController restarted = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                restarted.configureForLocalStart(address, "", 180);
                restarted.resumeLocalSession(old.id());
                barrier(restarted);
                assertEquals(RelayState.CAPTURE_REVIEW, restarted.getState());
                assertEquals(old.id(), ((LocalCaptureSession)get(restarted, "localSession")).id());
                assertArrayEquals(pending.jpeg, ((CaptureReviewStore)get(restarted, "captureReview")).peek().jpeg);
                assertEquals(2, restarted.savedCaptures().size());
                assertEquals(0, server.getRequestCount());
            } finally { restarted.close(); }
        }
    }

    @Test public void corruptLocalImageStopsWithoutRetryAndKeepsOriginal() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch stopped = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            LocalCaptureSession saved = LocalCaptureSession.create(new File(context.getFilesDir(), "local-scans"),
                    server.url("/").toString().replaceAll("/+$", ""), false);
            saved.bindDocument(17);
            saved.commit(new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "資料", 180, ""));
            File image = new File(saved.directory(), saved.page(0).fileName);
            java.nio.file.Files.write(image.toPath(), new byte[]{9});
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> { if (state == RelayState.ERROR) stopped.countDown(); },
                    new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 180);
                barrier(controller);
                set(controller, "localSession", saved);
                call(controller, "queueLocalUpload", new Class<?>[]{});
                assertTrue("Storage damage must stop, not enter network retry", stopped.await(2, TimeUnit.SECONDS));
                barrier(controller);
                assertEquals(RelayState.ERROR, controller.getState());
                assertTrue(image.isFile());
                assertEquals(0, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void assignedSessionIsPublishedBeforeFinalizationCanPutTheCpuToSleep() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        CountDownLatch finalizing = new CountDownLatch(1), release = new CountDownLatch(1);
        List<RelayState> updates = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().equals("/v1/exam-sessions")) return new MockResponse().setBody("{\"session_id\":7}");
                    if (request.getPath().contains("finalize-reading")) {
                        finalizing.countDown(); release.await(3, TimeUnit.SECONDS);
                        return new MockResponse().setBody("{\"status\":\"solving\",\"review_total\":1}");
                    }
                    return new MockResponse().setBody("{}");
                }
            });
            LocalCaptureSession saved = LocalCaptureSession.create(new File(context.getFilesDir(), "local-scans"),
                    server.url("/").toString().replaceAll("/+$", ""), false);
            saved.bindDocument(17);
            saved.commit(new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, ""));
            saved.acknowledge(saved.nextUnsent());
            saved.setPhase(LocalCaptureSession.Phase.ANALYSIS);
            DocScanController controller = new DocScanController(context, new Surface(), null,
                    (state, lines, diagnostic) -> updates.add(state), new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                barrier(controller);
                set(controller, "localSession", saved);
                call(controller, "queueLocalUpload", new Class<?>[]{});
                assertTrue(finalizing.await(2, TimeUnit.SECONDS));
                barrier(controller);
                assertEquals("watch must know the server session before the long request returns", 7, controller.sessionId());
                assertTrue(updates.contains(RelayState.FINALIZING));
            } finally { release.countDown(); controller.close(); }
        }
    }

    @Test public void committedPhotoDoesNotBlockNextGestureOnSlowHttpAndSurvivesRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        CountDownLatch uploading = new CountDownLatch(1);
        CountDownLatch response = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    if (request.getPath().equals("/v1/documents")) return new MockResponse().setBody("{\"document_id\":17}");
                    if (request.getPath().equals("/v1/documents/17/pages")) {
                        uploading.countDown();
                        response.await(10, TimeUnit.SECONDS);
                        return new MockResponse().setBody("{\"replaced\":false}");
                    }
                    return new MockResponse().setResponseCode(404);
                }
            });
            server.start();
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 180);
                controller.startLocalSession(false);
                barrier(controller);
                assertEquals(RelayState.AIMING, controller.getState());
                assertEquals("No health or document creation before capture", 0, server.getRequestCount());

                CaptureReviewStore.Pending photo = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "実資料", 180, "");
                call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, photo, null);
                assertEquals(0, server.getRequestCount());
                controller.confirmPendingCapture();
                barrier(controller);
                assertEquals("An unseen photo cannot be committed by a direct command", 0, server.getRequestCount());
                surface.visible = true;
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                // Keep the runnable check fast while preserving the timer's monotonic boundary.
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, (long)get(controller, "reviewGeneration"));
                assertTrue(uploading.await(5, TimeUnit.SECONDS));
                android.os.PowerManager.WakeLock transferLock = org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock();
                assertNotNull("a stored image's transfer needs a bounded CPU lease", transferLock);
                assertTrue(transferLock.isHeld());
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(121));
                assertFalse("transfer cannot retain CPU past two minutes", transferLock.isHeld());
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP);
                barrier(controller); // Times out if the capture executor still performs HTTP.
                assertEquals(RelayState.AIMING, controller.getState());
                assertEquals(1, (int)get(controller, "nextPageIndex"));
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
                assertTrue(saved.contains(photo));
                controller.close();
                DocScanController restarted = new DocScanController(context, surface, null,
                        (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
                try {
                    assertTrue(restarted.hasLocalSession());
                    assertEquals(17, restarted.documentId());
                    assertEquals(1, (int)get(restarted, "nextPageIndex"));
                    assertFalse(((CaptureReviewStore)get(restarted, "captureReview")).hasPending());
                    LocalCaptureSession retained = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id());
                    assertTrue(retained.contains(photo));
                    assertNotNull(retained.nextUnsent());
                    response.countDown();
                    restarted.configureForLocalStart(server.url("/").toString(), "", 180);
                    restarted.resumeLocalSession();
                    barrier(restarted);
                    ((ExecutorService)get(restarted, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                    barrier(restarted);
                    assertFalse("successful transfer releases the CPU before answer analysis", org.robolectric.shadows.ShadowPowerManager.getLatestWakeLock().isHeld());
                    RecordedRequest create = server.takeRequest(5, TimeUnit.SECONDS);
                    RecordedRequest first = server.takeRequest(5, TimeUnit.SECONDS);
                    RecordedRequest retry = server.takeRequest(5, TimeUnit.SECONDS);
                    assertEquals("/v1/documents", create.getPath());
                    assertEquals("/v1/documents/17/pages", first.getPath());
                    assertEquals(first.getPath(), retry.getPath());
                    String firstBody = first.getBody().readUtf8();
                    String retryBody = retry.getBody().readUtf8();
                    // Multipart boundaries vary, but every field and the original image are identical.
                    assertEquals(firstBody.substring(firstBody.indexOf("\r\n")),
                            retryBody.substring(retryBody.indexOf("\r\n")).replace(
                                    retryBody.substring(0, retryBody.indexOf("\r\n")),
                                    firstBody.substring(0, firstBody.indexOf("\r\n"))));
                    assertNull(LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id()).nextUnsent());
                } finally { restarted.close(); }
            } finally { response.countDown(); controller.close(); }
        }
    }

    @Test public void microphoneFailureCannotBeClearedByLatePhotoOrOcr() throws Exception {
        Surface surface = new Surface();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            CaptureLease lease = (CaptureLease)get(controller, "captureLease");
            lease.begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onListeningError();
            controller.onPhoto(new byte[]{1, 2, 3});
            barrier(controller);
            assertEquals(RelayState.ERROR, controller.getState());
            assertFalse(lease.isUnresolved());
            call(controller, "stageCaptureReview", new Class<?>[]{int.class, byte[].class,
                    String.class, int.class, String.class, PageFraming.class, OcrQuality.class},
                    0, new byte[]{1, 2, 3}, "late OCR", 0, "", PageFraming.UNKNOWN, null);
            assertEquals(RelayState.ERROR, controller.getState());
            assertFalse((boolean)get(controller, "autoCommitArmed"));
        } finally { controller.close(); }
    }

    @Test public void aDiagramOnlyPhotoIsReviewedWithoutCallingOcr() throws Exception {
        Surface surface = new Surface();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            ((CaptureLease)get(controller, "captureLease")).begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhoto(new byte[]{1, 2, 3});
            barrier(controller);
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            CaptureReviewStore.Pending photo = ((CaptureReviewStore)get(controller, "captureReview")).peek();
            assertArrayEquals(new byte[]{1, 2, 3}, photo.jpeg);
            assertEquals("", photo.ocrText);
            assertEquals(0, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void previewFailureBeforeAnyPhotoStopsAutomaticCaptureAndKeepsOriginals() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        List<Boolean> running = new java.util.concurrent.CopyOnWriteArrayList<>();
        DocScanController.Listener updates = new DocScanController.Listener() {
            public void onUpdate(RelayState state, List<String> lines, String diagnostic) { }
            public void onAutoCaptureChanged(boolean active) { running.add(active); }
        };
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    updates, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
                CaptureReviewStore.Pending original = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, "");
                saved.commit(original);
                assertTrue(controller.isAutoCaptureEnabled());
                assertFalse(((CaptureLease)get(controller, "captureLease")).isUnresolved());
                assertEquals(RelayState.READY, controller.getState());
                controller.onPhotoError("preview unavailable", null);
                barrier(controller);
                assertEquals(RelayState.ERROR, controller.getState());
                assertFalse(controller.isAutoCaptureEnabled());
                assertTrue(surface.pauses > 0);
                assertEquals(Boolean.FALSE, running.get(running.size() - 1));
                surface.pageReady.run(); // a late preview callback cannot restart the failed camera
                barrier(controller);
                assertEquals(RelayState.ERROR, controller.getState());
                assertEquals(0, surface.photos);
                assertTrue(saved.contains(original));
            } finally { controller.close(); }
        }
    }

    @Test public void microphoneFailureStopsLivePreviewAndKeepsThePendingOriginal() throws Exception {
        Surface surface = new Surface();
        List<Boolean> running = new java.util.concurrent.CopyOnWriteArrayList<>();
        DocScanController.Listener updates = new DocScanController.Listener() {
            public void onUpdate(RelayState state, List<String> lines, String diagnostic) { }
            public void onAutoCaptureChanged(boolean active) { running.add(active); }
        };
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                updates, new ClientIdentity("test", "test", "test"));
        try {
            CaptureReviewStore.Pending original = new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, "");
            call(controller, "stageCaptureReview", new Class<?>[]{CaptureReviewStore.Pending.class, OcrQuality.class}, original, null);
            set(controller, "autoCaptureEnabled", true);
            controller.onListeningError();
            barrier(controller);
            assertEquals(RelayState.ERROR, controller.getState());
            assertFalse(controller.isAutoCaptureEnabled());
            assertTrue(surface.pauses > 0);
            assertEquals(Boolean.FALSE, running.get(running.size() - 1));
            assertArrayEquals(original.jpeg, ((CaptureReviewStore)get(controller, "captureReview")).peek().jpeg);
        } finally { controller.close(); }
    }

    @Test public void localShutterHudDoesNotCoverThePaperWithCoaching() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        List<List<String>> captureHud = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> { if (state == RelayState.CAPTURING) captureHud.add(lines); },
                    new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);
                set(controller, "state", RelayState.STABILIZING);
                call(controller, "requestPhotoAt", new Class<?>[]{int.class, boolean.class}, 0, false);
                assertEquals(1, surface.photos);
                assertEquals(List.of("撮影中", "", ""), captureHud.get(0));
            } finally { controller.close(); }
        }
    }

    /** Operator, 2026-11-12: one tap clears the display and stops the camera, the next brings both back. */
    @Test public void oneTapPausesTheCameraAndDisplayAndTheNextTapResumesObservation() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        List<List<String>> hud = new java.util.ArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> hud.add(lines), new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);
                set(controller, "autoCaptureEnabled", true);
                call(controller, "waitForNextPage", new Class<?>[]{});
                Runnable onItsWay = surface.pageReady;
                assertNotNull(onItsWay);
                int pauses = surface.pauses;

                controller.toggleCapturePause();
                barrier(controller);
                assertTrue(controller.isCapturePaused());
                assertEquals("the camera stops", pauses + 1, surface.pauses);
                assertEquals("nothing is left on the display", List.of("", "", ""), hud.get(hud.size() - 1));
                onItsWay.run(); // a page seen just before the tap must not take a photo during the pause
                barrier(controller);
                assertEquals(0, surface.photos);
                assertTrue(controller.getState() == RelayState.READING || controller.getState() == RelayState.READY);

                surface.pageReady = null;
                controller.toggleCapturePause();
                barrier(controller);
                assertFalse(controller.isCapturePaused());
                assertNotNull("the next tap observes pages again", surface.pageReady);
                assertTrue(controller.isAutoCaptureEnabled());
            } finally { controller.close(); }
        }
    }

    /**
     * Worn, 2026-11-16 (register 1-16): a tap while a page was being recorded only booked the pause. The display
     * stayed on for up to 13 s, the wearer tapped again, and those taps were read as the double tap that ends the
     * capture. The tap now counts at once; the page it interrupts is kept and reviewed when the wearer returns.
     */
    @Test public void aTapWhileAClipIsRecordedEndsItAtOnceAndItsPageWaitsUnsavedForTheReturn() throws Exception {
        pausedWithAPageInHand(true);
    }

    /** A still the camera has been asked for cannot be cut short: it lands first, as before, and its camera closes then. */
    @Test public void aTapWhileAStillIsInHandLetsItLandAndThatPhotoWaitsUnsavedForTheReturn() throws Exception {
        pausedWithAPageInHand(false);
    }

    /**
     * A still is prepared for up to ten seconds before the camera is asked for it (the head has to be still). A tap
     * in that time cleared the display and left the camera to itself: it took whatever was in view when the head came
     * to rest, and that photo was saved after its review on return. The camera is told of the tap; it gives up a photo
     * it has not asked for and says so, and the page is looked for again on return.
     */
    @Test public void aTapWhileAStillIsOnlyBeingPreparedGivesItUpAndThePageIsLookedForAgainOnReturn() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        try {
            controller.startLocalSession(false); barrier(controller);
            set(controller, "localNetworkBusy", true); // no network in this test
            issueInspectionPhoto(controller, 0, false);
            surface.pageReady = null;
            int pauses = surface.pauses;

            controller.toggleCapturePause(); barrier(controller);
            assertEquals("the still camera is told of the tap too", pauses + 1, surface.pauses);
            controller.onPhotoNotStarted(); barrier(controller); // its answer: nothing had been asked of the sensor
            assertTrue(controller.isCapturePaused());
            assertFalse(((CaptureLease) get(controller, "captureLease")).isUnresolved());
            assertNull("no page is looked for behind a cleared display", surface.pageReady);
            assertNull(((CaptureReviewStore) get(controller, "captureReview")).peek());

            controller.toggleCapturePause(); barrier(controller);
            assertNotNull("the page that was not taken is looked for again", surface.pageReady);
            assertEquals(1, surface.photos);
        } finally { controller.close(); }
    }

    /**
     * A failure stops the camera, and a camera that is stopped while it only prepares a photo answers "not started".
     * That answer put "hold still" in the failure's place: it read as a capture going on, and no page was looked for.
     */
    @Test public void aFailureShownWhileAPageWasBeingAskedForIsNotReplacedByHoldStill() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        List<List<String>> hud = new java.util.concurrent.CopyOnWriteArrayList<>();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> hud.add(lines), new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false); barrier(controller);
            set(controller, "localNetworkBusy", true); // no network in this test
            issueInspectionPhoto(controller, 0, false);
            call(controller, "fail", new Class<?>[]{String.class, Throwable.class}, "保存・送信処理を停止しました", null);
            assertEquals(RelayState.ERROR, controller.getState());
            List<String> failure = hud.get(hud.size() - 1);

            controller.onPhotoNotStarted(); barrier(controller); // the stopped camera gives the photo up

            assertFalse("the page is no longer awaited", ((CaptureLease) get(controller, "captureLease")).isUnresolved());
            assertEquals(RelayState.ERROR, controller.getState());
            assertEquals("the failure is what the wearer still reads", failure, hud.get(hud.size() - 1));
        } finally { controller.close(); }
    }

    private static void pausedWithAPageInHand(boolean clips) throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                ClipInbox inbox = new ClipInbox(java.nio.file.Files.createTempDirectory("clip-inbox").toFile());
                if (clips) controller.setClipInbox(inbox);
                byte[] jpeg = {1, 2, 3};
                CaptureProvenance source = clips ? clipSource(inbox, jpeg, 100) : nativeSource(jpeg, 100);
                issueInspectionPhoto(controller, 0, false);
                int pauses = surface.pauses;

                controller.toggleCapturePause(); barrier(controller);
                assertTrue(controller.isCapturePaused());
                // A clip ends with the frames it has. A still the camera was asked for lands first; one it was only
                // preparing is given up (GlassCamera.pausePreview tells the two apart, the controller cannot).
                assertEquals("the camera is told at once", pauses + 1, surface.pauses);
                controller.onPhoto(jpeg, source); barrier(controller);
                assertTrue("the camera is stopped once the page has landed", surface.pauses > pauses);

                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                commitVisible(controller, surface); // three seconds behind a cleared display are not a review
                assertEquals("a page nobody was shown is not saved", 0, saved.pageCount());
                assertArrayEquals("it is held", jpeg, ((CaptureReviewStore) get(controller, "captureReview")).peek().jpeg);
                if (clips) assertTrue("and so is its clip", inbox.has(source.captureId));

                surface.pageReady = null; // the real camera drops its page callback when it stops
                long hidden = (long) get(controller, "reviewGeneration");
                controller.toggleCapturePause(); barrier(controller);
                assertFalse(controller.isCapturePaused());
                assertNotEquals("the return shows the page afresh", hidden, (long) get(controller, "reviewGeneration"));
                assertEquals(0, saved.pageCount());
                commitVisible(controller, surface);
                assertEquals("three visible seconds later it is saved", 1, saved.pageCount());
                if (clips) assertFalse("its clip went with it", inbox.has(source.captureId));
                assertEquals("the same page is not asked for again", 1, surface.photos);
                assertNotNull("and the next page is looked for", surface.pageReady);
            } finally { controller.close(); }
        }
    }

    @Test public void aTapDuringTheReviewClearsItAndThePageIsReviewedAfreshOnReturn() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses", 1));
        try (MockWebServer server = inspectionServer()) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] jpeg = {1, 2, 3};
                issueInspectionPhoto(controller, 0, false);
                controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller);
                surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
                long seen = (long) get(controller, "reviewGeneration");
                assertTrue("the three seconds are running", (long) get(controller, "reviewDeadlineMillis") > 0);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(1));
                int pauses = surface.pauses;

                controller.toggleCapturePause(); barrier(controller);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(2100));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, seen); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertEquals("a review cut short by the tap saves nothing", 0, saved.pageCount());
                assertEquals("the camera stops at once", pauses + 1, surface.pauses);

                controller.toggleCapturePause(); barrier(controller);
                assertEquals("nothing counts until the page is seen again", 0L, (long) get(controller, "reviewDeadlineMillis"));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, seen); barrier(controller);
                assertEquals("the countdown from before the tap is dead", 0, saved.pageCount());
                commitVisible(controller, surface);
                assertEquals(1, saved.pageCount());
                assertEquals(1, surface.photos);
            } finally { controller.close(); }
        }
    }

    /** The tap of 2026-11-16 came while the page was being prepared: the camera had not been asked for anything yet. */
    @Test public void aTapBeforeTheCameraWasAskedTakesNoPhotoAndThePageIsLookedForAgainOnReturn() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            surface.pageReady.run(); barrier(controller);
            controller.onCustomViewAvailable(3, "capture-aiming"); barrier(controller);
            controller.onCustomViewAvailable(3, "capture-stabilizing"); barrier(controller);
            assertEquals(RelayState.STABILIZING, controller.getState());
            surface.pageReady = null;
            int pauses = surface.pauses;

            controller.toggleCapturePause(); barrier(controller);
            assertEquals("the camera stops at once", pauses + 1, surface.pauses);
            clock.advanceBy(controller, 1500);
            assertEquals("no page is taken behind a cleared display", 0, surface.photos);
            assertFalse(((CaptureLease) get(controller, "captureLease")).isUnresolved());

            controller.toggleCapturePause(); barrier(controller);
            assertNotNull("the page that was not taken is looked for again", surface.pageReady);
        } finally { controller.close(); }
    }

    @Test public void aTapCountsFromTheTurnItIsMadeIn() throws Exception {
        // The display clears in the turn of the tap, and a double tap that follows before the controller's thread has
        // got to the tap must find the capture paused: writing a page out has held that thread for seconds (M-30).
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        CountDownLatch busy = new CountDownLatch(1);
        try {
            controller.startLocalSession(false); barrier(controller);
            ((ExecutorService) get(controller, "serial")).execute(() -> {
                try { busy.await(5, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
            int pauses = surface.pauses;
            controller.toggleCapturePause();
            assertTrue("known to the caller before the controller's thread has run", controller.isCapturePaused());
            assertEquals(pauses, surface.pauses);
            busy.countDown(); barrier(controller);
            assertEquals("and applied when it does", pauses + 1, surface.pauses);
        } finally { busy.countDown(); controller.close(); }
    }

    @Test public void anEndAskedForBeforeTheTapStillEndsTheCaptureAndLeavesNoPauseBehind() throws Exception {
        // A double tap made with the capture in view is an end, also when a tap follows before the controller's
        // thread has got to either. Behind a cleared display the Activity never passes a double tap on as an end.
        Surface surface = new Surface(); surface.holdForPage = true;
        List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> told.add(diagnostic), new ClientIdentity("test", "test", "test"));
        CountDownLatch busy = new CountDownLatch(1);
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false); barrier(controller);
            // One page is saved first: with none, an end is not taken and the capture goes on.
            set(controller, "localNetworkBusy", true);
            ((CaptureLease)get(controller, "captureLease")).begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhoto(new byte[]{1, 2, 3}, nativeSource(new byte[]{1, 2, 3}, 100)); barrier(controller);
            commitVisible(controller, surface);
            ((ExecutorService) get(controller, "serial")).execute(() -> {
                try { busy.await(5, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
            controller.onGlassesAction(GlassesInputAction.BACK);
            controller.toggleCapturePause();
            assertTrue(controller.isCapturePaused());
            busy.countDown(); barrier(controller);
            assertTrue("the end that was asked for first goes on", (boolean) get(controller, "finishCaptureRequested"));
            assertFalse(controller.isCapturePaused());
            assertTrue("and the display, cleared for the tap, is told", told.contains("Tap dropped: the capture is no longer running"));
        } finally { busy.countDown(); controller.close(); }
    }

    @Test public void aTapOvertakenByAFailureLeavesNoPauseBehind() throws Exception {
        // The tap is taken on the caller's thread, so the capture can fail before the controller's thread gets to it.
        Surface surface = new Surface(); surface.holdForPage = true;
        List<String> told = new java.util.concurrent.CopyOnWriteArrayList<>();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> told.add(diagnostic), new ClientIdentity("test", "test", "test"));
        CountDownLatch busy = new CountDownLatch(1);
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false); barrier(controller);
            ((ExecutorService) get(controller, "serial")).execute(() -> {
                try { busy.await(5, TimeUnit.SECONDS); } catch (InterruptedException stopped) { Thread.currentThread().interrupt(); }
            });
            controller.toggleCapturePause();
            assertTrue(controller.isCapturePaused());
            set(controller, "state", RelayState.ERROR); // the failure landed in between
            int pauses = surface.pauses;
            told.clear();
            busy.countDown(); barrier(controller);
            assertFalse("a failure is not left behind a cleared display", controller.isCapturePaused());
            assertEquals("and the display is told so", 1, told.size());
            assertEquals(pauses, surface.pauses);
        } finally { busy.countDown(); controller.close(); }
    }

    @Test public void aFailureEndsThePauseSoThatItCanBeShown() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        try {
            controller.startLocalSession(false); barrier(controller);
            controller.toggleCapturePause(); barrier(controller);
            controller.onPhotoError("camera lost", null); barrier(controller);
            assertEquals(RelayState.ERROR, controller.getState());
            assertFalse(controller.isCapturePaused());
        } finally { controller.close(); }
    }

    @Test public void returningBeforeTheCameraHasStoppedStillLooksForTheNextPage() throws Exception {
        // The camera reports itself stopped only once a still it had been asked for has landed. A page seen before
        // that is not taken, and its one notice is spent: without another look the capture stood still for good.
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.deferFutureStop = true;
            commitVisible(controller, surface);
            assertTrue((boolean) get(controller, "futureWatching"));
            controller.toggleCapturePause(); barrier(controller);
            controller.toggleCapturePause(); barrier(controller);
            surface.pageReady.run(); barrier(controller);
            assertNotEquals("no page is taken while the camera is stopping", RelayState.AIMING, controller.getState());
            surface.pageReady = null;
            surface.futureStopped.run(); barrier(controller);
            assertNotNull("once it has stopped the page is looked for again", surface.pageReady);
            surface.pageReady.run(); barrier(controller);
            assertEquals(RelayState.AIMING, controller.getState());
        } finally { controller.close(); }
    }

    @Test public void aPageSavedWhileTheCameraWasStoppingWaitsForTheReturnToo() throws Exception {
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            CaptureSurface.FuturePageListener future = surface.future;
            assertTrue(future.onCaptureStarting()); // the next page's still was already asked for
            surface.deferFutureStop = true;
            commitVisible(controller, surface);
            LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
            assertEquals(1, saved.pageCount());

            controller.toggleCapturePause(); barrier(controller);
            byte[] second = {4, 5, 6};
            future.onCandidate(second, nativeSource(second, 200), true); barrier(controller);
            surface.futureStopped.run(); barrier(controller);
            commitVisible(controller, surface);
            assertEquals("it is not saved behind a cleared display", 1, saved.pageCount());

            controller.toggleCapturePause(); barrier(controller);
            assertArrayEquals(second, ((CaptureReviewStore) get(controller, "captureReview")).peek().jpeg);
            commitVisible(controller, surface);
            assertEquals(2, saved.pageCount());
            assertEquals(0, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void preparationThatNeverBecameStillReturnsToWaitingInsteadOfEndingTheSession() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);
                set(controller, "autoCaptureEnabled", true);
                set(controller, "state", RelayState.STABILIZING);
                call(controller, "requestPhotoAt", new Class<?>[]{int.class, boolean.class}, 0, false);
                assertEquals(1, surface.photos);
                surface.pageReady = null;
                // The camera asked for no photo: the wearer moved for the whole preparation.
                controller.onPhotoNotStarted();
                barrier(controller);
                CaptureLease lease = (CaptureLease)get(controller, "captureLease");
                assertFalse(lease.isUnresolved());
                assertEquals(Boolean.FALSE, get(controller, "localCameraUnknown"));
                assertTrue(controller.getState() == RelayState.READING || controller.getState() == RelayState.READY);
                assertTrue(controller.isAutoCaptureEnabled());
                assertNotNull(surface.pageReady);  // Observing the same page again, no restart.
                set(controller, "state", RelayState.STABILIZING);
                call(controller, "requestPhotoAt", new Class<?>[]{int.class, boolean.class}, 0, false);
                assertEquals(2, surface.photos);
            } finally { controller.close(); }
        }
    }

    @Test public void aPhotoThatWasRequestedStaysUnknownWhenPreparationIsReportedLate() throws Exception {
        Surface surface = new Surface();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            CaptureLease lease = (CaptureLease)get(controller, "captureLease");
            long attempt = lease.begin(0);
            assertTrue(lease.markTimedOut(attempt));
            controller.onPhotoNotStarted();
            barrier(controller);
            assertTrue(lease.isTimedOut());
        } finally { controller.close(); }
    }

    @Test public void localCameraFailureRemainsUnknownAndBlocksAnotherPhoto() throws Exception {
        Surface surface = new Surface();
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            CaptureLease lease = (CaptureLease)get(controller, "captureLease");
            lease.begin(0);
            controller.onPhotoError("camera timeout", null);
            barrier(controller);
            assertTrue(lease.isTimedOut());
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP);
            barrier(controller);
            assertEquals(0, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void reviewNeedsVisibleAckAndRetakeRetiresItsCountdown() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        try (MockWebServer server = new MockWebServer()) {
            server.start();
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                set(controller, "api", new DocScanApi(server.url("/").toString(), "",
                        new ClientIdentity("test", "test", "test")));
                set(controller, "linkReady", true);
                set(controller, "documentId", 17L);
                call(controller, "stageCaptureReview", new Class<?>[]{int.class, byte[].class,
                        String.class, int.class, String.class, PageFraming.class, OcrQuality.class},
                        0, new byte[]{1, 2, 3}, "wide material", 0, "", PageFraming.UNKNOWN, null);
                long review = (long) get(controller, "reviewGeneration");
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                assertFalse((boolean) get(controller, "autoCommitScheduled"));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, review);
                barrier(controller);
                assertEquals(0, server.getRequestCount());

                surface.visible = true;
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                assertTrue((boolean) get(controller, "autoCommitScheduled"));
                controller.onGlassesAction(GlassesInputAction.SHORT_TAP);
                barrier(controller);
                assertEquals(RelayState.AIMING, controller.getState());
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, review);
                barrier(controller);
                assertEquals(0, server.getRequestCount());
                assertEquals(0, surface.photos); // retake also needs its own visible guide
            } finally { controller.close(); }
        }
    }

    @Test public void unreadPhotoIsReviewedWithoutAnyTextSimilarityGate() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        List<String> diagnostics = new java.util.concurrent.CopyOnWriteArrayList<>();
        byte[] sheet = {1, 2, 3};
        CountDownLatch release = new CountDownLatch(1);
        try (MockWebServer server = new MockWebServer()) {
            // The upload queued by the commit stays parked, so it cannot change state under the test.
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    release.await(10, TimeUnit.SECONDS);
                    return new MockResponse().setResponseCode(503);
                }
            });
            server.start();
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> diagnostics.add(diagnostic), new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(server.url("/").toString(), "", 0);
                controller.startLocalSession(false);
                barrier(controller);
                assertTrue((boolean) get(controller, "autoCaptureEnabled"));
                Class<?>[] shot = {CaptureReviewStore.Pending.class, OcrQuality.class};
                // A diagram-only image is kept for the model to read.

                call(controller, "stageCaptureReview", shot, new CaptureReviewStore.Pending(0, sheet, "", 0, ""), null);
                assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
                surface.visible = true;
                controller.onCustomViewAvailable(1, "capture-review");
                barrier(controller);
                org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofSeconds(3));
                call(controller, "enqueueAutoCommit", new Class<?>[]{long.class}, (long) get(controller, "reviewGeneration"));
                barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession) get(controller, "localSession");
                assertEquals(1, saved.pageCount());

                // Not turned yet, and OCR fails outright on the same JPEG. With no text to compare,
                // it is reviewed again: a duplicate the model can ignore, never a skipped page.

                call(controller, "stageCaptureReview", shot, new CaptureReviewStore.Pending(1, sheet, "", 0, "OCR error"), null);
                assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
                assertTrue(((CaptureReviewStore) get(controller, "captureReview")).hasPending());

                assertFalse(diagnostics.stream().anyMatch(d -> d.contains("skipped as a duplicate")));
                assertEquals(0, surface.photos);
            } finally { release.countDown(); controller.close(); }
        }
    }

    @Test public void automaticReadingStillCapturesAPageAfterThirtySecondsWithoutAChange() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            assertNotNull(surface.pageReady);
            int pausesBeforeWaiting = surface.pauses;
            clock.advanceBy(controller, 31_000);
            assertEquals("waiting for a page must keep observation active", pausesBeforeWaiting, surface.pauses);
            assertTrue(controller.isAutoCaptureEnabled());
            assertEquals(0, surface.photos);

            captureObservedPage(controller, surface, clock);
            assertEquals(RelayState.CAPTURING, controller.getState());
            assertEquals("a page change takes one photo without a resume tap", 1, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void finishedCaptureDoesNotResumeOnALatePageAfterThirtySeconds() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        // One page is saved first: with none, an end is not taken and the capture goes on.
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            commitVisible(controller, surface);
            Runnable latePage = surface.pageReady;
            assertNotNull(latePage);
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
            assertTrue((boolean)get(controller, "finishCaptureRequested"));
            assertFalse(controller.isAutoCaptureEnabled());
            int pausesAfterFinishing = surface.pauses;
            clock.advanceBy(controller, 31_000);
            latePage.run(); barrier(controller);
            assertEquals(0, surface.photos);
            assertEquals(pausesAfterFinishing, surface.pauses);
            assertTrue((boolean)get(controller, "finishCaptureRequested"));
        } finally { controller.close(); }
    }

    @Test public void stoppedOrClosedCaptureDoesNotResumeOnALatePageAfterThirtySeconds() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            Runnable latePage = surface.pageReady;
            controller.stopAutoCapture(); barrier(controller);
            clock.advanceBy(controller, 31_000);
            latePage.run(); barrier(controller);
            assertFalse(controller.isAutoCaptureEnabled());
            assertEquals(RelayState.READY, controller.getState());
            assertEquals(0, surface.photos);
            controller.close();
            latePage.run();
            assertEquals(0, surface.photos);
        } finally { controller.close(); }
    }

    @Test public void unknownCaptureDoesNotShootAgainAfterThirtySecondsAndALatePage() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        surface.photoStart = CaptureSurface.PhotoStartResult.UNKNOWN;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            Runnable latePage = surface.pageReady;
            captureObservedPage(controller, surface, clock);
            assertEquals(1, surface.photos);
            assertEquals(RelayState.ERROR, controller.getState());
            assertTrue(controller.isCaptureReconnectRequired());
            clock.advanceBy(controller, 31_000);
            latePage.run(); barrier(controller);
            assertEquals(1, surface.photos);
            assertFalse(controller.isAutoCaptureEnabled());
            assertTrue(controller.isCaptureReconnectRequired());
        } finally { controller.close(); }
    }

    @Test public void missingPhotoStillTimesOutAndDoesNotRestartOnALatePage() throws Exception {
        Surface surface = new Surface();
        surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            Runnable latePage = surface.pageReady;
            captureObservedPage(controller, surface, clock);
            assertEquals(RelayState.CAPTURING, controller.getState());
            clock.advanceBy(controller, 31_000);
            assertEquals(RelayState.ERROR, controller.getState());
            assertTrue(controller.isCaptureReconnectRequired());
            latePage.run(); barrier(controller);
            assertEquals(1, surface.photos);
            assertFalse(controller.isAutoCaptureEnabled());
        } finally { controller.close(); }
    }

    /** Manual mode never opens the camera on its own; a tap takes one photo. */
    @Test public void manualCaptureTakesNoPhotoUntilTheOperatorTaps() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface();
        List<String> diagnostics = new java.util.ArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> diagnostics.add(diagnostic == null ? "" : diagnostic),
                    new ClientIdentity("test", "test", "test"));
            try {
                controller.setManualCapture(true);
                controller.configureForLocalStart(server.url("/").toString(), "", 270);
                controller.startLocalSession(false);
                barrier(controller);

                assertFalse("no automatic loop", controller.isAutoCaptureEnabled());
                assertEquals("no photo before a tap", 0, surface.photos);
                assertTrue(diagnostics.stream().anyMatch(d -> d.contains("Manual capture")));

                // The tap arms the page; the photo still waits for the visible guide.
                call(controller, "manualCaptureNow", new Class<?>[]{});
                barrier(controller);
                assertEquals(RelayState.AIMING, controller.getState());
                assertEquals(0, surface.photos);

                // The shutter then waits out SHUTTER_STABILIZATION_MILLIS, so this
                // stops at the state; the photo itself is covered by the tests above.
                set(controller, "captureGuideAcknowledged", true);
                call(controller, "triggerArmedCaptureNow", new Class<?>[]{});
                barrier(controller);
                assertEquals("the tap is the shutter", RelayState.STABILIZING, controller.getState());
                assertFalse("still no automatic loop", controller.isAutoCaptureEnabled());

                // The listening recorder's start request is refused the same way.
                controller.startAutoCapture();
                barrier(controller);
                assertFalse(controller.isAutoCaptureEnabled());
            } finally { controller.close(); }
        }
    }

    @Test public void failedGapWriteCannotEraseAnObservedMissingSceneOnRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(context, surface);
        LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
        File blocker = new File(saved.directory(), "state.properties.tmp");
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(new byte[]{4, 5, 6}, nativeSource(new byte[]{4, 5, 6}, 200), true);
            barrier(controller);
            assertTrue(surface.future.onCaptureStarting());
            surface.future.onCandidate(new byte[]{7, 8, 9}, nativeSource(new byte[]{7, 8, 9}, 300), true);
            barrier(controller);
            assertFalse(saved.captureGap()); assertEquals(2, saved.candidateCount());
            assertTrue(blocker.mkdir());
            surface.future.onPageMissed(); barrier(controller);
            assertTrue(controller.isCaptureReconnectRequired());
            controller.finishReading(); barrier(controller);
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
        } finally {
            controller.close();
            assertEquals(0, java.util.Objects.requireNonNull(blocker.list()).length);
            java.nio.file.Files.delete(blocker.toPath());
        }
        LocalCaptureSession restored = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id());
        assertTrue("gap-write failure must not erase a missed scene", restored.captureGap());
        assertEquals(2, restored.candidateCount()); assertNull(restored.nextUnsent());
    }

    @Test public void futurePreparationUnknownBeforeNativeIssueRemainsUnresolvedOnRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(context, surface);
        LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            assertNotNull(surface.future);
            // The observer may already be preparing B; no native onCaptureStarting has occurred.
            controller.onPhotoError("future scene changed during preparation", null); barrier(controller);
            assertTrue(controller.isCaptureReconnectRequired());
            controller.finishReading(); barrier(controller);
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
            assertEquals(0, saved.candidateCount()); assertEquals(0, surface.photos);
        } finally { controller.close(); }
        LocalCaptureSession restored = LocalCaptureSession.load(new File(context.getFilesDir(), "local-scans"), saved.id());
        assertTrue("preparation failure is unresolved even before a native request was issued", restored.captureGap());
        assertNull(restored.nextUnsent());
    }

    @Test public void futureObservationIsResolvedOnlyAfterItsSuccessfulIdleBarrier() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        Surface surface = new Surface(); surface.futureEnabled = true; surface.holdForPage = true;
        DocScanController controller = localWithOriginal(context, surface);
        LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
        File root = new File(context.getFilesDir(), "local-scans");
        try {
            surface.visible = true; controller.onCustomViewAvailable(1, "capture-review"); barrier(controller);
            surface.deferFutureStop = true;
            call(controller, "stopFutureObservation", new Class<?>[]{Runnable.class}, (Runnable)() -> {});
            barrier(controller);
            assertTrue("an unacknowledged stop is still unresolved", LocalCaptureSession.load(root, saved.id()).captureGap());
            assertNotNull(surface.futureStopped); surface.futureStopped.run(); barrier(controller);
            assertFalse("a normal idle stop needs no recapture", LocalCaptureSession.load(root, saved.id()).captureGap());
        } finally { controller.close(); }
        assertFalse("a later close cannot restore a resolved observation", LocalCaptureSession.load(root, saved.id()).captureGap());
    }

    @Test public void aNativeUploadWithoutItsReceiptRemainsUnsentAfterRestart() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{\"document_id\":17,\"page_index\":0}"));
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(root, address, false);
            saved.bindDocument(17);
            byte[] jpeg = {1, 2, 3};
            CaptureProvenance source = nativeSource(jpeg, 100).bind(saved.id(), 0, 270);
            saved.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L, source));
            Surface surface = new Surface(); surface.holdForPage = true;
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 270); barrier(controller);
                controller.resumeLocalSession(saved.id()); barrier(controller);
                ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
                barrier(controller);
                LocalCaptureSession restored = LocalCaptureSession.load(root, saved.id());
                assertNotNull("HTTP success without the native receipt must not acknowledge the original", restored.nextUnsent());
                assertEquals(source, restored.read(restored.nextUnsent()).provenance);
                assertArrayEquals(jpeg, restored.read(restored.nextUnsent()).jpeg);
                assertEquals(RelayState.ERROR, controller.getState());
                assertEquals(1, server.getRequestCount());
            } finally { controller.close(); }
        }
    }

    @Test public void nativeUploadResumesWithTheSameOriginalAndCaptureIdentity() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        try (MockWebServer server = new MockWebServer()) {
            server.enqueue(new MockResponse().setBody("{}"));
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(root, address, false);
            saved.bindDocument(17);
            byte[] jpeg = {1, 2, 3};
            CaptureProvenance source = CaptureProvenance.nativeStill(jpeg, 4032, 3024,
                    100L, null, null, null, null, null, null).bind(saved.id(), 0, 270);
            saved.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L, source));
            Surface surface = new Surface(); surface.holdForPage = true;
            DocScanController first = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            RecordedRequest attempted;
            try {
                first.configureForLocalStart(address, "", 270); barrier(first);
                first.resumeLocalSession(saved.id()); waitForUpload(first);
                assertNotNull(LocalCaptureSession.load(root, saved.id()).nextUnsent());
                attempted = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(attempted);
            } finally { first.close(); }
            JSONObject metadata = new JSONObject(new String(uploadPart(attempted, "capture_provenance"), StandardCharsets.UTF_8));
            assertEquals(source.captureId, metadata.getString("capture_id"));
            assertEquals(source.jpegSha256, metadata.getString("jpeg_sha256"));
            assertEquals(saved.id(), metadata.getString("local_session_id"));
            assertSame(JSONObject.NULL, metadata.get("result_timestamp_ns"));
            server.enqueue(new MockResponse().setBody(new JSONObject().put("document_id", 17).put("page_index", 0)
                    .put("capture_provenance", metadata).put("canonical_image_sha256", "c".repeat(64)).toString()));
            DocScanController restarted = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                restarted.configureForLocalStart(address, "", 270); barrier(restarted);
                restarted.resumeLocalSession(saved.id()); waitForUpload(restarted);
                assertNull(LocalCaptureSession.load(root, saved.id()).nextUnsent());
                RecordedRequest retry = server.takeRequest(5, TimeUnit.SECONDS);
                assertNotNull(retry);
                assertArrayEquals(uploadPart(attempted, "capture_provenance"), uploadPart(retry, "capture_provenance"));
                assertArrayEquals(jpeg, uploadPart(retry, "image"));
                assertFalse("restored original must not borrow the current display generation",
                        retry.getBody().clone().readUtf8().contains("name=\"inspection_origin\""));
                assertEquals(2, server.getRequestCount());
            } finally { restarted.close(); }
        }
    }

    @Test public void anOldHttpReceiptCannotAcknowledgeANewerNativeRevisionOfTheSamePixels() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        CountDownLatch uploading = new CountDownLatch(1), release = new CountDownLatch(1);
        java.util.concurrent.atomic.AtomicReference<String> oldReceipt = new java.util.concurrent.atomic.AtomicReference<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) throws InterruptedException {
                    uploading.countDown(); release.await(5, TimeUnit.SECONDS);
                    return new MockResponse().setBody(oldReceipt.get());
                }
            });
            String address = server.url("/").toString().replaceAll("/+$", "");
            LocalCaptureSession saved = LocalCaptureSession.create(root, address, false);
            saved.bindDocument(17);
            byte[] jpeg = {1, 2, 3};
            CaptureProvenance firstSource = nativeSource(jpeg, 100).bind(saved.id(), 0, 270);
            saved.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L, firstSource));
            LocalCaptureSession.Page firstRevision = saved.nextUnsent();
            Surface surface = new Surface(); surface.holdForPage = true;
            DocScanController controller = new DocScanController(context, surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                controller.configureForLocalStart(address, "", 270); barrier(controller);
                controller.resumeLocalSession(saved.id()); barrier(controller);
                assertTrue(uploading.await(5, TimeUnit.SECONDS));
                RecordedRequest firstRequest = server.takeRequest(5, TimeUnit.SECONDS);
                JSONObject firstMetadata = new JSONObject(new String(uploadPart(firstRequest, "capture_provenance"), StandardCharsets.UTF_8));
                oldReceipt.set(new JSONObject().put("document_id", 17).put("page_index", 0)
                        .put("capture_provenance", firstMetadata).put("canonical_image_sha256", "c".repeat(64)).toString());
                LocalCaptureSession active = (LocalCaptureSession)get(controller, "localSession");
                CaptureProvenance retake = nativeSource(jpeg, 200).bind(saved.id(), 0, 270);
                active.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 2000L, retake));
                assertNotEquals(firstRevision.fileName, active.nextUnsent().fileName);
                release.countDown(); waitForUpload(controller);
                LocalCaptureSession restored = LocalCaptureSession.load(root, saved.id());
                assertNotNull("the old receipt must leave the newer revision unacknowledged", restored.nextUnsent());
                assertEquals(retake, restored.read(restored.nextUnsent()).provenance);
                assertEquals(firstSource, restored.read(firstRevision).provenance);
                RecordedRequest secondRequest = server.takeRequest(5, TimeUnit.SECONDS);
                JSONObject secondMetadata = new JSONObject(new String(uploadPart(secondRequest, "capture_provenance"), StandardCharsets.UTF_8));
                assertEquals(retake.captureId, secondMetadata.getString("capture_id"));
                assertNotEquals(firstMetadata.getString("capture_id"), secondMetadata.getString("capture_id"));
                assertArrayEquals(jpeg, uploadPart(secondRequest, "image"));
                assertEquals(RelayState.ERROR, controller.getState());
                assertEquals(2, server.getRequestCount());
            } finally { release.countDown(); controller.close(); }
        }
    }

    /**
     * Found by reading on 2026-11-17 (four ways in, none reachable on a desk). On the glasses a review is the photo
     * alone; a photo shown again without its three seconds is a frozen picture: nothing is saved, no page is looked
     * for, and the only gesture that moves on is the double tap, which saves it and sends the booklet.
     */
    @Test public void aRetakeThatDoesNotStartLeavesTheOldPhotoWithItsThreeSeconds() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true;
            controller.onCustomViewAvailable((long)get(controller, "reviewViewGeneration"), "capture-review"); barrier(controller);
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller); // the forward swipe: retake
            ((CaptureLease)get(controller, "captureLease")).begin(0);
            set(controller, "state", RelayState.CAPTURING);
            controller.onPhotoNotStarted(); barrier(controller); // the head was not still for ten seconds
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            assertTrue("the photo that stands is shown with its three seconds", (boolean)get(controller, "autoCommitArmed"));
            commitVisible(controller, surface);
            assertEquals(1, ((LocalCaptureSession)get(controller, "localSession")).pageCount());
        } finally { controller.close(); }
    }

    /** The other way a retake does not start: the camera refuses the request itself. The same frozen review followed. */
    @Test public void aRetakeTheCameraRefusesLeavesTheOldPhotoWithItsThreeSeconds() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true;
            controller.onCustomViewAvailable((long)get(controller, "reviewViewGeneration"), "capture-review"); barrier(controller);
            surface.photoStart = CaptureSurface.PhotoStartResult.REJECTED;
            set(controller, "state", RelayState.STABILIZING);
            java.lang.reflect.Method ask = DocScanController.class.getDeclaredMethod("requestPhotoAt", int.class, boolean.class);
            ask.setAccessible(true);
            ask.invoke(controller, 0, true); barrier(controller);
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            assertTrue("the photo that stands is shown with its three seconds", (boolean)get(controller, "autoCommitArmed"));
            commitVisible(controller, surface);
            assertEquals(1, ((LocalCaptureSession)get(controller, "localSession")).pageCount());
        } finally { controller.close(); }
    }

    /**
     * The view that shows a page's number has three seconds to be drawn. Writing a clip out stalls the glasses for
     * up to 5.6 s (M-30). After that the capture said "open the glasses' display again" (the phone relay's words) and
     * looked for no page: automatic capture was on in name only.
     */
    @Test public void aGuideThatIsNotDrawnInTimeDoesNotStopTheAutomaticCapture() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            controller.startLocalSession(false); barrier(controller);
            Runnable seen = surface.pageReady;
            surface.pageReady = null;
            seen.run(); barrier(controller);
            assertEquals(RelayState.AIMING, controller.getState());
            clock.advanceBy(controller, 3000); // never acknowledged
            assertTrue(controller.isAutoCaptureEnabled());
            assertNotNull("the page is looked for again", surface.pageReady);
        } finally { controller.close(); }
    }

    /**
     * Found by reading on 2026-11-18. The glasses make a small picture of each photo for its review; when that fails
     * (no memory for it, a JPEG they cannot decode) there is no view, so no view was ever reported as shown, the three
     * seconds never began, the page was never saved and every double tap was answered with the same review. The photo
     * itself is whole and kept: its three seconds run without the picture.
     */
    @Test public void aPageWhosePictureCannotBeDrawnIsSavedAfterItsThreeSecondsAndTheCaptureGoesOn() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.noReviewView = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            LocalCaptureSession saved = undrawablePage(controller, surface);
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            clock.advanceBy(controller, 2999);
            assertEquals("the forward swipe still has its three seconds to retake", 0, saved.pageCount());
            clock.advanceBy(controller, 1);
            assertEquals("the page is kept", 1, saved.pageCount());
            assertNotNull("and the next page is looked for", surface.pageReady);
        } finally { controller.close(); }
    }

    @Test public void aDoubleTapOverAPageWhosePictureCannotBeDrawnEndsTheCaptureWithThatPage() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.noReviewView = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            LocalCaptureSession saved = undrawablePage(controller, surface);
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
            clock.advanceBy(controller, 3000);
            assertEquals(1, saved.pageCount());
            assertEquals("the capture is over", LocalCaptureSession.Phase.ANALYSIS, saved.phase());
        } finally { controller.close(); }
    }

    @Test public void aPageWhosePictureCannotBeDrawnIsNotSavedBehindAClearedDisplay() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true; surface.noReviewView = true;
        DocScanController controller = waitingLocalController(surface);
        ClockedWatchdog clock = installClockedWatchdog(controller);
        try {
            LocalCaptureSession saved = undrawablePage(controller, surface);
            controller.toggleCapturePause(); barrier(controller);
            clock.advanceBy(controller, 3000);
            assertEquals("a tap holds the page as it holds any other", 0, saved.pageCount());
            controller.toggleCapturePause(); barrier(controller);
            clock.advanceBy(controller, 3000);
            assertEquals("three seconds after the return it is saved", 1, saved.pageCount());
        } finally { controller.close(); }
    }

    private static LocalCaptureSession undrawablePage(DocScanController controller, Surface surface) throws Exception {
        controller.startLocalSession(false); barrier(controller);
        set(controller, "localNetworkBusy", true); // no network in these tests
        surface.pageReady = null;
        ((CaptureLease)get(controller, "captureLease")).begin(0);
        set(controller, "state", RelayState.CAPTURING);
        controller.onPhoto(new byte[]{1, 2, 3}, nativeSource(new byte[]{1, 2, 3}, 100)); barrier(controller);
        return (LocalCaptureSession)get(controller, "localSession");
    }

    /** A fold during a page's three seconds: taken up again, the page was saved and no further page was ever looked for. */
    @Test public void aReadingTakenUpAgainWithAPageUnderReviewGoesOnTakingPages() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        LocalCaptureSession saved = LocalCaptureSession.create(root, "http://phone:8000", false);
        byte[] jpeg = {1, 2, 3};
        new CaptureReviewPersistence(new File(saved.directory(), "pending.bin")).save(new CaptureReviewStore.Pending(
                0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L, nativeSource(jpeg, 100).bind(saved.id(), 0, 270)));
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270); barrier(controller);
            set(controller, "localUploadBlocked", true); // no network in this test
            controller.resumeLocalSession(saved.id()); barrier(controller);
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            commitVisible(controller, surface);
            assertEquals(1, ((LocalCaptureSession)get(controller, "localSession")).pageCount());
            assertTrue(controller.isAutoCaptureEnabled());
            assertNotNull("the next page is looked for", surface.pageReady);
        } finally { controller.close(); }
    }

    /** A retake of the last page, asked for after the double tap: once it is saved the capture ended; it used to go on. */
    @Test public void aRetakeAfterTheEndWasAskedForStillEndsTheCapture() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = localWithOriginal(RuntimeEnvironment.getApplication(), surface);
        try {
            surface.visible = true;
            controller.onCustomViewAvailable((long)get(controller, "reviewViewGeneration"), "capture-review"); barrier(controller);
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);
            assertTrue((boolean)get(controller, "finishCaptureRequested"));
            controller.onGlassesAction(GlassesInputAction.SHORT_TAP); barrier(controller); // the forward swipe: retake
            assertTrue("the end that was asked for still stands", (boolean)get(controller, "finishCaptureRequested"));
        } finally { controller.close(); }
    }

    /** Register 3-1, met by the operator on 2026-11-17: see LocalCaptureSessionTest. What the chooser lists, and when it stops. */
    @Test public void aReadingClosedDuringTheWaitForAnswersIsListedUntilItsAnswersAreOnTheGlasses() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        LocalCaptureSession sent = LocalCaptureSession.create(root, "http://phone:8000", false);
        byte[] jpeg = {1, 2, 3};
        sent.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L,
                nativeSource(jpeg, 100).bind(sent.id(), 0, 270)));
        sent.bindDocument(17); sent.bindSession(23);
        sent.setPhase(LocalCaptureSession.Phase.ANALYSIS);
        sent.setPhase(LocalCaptureSession.Phase.REVIEW);
        sent.close();
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270); barrier(controller);
            List<DocScanController.SavedCapture> listed = controller.savedCaptures();
            assertEquals(1, listed.size());
            assertEquals(sent.id(), listed.get(0).id);
            assertTrue("the entry says what it waits for: " + listed.get(0).label, listed.get(0).label.contains("答え待ち"));

            controller.answersSaved(99); barrier(controller);
            assertEquals("another booklet's answers settle nothing here", 1, controller.savedCaptures().size());
            controller.answersSaved(23); barrier(controller);
            assertTrue("its answers are on the glasses: 前回の答案 has them", controller.savedCaptures().isEmpty());
        } finally { controller.close(); }
    }

    /**
     * A double tap before any page is saved (a second start double tap lands here, or the wearer gives up on a first
     * page that will not be taken). Found by reading on 2026-11-17: the end was refused for want of a page but stayed
     * requested, with the camera stopped and automatic capture off; after that the tap, the forward swipe and every
     * further double tap did nothing, and nothing was drawn. The end is not taken and the capture goes on.
     */
    @Test public void aReadingSaysWhetherAnythingHasBeenTakenInIt() throws Exception {
        // The display asks, to let a double tap leave a reading that holds nothing (the activity's part). On
        // 2026-11-20 such a double tap was "not taken as the end" fourteen times in seventeen seconds, and the
        // wearer folded the glasses to get out.
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            assertFalse("no reading", controller.nothingTakenYet());
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false); barrier(controller);
            assertTrue("a reading that waits for its first page", controller.nothingTakenYet());
            Runnable ready = surface.pageReady;
            surface.pageReady = null;
            ready.run(); barrier(controller);
            assertTrue("a page is aimed at, none is being taken yet", controller.nothingTakenYet());
            controller.close();
            assertFalse(controller.nothingTakenYet());
        } finally { controller.close(); }
    }

    @Test public void aReadingThatHoldsAPageIsNotOneInWhichNothingWasTaken() throws Exception {
        DocScanController controller = takenUpAgainAtAPageThatCanOnlyBeRetaken(0, new Surface());
        try {
            assertFalse("a page waits for its review", controller.nothingTakenYet());
        } finally { controller.close(); }
        controller = takenUpAgainAtAPageThatCanOnlyBeRetaken(2, new Surface());
        try {
            assertFalse(controller.nothingTakenYet());
        } finally { controller.close(); }
    }

    @Test public void aDoubleTapBeforeAnyPageIsSavedLeavesTheCaptureRunning() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270);
            controller.startLocalSession(false); barrier(controller);
            assertNotNull("the first page is looked for", surface.pageReady);
            surface.pageReady = null;

            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);

            assertFalse("no page, nothing to end: the request does not stay", (boolean)get(controller, "finishCaptureRequested"));
            assertTrue((boolean)get(controller, "autoCaptureEnabled"));
            assertNotNull("the first page is looked for again", surface.pageReady);
            assertEquals(LocalCaptureSession.Phase.CAPTURE, ((LocalCaptureSession)get(controller, "localSession")).phase());
        } finally { controller.close(); }
    }

    /**
     * Found by reading on 2026-11-18. A still whose capture result does not match what was asked of the sensor is kept
     * but can never be saved, and its camera is closed as unknown: the wearer leaves the app and takes the reading up
     * again. There that page stood under review without its three seconds, and each double tap showed it once more:
     * the capture could be ended only by retaking the page first. The end drops such a page (its original stays in the
     * reading's folder) and goes on with the pages that were saved.
     */
    @Test public void aDoubleTapOverAPageThatCanOnlyBeRetakenDropsItAndEndsTheCaptureWithThePagesSaved() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = takenUpAgainAtAPageThatCanOnlyBeRetaken(1, surface);
        try {
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(RelayState.CAPTURE_REVIEW, controller.getState());
            assertFalse("it has no three seconds: it cannot be saved", (boolean)get(controller, "autoCommitArmed"));

            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);

            assertNull("the page is out of the review", ((CaptureReviewStore)get(controller, "captureReview")).peek());
            assertEquals("it was not saved as a page", 1, saved.pageCount());
            assertEquals("the capture is over", LocalCaptureSession.Phase.ANALYSIS, saved.phase());
            assertFalse(new File(saved.directory(), "pending.bin").exists());
            File[] kept = saved.directory().listFiles((directory, name) -> name.startsWith("unresolved-"));
            assertEquals("its original stays on the glasses", 1, kept.length);
            assertArrayEquals(new byte[]{7, 8, 9}, new CaptureReviewPersistence(kept[0]).readPending().jpeg);
        } finally { controller.close(); }
    }

    /** With nothing saved there is nothing to end: the page is dropped all the same and the first page is looked for again. */
    @Test public void aDoubleTapOverAPageThatCanOnlyBeRetakenWithNothingSavedLeavesTheCaptureRunning() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        DocScanController controller = takenUpAgainAtAPageThatCanOnlyBeRetaken(0, surface);
        try {
            LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
            controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller);

            assertNull(((CaptureReviewStore)get(controller, "captureReview")).peek());
            assertEquals(0, saved.pageCount());
            assertEquals(LocalCaptureSession.Phase.CAPTURE, saved.phase());
            assertFalse("the end was not taken and does not stay asked for", (boolean)get(controller, "finishCaptureRequested"));
            assertTrue(controller.isAutoCaptureEnabled());
            assertNotNull("the first page is looked for again", surface.pageReady);
        } finally { controller.close(); }
    }

    /** A reading with {@code pages} saved pages and one more under review whose capture result did not match, taken up again. */
    private static DocScanController takenUpAgainAtAPageThatCanOnlyBeRetaken(int pages, Surface surface) throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        LocalCaptureSession saved = LocalCaptureSession.create(new File(context.getFilesDir(), "local-scans"), "http://phone:8000", false);
        for (int index = 0; index < pages; index++) {
            byte[] jpeg = {1, 2, (byte)index};
            saved.commit(new CaptureReviewStore.Pending(index, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L,
                    nativeSource(jpeg, 100 + index).bind(saved.id(), index, 270)));
            saved.bindDocument(17);
            saved.acknowledge(saved.page(index)); // the server holds it already: nothing is left to send
        }
        byte[] unmatched = {7, 8, 9};
        new CaptureReviewPersistence(new File(saved.directory(), "pending.bin")).save(new CaptureReviewStore.Pending(
                pages, unmatched, "", 270, CaptureReviewStore.Pending.CAPTURE_METADATA_UNRESOLVED, PageFraming.UNKNOWN, 2000L,
                nativeSource(unmatched, 200).bind(saved.id(), pages, 270)));
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        controller.configureForLocalStart("http://phone:8000", "", 270); barrier(controller);
        controller.resumeLocalSession(saved.id()); barrier(controller);
        waitForUpload(controller); // the pass that taking a reading up starts: it finds nothing to send
        set(controller, "localNetworkBusy", true); // and no later pass reaches for the network in these tests
        return controller;
    }

    /**
     * Found by reading on 2026-11-18. The sending of pages stops for good on a refusal that a retry cannot mend, and
     * says so. A page that was being taken at that moment still lands, is reviewed and saved, and the plain "saved"
     * took the failure's place: nothing was sent any more and nothing said so. After the save the stop is shown again.
     */
    @Test public void aPageThatLandsAfterTheSendingStoppedDoesNotHideTheStop() throws Exception {
        var refusing = new java.util.concurrent.atomic.AtomicBoolean(true);
        List<List<String>> hud = new java.util.concurrent.CopyOnWriteArrayList<>();
        Surface surface = new Surface(); surface.holdForPage = true;
        try (MockWebServer server = refusingServer(refusing)) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> hud.add(lines), new ClientIdentity("test", "test", "test"));
            try {
                sendingStopsWhileASecondPageIsBeingTaken(controller, surface, server, false);
                assertEquals(RelayState.ERROR, controller.getState());
                List<String> stop = hud.get(hud.size() - 1);

                controller.onPhoto(new byte[]{4, 5, 6}); barrier(controller); // the page in hand lands
                assertEquals("it is reviewed as any page", RelayState.CAPTURE_REVIEW, controller.getState());
                commitVisible(controller, surface);

                assertEquals(2, ((LocalCaptureSession)get(controller, "localSession")).pageCount());
                assertEquals("the stop is in view again, not a plain 'saved'", RelayState.ERROR, controller.getState());
                assertEquals(stop, hud.get(hud.size() - 1));
            } finally { controller.close(); }
        }
    }

    /**
     * The same stop with the end already asked for: the last page landed, was saved, and the capture went on to
     * "解析中" while the sending stayed stopped: nothing was sent and the wait never ended. The end tries the sending
     * again, so it either goes on or fails in view.
     */
    @Test public void anEndOverASendingThatHadStoppedTriesItAgainInsteadOfWaitingForEver() throws Exception {
        var refusing = new java.util.concurrent.atomic.AtomicBoolean(true);
        Surface surface = new Surface(); surface.holdForPage = true;
        try (MockWebServer server = refusingServer(refusing)) {
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                sendingStopsWhileASecondPageIsBeingTaken(controller, surface, server, true);
                assertTrue((boolean)get(controller, "localUploadBlocked"));
                refusing.set(false); // whatever refused has passed

                controller.onPhoto(new byte[]{4, 5, 6}); barrier(controller);
                commitVisible(controller, surface); // the last page is saved and the capture ends
                waitForUpload(controller); waitForUpload(controller);

                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
                assertEquals("both pages went and the booklet was handed over", LocalCaptureSession.Phase.REVIEW, saved.phase());
                assertNull(saved.nextUnsent());
                assertEquals(7, saved.sessionId());
            } finally { controller.close(); }
        }
    }

    /**
     * Register 3-4. Handing the booklet over is three calls, and the first is held by the server for as long as it
     * gathers the pages' clips (up to 150 s): a connection that drops in that time, or a server that answers 503,
     * ended in "解析を停止しました" with no further try, and the wearer had to leave the app and take the reading up
     * again. Finalizing the document and finalizing the reading can be repeated (read in app/main.py, 2026-11-18), so
     * they are tried again every five seconds as the sending of pages is.
     */
    @Test public void aConnectionLostWhileTheBookletIsHandedOverIsTriedAgain() throws Exception {
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        List<List<String>> hud = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                private int finalized, read;
                @Override public MockResponse dispatch(RecordedRequest request) {
                    String path = request.getPath();
                    requests.add(path);
                    if ("/v1/documents/17/finalize".equals(path) && ++finalized == 1) return new MockResponse()
                            .setBody("{\"document_id\":17,\"status\":\"ready\"}")
                            .setSocketPolicy(okhttp3.mockwebserver.SocketPolicy.DISCONNECT_DURING_RESPONSE_BODY);
                    if ("/v1/exam-sessions".equals(path)) return new MockResponse().setBody("{\"session_id\":7}");
                    if (path.contains("finalize-reading")) return ++read == 1 ? new MockResponse().setResponseCode(503).setBody("{}")
                            : new MockResponse().setBody("{\"status\":\"reviewing\",\"solving\":\"background\"}");
                    return new MockResponse().setBody("{}");
                }
            });
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), new Surface(), null,
                    (state, lines, diagnostic) -> hud.add(lines), new ClientIdentity("test", "test", "test"));
            try {
                String id = handedOver(controller, server);
                ClockedWatchdog clock = installClockedWatchdog(controller);
                controller.resumeLocalSession(id); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession");
                waitForUpload(controller);
                assertEquals("the connection dropped: not a stop", RelayState.FINALIZING, controller.getState());
                assertEquals("and the wearer is told what is waited for", "接続を待っています", hud.get(hud.size() - 1).get(0));
                assertFalse((boolean)get(controller, "localUploadBlocked"));

                clock.advanceBy(controller, 5000); waitForUpload(controller); // the document is finalized; the reading meets a 503
                assertEquals(RelayState.FINALIZING, controller.getState());
                assertEquals(7, saved.sessionId());

                clock.advanceBy(controller, 5000); waitForUpload(controller);
                assertEquals("the booklet is handed over", LocalCaptureSession.Phase.REVIEW, saved.phase());
                assertEquals(RelayState.REVIEW, controller.getState());
                assertEquals("its session is made once", 1, java.util.Collections.frequency(requests, "/v1/exam-sessions"));
                assertEquals("each call that was made a second time is written as one",
                        List.of("upload_retry kind=finalize index=-1 try=2", "upload_retry kind=finalize_reading index=-1 try=2"),
                        useLog("upload_retry"));
                List<String> failures = new java.util.ArrayList<>();
                for (String line : useLog("upload_end")) if (!line.endsWith("result=ok")) failures.add(line.replaceAll("ms=\\d+", "ms=N"));
                assertEquals("a failure is named by its class or its status, never by its message", 2, failures.size());
                assertLine("upload_end kind=finalize index=-1 ms=N result=io_[A-Za-z]+Exception", failures.get(0));
                assertEquals("upload_end kind=finalize_reading index=-1 ms=N result=http_503", failures.get(1));
            } finally { controller.close(); }
        }
    }

    /**
     * Making the session is not repeated by itself: the server makes a new one at every call (POST /v1/exam-sessions
     * inserts a row each time), so a try whose answer was lost would leave a second session for the same booklet.
     */
    @Test public void aFailedMakingOfTheSessionStopsAsBeforeAndIsNotRepeatedByItself() throws Exception {
        List<String> requests = new java.util.concurrent.CopyOnWriteArrayList<>();
        try (MockWebServer server = new MockWebServer()) {
            server.setDispatcher(new Dispatcher() {
                @Override public MockResponse dispatch(RecordedRequest request) {
                    requests.add(request.getPath());
                    return "/v1/exam-sessions".equals(request.getPath()) ? new MockResponse().setResponseCode(503).setBody("{}")
                            : new MockResponse().setBody("{}");
                }
            });
            DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), new Surface(), null,
                    (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
            try {
                String id = handedOver(controller, server);
                ClockedWatchdog clock = installClockedWatchdog(controller);
                controller.resumeLocalSession(id); barrier(controller);
                waitForUpload(controller);
                assertEquals(RelayState.ERROR, controller.getState());
                clock.advanceBy(controller, 5000); waitForUpload(controller);
                assertEquals(1, java.util.Collections.frequency(requests, "/v1/exam-sessions"));
            } finally { controller.close(); }
        }
    }

    /** The id of a reading whose one page the server holds, ended and waiting to be handed over; the controller is set to its server. */
    private static String handedOver(DocScanController controller, MockWebServer server) throws Exception {
        String address = server.url("/").toString().replaceAll("/+$", "");
        LocalCaptureSession saved = LocalCaptureSession.create(
                new File(RuntimeEnvironment.getApplication().getFilesDir(), "local-scans"), address, false);
        saved.commit(new CaptureReviewStore.Pending(0, new byte[]{1, 2, 3}, "", 270, ""));
        saved.acknowledge(saved.page(0));
        saved.bindDocument(17);
        saved.setPhase(LocalCaptureSession.Phase.ANALYSIS);
        controller.configureForLocalStart(address, "", 270); barrier(controller);
        return saved.id();
    }

    /** One page saved, a second being taken (the end asked for over it or not), and the server refuses the first thing sent. */
    private static void sendingStopsWhileASecondPageIsBeingTaken(DocScanController controller, Surface surface,
            MockWebServer server, boolean endAsked) throws Exception {
        controller.configureForLocalStart(server.url("/").toString(), "", 270);
        controller.startLocalSession(false); barrier(controller);
        set(controller, "localNetworkBusy", true); // nothing is sent before the second page is on its way
        issueInspectionPhoto(controller, 0, false);
        controller.onPhoto(new byte[]{1, 2, 3}); barrier(controller); commitVisible(controller, surface);
        issueInspectionPhoto(controller, 1, false);
        if (endAsked) { controller.onGlassesAction(GlassesInputAction.BACK); barrier(controller); }
        set(controller, "localNetworkBusy", false); call(controller, "queueLocalUpload", new Class<?>[]{}); waitForUpload(controller);
    }

    private static MockWebServer refusingServer(java.util.concurrent.atomic.AtomicBoolean refusing) throws Exception {
        MockWebServer server = new MockWebServer();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                String path = request.getPath();
                if (refusing.get()) return new MockResponse().setResponseCode(400).setBody("{\"detail\":\"refused\"}");
                if ("/v1/documents".equals(path)) return new MockResponse().setBody("{\"document_id\":17}");
                if ("/v1/exam-sessions".equals(path)) return new MockResponse().setBody("{\"session_id\":7}");
                if (path.contains("finalize-reading")) return new MockResponse().setBody("{\"status\":\"solving\",\"review_total\":1}");
                return new MockResponse().setBody("{\"replaced\":false}");
            }
        });
        server.start(); return server;
    }

    /**
     * Worn on 2026-11-17, a head's own motion was counted as pages turned during every review, each photo left a
     * "missed page" behind, and that state refused the double tap that ends the capture. The glasses no longer watch
     * during a review, so nothing there can settle such a state either: a reading that still carries one is freed.
     */
    @Test public void aMissedPageLeftByAnEarlierBuildDoesNotHoldACaptureThatNoLongerWatchesDuringAReview() throws Exception {
        Context context = RuntimeEnvironment.getApplication();
        File root = new File(context.getFilesDir(), "local-scans");
        LocalCaptureSession saved = LocalCaptureSession.create(root, "http://phone:8000", false);
        byte[] jpeg = {1, 2, 3};
        saved.commit(new CaptureReviewStore.Pending(0, jpeg, "", 270, "", PageFraming.UNKNOWN, 1000L,
                nativeSource(jpeg, 100).bind(saved.id(), 0, 270)));
        saved.markCaptureGap();
        Surface surface = new Surface(); surface.holdForPage = true; // futureEnabled stays false, as on the glasses
        DocScanController controller = new DocScanController(context, surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        try {
            controller.configureForLocalStart("http://phone:8000", "", 270); barrier(controller);
            set(controller, "localUploadBlocked", true); // no network in this test
            controller.resumeLocalSession(saved.id()); barrier(controller);
            LocalCaptureSession active = (LocalCaptureSession)get(controller, "localSession");
            assertEquals(saved.id(), active.id());
            assertFalse("no review is watched here, so nothing could ever settle it", active.captureGap());
            assertFalse(LocalCaptureSession.load(root, saved.id()).captureGap());
            assertNotNull("the next page is looked for", surface.pageReady);
            controller.finishReading(); barrier(controller);
            assertNotEquals("the double tap ends the capture", LocalCaptureSession.Phase.CAPTURE, active.phase());
        } finally { controller.close(); }
    }

    private static void waitForUpload(DocScanController controller) throws Exception {
        barrier(controller);
        ((ExecutorService)get(controller, "localNetwork")).submit(() -> {}).get(5, TimeUnit.SECONDS);
        barrier(controller);
    }

    private static byte[] uploadPart(RecordedRequest request, String name) {
        assertNotNull(request);
        String boundary = request.getHeader("Content-Type").split("boundary=", 2)[1];
        String body = request.getBody().clone().readString(StandardCharsets.ISO_8859_1);
        int header = body.indexOf("Content-Disposition: form-data; name=\"" + name + "\"");
        assertTrue("multipart field missing: " + name, header >= 0);
        int start = body.indexOf("\r\n\r\n", header) + 4;
        int end = body.indexOf("\r\n--" + boundary, start);
        assertTrue(end >= start);
        return body.substring(start, end).getBytes(StandardCharsets.ISO_8859_1);
    }

    private static final class Surface implements CaptureSurface {
        boolean qualityEnabled, sceneCurrent = true, futureObservedBeforeAlternative;
        long qualityView;
        int alternatives;
        NativeAlternative alternative;
        CountDownLatch qualitySampling, qualityRelease;
        volatile boolean qualityWaitExpired;
        public NativeScene nativeSelectionScene(CaptureProvenance source) {
            return !qualityEnabled ? null : new NativeScene("00000000-0000-0000-0000-000000000001",1,3,source.captureId,source.jpegSha256);
        }
        public boolean isNativeSelectionSceneCurrent(NativeScene scene) { return qualityEnabled && sceneCurrent; }
        public NativeImageQuality.Sample sampleNativeImage(byte[] jpeg, CaptureProvenance source) {
            if (qualitySampling != null) {
                qualitySampling.countDown();
                try { if (!qualityRelease.await(5,TimeUnit.SECONDS)) qualityWaitExpired = true; }
                catch (InterruptedException stopped) { Thread.currentThread().interrupt(); return null; }
            }
            return new NativeImageQuality.Sample(4032,3024,NativeImageQualityTest.page(jpeg[0] == 1,0));
        }
        public void requestNativeAlternative(NativeScene scene, NativeAlternative result) {
            alternatives++; alternative=result; futureObservedBeforeAlternative=future != null;
        }
        boolean futureEnabled;
        boolean deferFutureStop;
        FuturePageListener future;
        Runnable futureStopped;
        public boolean supportsFuturePages() { return futureEnabled; }
        public void observeFuturePages(int capacity, FuturePageListener listener) { future = listener; }
        public void stopFuturePages(Runnable idle) { if (deferFutureStop) futureStopped = idle; else idle.run(); }
        boolean visible;
        int photos;
        int pauses;
        boolean holdForPage;
        Runnable pageReady;
        PhotoStartResult photoStart = PhotoStartResult.STARTED;
        public void awaitNextPage(Runnable ready) { if (holdForPage) pageReady = ready; else ready.run(); }
        public void pausePreview() { pauses++; }
        public boolean supportsLocalCaptureReview() { return true; }
        public boolean isCaptureReviewVisible(long generation) { return visible && generation == (qualityEnabled ? qualityView : 1); }
        public PhotoStartResult takePhoto(int w, int h, int q) { photos++; return photoStart; }
        public long showHud(List<String> lines) { return 2; }
        public long showCaptureAiming(int page, boolean retake, boolean stable) { return 3; }
        boolean noReviewView; // the glasses could not decode the photo for display, or had no memory for it
        public long showCaptureReview(byte[] jpeg, int rotation, List<String> lines) {
            return noReviewView ? NO_VIEW_GENERATION : qualityEnabled ? ++qualityView : 1;
        }
        volatile CaptureInspectionFeedback.Notice inspectionNotice;
        final CountDownLatch inspectionShown = new CountDownLatch(1);
        public void showCaptureInspectionFeedback(CaptureInspectionFeedback.Notice notice,
                java.util.function.BooleanSupplier current) {
            if (notice == null) inspectionNotice = null;
            else if (current.getAsBoolean()) { inspectionNotice = notice; inspectionShown.countDown(); }
        }
        public void fenceCustomViewEpoch(long generation, String reason) { }
    }

    private static DocScanController waitingLocalController(Surface surface) throws Exception {
        DocScanController controller = new DocScanController(RuntimeEnvironment.getApplication(), surface, null,
                (state, lines, diagnostic) -> {}, new ClientIdentity("test", "test", "test"));
        controller.configureForLocalStart("http://phone:8000", "", 270); barrier(controller);
        return controller;
    }

    private static void captureObservedPage(DocScanController controller, Surface surface, ClockedWatchdog clock) throws Exception {
        surface.pageReady.run(); barrier(controller);
        assertEquals(RelayState.AIMING, controller.getState());
        controller.onCustomViewAvailable(3, "capture-aiming"); barrier(controller);
        assertEquals(RelayState.STABILIZING, controller.getState());
        controller.onCustomViewAvailable(3, "capture-stabilizing"); barrier(controller);
        clock.advanceBy(controller, 1500);
    }

    private static ClockedWatchdog installClockedWatchdog(DocScanController controller) throws Exception {
        ((ExecutorService)get(controller, "watchdog")).shutdownNow();
        ClockedWatchdog clock = new ClockedWatchdog();
        set(controller, "watchdog", clock);
        return clock;
    }

    /** Runs the real controller's delayed callbacks against the same clock as its deadlines. */
    private static final class ClockedWatchdog extends ScheduledThreadPoolExecutor {
        private final java.util.Map<ScheduledFuture<?>, Long> deadlines = new java.util.LinkedHashMap<>();
        ClockedWatchdog() { super(1); }
        @Override public synchronized ScheduledFuture<?> schedule(Runnable task, long delay, TimeUnit unit) {
            ScheduledFuture<?> future = super.schedule(task, 1, TimeUnit.DAYS);
            deadlines.put(future, android.os.SystemClock.elapsedRealtime() + unit.toMillis(delay));
            return future;
        }
        void advanceBy(DocScanController controller, long millis) throws Exception {
            org.robolectric.shadows.ShadowSystemClock.advanceBy(java.time.Duration.ofMillis(millis));
            java.util.List<Runnable> ready = new java.util.ArrayList<>();
            synchronized (this) {
                deadlines.entrySet().removeIf(entry -> {
                    if (entry.getValue() > android.os.SystemClock.elapsedRealtime()) return false;
                    ready.add((Runnable)entry.getKey());
                    return true;
                });
            }
            for (Runnable task : ready) task.run();
            barrier(controller);
        }
    }
    private static Object get(Object object, String name) throws Exception {
        Field field = object.getClass().getDeclaredField(name); field.setAccessible(true);
        return field.get(object);
    }
    private static void set(Object object, String name, Object value) throws Exception {
        Field field = object.getClass().getDeclaredField(name); field.setAccessible(true); field.set(object, value);
    }
    private static void call(Object object, String name, Class<?>[] types, Object... args) throws Exception {
        invoke(object, name, types, args);
    }
    private static Object invoke(Object object, String name, Class<?>[] types, Object... args) throws Exception {
        Method method = object.getClass().getDeclaredMethod(name, types); method.setAccessible(true);
        return ((ExecutorService) get(object, "serial")).submit(() -> {
            try { return method.invoke(object, args); } catch (Exception error) { throw new RuntimeException(error); }
        }).get(5, TimeUnit.SECONDS);
    }
    private static void barrier(Object object) throws Exception {
        ((ExecutorService) get(object, "serial")).submit(() -> {}).get(5, TimeUnit.SECONDS);
        ((ExecutorService) get(object, "serial")).submit(() -> {}).get(5, TimeUnit.SECONDS);
    }

    // AGENT_APPROVED=1: exercise real upload -> strict ACK -> diagnostic GET -> capture surface.
    @Test public void diagnosticFeedbackReadsAfterImageAckWithoutAnotherCapture() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses:one", 42));
        var savedRef = new java.util.concurrent.atomic.AtomicReference<LocalCaptureSession>();
        var ackBeforeRead = new java.util.concurrent.atomic.AtomicBoolean();
        try (MockWebServer server = feedbackServer(run.get(), null, null, savedRef, ackBeforeRead)) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] jpeg = {1,2,3};
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession"); savedRef.set(saved);
                commitVisible(controller, surface); uploadInspectionPages(controller, server);
                assertTrue("capture-bound diagnosis must reach the real surface", surface.inspectionShown.await(2, TimeUnit.SECONDS));
                assertEquals("P1 要確認", surface.inspectionNotice.text());
                assertTrue("diagnostic is independent of native ACK", ackBeforeRead.get());
                assertNull(saved.nextUnsent()); assertEquals(1, saved.pageCount()); assertEquals(1, surface.photos);
                assertEquals(RelayState.READING, controller.getState());
            } finally { controller.close(); }
        }
    }

    @Test public void lateDiagnosticCannotApplyToANewPhotoRetakeGenerationOrFinishedRun() throws Exception {
        for (String change : List.of("new_photo", "retake", "generation", "finish")) {
            Surface surface = new Surface(); surface.holdForPage = true;
            var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses:one", 42));
            CountDownLatch started = new CountDownLatch(1), release = new CountDownLatch(1);
            var savedRef = new java.util.concurrent.atomic.AtomicReference<LocalCaptureSession>();
            try (MockWebServer server = feedbackServer(run.get(), started, release, savedRef, new java.util.concurrent.atomic.AtomicBoolean())) {
                DocScanController controller = inspectionController(server, surface, run);
                try {
                    byte[] jpeg = {1,2,3};
                    issueInspectionPhoto(controller, 0, false); controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller);
                    LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession"); savedRef.set(saved);
                    commitVisible(controller, surface); uploadInspectionPages(controller, server);
                    assertTrue("read must not block upload/serial: " + change, started.await(2, TimeUnit.SECONDS));
                    assertNull(saved.nextUnsent());
                    if (change.equals("generation")) run.set(new CaptureInspectionOrigin.Context("glasses:one", 43));
                    else if (change.equals("finish")) call(controller, "finishLocalCaptureNow", new Class<?>[]{});
                    else issueInspectionPhoto(controller, change.equals("retake") ? 0 : 1, change.equals("retake"));
                    release.countDown();
                    assertFalse("old AI result must not reach later context: " + change, surface.inspectionShown.await(150, TimeUnit.MILLISECONDS));
                    assertNull(surface.inspectionNotice);
                    assertEquals(1, saved.pageCount());
                } finally { release.countDown(); controller.close(); }
            }
        }
    }

    private static MockWebServer feedbackServer(CaptureInspectionOrigin.Context context, CountDownLatch started,
            CountDownLatch release, java.util.concurrent.atomic.AtomicReference<LocalCaptureSession> saved,
            java.util.concurrent.atomic.AtomicBoolean ackBeforeRead) throws Exception {
        return feedbackServer(context, started, release, saved, ackBeforeRead, false);
    }

    private static MockWebServer feedbackServer(CaptureInspectionOrigin.Context context, CountDownLatch started,
            CountDownLatch release, java.util.concurrent.atomic.AtomicReference<LocalCaptureSession> saved,
            java.util.concurrent.atomic.AtomicBoolean ackBeforeRead, boolean malformedRegistration) throws Exception {
        MockWebServer server = new MockWebServer();
        var capture = new java.util.concurrent.atomic.AtomicReference<JSONObject>();
        server.setDispatcher(new Dispatcher() {
            @Override public MockResponse dispatch(RecordedRequest request) {
                try {
                    if ("/v1/documents".equals(request.getPath())) return new MockResponse().setBody("{\"document_id\":17}");
                    if ("/v1/documents/17/pages".equals(request.getPath())) {
                        JSONObject metadata = new JSONObject(new String(uploadPart(request, "capture_provenance"), StandardCharsets.UTF_8));
                        capture.set(metadata);
                        return new MockResponse().setBody(new JSONObject().put("document_id",17).put("page_index",metadata.getInt("page_index"))
                                .put("capture_provenance", metadata).put("canonical_image_sha256", "c".repeat(64))
                                .put("capture_inspection", DocScanApiCaptureTest.feedbackRegistration("queued")
                                        .put("inspection_id", malformedRegistration ? true : "a".repeat(64))).toString());
                    }
                    if (request.getPath().startsWith("/v1/capture-inspections/")) {
                        ackBeforeRead.set(saved.get().nextUnsent() == null);
                        if (started != null) started.countDown();
                        if (release != null) release.await(3, TimeUnit.SECONDS);
                        return new MockResponse().setBody(DocScanApiCaptureTest.feedbackReply(capture.get(), context, 17, "c".repeat(64), "issue").toString());
                    }
                    return new MockResponse().setResponseCode(404);
                } catch (Exception error) { return new MockResponse().setResponseCode(500); }
            }
        });
        server.start(); return server;
    }

    @Test public void malformedOptionalDiagnosticDoesNotUndoTheStrictImageAck() throws Exception {
        Surface surface = new Surface(); surface.holdForPage = true;
        var run = new java.util.concurrent.atomic.AtomicReference<>(new CaptureInspectionOrigin.Context("glasses:one", 42));
        var savedRef = new java.util.concurrent.atomic.AtomicReference<LocalCaptureSession>();
        try (MockWebServer server = feedbackServer(run.get(), null, null, savedRef, new java.util.concurrent.atomic.AtomicBoolean(), true)) {
            DocScanController controller = inspectionController(server, surface, run);
            try {
                byte[] jpeg = {1,2,3};
                issueInspectionPhoto(controller, 0, false); controller.onPhoto(jpeg, nativeSource(jpeg, 100)); barrier(controller);
                LocalCaptureSession saved = (LocalCaptureSession)get(controller, "localSession"); savedRef.set(saved);
                commitVisible(controller, surface); uploadInspectionPages(controller, server);
                assertNull(saved.nextUnsent()); assertEquals(1, saved.pageCount());
                assertFalse(surface.inspectionShown.await(100, TimeUnit.MILLISECONDS));
                assertEquals(1, surface.photos); assertEquals(RelayState.READING, controller.getState());
            } finally { controller.close(); }
        }
    }
}
