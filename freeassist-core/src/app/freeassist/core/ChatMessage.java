package app.freeassist.core;

/** One message in an OpenAI-style chat request. */
public final class ChatMessage {
    public final String role;     // "system" | "user" | "assistant"
    public final String content;
    public ChatMessage(String role, String content) { this.role = role; this.content = content; }
}
