package io.github.shellmind;

import org.json.JSONObject;

/** Receipt for a single desktop request. Delivery, acknowledgement and task completion are distinct. */
public final class MobileDeliveryReceipt {
    public final String deliveryId;
    public final String deliveryStatus;
    public final String ackStatus;
    public final String wakeState;
    public final String wakeReason;
    public final boolean queued;
    public final String validationError;
    private final String wakeDetail;

    private static String field(JSONObject obj, String name) {
        return obj == null || obj.isNull(name) ? "" : obj.optString(name, "").trim();
    }

    public MobileDeliveryReceipt(JSONObject frame, String expectedHost, String expectedSession) {
        JSONObject data = frame != null ? frame.optJSONObject("data") : null;
        JSONObject wake = frame != null ? frame.optJSONObject("wake") : null;
        if (wake == null && data != null) wake = data.optJSONObject("wake");
        String id = field(frame, "deliveryId");
        deliveryId = id.isEmpty() ? field(data, "deliveryId") : id;
        deliveryStatus = field(frame, "deliveryStatus");
        ackStatus = field(frame, "ackStatus");
        wakeState = field(wake, "state");
        wakeReason = field(wake, "reason");
        wakeDetail = field(wake, "detail");
        queued = deliveryStatus.startsWith("queued_") || (frame != null && frame.optBoolean("queued", false));
        String host = field(frame, "hostId");
        String sid = field(frame, "sessionId");
        if (sid.isEmpty()) sid = field(frame, "conversationId");
        boolean targeted = expectedSession != null && !expectedSession.trim().isEmpty();
        boolean explicitHost = expectedHost != null && !expectedHost.isEmpty() && !"auto".equals(expectedHost);
        boolean mismatch = targeted && (!expectedSession.equals(sid) || (explicitHost && !expectedHost.equals(host))
                || deliveryStatus.startsWith("created_") || field(frame, "conversationId").length() > 0
                && !expectedSession.equals(field(frame, "conversationId")));
        validationError = mismatch ? "电脑回执与所选对话不符，结果待核对，未自动重发。" : "";
    }

    public String displayText(String reply) {
        if (!validationError.isEmpty()) return validationError;
        if (!queued) return reply == null ? "" : reply.trim();
        String ref = deliveryId.isEmpty() ? "" : " 投递号 " + deliveryId;
        if ("acknowledged".equals(ackStatus)) return "原对话已签收，任务结果待核对。" + ref;
        if ("queued_timeline".equals(deliveryStatus)) return "已记入电脑共享时间线，尚无助手签收。" + ref;
        if (!wakeDetail.isEmpty()) return "已排队。" + wakeDetail + ref;
        if ("accepted".equals(wakeState)) return "已排队，后台已接受提醒请求，等待原对话签收。" + ref;
        if ("unknown".equals(wakeState)) return "已排队，后台提醒结果待核对，未自动重发。" + ref;
        return "已排队，尚无签收或执行结果。" + ref;
    }
}
