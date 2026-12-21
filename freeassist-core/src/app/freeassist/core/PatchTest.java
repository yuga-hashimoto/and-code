package app.freeassist.core;

import java.util.*;

public final class PatchTest {
    static int checks;
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }
    static void fails(Map<String, String> f, String diff, String name) {
        try { PatchApplier.preview(f, diff); } catch (PatchApplier.PatchException e) { checks++; return; }
        throw new AssertionError(name);
    }

    public static void main(String[] args) throws Exception {
        Map<String, String> f = new HashMap<>(Map.of("a.txt", "one\ntwo\nthree\n"));
        Map<String, String> original = new HashMap<>(f);
        var r = PatchApplier.preview(f, "--- a/a.txt\n+++ b/a.txt\n@@ -1,3 +1,3 @@\n one\n-two\n+2\n three\n");
        check(f.equals(original), "preview does not modify");
        r.applyTo(f);
        check(f.get("a.txt").equals("one\n2\nthree\n"), "edit");
        r.undo(f);
        check(f.equals(original), "undo");

        r = PatchApplier.preview(f, "--- a/a.txt\n+++ b/a.txt\n@@ -40 +40 @@\n-three\n+3\n");
        check(r.after.get("a.txt").equals("one\ntwo\n3\n"), "wrong line number");

        r = PatchApplier.preview(f, "--- /dev/null\n+++ b/n/new.txt\n@@ -0,0 +1 @@\n+hi\n");
        r.applyTo(f);
        check(f.get("n/new.txt").equals("hi\n"), "create");
        r.undo(f);
        check(f.equals(original), "undo create");

        r = PatchApplier.preview(f, "--- a/a.txt\n+++ /dev/null\n@@ -1,3 +0,0 @@\n-one\n-two\n-three\n");
        r.applyTo(f);
        check(!f.containsKey("a.txt"), "delete");
        r.undo(f);
        check(f.equals(original), "undo delete");

        r = PatchApplier.preview(f, "--- a/a.txt\n+++ b/a.txt\n@@ -3 +3 @@\n-three\n+3\n\\ No newline at end of file\n");
        check(r.after.get("a.txt").equals("one\ntwo\n3"), "removes final newline");

        r = PatchApplier.preview(Map.of("b.txt", "x"),
                "--- a/b.txt\n+++ b/b.txt\n@@ -1 +1 @@\n-x\n\\ No newline at end of file\n+y\n");
        check(r.after.get("b.txt").equals("y\n"), "adds final newline");

        fails(f, "--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-nope\n+x\n", "mismatch");
        fails(f, "--- /dev/null\n+++ b/../x\n@@ -0,0 +1 @@\n+x\n", "traversal");
        fails(f, "--- a/a.txt\n+++ b/a.txt\n@@ -1,2 +1,2 @@\n one\n", "truncated");
        fails(f, "no diff here", "no diff");
        fails(f, "--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-one\n+1\n--- a/missing\n+++ b/missing\n@@ -1 +1 @@\n-a\n+b\n", "all or nothing");
        check(f.equals(original), "unchanged after failures");
        System.out.println(checks + " checks passed");
    }
}
