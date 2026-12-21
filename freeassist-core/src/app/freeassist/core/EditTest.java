package app.freeassist.core;

public final class EditTest {
    static int checks;
    static void check(boolean ok, String name) {
        if (!ok) throw new AssertionError(name);
        checks++;
    }

    public static void main(String[] args) throws Exception {
        ProjectContext c = new ProjectContext();
        c.putFile("a.txt", "one\n");
        ChatSession s = new ChatSession(c, null, null, null);
        String reply = "Here:\n```diff\n--- a/a.txt\n+++ b/a.txt\n@@ -1 +1 @@\n-one\n+two\n```\nDone.";
        PatchApplier.Result edit = s.previewEdit(reply);
        check(c.files.get("a.txt").equals("one\n"), "preview only");
        s.applyEdit(edit);
        check(c.files.get("a.txt").equals("two\n"), "apply");
        check(s.undoEdit() && c.files.get("a.txt").equals("one\n"), "undo");
        check(!s.undoEdit(), "one undo step");
        c.putFile("a.txt", "changed\n");
        try { s.applyEdit(edit); throw new AssertionError("stale"); }
        catch (PatchApplier.PatchException e) { checks++; }
        check(c.files.get("a.txt").equals("changed\n"), "stale edit not applied");
        System.out.println(checks + " checks passed");
    }
}
