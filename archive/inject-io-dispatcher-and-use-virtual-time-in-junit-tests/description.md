# Task name
Inject IO dispatcher and use virtual time in JUnit tests

## Task description
Inject the IO dispatcher instead of accessing it directly. Use dispatcher injection to improve test performance. JUnit tests must not wait for real time; use proper test schedulers and advance virtual time. Follow best practices from official documentation.

## Details
- Inject CoroutineDispatcher through constructors using the existing dependency injection setup. Provide Dispatchers.IO in production and a test dispatcher in unit tests.
- Use kotlinx-coroutines-test and runTest for coroutine tests. Inject StandardTestDispatcher(testScheduler), sharing one TestCoroutineScheduler across every test dispatcher in each test.
- Replace sleeps and real-time polling with runCurrent for current work, advanceTimeBy for timed behavior, and advanceUntilIdle for finite pending work. After advanceTimeBy, use runCurrent when asserting work scheduled exactly at the target time.
- For JVM tests that require Dispatchers.Main, replace it with a test dispatcher and restore it after each test. Ensure it shares the same scheduler.
- Use backgroundScope for ongoing test collectors and cancel other long-lived work. Replace external blocking dependencies with controllable test doubles so tests do not wait on real IO.
- Preserve assertions about intermediate states, timing boundaries, completion, and cancellation while removing real-time waits.
- Official Android guidance: https://developer.android.com/kotlin/coroutines/test
- Official coroutine test documentation explains that hardcoded IO and Default dispatchers do not skip delays: https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/
- Official advanceTimeBy semantics: https://kotlinlang.org/api/kotlinx.coroutines/kotlinx-coroutines-test/kotlinx.coroutines.test/advance-time-by.html
