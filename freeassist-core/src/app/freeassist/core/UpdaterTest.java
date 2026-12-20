package app.freeassist.core;

import java.util.ArrayList;
import java.util.List;

/** Checks for ContextUpdater (no network). */
public final class UpdaterTest {
    static int failures = 0;
    static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
        if (!ok) failures++;
    }

    static final class Fake implements ChatTransport {
        final List<Response> queue = new ArrayList<Response>();
        final List<String> userPrompts = new ArrayList<String>();
        public Response send(ProviderAccount a, String key, List<ChatMessage> msgs) {
            userPrompts.add(msgs.get(1).content);
            return queue.isEmpty() ? new Response(500, null, "", "empty") : queue.remove(0);
        }
    }

    static ProjectContext sample() {
        ProjectContext c = new ProjectContext();
        c.projectName = "demo";
        c.summary = "Old summary.";
        c.architecture = "Old architecture.";
        c.currentTask = "Old task";
        c.decisions.add("Use Room");
        c.addTask("Login", ProjectContext.TaskStatus.TODO);
        for (int i = 0; i < 6; i++) c.addMessage(i % 2 == 0 ? "user" : "assistant", i % 2 == 0 ? "" : "a", "msg " + i);
        return c;
    }

    public static void main(String[] args) {
        final long[] now = { 1_000L };
        ProviderRouter router = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        ProviderAccount a = new ProviderAccount("a", "p", "u", "m", 50_000, false);
        ProviderAccount b = new ProviderAccount("b", "p", "u", "m", 50_000, false);
        router.add(a); router.add(b);
        KeyProvider keys = new KeyProvider() { public String keyFor(String id) { return "k"; } };

        String good = "Here you go:\n```json\n{\"summary\":\"New summary\",\"architecture\":\"MVVM\","
                + "\"currentTask\":\"Add reset\",\"nextSteps\":[\"Write VM\",\"Add test\"],"
                + "\"decisions_add\":[\"Use Hilt because it is standard\",\"Use Room\"],"
                + "\"tasks\":[{\"title\":\"Login\",\"status\":\"DONE\"},{\"title\":\"Reset\",\"status\":\"IN_PROGRESS\"}]}\n```";

        // threshold
        Fake f = new Fake();
        ContextUpdater u = new ContextUpdater(router, f, keys);
        ProjectContext c = sample();
        check(!u.updateIfNeeded(c, 10).updated && f.userPrompts.isEmpty(), "below threshold: no request is made");

        // success
        f.queue.add(new ChatTransport.Response(200, null, good, ""));
        ContextUpdater.Outcome o = u.updateIfNeeded(c, 4);
        check(o.updated && c.summary.equals("New summary") && c.currentTask.equals("Add reset"), "valid answer (inside code fence) updates memory");
        check(c.decisions.size() == 2 && c.decisions.contains("Use Hilt because it is standard"), "new decision added, duplicate not repeated");
        check(c.tasks.size() == 2 && c.tasks.get(0).status == ProjectContext.TaskStatus.DONE, "task list updated");
        check(c.nextSteps.size() == 2, "next steps updated");
        check(c.summarizedMessageCount == 6 && o.pendingAfter == 0, "messages marked as summarised only after success");
        check(f.userPrompts.get(0).contains("Old summary.") && f.userPrompts.get(0).contains("msg 5"), "request contains current memory and new messages");

        // nothing new
        check(!u.update(c).updated && f.userPrompts.size() == 1, "nothing new: no request is made");

        // garbage answer leaves memory untouched, counter unchanged
        ProjectContext c2 = sample();
        f.queue.add(new ChatTransport.Response(200, null, "Sorry, I cannot do that.", ""));
        f.queue.add(new ChatTransport.Response(200, null, "{\"summary\": ", ""));
        ContextUpdater.Outcome o2 = u.update(c2);
        check(!o2.updated && c2.summary.equals("Old summary.") && c2.summarizedMessageCount == 0, "unusable answers never change memory or counter");

        // empty fields never blank memory
        ProjectContext c3 = sample();
        Fake f3 = new Fake();
        f3.queue.add(new ChatTransport.Response(200, null, "{\"summary\":\"  \",\"architecture\":\"\",\"nextSteps\":[],\"tasks\":[]}", ""));
        ContextUpdater.Outcome o3 = new ContextUpdater(router, f3, keys).update(c3);
        check(o3.updated && c3.summary.equals("Old summary.") && c3.architecture.equals("Old architecture.") && c3.tasks.size() == 1, "empty values do not blank existing memory");

        // limit on first account -> second account does the update
        ProviderRouter r4 = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        ProviderAccount a4 = new ProviderAccount("a", "p", "u", "m", 50_000, false);
        ProviderAccount b4 = new ProviderAccount("b", "p", "u", "m", 50_000, false);
        r4.add(a4); r4.add(b4);
        Fake f4 = new Fake();
        f4.queue.add(new ChatTransport.Response(429, 600L, "", "limit"));
        f4.queue.add(new ChatTransport.Response(200, null, good, ""));
        ProjectContext c4 = sample();
        ContextUpdater.Outcome o4 = new ContextUpdater(r4, f4, keys).update(c4);
        check(o4.updated && o4.account == b4 && a4.state(now[0]) == ProviderAccount.State.COOLING_DOWN, "rate-limited account is skipped, next one updates memory");

        // no account at all
        ProviderRouter r5 = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        ContextUpdater.Outcome o5 = new ContextUpdater(r5, new Fake(), keys).update(sample());
        check(!o5.updated && o5.pendingAfter == 6, "no account: reports failure, nothing lost");

        // small window -> batch is split, remainder stays pending
        ProviderRouter r6 = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        r6.add(new ProviderAccount("s", "p", "u", "m", 4_000, false));
        ProjectContext c6 = sample();
        c6.messages.clear();
        StringBuilder big = new StringBuilder();
        for (int i = 0; i < 3000; i++) big.append("w");
        for (int i = 0; i < 4; i++) c6.addMessage("user", "", big.toString());
        Fake f6 = new Fake();
        f6.queue.add(new ChatTransport.Response(200, null, good, ""));
        ContextUpdater.Outcome o6 = new ContextUpdater(r6, f6, keys).update(c6);
        check(o6.updated && o6.pendingAfter > 0 && c6.summarizedMessageCount < 4, "small context window: only what fits is summarised, rest stays pending");

        // window too small for even one message -> refuses, memory and counter untouched
        ProviderRouter r7 = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        r7.add(new ProviderAccount("t", "p", "u", "m", 1_500, false));
        ProjectContext c7 = sample();
        c7.messages.clear();
        c7.addMessage("user", "", big.toString());
        Fake f7 = new Fake();
        ContextUpdater.Outcome o7 = new ContextUpdater(r7, f7, keys).update(c7);
        check(!o7.updated && f7.userPrompts.isEmpty() && c7.summarizedMessageCount == 0, "window too small: no request, memory untouched");

        // very long message is truncated in the prompt
        String long1 = ContextUpdater.renderMessage(new ProjectContext.Message("user", "", big.toString() + big));
        check(long1.length() < 4100 && long1.contains("[truncated]"), "overlong messages are truncated");

        System.out.println(failures == 0 ? "\nALL PASSED" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
