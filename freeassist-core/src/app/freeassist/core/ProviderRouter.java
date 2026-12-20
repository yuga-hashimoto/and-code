package app.freeassist.core;

import java.util.ArrayList;
import java.util.List;

/**
 * Chooses which account handles the next request.
 *
 * Rules (by design):
 *  - Only accounts the user configured, in the user's priority order.
 *  - A rate-limited account is left alone until its reset time. The router never retries it
 *    early, never reshapes requests to dodge limits, and never creates or shares accounts.
 *  - Paid accounts are skipped unless the user explicitly allowed them.
 */
public final class ProviderRouter {
    public interface Clock { long nowMs(); }

    private static final long BASE_BACKOFF_MS = 60_000L;      // used when no Retry-After is given
    private static final long MAX_BACKOFF_MS = 60 * 60_000L;  // 1 hour cap
    private static final long SERVER_ERROR_COOLDOWN_MS = 30_000L;

    private final List<ProviderAccount> accounts = new ArrayList<ProviderAccount>();
    private final Clock clock;
    private boolean allowPaid = false;

    public ProviderRouter(Clock clock) { this.clock = clock; }

    public synchronized void add(ProviderAccount a) { accounts.add(a); }
    public synchronized void setAllowPaid(boolean v) { allowPaid = v; }
    public synchronized List<ProviderAccount> accounts() { return new ArrayList<ProviderAccount>(accounts); }

    /** First usable account in priority order, or null if none is available right now. */
    public synchronized ProviderAccount pick() {
        return pick(java.util.Collections.<String>emptySet());
    }

    /** Like {@link #pick()} but skips the given account ids (already tried for this request). */
    public synchronized ProviderAccount pick(java.util.Set<String> excludeIds) {
        long now = clock.nowMs();
        for (ProviderAccount a : accounts) {
            if (excludeIds.contains(a.id)) continue;
            if (a.paid && !allowPaid) continue;
            if (a.state(now) == ProviderAccount.State.READY) return a;
        }
        return null;
    }

    /**
     * Report the outcome of a request.
     * @param httpStatus      HTTP status code of the response (0 = network failure)
     * @param retryAfterSecs  value of Retry-After in seconds, or null if the header was absent
     */
    public synchronized void report(ProviderAccount a, int httpStatus, Long retryAfterSecs) {
        long now = clock.nowMs();
        if (httpStatus >= 200 && httpStatus < 300) {
            a.resetLimits();
        } else if (httpStatus == 429) {
            int n = a.incrementLimits();
            long wait;
            if (retryAfterSecs != null && retryAfterSecs >= 0) {
                wait = retryAfterSecs * 1000L;
            } else {
                long shift = Math.min(n - 1, 10);
                wait = Math.min(BASE_BACKOFF_MS << shift, MAX_BACKOFF_MS);
            }
            a.startCooldown(now + wait);
        } else if (httpStatus == 401 || httpStatus == 403) {
            a.markInvalidKey();
        } else if (httpStatus >= 500 || httpStatus <= 0) {   // server error or network failure
            a.startCooldown(now + SERVER_ERROR_COOLDOWN_MS);
        }
    }

    /** Earliest time any eligible account becomes ready again, or -1 if none will. */
    public synchronized long earliestReadyMs() {
        long now = clock.nowMs();
        long best = -1;
        for (ProviderAccount a : accounts) {
            if (a.paid && !allowPaid) continue;
            ProviderAccount.State s = a.state(now);
            if (s == ProviderAccount.State.READY) return now;
            if (s == ProviderAccount.State.COOLING_DOWN) {
                long t = a.cooldownUntilMs();
                if (best < 0 || t < best) best = t;
            }
        }
        return best;
    }

    /** Text for the UI banner shown when the active account changes. */
    public static String switchNotice(ProviderAccount from, ProviderAccount to, String reason) {
        return "Switched from " + from + " to " + to + ": " + reason;
    }
}
