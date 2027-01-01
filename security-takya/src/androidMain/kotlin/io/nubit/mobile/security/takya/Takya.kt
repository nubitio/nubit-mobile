package io.nubit.mobile.security.takya

import android.content.Context
import io.nubit.mobile.network.DeviceAttestor
import io.nubit.mobile.security.DeviceCheck
import io.nubit.mobile.security.DeviceSignals
import io.nubit.takya.runtime.TakyaAttestationOptions
import io.nubit.takya.runtime.TakyaAttestationResult
import io.nubit.takya.runtime.TakyaIntegrity
import io.nubit.takya.runtime.TakyaIntegrityResult
import io.nubit.takya.runtime.TakyaKeyAttestation
import kotlin.io.encoding.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * What Takya finds of the app and the phone, as the library's [DeviceSignals].
 *
 * It reports; it does not react. What happens when something is found is Takya's policy (`report_only`, `callback`,
 * `fail_fast`), pinned in each build by `takya protect`. In a build that was not protected there is nothing pinned
 * and Takya has little to compare against: use it in the builds that are.
 */
public class TakyaDeviceCheck(context: Context) : DeviceCheck {
    private val context = context.applicationContext

    // It reads files and may load a native library: off the main thread.
    override suspend fun check(): DeviceSignals = withContext(Dispatchers.Default) { TakyaIntegrity.check(context).toSignals() }
}

/** Each thing Takya found, by a short name. Its own texts may name files of the phone: they stay out. */
internal fun TakyaIntegrityResult.toSignals(): DeviceSignals {
    val findings = buildSet {
        if (!signatureMatches) add("signature")
        if (!dexMatches) add("dex")
        if (debuggable) add("debuggable")
        if (debuggerAttached) add("debugger")
        if (nativeTracerDetected) add("tracer")
        if (suspiciousMapsDetected) add("maps")
        if (rootDetected) add("root")
        if (hookingDetected) add("hooking")
        if (emulatorDetected) add("emulator")
        if (overlayDetected) add("overlay")
        if (accessibilityDetected) add("accessibility")
        if (screenCaptureDetected) add("screen_capture")
        if (appCloneDetected) add("app_clone")
        if (developerOptionsDetected) add("developer_options")
        if (vpnDetected) add("vpn")
    }
    return DeviceSignals(trusted = valid, findings = findings)
}

/**
 * Android Key Attestation through Takya: a key made in the phone's hardware for the server's nonce, and the
 * certificate chain that proves it. The statement is the chain in PEM; the server verifies it off the phone
 * (`takya verify-attestation`).
 *
 * Pass it to `Authenticator`, with a contract that has a nonce path.
 */
public class TakyaAttestor : DeviceAttestor {
    override suspend fun attest(nonce: String): String? = withContext(Dispatchers.Default) {
        val challenge = decodeNonce(nonce) ?: return@withContext null
        val result = TakyaKeyAttestation.attest(TakyaAttestationOptions.withChallenge(challenge))
        if (result.status == TakyaAttestationResult.Status.OK) result.certificateChainPem() else null
    }
}

/** The nonce as bytes: the server sends hex or Base64. Null for what is neither. */
internal fun decodeNonce(nonce: String): ByteArray? {
    val text = nonce.trim()
    if (text.isEmpty()) return null
    if (text.length % 2 == 0 && text.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) {
        return ByteArray(text.length / 2) { text.substring(it * 2, it * 2 + 2).toInt(HEX).toByte() }
    }
    return try {
        Base64.decode(text).takeIf { it.isNotEmpty() }
    } catch (e: IllegalArgumentException) {
        null
    }
}

private const val HEX = 16
