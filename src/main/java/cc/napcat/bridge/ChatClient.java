package cc.napcat.bridge;

@FunctionalInterface
public interface ChatClient {
    record Result(boolean ok, String text, String sessionId, boolean resumeFailed) {
    }

    Result run(String prompt, String sessionId);
}
