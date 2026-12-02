package de.ulf.dashboard

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Browser sessions of the settings portal, persisted in [file] so they survive an app restart.
 * Only a SHA-256 hash of each token is stored. A session expires after [IDLE_TIMEOUT_MS] without use;
 * every use extends it (sliding expiry). [onChange] receives the number of active sessions.
 */
class SessionStore(
    private val file: File,
    private val clock: () -> Long = System::currentTimeMillis,
    private val onChange: (Int) -> Unit = {},
) {
    private class Session(val label: String, val created: Long, var lastUsed: Long)

    private val random = SecureRandom()
    private var sessions: MutableMap<String, Session>? = null // by token hash; loaded lazily

    /** Creates a session for a client described by [label] and returns its token (the cookie value). */
    @Synchronized
    fun create(label: String): String {
        val token = ByteArray(TOKEN_BYTES).also(random::nextBytes).let { Base64.getUrlEncoder().withoutPadding().encodeToString(it) }
        val now = clock()
        all()[hash(token)] = Session(label, now, now)
        persist()
        changed()
        return token
    }

    /** True if [token] belongs to a session that has not expired; extends its lifetime. */
    @Synchronized
    fun validate(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        val now = clock()
        val all = all()
        val key = hash(token)
        val session = all[key] ?: return false
        if (now - session.lastUsed > IDLE_TIMEOUT_MS) {
            all.remove(key)
            persistQuietly()
            changed()
            return false
        }
        // Writing on every request would wear the flash; the lifetime only needs day precision
        val persistDue = now - session.lastUsed > PERSIST_INTERVAL_MS
        session.lastUsed = now
        if (persistDue) persistQuietly()
        return true
    }

    /** Ends the session of [token] (logout); unknown tokens are ignored. */
    @Synchronized
    fun remove(token: String?) {
        if (token.isNullOrEmpty()) return
        if (all().remove(hash(token)) != null) {
            persistQuietly()
            changed()
        }
    }

    /** Revokes every session, e.g. when a device was lost. @throws IOException if this cannot be persisted */
    @Synchronized
    fun clear() {
        all().clear()
        persist()
        changed()
    }

    @Synchronized
    fun count(): Int = all().size

    private fun all(): MutableMap<String, Session> {
        sessions?.let { return it }
        val loaded = load()
        sessions = loaded
        return loaded
    }

    private fun load(): MutableMap<String, Session> {
        val result = mutableMapOf<String, Session>()
        if (!file.exists()) return result
        val now = clock()
        try {
            val array = JSONArray(file.readText(Charsets.UTF_8))
            for (i in 0 until array.length()) {
                val o = array.getJSONObject(i)
                val session = Session(o.getString("label"), o.getLong("created"), o.getLong("lastUsed"))
                if (now - session.lastUsed <= IDLE_TIMEOUT_MS) result[o.getString("hash")] = session
            }
        } catch (e: JSONException) {
            // A corrupt file only costs a new login per browser; never block the portal because of it
        } catch (e: IOException) {
        }
        return result
    }

    private fun persist() {
        val array = JSONArray()
        all().forEach { (hash, s) ->
            array.put(JSONObject().put("hash", hash).put("label", s.label).put("created", s.created).put("lastUsed", s.lastUsed))
        }
        val tmp = File(file.parentFile, file.name + ".tmp")
        tmp.writeText(array.toString(), Charsets.UTF_8)
        if (!tmp.renameTo(file)) throw IOException("Could not replace ${file.path} - check free storage space and retry")
    }

    /** For bookkeeping writes: the in-memory state stays correct, at worst a restart forgets a timestamp. */
    private fun persistQuietly() {
        try {
            persist()
        } catch (e: IOException) {
        }
    }

    private fun changed() = onChange(all().size)

    private fun hash(token: String): String =
        MessageDigest.getInstance("SHA-256").digest(token.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }

    companion object {
        const val IDLE_TIMEOUT_MS = 30L * 24 * 60 * 60 * 1000
        private const val PERSIST_INTERVAL_MS = 60L * 60 * 1000
        private const val TOKEN_BYTES = 32
    }
}
