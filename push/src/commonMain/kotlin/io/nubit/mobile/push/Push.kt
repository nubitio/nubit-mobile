package io.nubit.mobile.push

import io.ktor.client.HttpClient
import io.ktor.client.request.delete
import io.ktor.client.request.post
import io.nubit.mobile.core.ApiError
import io.nubit.mobile.core.Outcome
import io.nubit.mobile.network.apiCall
import io.nubit.mobile.network.jsonBody
import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.UserDataCleaner
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * The address notifications reach this phone at. The app gets it from its provider (on iOS, in Swift) and passes it on.
 *
 * @property provider `fcm` or `apns`: the server needs to know whom to send through.
 */
public class PushToken(public val value: String, public val provider: String) {
    // Whoever has it can notify this phone.
    override fun toString(): String = "PushToken($provider)"
}

/**
 * Tells the company's server where to notify the person signed in.
 *
 * The phone is registered once per session and token: calling [register] again with nothing new sends nothing, so
 * the app can call it every time it comes to the front. Another person who signs in on the same phone registers
 * again, and the server moves the phone to them.
 *
 * `POST {path}` with `installationId`, `token`, `provider`, `platform` and `app`; `DELETE {path}/{installationId}`.
 * Add this to the cleaners of `SessionManager`.
 *
 * @param client the session's.
 * @param store keeps the id of this installation and what was registered. The app's secure storage.
 * @param platform `android` or `ios`.
 * @param app the app's id, for a server with several apps.
 */
public class PushRegistrar(
    private val client: HttpClient,
    private val store: SecureStore,
    private val platform: String,
    private val app: String,
    private val path: String = "api/push-devices",
) : UserDataCleaner {
    private val lock = Mutex()

    /** @return true when the server was told; false when it already knew. */
    public suspend fun register(session: Session, token: PushToken): Outcome<Boolean, ApiError> = lock.withLock {
        val mark = "${session.id}|${token.provider}|${token.value}"
        if (store.read(KEY_REGISTERED) == mark) return@withLock Outcome.Success(false)
        val answer = apiCall<Unit> {
            client.post("${session.tenant.origin}/$path") {
                jsonBody(
                    buildJsonObject {
                        put("installationId", installationId())
                        put("token", token.value)
                        put("provider", token.provider)
                        put("platform", platform)
                        put("app", app)
                    },
                )
            }
        }
        when (answer) {
            is Outcome.Failure -> answer
            is Outcome.Success -> {
                store.write(KEY_REGISTERED, mark)
                Outcome.Success(true)
            }
        }
    }

    /**
     * Stops the notifications of [session]: call it before signing out, while the session can still ask. Without
     * connection it fails, and the phone stays registered to that person until someone registers on it again or the
     * server drops it for not registering in a long time.
     */
    public suspend fun unregister(session: Session): Outcome<Unit, ApiError> = lock.withLock {
        if (store.read(KEY_REGISTERED) == null) return@withLock Outcome.Success(Unit)
        val answer = apiCall<Unit> { client.delete("${session.tenant.origin}/$path/${installationId()}") }
        if (answer is Outcome.Success) store.remove(KEY_REGISTERED)
        answer
    }

    /** The session ended: the next one registers again. The id of the installation stays. */
    override suspend fun clear(): Unit = lock.withLock { store.remove(KEY_REGISTERED) }

    @OptIn(ExperimentalUuidApi::class)
    private fun installationId(): String =
        store.read(KEY_INSTALLATION) ?: Uuid.random().toString().also { store.write(KEY_INSTALLATION, it) }

    private companion object {
        const val KEY_INSTALLATION = "push_installation"
        const val KEY_REGISTERED = "push_registered"
    }
}

/**
 * A notification's data, as the provider delivers it.
 *
 * What it opens is [link], and whether it may be opened is decided by `links`: a notification for another company, or
 * with nobody signed in, goes through the same rules as any other link.
 */
public class PushMessage(public val data: Map<String, String>) {
    public val link: String? get() = data["link"]?.takeIf { it.isNotBlank() }
}
