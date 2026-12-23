package io.nubit.mobile.session

/**
 * Small secrets kept encrypted on the device: `AndroidSecureStore` (Keystore) or `KeychainSecureStore`.
 * Calls block on disk; [SessionManager] makes them off the main thread.
 */
public interface SecureStore {
    /** The value, or null when there is none or it can no longer be decrypted (a backup restored on another phone). */
    public fun read(key: String): String?

    /** Throws when the value could not be kept. */
    public fun write(key: String, value: String)

    public fun remove(key: String)
}
