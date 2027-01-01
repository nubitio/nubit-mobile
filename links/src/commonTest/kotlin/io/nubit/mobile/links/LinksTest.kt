package io.nubit.mobile.links

import io.nubit.mobile.session.SecureStore
import io.nubit.mobile.session.Session
import io.nubit.mobile.session.SessionManager
import io.nubit.mobile.session.TenantPolicy
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest

private sealed interface Destination {
    data class Sale(val id: Int, val tab: String?) : Destination

    data object Inbox : Destination
}

private class MemoryStore : SecureStore {
    private val values = mutableMapOf<String, String>()

    override fun read(key: String): String? = values[key]

    override fun write(key: String, value: String) {
        values[key] = value
    }

    override fun remove(key: String) {
        values.remove(key)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class LinksTest {
    private val policy = TenantPolicy(setOf("lency.app"), developmentOrigins = setOf("http://localhost:8000"))
    private val acme = policy.resolve("https://acme.lency.app")!!
    private val globex = policy.resolve("https://globex.lency.app")!!
    private val parser = DeepLinkParser(policy, scheme = "lency", pathPrefix = "app")
    private val routes = LinkRoutes<Destination>()
        .route("sales/{id}") { params, query -> params.getValue("id").toIntOrNull()?.let { Destination.Sale(it, query["tab"]) } }
        .route("inbox") { _, _ -> Destination.Inbox }

    private suspend fun TestScope.session(tenant: io.nubit.mobile.session.Tenant): Session =
        SessionManager(MemoryStore(), policy, io = UnconfinedTestDispatcher(testScheduler)).start(tenant, "a1", "r1")

    @Test
    fun aLinkIsOfThisAppOnlyIfItsServerIs() {
        val link = parser.parse("https://acme.lency.app/app/sales/12?tab=pagos&note=caf%C3%A9+con+leche#top")!!
        assertEquals(Triple(acme, "sales/12", mapOf("tab" to "pagos", "note" to "café con leche")), Triple(link.tenant, link.path, link.query))
        assertEquals("inbox", parser.parse("http://localhost:8000/app/inbox/")?.path)
        assertEquals("", parser.parse("https://acme.lency.app/app")?.path)

        assertNull(parser.parse("https://acme.evil.app/app/sales/12"))
        assertNull(parser.parse("https://acme.lency.app@evil.app/app/sales/12"))
        assertNull(parser.parse("http://acme.lency.app/app/sales/12"))
        assertNull(parser.parse("https://acme.lency.app/other/sales/12"))
        assertNull(parser.parse("https://acme.lency.app/application/sales/12"))
        assertNull(parser.parse("ftp://acme.lency.app/app/inbox"))
        assertNull(parser.parse("sales/12"))
    }

    @Test
    fun theAppsOwnSchemeNamesTheCompanyOrNone() {
        val any = parser.parse("lency://sales/12?tab=pagos")!!
        assertEquals(Triple(null, "sales/12", mapOf("tab" to "pagos")), Triple(any.tenant, any.path, any.query))
        val named = parser.parse("LENCY://inbox?tenant=globex")!!
        assertEquals(Triple(globex, "inbox", emptyMap<String, String>()), Triple(named.tenant, named.path, named.query))
        assertEquals(acme, parser.parse("lency://inbox?tenant=https%3A%2F%2Facme.lency.app")?.tenant)

        assertNull(parser.parse("lency://inbox?tenant=https%3A%2F%2Facme.evil.app"))
        assertNull(DeepLinkParser(policy).parse("lency://inbox"))
    }

    @Test
    fun aPathLeadsToADestinationOfTheAppOrNowhere() {
        fun match(url: String) = parser.parse(url)?.let(routes::match)

        assertEquals(Destination.Sale(12, "pagos"), match("lency://sales/12?tab=pagos"))
        assertEquals(Destination.Inbox, match("https://acme.lency.app/app/inbox"))
        assertNull(match("lency://sales/abc"))
        assertNull(match("lency://sales"))
        assertNull(match("lency://sales/12/lines"))
        assertNull(match("lency://sales//"))
    }

    @Test
    fun aLinkOpensOnlyInItsOwnCompany() = runTest {
        val links = DeepLinks(parser, routes)
        val inAcme = session(acme)

        assertEquals(LinkDecision.Open(Destination.Sale(12, null)), links.open("https://acme.lency.app/app/sales/12", inAcme))
        assertEquals(LinkDecision.Open(Destination.Inbox), links.open("lency://inbox", inAcme))
        assertEquals(globex, assertIs<LinkDecision.OtherTenant>(links.open("https://globex.lency.app/app/sales/12", inAcme)).tenant)
        assertEquals(LinkDecision.Unknown, links.open("https://acme.lency.app/app/reports", inAcme))
        assertEquals(LinkDecision.Unknown, links.open("https://acme.evil.app/app/inbox", inAcme))
        // Nothing of the above was kept for later.
        assertNull(links.resume(inAcme))
    }

    @Test
    fun aLinkWithNobodySignedInWaitsForTheSignInAndIsGivenOnce() = runTest {
        val links = DeepLinks(parser, routes)

        assertEquals(LinkDecision.Unknown, links.open("lency://reports", null))
        assertEquals(LinkDecision.Wait, links.open("https://acme.lency.app/app/inbox", null))
        assertEquals(LinkDecision.Wait, links.open("https://acme.lency.app/app/sales/12", null))

        val inAcme = session(acme)
        assertEquals(LinkDecision.Open(Destination.Sale(12, null)), links.resume(inAcme))
        assertNull(links.resume(inAcme))
    }

    @Test
    fun aWaitingLinkIsNotOpenedInAnotherCompanyNorAfterLeavingTheSignIn() = runTest {
        val links = DeepLinks(parser, routes)

        links.open("https://acme.lency.app/app/sales/12", null)
        val inGlobex = session(globex)
        assertEquals(acme, assertIs<LinkDecision.OtherTenant>(links.resume(inGlobex)).tenant)
        assertNull(links.resume(inGlobex))

        links.open("lency://inbox", null)
        links.discard()
        assertNull(links.resume(inGlobex))
    }
}
