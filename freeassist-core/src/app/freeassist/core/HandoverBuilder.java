package app.freeassist.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Builds the text a new AI session receives so it can continue the work.
 * Sized to the TARGET model's context window. Nothing is dropped silently: whatever does not
 * fit is listed in {@link Result#omitted}, and the prompt itself says what was left out.
 */
public final class HandoverBuilder {

    public static final class Result {
        public final String prompt;
        public final List<String> omitted;
        public final int estimatedTokens;
        Result(String prompt, List<String> omitted, int estimatedTokens) {
            this.prompt = prompt; this.omitted = omitted; this.estimatedTokens = estimatedTokens;
        }
    }

    private static final class Section {
        final int order;      // position in the final prompt
        final int priority;   // lower = more important, included first
        final String title;
        final String body;
        Section(int order, int priority, String title, String body) {
            this.order = order; this.priority = priority; this.title = title; this.body = body;
        }
        String render() { return "## " + title + "\n" + body + "\n\n"; }
    }

    /** Rough estimate: ~4 characters per token. Real tokenizers differ, so keep a margin. */
    public static int estimateTokens(String s) { return (s.length() + 3) / 4; }

    public static Result build(ProjectContext c, int targetWindowTokens, int reserveForReplyTokens) {
        int budget = Math.max(0, targetWindowTokens - reserveForReplyTokens);
        List<String> omitted = new ArrayList<String>();
        List<Section> chosen = new ArrayList<Section>();
        int used = 0;

        // Fixed header: always included.
        String header = "You are taking over an in-progress coding project from another AI session. "
                + "Continue the work using the context below. Do not ask the user to re-explain the project. "
                + "If something you need is listed under 'Left out', ask for that specific item only.\n\n"
                + "Project: " + c.projectName + "\n\n";
        used += estimateTokens(header);

        List<Section> candidates = new ArrayList<Section>();
        candidates.add(new Section(1, 1, "Current task", c.currentTask + nextStepsText(c)));
        candidates.add(new Section(2, 2, "Project summary", c.summary));
        candidates.add(new Section(3, 3, "Tasks", tasksText(c)));
        candidates.add(new Section(4, 4, "Decisions made", listText(c.decisions)));
        candidates.add(new Section(5, 5, "Architecture", c.architecture));

        int prio = 10;
        int fileOrder = 6;
        for (Map.Entry<String, String> f : c.files.entrySet()) {
            candidates.add(new Section(fileOrder, prio++, "File: " + f.getKey(),
                    "```\n" + f.getValue() + "\n```"));
        }

        // Pick sections in priority order while they fit.
        Collections.sort(candidates, new Comparator<Section>() {
            public int compare(Section a, Section b) { return a.priority - b.priority; }
        });
        for (Section s : candidates) {
            if (s.body.trim().isEmpty()) continue;
            int cost = estimateTokens(s.render());
            if (used + cost <= budget) {
                chosen.add(s);
                used += cost;
            } else {
                omitted.add(s.title);
            }
        }

        // Messages: newest first, as many as still fit, then restore chronological order.
        int reservedForNotes = 200;
        List<ProjectContext.Message> keep = new ArrayList<ProjectContext.Message>();
        int skipped = 0;
        for (int i = c.messages.size() - 1; i >= 0; i--) {
            ProjectContext.Message m = c.messages.get(i);
            int cost = estimateTokens(messageText(m));
            if (used + cost + reservedForNotes <= budget) {
                keep.add(m);
                used += cost;
            } else {
                skipped = i + 1;   // this message and all older ones are dropped
                break;
            }
        }
        Collections.reverse(keep);
        if (skipped > 0) omitted.add(skipped + " older messages (see Project summary)");

        // Render in display order.
        Collections.sort(chosen, new Comparator<Section>() {
            public int compare(Section a, Section b) { return a.order - b.order; }
        });
        StringBuilder sb = new StringBuilder(header);
        for (Section s : chosen) sb.append(s.render());
        if (!keep.isEmpty()) {
            sb.append("## Recent conversation\n");
            for (ProjectContext.Message m : keep) sb.append(messageText(m));
            sb.append("\n");
        }
        if (!omitted.isEmpty()) {
            sb.append("## Left out (did not fit this model's context window)\n");
            for (String o : omitted) sb.append("- ").append(o).append("\n");
        }
        String prompt = sb.toString();
        return new Result(prompt, omitted, estimateTokens(prompt));
    }

    private static String messageText(ProjectContext.Message m) {
        String who = m.provider.isEmpty() ? m.role : m.role + " (" + m.provider + ")";
        return who + ": " + m.content + "\n";
    }

    private static String nextStepsText(ProjectContext c) {
        if (c.nextSteps.isEmpty()) return "";
        return "\n\nNext steps:\n" + listText(c.nextSteps);
    }

    private static String listText(List<String> items) {
        StringBuilder sb = new StringBuilder();
        for (String s : items) sb.append("- ").append(s).append("\n");
        return sb.toString().trim();
    }

    private static String tasksText(ProjectContext c) {
        StringBuilder sb = new StringBuilder();
        for (ProjectContext.Task t : c.tasks) {
            sb.append("- [").append(t.status).append("] ").append(t.title).append("\n");
        }
        return sb.toString().trim();
    }
}
