package com.zoffl.mybot.device

import org.junit.Assert.*
import org.junit.Test

class HiddenDisplayPoolTest {
    private class Display(var hasTask: Boolean = true)

    @Test
    fun sequentialOwnersReuseOneDisplayAndRejectThePreviousOwner() {
        val pool = HiddenDisplayPool<Display>()
        var created = 0
        val factory = HiddenDisplayPool.Factory { created++; Display() }
        val first = pool.acquire("first", factory)
        assertSame(first, pool.owned("first"))
        assertTrue(pool.release("first", 100))
        assertNull(pool.owned("first"))
        assertSame(first, pool.acquire("second", factory))
        assertNull(pool.owned("first"))
        assertSame(first, pool.owned("second"))
        assertFalse(pool.release("first", 200))
        assertSame(first, pool.owned("second"))
        assertEquals(1, created)
    }

    @Test
    fun anActiveOwnerKeepsTheDisplayPastSixtySeconds() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first") { Display() }
        assertNull(pool.expire(pool.generation, 600_000))
        assertSame(display, pool.owned("first"))
        try {
            pool.acquire("second") { fail("A busy display must not be created"); Display() }
            fail("A second owner acquired an active display")
        } catch (error: IllegalStateException) { assertEquals("busy", error.message) }
        assertSame(display, pool.owned("first"))
    }

    @Test
    fun anIdleDisplayExpiresAtSixtySecondsWhileItsTaskStillExists() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first") { Display() }
        pool.release("first", 20_000)
        val generation = pool.generation
        assertNull(pool.expire(generation, 79_999))
        assertTrue(display.hasTask)
        assertSame(display, pool.expire(generation, 80_000))
        assertNull(pool.owned("first"))
        assertNull(pool.expire(generation, 80_001))
        assertNotSame(display, pool.acquire("second") { Display() })
    }

    @Test
    fun reacquiringCancelsThePreviousDeadlineAndStartsANewDeadlineOnRelease() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first") { Display() }
        pool.release("first", 0)
        val oldGeneration = pool.generation
        assertSame(display, pool.acquire("second") { Display() })
        assertNull(pool.expire(oldGeneration, 60_000))
        assertSame(display, pool.owned("second"))
        pool.release("second", 70_000)
        val generation = pool.generation
        assertFalse(pool.release("first", 90_000))
        assertNull(pool.expire(oldGeneration, 130_000))
        assertNull(pool.expire(generation, 129_999))
        assertSame(display, pool.expire(generation, 130_000))
    }

    @Test
    fun anEmptyDisplayRemainsReusableDuringItsIdleWindow() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first") { Display(false) }
        pool.release("first", 500)
        assertNull(pool.expire(pool.generation, 60_499))
        assertSame(display, pool.acquire("second") { Display() })
    }

    @Test
    fun failedCreationDoesNotKeepAnOwnerOrADisplay() {
        val pool = HiddenDisplayPool<Display>()
        try {
            pool.acquire("first") { throw IllegalStateException("creation_failed") }
            fail("Creation succeeded")
        } catch (error: IllegalStateException) { assertEquals("creation_failed", error.message) }
        assertNull(pool.owned("first"))
        assertFalse(pool.release("first", 0))
        val display = pool.acquire("second") { Display() }
        assertSame(display, pool.owned("second"))
    }

    @Test
    fun destroyingTheDisplayInvalidatesOwnersAndOldCallbacks() {
        val pool = HiddenDisplayPool<Display>()
        val first = pool.acquire("first") { Display() }
        pool.release("first", 0)
        val generation = pool.generation
        assertSame(first, pool.destroy())
        assertNull(pool.destroy())
        val second = pool.acquire("second") { Display() }
        assertNotSame(first, second)
        assertNull(pool.owned("first"))
        assertNull(pool.expire(generation, 600_000))
        assertSame(second, pool.owned("second"))
    }
}
