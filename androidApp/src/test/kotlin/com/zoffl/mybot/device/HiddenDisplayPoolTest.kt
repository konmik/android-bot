package com.zoffl.mybot.device

import io.mockk.every
import io.mockk.mockk
import org.junit.Assert.*
import com.zoffl.mybot.util.Result
import com.zoffl.mybot.result.assertSuccess
import com.zoffl.mybot.result.assertFailure
import org.junit.Test
import com.zoffl.mybot.gateway.device.DeviceError
import com.zoffl.mybot.stateful.device.HiddenDisplayPool

class HiddenDisplayPoolTest {
    private class Display(var hasTask: Boolean = true)

    @Test
    fun anEmptyPoolHasNoExpiryUntilADisplayIsReleased() {
        val pool = HiddenDisplayPool<Display>()
        assertNull(pool.expire(pool.state.value.generation, 600_000))
        val display = pool.acquire("owner", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertSame(display, pool.owned("owner"))
        assertNull(pool.expire(pool.state.value.generation, 600_000))
        assertTrue(pool.release("owner", 600_000))
        assertSame(display, pool.expire(pool.state.value.generation, 660_000))
    }

    @Test
    fun sequentialOwnersReuseOneDisplayAndRejectThePreviousOwner() {
        val pool = HiddenDisplayPool<Display>()
        var created = 0
        val factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
created++; Result.Success(Display())
} }
        val first = pool.acquire("first", factory).assertSuccess()
        assertSame(first, pool.owned("first"))
        assertTrue(pool.release("first", 100))
        assertNull(pool.owned("first"))
        assertSame(first, pool.acquire("second", factory).assertSuccess())
        assertNull(pool.owned("first"))
        assertSame(first, pool.owned("second"))
        assertFalse(pool.release("first", 200))
        assertSame(first, pool.owned("second"))
        assertEquals(1, created)
    }

    @Test
    fun anActiveOwnerKeepsTheDisplayPastSixtySeconds() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertNull(pool.expire(pool.state.value.generation, 600_000))
        assertSame(display, pool.owned("first"))
        assertEquals("busy", pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
fail("A busy display must not be created")
            Result.Success(Display())
} }).assertFailure().code)
        assertSame(display, pool.owned("first"))
    }

    @Test
    fun anIdleDisplayExpiresAtSixtySecondsWhileItsTaskStillExists() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertTrue(pool.release("first", 20_000))
        val generation = pool.state.value.generation
        assertNull(pool.expire(generation, 79_999))
        assertTrue(display.hasTask)
        assertSame(display, pool.expire(generation, 80_000))
        assertNull(pool.owned("first"))
        assertNull(pool.expire(generation, 80_001))
        assertNotSame(display, pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess())
    }

    @Test
    fun reacquiringCancelsThePreviousDeadlineAndStartsANewDeadlineOnRelease() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertTrue(pool.release("first", 0))
        val oldGeneration = pool.state.value.generation
        assertSame(display, pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess())
        assertNull(pool.expire(oldGeneration, 60_000))
        assertSame(display, pool.owned("second"))
        assertTrue(pool.release("second", 70_000))
        val generation = pool.state.value.generation
        assertFalse(pool.release("first", 90_000))
        assertNull(pool.expire(oldGeneration, 130_000))
        assertNull(pool.expire(generation, 129_999))
        assertSame(display, pool.expire(generation, 130_000))
    }

    @Test
    fun anEmptyDisplayRemainsReusableDuringItsIdleWindow() {
        val pool = HiddenDisplayPool<Display>()
        val display = pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display(false))
} }).assertSuccess()
        assertTrue(pool.release("first", 500))
        assertNull(pool.expire(pool.state.value.generation, 60_499))
        assertSame(display, pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess())
    }

    @Test
    fun failedCreationDoesNotKeepAnOwnerOrADisplay() {
        val pool = HiddenDisplayPool<Display>()
        assertEquals("creation_failed", pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Failure(DeviceError("creation_failed", "Creation failed."))
} }).assertFailure().code)
        assertNull(pool.owned("first"))
        assertFalse(pool.release("first", 0))
        val display = pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertSame(display, pool.owned("second"))
    }

    @Test
    fun destroyingTheDisplayInvalidatesOwnersAndOldCallbacks() {
        val pool = HiddenDisplayPool<Display>()
        val first = pool.acquire("first", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertTrue(pool.release("first", 0))
        val generation = pool.state.value.generation
        assertSame(first, pool.destroy())
        assertNull(pool.destroy())
        val second = pool.acquire("second", factory = mockk<() -> Result<Display, DeviceError>> { every { this@mockk.invoke() } answers {
Result.Success(Display())
} }).assertSuccess()
        assertNotSame(first, second)
        assertNull(pool.owned("first"))
        assertNull(pool.expire(generation, 600_000))
        assertSame(second, pool.owned("second"))
    }
}
