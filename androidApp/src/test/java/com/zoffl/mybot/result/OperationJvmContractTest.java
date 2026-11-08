package com.zoffl.mybot.result;

import com.zoffl.mybot.util.OperationKt;
import com.zoffl.mybot.util.Result;
import com.zoffl.mybot.util.UserFacingError;

import java.util.concurrent.CancellationException;
import kotlin.Unit;
import kotlin.jvm.functions.Function0;
import kotlin.jvm.functions.Function2;
import org.junit.Test;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;

public final class OperationJvmContractTest {
    @Test
    public void deferredNativeIoFailuresKeepTheirCauseAndCancellationEscapes() {
        final Function2<String, Function0<Unit>, Result<Unit, UserFacingError>> runOperation = OperationKt::operation;
        final SecurityException cause = new SecurityException("Catalog access was denied");
        final UserFacingError error = ResultAssertionsKt.assertFailure(
                runOperation.invoke("load catalog", () -> { throw cause; }));
        assertEquals("Failed to load catalog", error.getMessage());
        assertSame(cause, error.getException());
        final CancellationException cancelled = new CancellationException("cancelled");
        assertSame(cancelled, assertThrows(CancellationException.class,
                () -> runOperation.invoke("load catalog", () -> { throw cancelled; })));
    }
}
