package io.nubit.mobile.links

import io.nubit.mobile.session.Session
import io.nubit.mobile.session.Tenant
import io.nubit.mobile.session.TenantPolicy

/**
 * A link as the app may act on it.
 *
 * @property tenant whose it is; null for a link that is good in any company.
 * @property path without the slashes at its ends: `sales/12`.
 */
public class DeepLink(public val tenant: Tenant?, public val path: String, public val query: Map<String, String>) {
    override fun toString(): String = "DeepLink(${tenant ?: "any"}, $path)"
}

/**
 * Reads a link, wherever it comes from: an App Link or Universal Link (`https://acme.lency.app/app/sales/12`), the
 * app's own scheme (`lency://sales/12?tenant=acme`) or a notification.
 *
 * The host of a web link goes through [policy], as a sign-in does: a link to a server the app does not talk to is
 * not a link of this app.
 *
 * @param scheme the app's own, without `://`; null when it has none.
 * @param pathPrefix what web links have before the part the app routes, such as `app`.
 */
public class DeepLinkParser(
    private val policy: TenantPolicy,
    private val scheme: String? = null,
    private val pathPrefix: String = "",
) {
    /** Null for what is not a link of this app. */
    public fun parse(url: String): DeepLink? {
        val text = url.trim()
        val linkScheme = text.substringBefore("://", "").lowercase()
        if (linkScheme.isEmpty()) return null
        val rest = text.substringAfter("://").substringBefore('#')
        val query = parseQuery(rest.substringAfter('?', ""))
        val location = rest.substringBefore('?')
        return when (linkScheme) {
            scheme?.lowercase() -> own(location, query)
            "https", "http" -> web(linkScheme, location, query)
            else -> null
        }
    }

    private fun web(linkScheme: String, location: String, query: Map<String, String>): DeepLink? {
        val authority = location.substringBefore('/')
        // user@host is how a link pretends to be of another server.
        if ('@' in authority) return null
        val tenant = policy.resolve("$linkScheme://$authority") ?: return null
        val path = location.substringAfter('/', "").trim('/')
        val prefix = pathPrefix.trim('/')
        val routed = when {
            prefix.isEmpty() -> path
            path == prefix -> ""
            path.startsWith("$prefix/") -> path.removePrefix("$prefix/")
            else -> return null
        }
        return DeepLink(tenant, routed, query)
    }

    private fun own(location: String, query: Map<String, String>): DeepLink? {
        val named = query[TENANT]
        val tenant = when {
            named == null -> null
            "://" in named -> policy.resolve(named) ?: return null
            else -> policy.fromSlug(named) ?: return null
        }
        return DeepLink(tenant, location.trim('/'), query - TENANT)
    }

    private fun parseQuery(text: String): Map<String, String> = text.split('&').filter { it.isNotEmpty() }.associate {
        decode(it.substringBefore('=')) to decode(it.substringAfter('=', ""))
    }

    private companion object {
        const val TENANT = "tenant"
        const val HEX = 16

        fun decode(text: String): String {
            if ('%' !in text && '+' !in text) return text
            val bytes = ArrayList<Byte>(text.length)
            var index = 0
            while (index < text.length) {
                val char = text[index]
                val code = if (char == '%' && index + 2 < text.length) text.substring(index + 1, index + 3).toIntOrNull(HEX) else null
                when {
                    code != null -> {
                        bytes += code.toByte()
                        index += 2
                    }
                    char == '+' -> bytes += ' '.code.toByte()
                    else -> char.toString().encodeToByteArray().forEach { bytes += it }
                }
                index++
            }
            return bytes.toByteArray().decodeToString()
        }
    }
}

/**
 * Which destination of the app a path leads to. A pattern is a path with names in braces: `sales/{id}/lines`.
 *
 * @param D what the app navigates with: its own type.
 */
public class LinkRoutes<D : Any> {
    private class Route<D>(val parts: List<String>, val build: (params: Map<String, String>, query: Map<String, String>) -> D?)

    private val routes = mutableListOf<Route<D>>()

    /** @param build null when the values are not good (an id that is not a number): the link leads nowhere. */
    public fun route(pattern: String, build: (params: Map<String, String>, query: Map<String, String>) -> D?): LinkRoutes<D> {
        routes += Route(pattern.trim('/').split('/'), build)
        return this
    }

    /** The first route that takes [link], in the order they were added. */
    public fun match(link: DeepLink): D? {
        val parts = link.path.split('/')
        return routes.firstNotNullOfOrNull { route ->
            if (route.parts.size != parts.size) return@firstNotNullOfOrNull null
            val params = mutableMapOf<String, String>()
            val fits = route.parts.indices.all { index ->
                val expected = route.parts[index]
                if (expected.startsWith("{") && expected.endsWith("}")) {
                    params[expected.substring(1, expected.length - 1)] = parts[index]
                    parts[index].isNotEmpty()
                } else {
                    expected == parts[index]
                }
            }
            if (fits) route.build(params, link.query) else null
        }
    }
}

/** What to do with a link. */
public sealed interface LinkDecision<out D> {
    /** Navigate there. */
    public data class Open<D>(val destination: D) : LinkDecision<D>

    /** Nobody is signed in: it is kept, and [DeepLinks.resume] gives it after the sign-in. */
    public data object Wait : LinkDecision<Nothing>

    /** It is of another company than the one signed in to. The app asks the person or drops it; it is not kept. */
    public class OtherTenant(public val tenant: Tenant) : LinkDecision<Nothing>

    /** Not a link of this app, or one that leads nowhere. */
    public data object Unknown : LinkDecision<Nothing>
}

/**
 * Decides whether a link may be opened. Navigating is the app's.
 *
 * A link is never opened with the session of another company, and one that arrives with nobody signed in waits for
 * the sign-in. Only the last link waits, and only while the app is alive. Call it from the main thread.
 */
public class DeepLinks<D : Any>(private val parser: DeepLinkParser, private val routes: LinkRoutes<D>) {
    private var waiting: DeepLink? = null

    /** @param session the current one, or null when nobody is signed in. */
    public fun open(url: String, session: Session?): LinkDecision<D> {
        val link = parser.parse(url) ?: return LinkDecision.Unknown
        // Checked before waiting: a link that leads nowhere is not worth a sign-in.
        routes.match(link) ?: return LinkDecision.Unknown
        if (session == null) {
            waiting = link
            return LinkDecision.Wait
        }
        return decide(link, session)
    }

    /** The link that was waiting, once: call it when a session starts. Null when there was none. */
    public fun resume(session: Session): LinkDecision<D>? {
        val link = waiting ?: return null
        waiting = null
        return decide(link, session)
    }

    /** Forgets the link that was waiting: the person left the sign-in. */
    public fun discard() {
        waiting = null
    }

    private fun decide(link: DeepLink, session: Session): LinkDecision<D> {
        val tenant = link.tenant
        if (tenant != null && tenant != session.tenant) return LinkDecision.OtherTenant(tenant)
        return routes.match(link)?.let { LinkDecision.Open(it) } ?: LinkDecision.Unknown
    }
}
