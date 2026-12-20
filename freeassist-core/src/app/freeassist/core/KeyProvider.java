package app.freeassist.core;

/** Supplies the API key for an account. On Android this reads from the Keystore-backed store. */
public interface KeyProvider {
    String keyFor(String accountId);
}
