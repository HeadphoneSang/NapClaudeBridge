package cc.napcat.bridge.messenger;

/**
 * 回复消息的出口。实现：HttpMessenger（NapCat HTTP 服务器）、WebSocketMessenger（NapCat WebSocket 服务器）。
 */
public interface Messenger {

    /**
     * 发送一条文本消息。
     *
     * @param kind     "private" 或 "group"
     * @param targetId 私聊为 QQ 号，群聊为群号
     * @param text     消息文本
     * @return 是否发送成功
     */
    boolean sendText(String kind, long targetId, String text);
}
