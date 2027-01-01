package io.nubit.mobile.outbox

import java.security.SecureRandom
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

private const val TRANSFORMATION = "AES/GCM/NoPadding"
private const val KEY_BYTES = 32
private const val IV_BYTES = 12
private const val TAG_BITS = 128

internal actual fun randomBytes(size: Int): ByteArray = ByteArray(size).also { SecureRandom().nextBytes(it) }

internal actual fun sealBytes(key: ByteArray, plain: ByteArray, context: ByteArray): ByteArray {
    val iv = randomBytes(IV_BYTES)
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, 0, KEY_BYTES, "AES"), GCMParameterSpec(TAG_BITS, iv))
    cipher.updateAAD(context)
    return iv + cipher.doFinal(plain)
}

internal actual fun openBytes(key: ByteArray, sealed: ByteArray, context: ByteArray): ByteArray {
    require(sealed.size > IV_BYTES) { "Too short to have been sealed" }
    val cipher = Cipher.getInstance(TRANSFORMATION)
    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, 0, KEY_BYTES, "AES"), GCMParameterSpec(TAG_BITS, sealed, 0, IV_BYTES))
    cipher.updateAAD(context)
    return cipher.doFinal(sealed, IV_BYTES, sealed.size - IV_BYTES)
}
