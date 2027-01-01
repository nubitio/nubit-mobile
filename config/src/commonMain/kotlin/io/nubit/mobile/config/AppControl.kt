package io.nubit.mobile.config

import io.ktor.client.HttpClient
import io.ktor.client.request.get
import io.ktor.client.request.parameter
import io.nubit.mobile.core.getOrNull
import io.nubit.mobile.network.NubitJson
import io.nubit.mobile.network.apiCall
import io.nubit.mobile.session.SecureStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException

/**
 * The app as it is installed.
 *
 * @property platform `android` or `ios`.
 * @property deviceId an id of this installation, for a release that goes out to a part of the phones. Not the
 *   person's.
 */
public class InstalledApp(
    public val packageName: String,
    public val version: String,
    public val versionCode: Int,
    public val platform: String,
    public val channel: String = "stable",
    public val deviceId: String = "",
)

/** A newer version. [downloadUrl] is where to get it: a file, or the store's page. */
public data class AppUpdate(
    val version: String,
    val versionCode: Int,
    val changelog: String? = null,
    val downloadUrl: String? = null,
    val sha256: String? = null,
    val sizeBytes: Long? = null,
)

/** Whether this version of the app may be used now. The library only says it: each app draws its own screens. */
public sealed interface AppControl {
    public data object Ok : AppControl

    /** The app works; the person can be told there is something newer. */
    public data class UpdateAvailable(val update: AppUpdate) : AppControl

    /** This version must not be used any more. [update] is null when only the minimum is known. */
    public data class UpdateRequired(val update: AppUpdate?) : AppControl

    /** The server is being worked on: nobody can use the app for now. */
    public data class Maintenance(val title: String?, val message: String?) : AppControl
}

private val AppControl.severity: Int
    get() = when (this) {
        AppControl.Ok -> 0
        is AppControl.UpdateAvailable -> 1
        is AppControl.UpdateRequired -> 2
        is AppControl.Maintenance -> 3
    }

/** Someone who knows whether the app may be used. */
public fun interface AppControlSource {
    /** Null when it cannot tell now (no connection, nothing configured): what it said before stands. */
    public suspend fun check(app: InstalledApp): AppControl?
}

/**
 * The Nubit app store (`GET /api/v1/update-check/{packageName}`): whether there is a newer release, whether one
 * between it and the installed one is mandatory, and whether the app is closed for maintenance on every phone.
 *
 * On iOS the store answers with what is in the App Store, and the update's address is its page there.
 *
 * @param client a plain one: the store is not the company's server and must not get its session.
 * @param baseUrl the store, such as `https://apps.example.com`.
 */
public class AppStoreControl(private val client: HttpClient, private val baseUrl: String) : AppControlSource {
    override suspend fun check(app: InstalledApp): AppControl? {
        val answer = apiCall<UpdateCheck> {
            client.get("${baseUrl.trimEnd('/')}/api/v1/update-check/${app.packageName}") {
                parameter("currentVersion", app.version)
                parameter("currentVersionCode", app.versionCode)
                parameter("channel", app.channel)
                parameter("platform", app.platform)
                if (app.deviceId.isNotEmpty()) parameter("deviceId", app.deviceId)
            }
        }.getOrNull() ?: return null
        val maintenance = answer.maintenance
        if (maintenance?.enabled == true) return AppControl.Maintenance(maintenance.title, maintenance.message)
        val release = answer.release
        if (!answer.updateAvailable || release == null) return AppControl.Ok
        val update = AppUpdate(release.version, release.versionCode, release.changelog, release.downloadUrl, release.sha256, release.size)
        return if (release.mandatory) AppControl.UpdateRequired(update) else AppControl.UpdateAvailable(update)
    }

    @Serializable
    private class UpdateCheck(
        val updateAvailable: Boolean = false,
        val release: Release? = null,
        val maintenance: Maintenance? = null,
    )

    @Serializable
    private class Maintenance(val enabled: Boolean = false, val title: String? = null, val message: String? = null)

    @Serializable
    private class Release(
        val version: String,
        val versionCode: Int,
        val changelog: String? = null,
        val mandatory: Boolean = false,
        val sha256: String? = null,
        val size: Long? = null,
        val downloadUrl: String? = null,
    )
}

/**
 * What the company's server says in its runtime config, for a backend that has these keys:
 *
 * ```json
 * { "app": { "maintenance": { "enabled": true, "title": "…", "message": "…" },
 *            "minVersionCode": { "android": 120, "ios": 14 } } }
 * ```
 *
 * A config without `app` says nothing.
 */
public class RuntimeConfigControl(private val config: () -> RuntimeConfig) : AppControlSource {
    override suspend fun check(app: InstalledApp): AppControl? {
        val current = config()
        if (current.element("app") == null) return null
        if (current.boolean("app.maintenance.enabled")) {
            return AppControl.Maintenance(current.string("app.maintenance.title"), current.string("app.maintenance.message"))
        }
        val minimum = current.int("app.minVersionCode.${app.platform}") ?: return AppControl.Ok
        return if (app.versionCode < minimum) AppControl.UpdateRequired(null) else AppControl.Ok
    }
}

/**
 * Asks every source and keeps the strictest answer.
 *
 * A required update is remembered for the installed version, so turning the network off does not get around it. A
 * maintenance is not: it is over when the server says so. While no source has answered, the app is [AppControl.Ok]:
 * a phone without connection is never locked out by this.
 */
public class AppControlGate(
    private val app: InstalledApp,
    private val sources: List<AppControlSource>,
    private val store: SecureStore,
) {
    private val lock = Mutex()
    private val verdicts = arrayOfNulls<AppControl>(sources.size)
    private val _state = MutableStateFlow<AppControl>(AppControl.Ok)
    public val state: StateFlow<AppControl> = _state.asStateFlow()

    /** What was known when the app was last open: call it when the app starts. */
    public fun restore(): AppControl {
        val kept = store.read(KEY)?.let(::decode)
        if (kept != null && kept.versionCode == app.versionCode) {
            kept.required.filter { it in verdicts.indices }.forEach { verdicts[it] = AppControl.UpdateRequired(null) }
        }
        return strictest().also { _state.value = it }
    }

    /** Call it when the app starts and each time it comes to the front. */
    public suspend fun refresh(): AppControl = lock.withLock {
        sources.forEachIndexed { index, source -> source.ask()?.let { verdicts[index] = it } }
        val required = verdicts.indices.filter { verdicts[it] is AppControl.UpdateRequired }
        if (required.isEmpty()) {
            store.remove(KEY)
        } else {
            store.write(KEY, NubitJson.encodeToString(Kept.serializer(), Kept(app.versionCode, required)))
        }
        strictest().also { _state.value = it }
    }

    private fun strictest(): AppControl = verdicts.filterNotNull().maxByOrNull { it.severity } ?: AppControl.Ok

    @Suppress("TooGenericExceptionCaught") // A source of an app that throws has not said anything.
    private suspend fun AppControlSource.ask(): AppControl? = try {
        check(app)
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        null
    }

    private fun decode(text: String): Kept? = try {
        NubitJson.decodeFromString(Kept.serializer(), text)
    } catch (e: SerializationException) {
        null
    } catch (e: IllegalArgumentException) {
        null
    }

    @Serializable
    private class Kept(val versionCode: Int, val required: List<Int>)

    private companion object {
        const val KEY = "app_control"
    }
}
