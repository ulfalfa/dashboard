package de.ulf.dashboard

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class SessionStoreTest {
    @get:Rule val tmp = TemporaryFolder()

    private var now = 1_000_000L
    private val counts = mutableListOf<Int>()
    private val file by lazy { File(tmp.root, "sessions.json") }

    private fun store() = SessionStore(file, { now }) { counts += it }

    @Test
    fun createdSessionValidatesAndSurvivesRestart() {
        val token = store().create("Edge · Windows · 10.0.0.1")
        assertTrue(store().validate(token))
        assertFalse(store().validate("other"))
        assertFalse(store().validate(null))
    }

    @Test
    fun onlyHashIsStored() {
        val token = store().create("x")
        assertFalse(file.readText().contains(token))
    }

    @Test
    fun expiresAfterThirtyIdleDays() {
        val s = store()
        val token = s.create("x")
        now += SessionStore.IDLE_TIMEOUT_MS + 1
        assertFalse(s.validate(token))
        assertEquals(0, s.count())
    }

    @Test
    fun everyUseExtendsTheLifetimeAlsoAfterRestart() {
        val token = store().create("x")
        repeat(3) {
            now += SessionStore.IDLE_TIMEOUT_MS - 1000
            assertTrue(store().validate(token)) // a new instance each time: the extension must have been persisted
        }
    }

    @Test
    fun removeAndClear() {
        val s = store()
        val a = s.create("a")
        val b = s.create("b")
        s.remove(a)
        assertFalse(s.validate(a))
        assertTrue(s.validate(b))
        s.clear()
        assertFalse(store().validate(b))
        assertEquals(listOf(1, 2, 1, 0), counts)
    }

    @Test
    fun corruptFileMeansNoSessions() {
        file.writeText("{not json")
        val s = store()
        assertEquals(0, s.count())
        assertTrue(s.validate(s.create("x")))
    }
}
