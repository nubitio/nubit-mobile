package io.nubit.mobile.security.takya

import io.nubit.takya.runtime.TakyaIntegrityResult
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TakyaTest {
    @Test
    fun whatTakyaFindsIsNamedWithoutItsTexts() {
        val clean = TakyaIntegrityResult(true, true, true, false, false, false, false, true, emptyList())
        val tampered = TakyaIntegrityResult(
            false, false, true, true, false, false, true, true,
            listOf("signature of /data/app/pe.nubit.app-1/base.apk does not match"),
        )

        assertTrue(clean.toSignals().trusted)
        assertEquals(emptySet(), clean.toSignals().findings)
        assertFalse(tampered.toSignals().trusted)
        assertEquals(setOf("signature", "debuggable", "maps"), tampered.toSignals().findings)
    }

    @Test
    fun theNonceIsReadAsHexOrBase64() {
        assertEquals(listOf<Byte>(0x0a, 0x1b, -1), decodeNonce("0A1bff")?.toList())
        assertEquals("nonce".encodeToByteArray().toList(), decodeNonce(" bm9uY2U= ")?.toList())
        assertEquals(null, decodeNonce("not a nonce!"))
        assertEquals(null, decodeNonce(""))
    }
}
