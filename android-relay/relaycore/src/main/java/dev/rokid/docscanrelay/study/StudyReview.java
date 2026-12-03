package dev.rokid.docscanrelay.study;

import android.util.JsonWriter;
import java.io.IOException;
import java.math.BigDecimal;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONException;
import org.json.JSONObject;

/** Optional post-exercise material. The canonical answer always comes from the AnswerItem. */
public final class StudyReview {
    private final JSONObject data;
    private final JSONObject examples;
    final String summary;
    final long target;

    private StudyReview(JSONObject data, JSONObject examples, String summary) {
        this.data = data;
        this.examples = examples;
        this.summary = summary;
        this.target = data.optLong("target_percent");
    }

    public static boolean supportsTarget(long percent) { return percent == 100 || percent == 90 || percent == 70; }

    static StudyReview unavailable(long target, String reason) throws JSONException {
        JSONObject data = new JSONObject().put("target_percent", target).put("status", "unavailable").put("reason", reason);
        return new StudyReview(data, null, "目標得点率 " + target + "%\n" + reason);
    }

    static StudyReview parse(JSONObject data, Set<String> questionIds) throws JSONException {
        long target = AnswerBundle.number(data, "target_percent");
        if (!supportsTarget(target)) throw new JSONException("invalid study target");
        String heading = "目標得点率 " + target + "%";
        String status = AnswerBundle.string(data, "status");
        if (status.equals("pending") || status.equals("unavailable")) {
            return new StudyReview(data, null, heading + "\n" + AnswerBundle.string(data, "reason"));
        }
        if (!status.equals("ready")) throw new JSONException("invalid study review status");
        BigDecimal points = number(data, "earned_points");
        BigDecimal max = number(data, "max_points");
        BigDecimal percent = number(data, "result_percent");
        if (max.signum() <= 0 || points.compareTo(max) > 0 || percent.compareTo(BigDecimal.valueOf(100)) > 0
                || !(data.get("estimated") instanceof Boolean)) throw new JSONException("invalid study score");
        JSONObject examples = data.getJSONObject("examples");
        if (target == 100 && examples.length() != 0) throw new JSONException("unexpected mistake at full score");
        Iterator<String> keys = examples.keys();
        while (keys.hasNext()) {
            String key = keys.next();
            if (!questionIds.contains(key)) throw new JSONException("unknown study question");
            JSONObject example = examples.getJSONObject(key);
            for (String field : List.of("answer", "cause", "knowledge", "prevention")) {
                if (AnswerBundle.string(example, field).trim().isEmpty()) throw new JSONException("incomplete mistake example");
            }
        }
        String summary = heading + "\n結果 " + percent.toPlainString() + "%\n予想得点 " + points.toPlainString()
                + " / " + max.toPlainString() + "点" + (data.getBoolean("estimated") ? "（推定）" : "");
        return new StudyReview(data, examples, summary);
    }

    private static BigDecimal number(JSONObject data, String key) throws JSONException {
        Object value = data.get(key);
        if (!(value instanceof Number) || !Double.isFinite(((Number)value).doubleValue()))
            throw new JSONException("invalid study points");
        BigDecimal number = new BigDecimal(value.toString()).stripTrailingZeros();
        if (number.signum() < 0) throw new JSONException("negative study points");
        return number;
    }

    boolean hasExample(String questionId) { return examples != null && examples.has(questionId); }

    String detail(String questionId) {
        JSONObject example = examples.optJSONObject(questionId);
        return "誤答例　" + example.optString("answer") + "\n原因　" + example.optString("cause")
                + "\n関連知識　" + example.optString("knowledge") + "\n防ぎ方　" + example.optString("prevention");
    }

    void write(JsonWriter writer) throws IOException, JSONException { AnswerJson.writeValue(writer, data); }
}
