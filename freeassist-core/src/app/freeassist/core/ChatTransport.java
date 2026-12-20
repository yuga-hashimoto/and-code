package app.freeassist.core;

import java.util.List;

/** Sends one chat request to one account. Implemented over HTTP, or faked in tests. */
public interface ChatTransport {
    final class Response {
        public final int status;           // HTTP status, or 0 for a network failure
        public final Long retryAfterSecs;  // from Retry-After, or null
        public final String content;       // assistant text when status is 2xx
        public final String error;         // short error text otherwise (never contains the key)
        public Response(int status, Long retryAfterSecs, String content, String error) {
            this.status = status; this.retryAfterSecs = retryAfterSecs;
            this.content = content; this.error = error;
        }
        public boolean ok() { return status >= 200 && status < 300; }
    }

    Response send(ProviderAccount account, String apiKey, List<ChatMessage> messages);
}
