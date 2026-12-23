package io.nubit.mobile.session

import com.russhwolf.settings.ExperimentalSettingsImplementation
import com.russhwolf.settings.KeychainSettings

/** Values kept in the Keychain under [service], which should be the app's own (`io.nubit.lency.session`). */
@OptIn(ExperimentalSettingsImplementation::class)
public class KeychainSecureStore(service: String) : SecureStore {
    private val settings = KeychainSettings(service = service)

    override fun read(key: String): String? = settings.getStringOrNull(key)

    override fun write(key: String, value: String): Unit = settings.putString(key, value)

    override fun remove(key: String): Unit = settings.remove(key)
}
