package io.nubit.mobile.session

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.security.KeyStore
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import org.junit.runner.RunWith

/** The real Android Keystore, which exists only on a device. */
@RunWith(AndroidJUnit4::class)
class AndroidSecureStoreTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val preferences = context.getSharedPreferences(NAME, Context.MODE_PRIVATE)
    private val store = AndroidSecureStore(context, NAME)

    @AfterTest
    fun clean() {
        preferences.edit().clear().commit()
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(NAME)
    }

    @Test
    fun valuesComeBackAndAreNotStoredInTheClear() {
        store.write("session", "secreto ñ")
        assertEquals("secreto ñ", AndroidSecureStore(context, NAME).read("session"))
        assertFalse("secreto" in preferences.getString("session", "")!!)
        store.remove("session")
        assertNull(store.read("session"))
    }

    @Test
    fun aValueMovedToAnotherNameIsRefused() {
        store.write("a", "secreto")
        preferences.edit().putString("b", preferences.getString("a", null)).commit()
        assertNull(store.read("b"))
    }

    @Test
    fun damagedValuesAndLostKeysReadAsNothing() {
        preferences.edit().putString("session", "%%%").commit()
        assertNull(store.read("session"))
        store.write("session", "secreto")
        KeyStore.getInstance("AndroidKeyStore").apply { load(null) }.deleteEntry(NAME)
        assertNull(store.read("session"))
        store.write("session", "otro")
        assertEquals("otro", store.read("session"))
    }

    private companion object {
        const val NAME = "nubit_secure_store_test"
    }
}
