package app.freeassist.core;

/** Plain-Java checks, no test framework needed: `java -cp out app.freeassist.core.SelfTest`. */
public final class SelfTest {
    static int failures = 0;
    static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
        if (!ok) failures++;
    }

    public static void main(String[] args) {
        final long[] now = { 1_000_000L };
        ProviderRouter r = new ProviderRouter(new ProviderRouter.Clock() {
            public long nowMs() { return now[0]; }
        });
        ProviderAccount a = new ProviderAccount("a", "groq", "https://api.groq.com/openai/v1", "m1", 8000, false);
        ProviderAccount b = new ProviderAccount("b", "gemini", "https://example/v1", "m2", 100000, false);
        ProviderAccount p = new ProviderAccount("p", "claude-api", "https://example/v1", "m3", 200000, true);
        r.add(a); r.add(b); r.add(p);

        check(r.pick() == a, "picks first account in user's order");

        r.report(a, 429, 120L);
        check(r.pick() == b, "fails over to next account after 429");
        check(a.state(now[0]) == ProviderAccount.State.COOLING_DOWN, "limited account is cooling down");
        check(a.cooldownUntilMs() == now[0] + 120_000L, "honours Retry-After");

        now[0] += 119_000L;
        check(r.pick() == b, "limited account is NOT reused before its reset");
        now[0] += 2_000L;
        check(r.pick() == a, "limited account is used again after its reset");

        r.report(a, 200, null);   // reset the consecutive-limit counter first
        r.report(a, 429, null);
        long first = a.cooldownUntilMs() - now[0];
        now[0] = a.cooldownUntilMs();
        r.report(a, 429, null);
        long second = a.cooldownUntilMs() - now[0];
        check(first == 60_000L && second == 120_000L, "exponential backoff without Retry-After");

        r.report(a, 200, null);
        r.report(b, 429, 600L);
        now[0] = a.cooldownUntilMs();
        check(r.pick() == a, "success resets the backoff counter");
        r.report(a, 429, 600L);
        check(r.pick() == null, "paid account is never used unless allowed");
        r.setAllowPaid(true);
        check(r.pick() == p, "paid account used only after explicit opt-in");
        r.setAllowPaid(false);

        r.report(a, 401, null);
        check(a.state(now[0]) == ProviderAccount.State.INVALID_KEY, "401 marks the key invalid");

        long ready = r.earliestReadyMs();
        check(ready == b.cooldownUntilMs(), "reports when the next account becomes ready");

        // Handover
        ProjectContext c = new ProjectContext();
        c.projectName = "demo";
        c.summary = "Notes app with login screen.";
        c.architecture = "MVVM, Room database.";
        c.currentTask = "Add password reset.";
        c.nextSteps.add("Write ViewModel");
        c.addDecision("Use Room, not raw SQLite");
        c.addTask("Login screen", ProjectContext.TaskStatus.DONE);
        c.addTask("Password reset", ProjectContext.TaskStatus.IN_PROGRESS);
        c.putFile("Login.kt", "class Login {}");
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 20000; i++) big.append("x");
        c.putFile("Huge.kt", big.toString());
        for (int i = 0; i < 50; i++) c.addMessage(i % 2 == 0 ? "user" : "assistant", i % 2 == 0 ? "" : "groq", "message " + i);

        HandoverBuilder.Result big1 = HandoverBuilder.build(c, 100_000, 4_000);
        check(big1.prompt.contains("Add password reset.") && big1.prompt.contains("Huge.kt"), "large window includes everything");
        check(big1.omitted.isEmpty(), "nothing omitted when it fits");

        HandoverBuilder.Result small = HandoverBuilder.build(c, 1_000, 200);
        check(small.estimatedTokens <= 1_000, "prompt stays within target window");
        check(small.prompt.contains("Add password reset."), "current task always kept");
        check(!small.prompt.contains("xxxxxxxxxx"), "oversized file is not stuffed in");
        check(small.omitted.contains("File: Huge.kt"), "omitted items are reported");
        check(small.prompt.contains("Left out"), "prompt tells the new model what was left out");
        check(small.prompt.contains("message 49"), "newest messages kept");
        check(small.prompt.indexOf("Current task") < small.prompt.indexOf("Architecture"), "sections in display order");

        System.out.println(failures == 0 ? "\nALL PASSED" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
