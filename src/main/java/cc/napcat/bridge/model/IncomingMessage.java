package cc.napcat.bridge.model;

public record IncomingMessage(
        String kind,        // "private" | "group"
        long userId,
        Long groupId,
        long selfId,
        String nickname,
        String card,
        String text,
        boolean mentionsSelf,
        Long messageId
) {
    public String convKey() {
        return kind.equals("private") ? "private:" + userId : "group:" + groupId;
    }

    public String senderName() {
        if (card != null && !card.isEmpty()) {
            return card;
        }
        if (nickname != null && !nickname.isEmpty()) {
            return nickname;
        }
        return Long.toString(userId);
    }

    public long replyTarget() {
        return kind.equals("private") ? userId : (groupId == null ? 0L : groupId);
    }
}
