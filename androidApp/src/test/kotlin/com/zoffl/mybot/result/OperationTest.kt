package com.zoffl.mybot.result

import com.zoffl.mybot.util.Result
import com.zoffl.mybot.util.operation

import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Test

class OperationTest {
    @Test
    fun successWrapsTheValueAfterSuspension() = runTest {
        val result = operation("load catalog") {
            yield()
            7
        }
        assertEquals(Result.Success(7), result)
    }
}
