package app.freeassist.core;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * One conversation about one project. Each request carries the project context (built by
 * HandoverBuilder for the account that will answer), so any account can continue the work.
 *
 * Failover rules: each account is tried at most once per send(); a limited account is not
 * retried before its reset; if every eligible account fails, the caller gets the earliest
 * time something becomes available again.
 */
public final class ChatSession {

    public static final class Result {
        public final boolean ok;
        public final String reply;               // assistant text when ok
        public final ProviderAccount account;    // who answered, or null
        public final List<String> notices;       // messages for the UI (switches, omissions, errors)
        public final long retryAtMs;             // when to try again if !ok, or -1
        Result(boolean ok, String reply, ProviderAccount account, List<String> notices, long retryAtMs) {
            this.ok = ok; this.reply = reply; this.account = account;
            this.notices = notices; this.retryAtMs = retryAtMs;
        }
    }

    private final ProjectContext context;
    private final ProviderRouter router;
    private final ChatTransport transport;
    private final KeyProvider keys;
    private ProviderAccount lastUsed;
    private PatchApplier.Result lastEdit;   // one undo step, in memory only

    public ChatSession(ProjectContext context, ProviderRouter router, ChatTransport transport, KeyProvider keys) {
        this.context = context;
        this.router = router;
        this.transport = transport;
        this.keys = keys;
    }

    public Result send(String userText) {
        List<String> notices = new ArrayList<String>();
        Set<String> tried = new HashSet<String>();
        ProviderAccount previous = lastUsed;

        while (true) {
            ProviderAccount a = router.pick(tried);
            if (a == null) {
                long retryAt = router.earliestReadyMs();
                notices.add(retryAt < 0
                        ? "No usable account. Check your keys and settings."
                        : "All accounts are limited right now. Next one is ready at " + retryAt + " (epoch ms).");
                return new Result(false, "", null, notices, retryAt);
            }
            tried.add(a.id);

            int reserve = Math.min(4000, a.contextWindowTokens / 4);
            HandoverBuilder.Result h = HandoverBuilder.build(context, a.contextWindowTokens, reserve);
            List<ChatMessage> msgs = new ArrayList<ChatMessage>();
            msgs.add(new ChatMessage("system", context.files.isEmpty() ? h.prompt
                    : h.prompt + "\n\nTo change files, answer with a unified diff (--- a/path, +++ b/path, @@ hunks)."));
            msgs.add(new ChatMessage("user", userText));

            ChatTransport.Response r = transport.send(a, keys.keyFor(a.id), msgs);
            router.report(a, r.status, r.retryAfterSecs);

            if (r.ok()) {
                if (previous != null && previous != a) {
                    notices.add(ProviderRouter.switchNotice(previous, a, "previous account was not available"));
                }
                if (!h.omitted.isEmpty()) {
                    notices.add("Left out for " + a + ": " + h.omitted);
                }
                context.addMessage("user", "", userText);
                context.addMessage("assistant", a.id, r.content);
                lastUsed = a;
                return new Result(true, r.content, a, notices, -1);
            }

            // Failure: say why, then move on to the next account (never the same one again).
            notices.add(a + " failed (" + (r.status == 0 ? "network" : "HTTP " + r.status) + "): " + r.error);
        }
    }

    /** Shows what the diff in a reply would change in context.files. Changes nothing. */
    public PatchApplier.Result previewEdit(String reply) throws PatchApplier.PatchException {
        return PatchApplier.preview(context.files, reply);
    }

    /** Applies a previewed edit, unless one of its files changed since the preview. */
    public void applyEdit(PatchApplier.Result edit) throws PatchApplier.PatchException {
        for (String path : edit.before.keySet()) {
            if (!Objects.equals(context.files.get(path), edit.before.get(path)))
                throw new PatchApplier.PatchException("File changed since preview: " + path);
        }
        edit.applyTo(context.files);
        lastEdit = edit;
    }

    /** Reverts the last applied edit. Returns false if there is none. */
    public boolean undoEdit() {
        if (lastEdit == null) return false;
        lastEdit.undo(context.files);
        lastEdit = null;
        return true;
    }
}
