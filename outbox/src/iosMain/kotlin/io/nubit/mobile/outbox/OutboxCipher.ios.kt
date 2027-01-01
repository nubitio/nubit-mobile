package io.nubit.mobile.outbox

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.usePinned
import kotlinx.cinterop.value
import platform.CoreCrypto.CCCrypt
import platform.CoreCrypto.CCHmac
import platform.CoreCrypto.CCOperation
import platform.CoreCrypto.kCCAlgorithmAES
import platform.CoreCrypto.kCCDecrypt
import platform.CoreCrypto.kCCEncrypt
import platform.CoreCrypto.kCCHmacAlgSHA256
import platform.CoreCrypto.kCCOptionPKCS7Padding
import platform.CoreCrypto.kCCSuccess
import platform.Security.SecRandomCopyBytes
import platform.Security.errSecSuccess
import platform.Security.kSecRandomDefault
import platform.posix.size_tVar

private const val KEY_BYTES = 32
private const val IV_BYTES = 16
private const val BLOCK_BYTES = 16
private const val TAG_BYTES = 32

@OptIn(ExperimentalForeignApi::class)
internal actual fun randomBytes(size: Int): ByteArray = ByteArray(size).also { bytes ->
    val status = bytes.usePinned { SecRandomCopyBytes(kSecRandomDefault, size.convert(), it.addressOf(0)) }
    check(status == errSecSuccess) { "The system gave no random bytes: $status" }
}

// CommonCrypto has no AES-GCM for apps, so: encrypt, then sign the context, the IV and what was encrypted.
internal actual fun sealBytes(key: ByteArray, plain: ByteArray, context: ByteArray): ByteArray {
    val iv = randomBytes(IV_BYTES)
    val encrypted = aes(kCCEncrypt, key.copyOfRange(0, KEY_BYTES), iv, plain)
    return iv + encrypted + tag(key, context, iv, encrypted)
}

internal actual fun openBytes(key: ByteArray, sealed: ByteArray, context: ByteArray): ByteArray {
    require(sealed.size >= IV_BYTES + BLOCK_BYTES + TAG_BYTES) { "Too short to have been sealed" }
    val iv = sealed.copyOfRange(0, IV_BYTES)
    val encrypted = sealed.copyOfRange(IV_BYTES, sealed.size - TAG_BYTES)
    val signed = sealed.copyOfRange(sealed.size - TAG_BYTES, sealed.size)
    require(sameBytes(signed, tag(key, context, iv, encrypted))) { "Not sealed with this key for this place" }
    return aes(kCCDecrypt, key.copyOfRange(0, KEY_BYTES), iv, encrypted)
}

/** The length of the context goes first: no context and IV can be told as another pair. */
private fun tag(key: ByteArray, context: ByteArray, iv: ByteArray, encrypted: ByteArray): ByteArray {
    val length = ByteArray(Int.SIZE_BYTES) { (context.size ushr (8 * (Int.SIZE_BYTES - 1 - it))).toByte() }
    return hmac(key.copyOfRange(KEY_BYTES, 2 * KEY_BYTES), length + context + iv + encrypted)
}

/** Takes the same time wherever the first difference is. */
private fun sameBytes(a: ByteArray, b: ByteArray): Boolean {
    if (a.size != b.size) return false
    var difference = 0
    for (index in a.indices) difference = difference or (a[index].toInt() xor b[index].toInt())
    return difference == 0
}

@OptIn(ExperimentalForeignApi::class)
private fun aes(operation: CCOperation, key: ByteArray, iv: ByteArray, input: ByteArray): ByteArray = memScoped {
    val output = ByteArray(input.size + BLOCK_BYTES)
    val moved = alloc<size_tVar>()
    val status = key.usePinned { pinnedKey ->
        iv.usePinned { pinnedIv ->
            input.usePinned { pinnedInput ->
                output.usePinned { pinnedOutput ->
                    CCCrypt(
                        operation,
                        kCCAlgorithmAES,
                        kCCOptionPKCS7Padding,
                        pinnedKey.addressOf(0),
                        key.size.convert(),
                        pinnedIv.addressOf(0),
                        if (input.isEmpty()) null else pinnedInput.addressOf(0),
                        input.size.convert(),
                        pinnedOutput.addressOf(0),
                        output.size.convert(),
                        moved.ptr,
                    )
                }
            }
        }
    }
    check(status == kCCSuccess) { "AES failed: $status" }
    output.copyOf(moved.value.toInt())
}

@OptIn(ExperimentalForeignApi::class)
private fun hmac(key: ByteArray, data: ByteArray): ByteArray = ByteArray(TAG_BYTES).also { output ->
    key.usePinned { pinnedKey ->
        data.usePinned { pinnedData ->
            output.usePinned { pinnedOutput ->
                CCHmac(
                    kCCHmacAlgSHA256,
                    pinnedKey.addressOf(0),
                    key.size.convert(),
                    pinnedData.addressOf(0),
                    data.size.convert(),
                    pinnedOutput.addressOf(0),
                )
            }
        }
    }
}
