package app.freeassist.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Everything the context manager knows about a project. Persist it (Room/SQLite or files). */
public final class ProjectContext {
    public enum TaskStatus { TODO, IN_PROGRESS, DONE }

    public static final class Task {
        public final String title;
        public TaskStatus status;
        public Task(String title, TaskStatus status) { this.title = title; this.status = status; }
    }

    public static final class Message {
        public final String role;      // "user" | "assistant"
        public final String provider;  // which account answered, "" for user
        public final String content;
        public Message(String role, String provider, String content) {
            this.role = role; this.provider = provider; this.content = content;
        }
    }

    public String projectName = "";
    public String summary = "";        // rolling project summary (PROJECT_STATE.md)
    public String architecture = "";   // ARCHITECTURE.md
    public String currentTask = "";
    /** How many of `messages` are already reflected in summary/architecture/decisions/tasks. */
    public int summarizedMessageCount = 0;
    public final List<String> nextSteps = new ArrayList<String>();
    public final List<String> decisions = new ArrayList<String>();   // DECISIONS.md entries
    public final List<Task> tasks = new ArrayList<Task>();
    public final List<Message> messages = new ArrayList<Message>();
    /** Relevant files, path -> content, in priority order. */
    public final Map<String, String> files = new LinkedHashMap<String, String>();

    public void addMessage(String role, String provider, String content) {
        messages.add(new Message(role, provider, content));
    }
    public void addDecision(String decision) { decisions.add(decision); }
    public void addTask(String title, TaskStatus status) { tasks.add(new Task(title, status)); }
    public void putFile(String path, String content) { files.put(path, content); }
}
