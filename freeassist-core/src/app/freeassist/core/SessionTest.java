package app.freeassist.core;

import java.io.File;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** Checks for JSON, storage, response parsing and the full failover flow (no network). */
public final class SessionTest {
    static int failures = 0;
    static void check(boolean ok, String name) {
        System.out.println((ok ? "PASS  " : "FAIL  ") + name);
        if (!ok) failures++;
    }

    /** Scripted fake provider: returns the next queued response for an account id. */
    static final class FakeTransport implements ChatTransport {
        final Map<String, List<Response>> script = new HashMap<String, List<Response>>();
        final List<String> calls = new ArrayList<String>();
        final List<String> systemPrompts = new ArrayList<String>();
        void queue(String id, Response r) {
            if (!script.containsKey(id)) script.put(id, new ArrayList<Response>());
            script.get(id).add(r);
        }
        public Response send(ProviderAccount a, String apiKey, List<ChatMessage> msgs) {
            calls.add(a.id + ":" + apiKey);
            systemPrompts.add(msgs.get(0).content);
            List<Response> q = script.get(a.id);
            if (q == null || q.isEmpty()) return new Response(500, null, "", "no script");
            return q.remove(0);
        }
    }

    public static void main(String[] args) throws Exception {
        // ---- JSON
        Object o = Json.parse("{\"a\":[1,2.5,true,null],\"b\":\"x\\n\\u00e4\\\"y\"}");
        Map<String, Object> m = Json.asMap(o);
        check(Json.asList(m.get("a")).size() == 4 && "x\n\u00e4\"y".equals(m.get("b")), "JSON parses nested data and escapes");
        check(Json.write(Json.parse(Json.write(m))).equals(Json.write(m)), "JSON round trip is stable");
        boolean threw = false;
        try { Json.parse("{\"a\":"); } catch (IllegalArgumentException e) { threw = true; }
        check(threw, "malformed JSON is rejected");

        // ---- HTTP response helpers
        String body = "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"Hi there\"}}]}";
        check("Hi there".equals(HttpChatTransport.extractContent(body)), "extracts assistant text");
        check(HttpChatTransport.extractContent("{\"error\":\"x\"}") == null, "unexpected response shape -> null");
        check(HttpChatTransport.extractContent("not json") == null, "non-JSON response -> null");
        check(Long.valueOf(30).equals(HttpChatTransport.parseRetryAfter("30")), "Retry-After seconds parsed");
        check(HttpChatTransport.parseRetryAfter("Wed, 21 Oct 2026 07:28:00 GMT") == null, "Retry-After date form ignored safely");
        String req = HttpChatTransport.buildRequest("m", java.util.Arrays.asList(new ChatMessage("user", "a \"q\"\nb")));
        check(Json.asMap(Json.parse(req)).get("model").equals("m"), "request body is valid JSON with special characters");

        // ---- Store
        ProjectContext c = new ProjectContext();
        c.projectName = "demo";
        c.summary = "S \"quoted\"\nline2";
        c.architecture = "A";
        c.currentTask = "T";
        c.nextSteps.add("n1");
        c.addDecision("d1");
        c.addTask("t1", ProjectContext.TaskStatus.IN_PROGRESS);
        c.addMessage("user", "", "hello \u00e4");
        c.addMessage("assistant", "a", "world");
        c.putFile("x/y.kt", "fun main() {}\n");
        File f = File.createTempFile("proj", ".json");
        f.delete();
        ProjectStore.save(c, f);
        ProjectContext d = ProjectStore.load(f);
        check(d.summary.equals(c.summary) && d.messages.size() == 2 && d.messages.get(0).content.equals("hello \u00e4"), "context survives save/load");
        check(d.tasks.get(0).status == ProjectContext.TaskStatus.IN_PROGRESS && d.files.containsKey("x/y.kt"), "tasks and files survive save/load");
        check(!new File(f.getPath() + ".tmp").exists(), "no temp file left behind");
        check(ProjectStore.load(new File("/nonexistent/none.json")).messages.isEmpty(), "missing file -> empty context");
        f.delete();

        // ---- Failover flow
        final long[] now = { 5_000_000L };
        ProviderRouter router = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        ProviderAccount a = new ProviderAccount("a", "groq", "u", "m", 8000, false);
        ProviderAccount b = new ProviderAccount("b", "gemini", "u", "m", 100000, false);
        router.add(a); router.add(b);
        FakeTransport t = new FakeTransport();
        KeyProvider keys = new KeyProvider() { public String keyFor(String id) { return "key-" + id; } };

        ProjectContext ctx = new ProjectContext();
        ctx.projectName = "demo";
        ctx.summary = "Notes app.";
        ctx.currentTask = "Add reset.";
        ChatSession s = new ChatSession(ctx, router, t, keys);

        t.queue("a", new ChatTransport.Response(200, null, "answer 1", ""));
        ChatSession.Result r1 = s.send("first question");
        check(r1.ok && r1.account == a && "answer 1".equals(r1.reply), "first request answered by first account");
        check(t.calls.get(0).equals("a:key-a"), "uses the key belonging to the account");

        t.queue("a", new ChatTransport.Response(429, 300L, "", "rate limit"));
        t.queue("b", new ChatTransport.Response(200, null, "answer 2", ""));
        ChatSession.Result r2 = s.send("second question");
        check(r2.ok && r2.account == b, "limit on A -> request continues on B automatically");
        check(r2.notices.toString().contains("Switched from"), "user is told about the switch");
        check(t.systemPrompts.get(t.systemPrompts.size() - 1).contains("first question")
                && t.systemPrompts.get(t.systemPrompts.size() - 1).contains("answer 1"),
                "B received the earlier conversation in its handover");
        check(t.systemPrompts.get(t.systemPrompts.size() - 1).contains("Add reset."), "B received the current task");
        check(ctx.messages.size() == 4, "conversation history keeps both turns");

        int callsBefore = t.calls.size();
        t.queue("b", new ChatTransport.Response(200, null, "answer 3", ""));
        ChatSession.Result r3 = s.send("third");
        check(r3.ok && r3.account == b && t.calls.size() == callsBefore + 1, "limited account A is not contacted again before reset");

        t.queue("b", new ChatTransport.Response(429, null, "", "limit"));
        ChatSession.Result r4 = s.send("fourth");
        check(!r4.ok && r4.retryAtMs > now[0], "all accounts limited -> clear failure with retry time");
        check(ctx.messages.size() == 6, "failed request does not pollute the history");

        now[0] += 400_000L;   // A's 300s cooldown is over
        t.queue("a", new ChatTransport.Response(200, null, "answer 5", ""));
        ChatSession.Result r5 = s.send("fifth");
        check(r5.ok && r5.account == a, "after reset the first account is used again");

        // Bad request on one account moves to the next without penalising the first
        ProviderRouter r2x = new ProviderRouter(new ProviderRouter.Clock() { public long nowMs() { return now[0]; } });
        ProviderAccount x = new ProviderAccount("x", "p", "u", "m", 8000, false);
        ProviderAccount y = new ProviderAccount("y", "p", "u", "m", 8000, false);
        r2x.add(x); r2x.add(y);
        FakeTransport t2 = new FakeTransport();
        t2.queue("x", new ChatTransport.Response(400, null, "", "context too long"));
        t2.queue("y", new ChatTransport.Response(200, null, "ok", ""));
        ChatSession.Result r6 = new ChatSession(new ProjectContext(), r2x, t2, keys).send("q");
        check(r6.ok && r6.account == y && x.state(now[0]) == ProviderAccount.State.READY, "HTTP 400 skips to next account, first stays usable");

        System.out.println(failures == 0 ? "\nALL PASSED" : "\n" + failures + " FAILED");
        System.exit(failures == 0 ? 0 : 1);
    }
}
