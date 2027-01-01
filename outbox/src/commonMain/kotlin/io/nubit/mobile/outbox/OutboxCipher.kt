package io.nubit.mobile.outbox

import kotlin.io.encoding.Base64

/**
 * Hides what an operation carries while it waits on the device: its body, what the server answered to it and why it was
 * refused. Its key, tenant, lane and kind stay readable: the queue is ordered by them.
 *
 * [DeviceOutboxCipher] is the one to use; this is an interface so that an app can bring its own.
 */
public interface OutboxCipher {
    /** @param context where the text belongs. What was sealed for one place must not open in another. */
    public fun seal(plain: String, context: String): String

    /** Throws when [sealed] was not sealed by this cipher, with this key, for [context]. */
    public fun open(sealed: String, context: String): String
}

/**
 * Seals with a key made on the device the first time and kept where [read] and [write] say, which should be the app's
 * secure storage: `AndroidSecureStore(context, "nubit_outbox_key")` or `KeychainSecureStore(...)` of `session`.
 *
 * AES-256-GCM on Android; AES-256-CBC with HMAC-SHA-256 on iOS. Nothing sealed on one phone opens on another, and
 * what was sealed is lost with the key: keep it out of what the user can erase without erasing the outbox.
 */
public class DeviceOutboxCipher(private val read: () -> String?, private val write: (String) -> Unit) : OutboxCipher {
    private val key: ByteArray by lazy {
        read()?.let { runCatching { Base64.decode(it) }.getOrNull() }?.takeIf { it.size == KEY_BYTES }
            ?: randomBytes(KEY_BYTES).also { write(Base64.encode(it)) }
    }

    override fun seal(plain: String, context: String): String =
        Base64.encode(sealBytes(key, plain.encodeToByteArray(), context.encodeToByteArray()))

    override fun open(sealed: String, context: String): String =
        openBytes(key, Base64.decode(sealed), context.encodeToByteArray()).decodeToString(throwOnInvalidSequence = true)

    private companion object {
        // Two keys of 256 bits: iOS encrypts with one and signs with the other; Android needs only the first.
        const val KEY_BYTES = 64
    }
}

internal expect fun randomBytes(size: Int): ByteArray

/** Authenticated encryption: [openBytes] throws unless key, bytes and context are the ones of [sealBytes]. */
internal expect fun sealBytes(key: ByteArray, plain: ByteArray, context: ByteArray): ByteArray

internal expect fun openBytes(key: ByteArray, sealed: ByteArray, context: ByteArray): ByteArray
