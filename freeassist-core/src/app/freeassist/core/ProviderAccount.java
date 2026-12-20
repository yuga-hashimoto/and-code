package app.freeassist.core;

/**
 * One configured AI account. The API key is NOT stored here; the Android app keeps it in the
 * Android Keystore and passes it to the HTTP layer separately.
 */
public final class ProviderAccount {
    public enum State { READY, COOLING_DOWN, INVALID_KEY, DISABLED }

    public final String id;
    public final String provider;      // e.g. "groq", "gemini"
    public final String baseUrl;       // OpenAI-compatible base URL
    public final String model;
    public final int contextWindowTokens;
    /** true if using this account can cost money. Paid accounts are never used unless allowed. */
    public final boolean paid;

    private boolean enabled = true;
    private boolean invalidKey = false;
    private long cooldownUntilMs = 0;
    private int consecutiveLimits = 0;

    public ProviderAccount(String id, String provider, String baseUrl, String model,
                           int contextWindowTokens, boolean paid) {
        this.id = id;
        this.provider = provider;
        this.baseUrl = baseUrl;
        this.model = model;
        this.contextWindowTokens = contextWindowTokens;
        this.paid = paid;
    }

    public synchronized State state(long nowMs) {
        if (!enabled) return State.DISABLED;
        if (invalidKey) return State.INVALID_KEY;
        if (nowMs < cooldownUntilMs) return State.COOLING_DOWN;
        return State.READY;
    }

    public synchronized long cooldownUntilMs() { return cooldownUntilMs; }
    public synchronized void setEnabled(boolean e) { enabled = e; }
    public synchronized void markKeyFixed() { invalidKey = false; }

    synchronized void markInvalidKey() { invalidKey = true; }

    synchronized void startCooldown(long untilMs) {
        cooldownUntilMs = Math.max(cooldownUntilMs, untilMs);
    }

    synchronized int incrementLimits() { return ++consecutiveLimits; }
    synchronized void resetLimits() { consecutiveLimits = 0; }

    @Override public String toString() { return provider + "/" + model + " (" + id + ")"; }
}
