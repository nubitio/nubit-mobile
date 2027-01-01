package io.nubit.mobile.session

/** The origin of a company's server, such as `https://acme.lency.app`. Only [TenantPolicy] makes one. */
public class Tenant internal constructor(public val origin: String) {
    override fun equals(other: Any?): Boolean = other is Tenant && other.origin == origin

    override fun hashCode(): Int = origin.hashCode()

    override fun toString(): String = origin
}

/**
 * Which servers an app may send credentials to: HTTPS subdomains of [domains], on the standard port.
 *
 * @param developmentOrigins exact origins accepted besides those (`http://10.0.2.2:8000`). Debug builds only.
 * @param anyHostInDevelopment accepts any host over HTTPS, and this machine (`localhost`, `127.0.0.1` and the
 *   emulator's `10.0.2.2`) over HTTP on any port: what lets a build be pointed at a staging server. Debug builds only.
 */
public class TenantPolicy(
    private val domains: Set<String>,
    private val developmentOrigins: Set<String> = emptySet(),
    private val anyHostInDevelopment: Boolean = false,
) {
    /** The tenant at [address], or null when the app must not talk to it. A path or a user in it is refused. */
    public fun resolve(address: String): Tenant? {
        val origin = address.trim().lowercase().removeSuffix("/")
        if (origin in developmentOrigins) return Tenant(origin)
        val host = httpsHost.matchEntire(origin)?.groupValues?.get(1)
        return when {
            host == null -> if (anyHostInDevelopment && isThisMachine(origin)) Tenant(origin) else null
            anyHostInDevelopment || domains.any { host.endsWith(".$it") } -> Tenant("https://$host")
            else -> null
        }
    }

    private fun isThisMachine(origin: String): Boolean {
        val port = localHttp.matchEntire(origin)?.groupValues?.get(1) ?: return false
        return port.isEmpty() || port.toInt() in 1..MAX_PORT
    }

    /** The tenant called [slug] under [domain], for a "your company" field. */
    public fun fromSlug(slug: String, domain: String = domains.first()): Tenant? =
        resolve("https://${slug.trim()}.$domain")

    private companion object {
        const val LABEL = "[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"
        const val MAX_PORT = 65_535
        val httpsHost = Regex("""https://($LABEL(?:\.$LABEL)+)(?::443)?""")
        val localHttp = Regex("""http://(?:10\.0\.2\.2|127\.0\.0\.1|localhost)(?::([0-9]{1,5}))?""")
    }
}
