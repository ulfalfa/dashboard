package de.ulf.dashboard

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class PortalAuthTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val prompts = mutableListOf<PairingRequest?>()
    private val sessions by lazy { SessionStore(File(tmp.root, "s.json"), { now }) }
    private val auth by lazy { PortalAuth(sessions, { PASSWORD }, { prompts += it }, { now }) }

    private fun request(method: String, path: String, body: String = "", address: String = "10.0.0.1", token: String? = null, portal: Boolean = true) =
        HttpRequest(method, path, body, sessionToken = token, userAgent = EDGE_WINDOWS, portalClient = portal, remoteAddress = address)

    private fun pair(address: String = "10.0.0.1"): HttpResponse = auth.handle(request("POST", "/api/pair", address = address))!!

    private fun poll(id: String): HttpResponse = auth.handle(request("GET", "/api/pair/$id"))!!

    private fun state(response: HttpResponse): String = JSONObject(response.body).getString("state")

    private fun id(response: HttpResponse): String = JSONObject(response.body).getString("id")

    private fun cookieOf(response: HttpResponse): String? =
        response.headers["Set-Cookie"]?.substringAfter('=')?.substringBefore(';')?.takeIf { it.isNotEmpty() }

    private fun authorized(token: String?, portal: Boolean = true) = auth.isAuthorized(request("GET", "/api/pages", token = token, portal = portal))

    @Test
    fun approvedPairingHandsOutSessionCookieOnce() {
        val started = pair()
        assertEquals(200, started.status)
        assertEquals(4, JSONObject(started.body).getString("code").length)
        val prompt = prompts.single()!!
        assertEquals("Edge · Windows · 10.0.0.1", prompt.client)
        assertEquals("pending", state(poll(prompt.id)))

        assertTrue(auth.approve(prompt.id))
        assertNull(prompts.last()) // the board hides the prompt
        val approved = poll(prompt.id)
        assertEquals("approved", state(approved))
        val token = cookieOf(approved)!!
        assertTrue(authorized(token))
        assertEquals("expired", state(poll(prompt.id)))
    }

    @Test
    fun cookieOnlyCountsWithPortalHeader() {
        val started = pair()
        auth.approve(id(started))
        val token = cookieOf(poll(id(started)))
        assertFalse(authorized(token, portal = false))
    }

    @Test
    fun rejectedClientMustWaitBeforeAskingAgain() {
        val id = id(pair())
        auth.reject(id)
        assertEquals("rejected", state(poll(id)))
        assertEquals(429, pair().status)
        now += PortalAuth.REJECT_COOLDOWN_MS
        assertEquals(200, pair().status)
    }

    @Test
    fun onlyOnePendingRequestAtATime() {
        val first = id(pair("10.0.0.1"))
        assertEquals(429, pair("10.0.0.2").status)
        val second = id(pair("10.0.0.1")) // the same client asking again replaces its request
        assertEquals("expired", state(poll(first)))
        assertFalse(auth.approve(first))
        assertTrue(auth.approve(second))
    }

    @Test
    fun expiredRequestCannotBeApproved() {
        val id = id(pair())
        now += PortalAuth.PAIRING_TIMEOUT_MS + 1
        assertFalse(auth.approve(id))
        assertEquals("expired", state(poll(id)))
        assertEquals(200, pair("10.0.0.2").status) // the board is free for the next client
    }

    @Test
    fun passwordLoginSetsCookie() {
        val response = auth.handle(request("POST", "/api/login", """{"password":"$PASSWORD"}"""))!!
        assertEquals(200, response.status)
        assertTrue(authorized(cookieOf(response)))
    }

    @Test
    fun wrongPasswordsBlockTheClientForAWhile() {
        repeat(PortalAuth.MAX_LOGIN_FAILURES) {
            val wrong = auth.handle(request("POST", "/api/login", """{"password":"nope"}"""))!!
            assertEquals(401, wrong.status)
            assertFalse(wrong.headers.containsKey("WWW-Authenticate"))
        }
        assertEquals(429, auth.handle(request("POST", "/api/login", """{"password":"$PASSWORD"}"""))!!.status)
        now += PortalAuth.LOGIN_BLOCK_MS
        assertEquals(200, auth.handle(request("POST", "/api/login", """{"password":"$PASSWORD"}"""))!!.status)
    }

    @Test
    fun logoutEndsSession() {
        val token = cookieOf(auth.handle(request("POST", "/api/login", """{"password":"$PASSWORD"}"""))!!)
        val response = auth.handle(request("POST", "/api/logout", token = token))!!
        assertTrue(response.headers["Set-Cookie"]!!.contains("Max-Age=0"))
        assertFalse(authorized(token))
    }

    @Test
    fun basicAuthStillWorksForScripts() {
        val header = "Basic " + java.util.Base64.getEncoder().encodeToString("admin:$PASSWORD".toByteArray())
        assertTrue(auth.isAuthorized(HttpRequest("GET", "/api/status", "", authorization = header)))
    }

    @Test
    fun challengeOnlyForScripts() {
        assertTrue(auth.unauthorized(request("GET", "/api/pages", portal = false)).headers.containsKey("WWW-Authenticate"))
        assertFalse(auth.unauthorized(request("GET", "/api/pages")).headers.containsKey("WWW-Authenticate"))
    }

    @Test
    fun sessionEndpointReportsLoginState() {
        assertEquals(401, auth.handle(request("GET", "/api/session"))!!.status)
        val token = cookieOf(auth.handle(request("POST", "/api/login", """{"password":"$PASSWORD"}"""))!!)
        assertEquals(200, auth.handle(request("GET", "/api/session", token = token))!!.status)
    }

    @Test
    fun otherPathsAreNotHandled() {
        assertNull(auth.handle(request("GET", "/api/pages")))
    }

    @Test
    fun clientLabel() {
        assertEquals("Edge · Windows · 10.0.0.1", ClientLabel.describe(EDGE_WINDOWS, "10.0.0.1"))
        assertEquals("10.0.0.1", ClientLabel.describe("curl/8.4.0", "10.0.0.1"))
        assertEquals("Safari · iOS · 10.0.0.1", ClientLabel.describe(
            "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1",
            "10.0.0.1"))
    }

    private companion object {
        const val PASSWORD = "test-pw"
        const val EDGE_WINDOWS = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36 Edg/131.0.0.0"
    }
}
