package de.ulf.dashboard

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketException
import java.util.concurrent.Executors

/** What the server parsed from one request; [sessionToken] is the portal session cookie, [remoteAddress] the client IP. */
class HttpRequest(
    val method: String,
    val path: String,
    val body: String,
    val authorization: String? = null,
    val sessionToken: String? = null,
    val userAgent: String? = null,
    val portalClient: Boolean = false,
    val remoteAddress: String = "",
)

/**
 * Minimal blocking HTTP/1.1 server: one request per connection.
 * The portal page itself is public (it holds no data and shows the login); login and pairing go to [auth],
 * everything else needs a session or Basic auth and is delegated to [ConfigApi].
 */
class HttpServer(
    private val port: Int,
    private val api: ConfigApi,
    private val auth: PortalAuth,
    private val log: (String) -> Unit,
) {

    private class BadRequest(message: String) : Exception(message)

    private var serverSocket: ServerSocket? = null
    private val pool = Executors.newCachedThreadPool { r -> Thread(r).apply { isDaemon = true } }

    /** @throws IOException if the port cannot be bound (e.g. already in use) */
    fun start() {
        val socket = ServerSocket()
        socket.reuseAddress = true
        socket.bind(InetSocketAddress(port))
        serverSocket = socket
        pool.execute { acceptLoop(socket) }
    }

    fun stop() {
        serverSocket?.close()
        pool.shutdownNow()
    }

    private fun acceptLoop(socket: ServerSocket) {
        while (!socket.isClosed) {
            try {
                val client = socket.accept()
                pool.execute { serve(client) }
            } catch (e: SocketException) {
                if (!socket.isClosed) log("accept failed: ${e.message}")
            }
        }
    }

    private fun serve(client: Socket) {
        client.use {
            try {
                it.soTimeout = READ_TIMEOUT_MS
                val response = try {
                    val request = readRequest(DataInputStream(it.getInputStream().buffered()), it.inetAddress?.hostAddress.orEmpty())
                    route(request)
                } catch (e: BadRequest) {
                    HttpResponse(400, "text/plain; charset=utf-8", e.message.orEmpty())
                }
                write(it, response)
            } catch (e: IOException) {
                log("connection failed: ${e.message}")
            }
        }
    }

    private fun route(request: HttpRequest): HttpResponse =
        auth.handle(request) ?: when {
            request.path == "/" -> api.handle(request.method, request.path, request.body)
            auth.isAuthorized(request) -> api.handle(request.method, request.path, request.body)
            else -> auth.unauthorized(request)
        }

    private fun readRequest(input: DataInputStream, remoteAddress: String): HttpRequest {
        val requestLine = readLine(input).split(" ")
        if (requestLine.size < 2) throw BadRequest("Malformed request line")
        val headers = mutableMapOf<String, String>()
        while (true) {
            val header = readLine(input)
            if (header.isEmpty()) break
            headers[header.substringBefore(':').trim().lowercase()] = header.substringAfter(':', "").trim()
        }
        val contentLength = headers["content-length"]?.let { it.toIntOrNull() ?: throw BadRequest("Invalid Content-Length") } ?: 0
        if (contentLength !in 0..MAX_BODY_BYTES) throw BadRequest("Body must be 0-$MAX_BODY_BYTES bytes")
        val body = ByteArray(contentLength).also { input.readFully(it) }
        return HttpRequest(
            method = requestLine[0],
            path = requestLine[1].substringBefore('?'),
            body = body.toString(Charsets.UTF_8),
            authorization = headers["authorization"],
            sessionToken = cookie(headers["cookie"], PortalAuth.COOKIE),
            userAgent = headers["user-agent"],
            portalClient = headers.containsKey(PortalAuth.PORTAL_HEADER.lowercase()),
            remoteAddress = remoteAddress,
        )
    }

    private fun cookie(header: String?, name: String): String? =
        header?.split(';')?.map { it.trim() }?.firstOrNull { it.startsWith("$name=") }?.substringAfter('=')?.takeIf { it.isNotEmpty() }

    private fun readLine(input: DataInputStream): String {
        val line = ByteArrayOutputStream()
        while (true) {
            val b = input.read()
            if (b == -1) throw BadRequest("Connection closed mid-request")
            if (b == '\n'.code) break
            if (b != '\r'.code) line.write(b)
            if (line.size() > MAX_LINE_BYTES) throw BadRequest("Header line too long")
        }
        return line.toString(Charsets.ISO_8859_1.name())
    }

    private fun write(client: Socket, response: HttpResponse) {
        val body = response.body.toByteArray(Charsets.UTF_8)
        val head = "HTTP/1.1 ${response.status} ${reason(response.status)}\r\n" +
            "Content-Type: ${response.contentType}\r\n" +
            "Content-Length: ${body.size}\r\n" +
            "Cache-Control: no-store\r\n" +
            response.headers.entries.joinToString("") { (name, value) -> "$name: $value\r\n" } +
            "Connection: close\r\n\r\n"
        client.getOutputStream().apply {
            write(head.toByteArray(Charsets.ISO_8859_1))
            write(body)
            flush()
        }
    }

    private fun reason(status: Int): String =
        when (status) {
            200 -> "OK"
            400 -> "Bad Request"
            401 -> "Unauthorized"
            404 -> "Not Found"
            405 -> "Method Not Allowed"
            429 -> "Too Many Requests"
            500 -> "Internal Server Error"
            else -> "Error"
        }

    private companion object {
        const val READ_TIMEOUT_MS = 5_000
        const val MAX_BODY_BYTES = 64 * 1024
        const val MAX_LINE_BYTES = 8 * 1024
    }
}
