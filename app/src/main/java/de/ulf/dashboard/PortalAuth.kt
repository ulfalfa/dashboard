package de.ulf.dashboard

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/** A browser asking for portal access; shown on the board with its [code] until approved, rejected or [expiresAt]. */
data class PairingRequest(val id: String, val code: String, val client: String, val expiresAt: Long)

/**
 * Who may use the portal and the API:
 * - Browsers get a session cookie, either after someone confirms the access request on the board (pairing)
 *   or by entering the password (for when nobody stands at the board). No HTTP Basic auth dialog is involved,
 *   so it works where browsers block Basic auth on plain HTTP (e.g. managed Edge on Windows).
 * - Scripts keep using HTTP Basic auth with the password.
 * Cookie sessions only count on requests carrying [PORTAL_HEADER]: the portal's own scripts send it, while a
 * foreign page cannot add a custom header to a cross-origin request without a CORS preflight this server never grants.
 */
class PortalAuth(
    private val sessions: SessionStore,
    private val password: () -> String,
    private val onPairing: (PairingRequest?) -> Unit,
    private val clock: () -> Long = System::currentTimeMillis,
) {
    private enum class State { PENDING, APPROVED, REJECTED }

    private class Pairing(val request: PairingRequest, val address: String, var state: State, var decidedAt: Long = 0) {
        var token: String? = null
    }

    private class Failures(var count: Int, var blockedUntil: Long)

    private val random = SecureRandom()
    private val pairings = mutableMapOf<String, Pairing>()
    private val rejectedUntil = mutableMapOf<String, Long>() // by client address
    private val loginFailures = mutableMapOf<String, Failures>() // by client address

    /** Handles the login and pairing endpoints; null for every other path. */
    fun handle(request: HttpRequest): HttpResponse? {
        val path = request.path
        return when {
            path == "/api/pair" -> only(request, "POST") { startPairing(request) }
            path.startsWith("/api/pair/") -> only(request, "GET") { pollPairing(path.removePrefix("/api/pair/")) }
            path == "/api/login" -> only(request, "POST") { login(request) }
            path == "/api/logout" -> only(request, "POST") { logout(request) }
            path == "/api/session" -> only(request, "GET") {
                if (isAuthorized(request)) json(200, JSONObject().put("loggedIn", true)) else unauthorized(request)
            }
            else -> null
        }
    }

    fun isAuthorized(request: HttpRequest): Boolean =
        BasicAuth.isAuthorized(request.authorization, password()) ||
            (request.portalClient && sessions.validate(request.sessionToken))

    /** 401 for [request]; scripts get a Basic auth challenge, the portal does not, so browsers never pop up their own dialog. */
    fun unauthorized(request: HttpRequest): HttpResponse {
        val headers = if (request.portalClient) emptyMap() else mapOf("WWW-Authenticate" to "Basic realm=\"Dashboard\"")
        return error(401, "Login required (portal: confirm on the board or enter the password; scripts: Basic auth, user ${BasicAuth.USER})", headers)
    }

    /** Board tapped "Erlauben". @return false if the request is gone (expired, replaced) or the session could not be stored */
    @Synchronized
    fun approve(id: String): Boolean {
        val pairing = pairings[id]?.takeIf { it.state == State.PENDING && clock() <= it.request.expiresAt } ?: return false
        val token = try {
            sessions.create(pairing.request.client)
        } catch (e: IOException) {
            return false
        }
        pairing.token = token
        decide(pairing, State.APPROVED)
        return true
    }

    /** Board tapped "Ablehnen": the client may not ask again for [REJECT_COOLDOWN_MS]. */
    @Synchronized
    fun reject(id: String) {
        val pairing = pairings[id]?.takeIf { it.state == State.PENDING } ?: return
        rejectedUntil[pairing.address] = clock() + REJECT_COOLDOWN_MS
        decide(pairing, State.REJECTED)
    }

    private fun decide(pairing: Pairing, state: State) {
        pairing.state = state
        pairing.decidedAt = clock()
        onPairing(null)
    }

    @Synchronized
    private fun startPairing(request: HttpRequest): HttpResponse {
        val now = clock()
        prune(now)
        val address = request.remoteAddress
        rejectedUntil[address]?.let {
            return error(429, "Die letzte Anfrage wurde am Board abgelehnt - in ${secondsUntil(it, now)} s erneut versuchen")
        }
        val pending = pairings.values.firstOrNull { it.state == State.PENDING }
        if (pending != null && pending.address != address) {
            // One prompt at a time, so nobody can flood the board or slip a request in next to someone else's
            return error(429, "Am Board wartet bereits eine andere Anfrage - in ${secondsUntil(pending.request.expiresAt, now)} s erneut versuchen")
        }
        pending?.let { pairings.remove(it.request.id) } // the same client asked again: the new code replaces the old one
        val pairingRequest = PairingRequest(
            id = randomToken(),
            code = "%04d".format(random.nextInt(10_000)),
            client = ClientLabel.describe(request.userAgent, address),
            expiresAt = now + PAIRING_TIMEOUT_MS,
        )
        pairings[pairingRequest.id] = Pairing(pairingRequest, address, State.PENDING)
        onPairing(pairingRequest)
        return json(200, JSONObject()
            .put("id", pairingRequest.id)
            .put("code", pairingRequest.code)
            .put("expiresInSeconds", PAIRING_TIMEOUT_MS / 1000))
    }

    @Synchronized
    private fun pollPairing(id: String): HttpResponse {
        prune(clock())
        val pairing = pairings[id] ?: return json(200, JSONObject().put("state", "expired"))
        return when (pairing.state) {
            State.PENDING -> json(200, JSONObject().put("state", "pending"))
            State.REJECTED -> json(200, JSONObject().put("state", "rejected"))
            State.APPROVED -> {
                pairings.remove(id) // the token is handed out exactly once
                json(200, JSONObject().put("state", "approved"), sessionCookie(pairing.token.orEmpty()))
            }
        }
    }

    private fun login(request: HttpRequest): HttpResponse {
        val address = request.remoteAddress
        val now = clock()
        synchronized(this) {
            loginFailures[address]?.takeIf { it.blockedUntil > now }?.let {
                return error(429, "Zu viele Fehlversuche - in ${secondsUntil(it.blockedUntil, now)} s erneut versuchen")
            }
        }
        val given = try {
            JSONObject(request.body).getString("password")
        } catch (e: JSONException) {
            return error(400, "Body must be {\"password\": \"...\"}")
        }
        // Constant-time comparison so response timing does not leak the password
        if (!MessageDigest.isEqual(given.toByteArray(Charsets.UTF_8), password().toByteArray(Charsets.UTF_8))) {
            synchronized(this) {
                val failures = loginFailures.getOrPut(address) { Failures(0, 0) }
                failures.count++
                if (failures.count >= MAX_LOGIN_FAILURES) {
                    failures.count = 0
                    failures.blockedUntil = now + LOGIN_BLOCK_MS
                }
            }
            return error(401, "Falsches Passwort")
        }
        synchronized(this) { loginFailures.remove(address) }
        val token = try {
            sessions.create(ClientLabel.describe(request.userAgent, address))
        } catch (e: IOException) {
            return error(500, "Anmeldung nicht gespeichert: ${e.message}")
        }
        return json(200, JSONObject().put("loggedIn", true), sessionCookie(token))
    }

    private fun logout(request: HttpRequest): HttpResponse {
        sessions.remove(request.sessionToken)
        return json(200, JSONObject().put("loggedIn", false), mapOf("Set-Cookie" to "$COOKIE=; Path=/; Max-Age=0; HttpOnly; SameSite=Strict"))
    }

    private fun prune(now: Long) {
        pairings.values.removeAll {
            if (it.state == State.PENDING) now > it.request.expiresAt else now - it.decidedAt > DECIDED_KEEP_MS
        }
        rejectedUntil.values.removeAll { it <= now }
        loginFailures.values.removeAll { it.count == 0 && it.blockedUntil <= now }
    }

    private fun secondsUntil(time: Long, now: Long): Long = ((time - now + 999) / 1000).coerceAtLeast(1)

    private fun randomToken(): String =
        ByteArray(16).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }

    // The server-side session expires after 30 idle days; the cookie itself may live as long as browsers allow
    private fun sessionCookie(token: String): Map<String, String> =
        mapOf("Set-Cookie" to "$COOKIE=$token; Path=/; Max-Age=$COOKIE_MAX_AGE_S; HttpOnly; SameSite=Strict")

    private fun only(request: HttpRequest, method: String, ok: () -> HttpResponse): HttpResponse =
        if (request.method == method) ok() else error(405, "Use $method on this path")

    private fun json(status: Int, body: JSONObject, headers: Map<String, String> = emptyMap()): HttpResponse =
        HttpResponse(status, JSON, body.toString(), headers)

    private fun error(status: Int, message: String, headers: Map<String, String> = emptyMap()): HttpResponse =
        json(status, JSONObject().put("error", message), headers)

    companion object {
        const val COOKIE = "dashboard_session"
        const val PORTAL_HEADER = "X-Dashboard-Portal"
        const val PAIRING_TIMEOUT_MS = 60_000L
        const val REJECT_COOLDOWN_MS = 30_000L
        const val MAX_LOGIN_FAILURES = 5
        const val LOGIN_BLOCK_MS = 60_000L
        private const val DECIDED_KEEP_MS = 120_000L
        private const val COOKIE_MAX_AGE_S = 400L * 24 * 60 * 60
        private const val JSON = "application/json; charset=utf-8"
    }
}

/** Short human description of a client for the board prompt and the session list, e.g. "Edge · Windows · 10.1.2.34". */
object ClientLabel {
    fun describe(userAgent: String?, address: String): String {
        val ua = userAgent.orEmpty()
        val browser = when {
            "Edg/" in ua -> "Edge"
            "OPR/" in ua -> "Opera"
            "Firefox/" in ua -> "Firefox"
            "Chrome/" in ua -> "Chrome"
            "Safari/" in ua -> "Safari"
            else -> null
        }
        val os = when {
            "Windows" in ua -> "Windows"
            "Android" in ua -> "Android"
            "iPhone" in ua || "iPad" in ua -> "iOS"
            "Mac OS X" in ua -> "macOS"
            "Linux" in ua -> "Linux"
            else -> null
        }
        return listOfNotNull(browser, os, address).joinToString(" · ")
    }
}
