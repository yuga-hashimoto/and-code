package app.freeassist.core;

import java.util.*;

/** Applies unified diffs to an in-memory map of path -> content. All or nothing; the input map is never modified. */
public final class PatchApplier {
    public static final class PatchException extends Exception {
        public PatchException(String message) { super(message); }
    }

    /** before/after hold only the touched files; a null value means "file does not exist". */
    public static final class Result {
        public final Map<String, String> before = new LinkedHashMap<>();
        public final Map<String, String> after = new LinkedHashMap<>();
        public void applyTo(Map<String, String> files) { write(files, after); }
        /** Restores the snapshot (also discards later edits to the same files). */
        public void undo(Map<String, String> files) { write(files, before); }
        private static void write(Map<String, String> files, Map<String, String> values) {
            values.forEach((path, text) -> {
                if (text == null) files.remove(path); else files.put(path, text);
            });
        }
    }

    /** Computes the change for preview; call Result.applyTo to commit it. */
    public static Result preview(Map<String, String> files, String diff) throws PatchException {
        String[] d = diff.replace("\r\n", "\n").split("\n", -1);
        Result result = new Result();
        int i = 0;
        while (i < d.length) {
            if (!isHeader(d, i)) { i++; continue; }
            String from = path(d[i]), to = path(d[i + 1]);
            i += 2;
            if (from == null && to == null) throw new PatchException("Both paths are /dev/null");
            String path = to != null ? to : from;
            check(path);
            if (from != null && to != null && !from.equals(to)) throw new PatchException("Renames are not supported: " + path);
            String old = result.after.containsKey(path) ? result.after.get(path) : files.get(path);
            if (from == null && old != null) throw new PatchException("File already exists: " + path);
            if (from != null && old == null) throw new PatchException("File not found: " + path);

            List<String> lines = old == null || old.isEmpty() ? new ArrayList<>()
                    : new ArrayList<>(Arrays.asList(old.split("\n", -1)));
            boolean newline = old == null || old.isEmpty() || old.endsWith("\n");
            if (!lines.isEmpty() && newline) lines.remove(lines.size() - 1);

            int searchFrom = 0, hunks = 0;
            while (i < d.length && d[i].startsWith("@@")) {
                int[] h = header(d[i++]); // oldStart, oldCount, newCount
                List<String> remove = new ArrayList<>(), add = new ArrayList<>();
                int oldLeft = h[1], newLeft = h[2];
                char last = ' ';
                while (oldLeft > 0 || newLeft > 0) {
                    if (i >= d.length) throw new PatchException("Truncated hunk in " + path);
                    String line = d[i++];
                    if (line.startsWith("\\")) { newline = last == '-'; continue; }
                    char kind = line.isEmpty() ? ' ' : line.charAt(0);
                    String text = line.isEmpty() ? "" : line.substring(1);
                    if (kind != ' ' && kind != '+' && kind != '-') throw new PatchException("Bad hunk line in " + path);
                    if (kind != '+') { remove.add(text); oldLeft--; }
                    if (kind != '-') { add.add(text); newLeft--; }
                    last = kind;
                }
                if (oldLeft < 0 || newLeft < 0) throw new PatchException("Wrong hunk line counts in " + path);
                if (i < d.length && d[i].startsWith("\\")) {
                    i++;
                    newline = last == '-';
                }
                int expected = h[1] == 0 ? h[0] : h[0] - 1;
                int at = locate(lines, remove, expected, searchFrom);
                if (at < 0) throw new PatchException("Hunk " + (hunks + 1) + " does not match " + path);
                lines.subList(at, at + remove.size()).clear();
                lines.addAll(at, add);
                searchFrom = at + add.size();
                hunks++;
            }
            if (hunks == 0) throw new PatchException("No hunks for " + path);
            if (to == null && !lines.isEmpty()) throw new PatchException("Delete leaves content: " + path);
            if (!result.before.containsKey(path)) result.before.put(path, files.get(path));
            String text = String.join("\n", lines) + (newline && !lines.isEmpty() ? "\n" : "");
            result.after.put(path, to == null ? null : text);
        }
        if (result.after.isEmpty()) throw new PatchException("No file changes found");
        return result;
    }

    private static boolean isHeader(String[] d, int i) {
        return d[i].startsWith("--- ") && i + 1 < d.length && d[i + 1].startsWith("+++ ");
    }

    private static String path(String line) {
        String p = line.substring(4).split("\t", 2)[0].trim();
        if (p.equals("/dev/null")) return null;
        return p.startsWith("a/") || p.startsWith("b/") ? p.substring(2) : p;
    }

    private static void check(String path) throws PatchException {
        if (path.isEmpty() || path.startsWith("/") || path.contains("\\")
                || Arrays.asList(path.split("/")).contains(".."))
            throw new PatchException("Unsafe path: " + path);
    }

    private static int[] header(String line) throws PatchException {
        var m = java.util.regex.Pattern
                .compile("@@ -(\\d{1,7})(?:,(\\d{1,7}))? \\+\\d{1,7}(?:,(\\d{1,7}))? @@.*").matcher(line);
        if (!m.matches()) throw new PatchException("Bad hunk header: " + line);
        return new int[] { Integer.parseInt(m.group(1)),
                m.group(2) == null ? 1 : Integer.parseInt(m.group(2)),
                m.group(3) == null ? 1 : Integer.parseInt(m.group(3)) };
    }

    /** Exact match nearest to the expected line, because models often get line numbers wrong. */
    private static int locate(List<String> lines, List<String> block, int expected, int min) {
        if (block.isEmpty()) return expected >= min && expected <= lines.size() ? expected : -1;
        int best = -1;
        for (int at = min; at + block.size() <= lines.size(); at++) {
            if (lines.subList(at, at + block.size()).equals(block)
                    && (best < 0 || Math.abs(at - expected) < Math.abs(best - expected))) best = at;
        }
        return best;
    }
}
