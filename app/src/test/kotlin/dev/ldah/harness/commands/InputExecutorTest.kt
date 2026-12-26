package dev.ldah.harness.commands

import dev.ldah.harness.audit.JsonValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** D59: input action validation and accessibility-first / shell-fallback selection. */
class InputExecutorTest {

    private class FakeInput(private val result: Boolean) : InputActions {
        val calls = ArrayList<String>()
        override fun tap(x: Int, y: Int): Boolean = record("tap:$x,$y")
        override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
            record("swipe:$x1,$y1,$x2,$y2,$durationMs")
        override fun key(key: String): Boolean = record("key:$key")
        private fun record(call: String): Boolean {
            calls.add(call)
            return result
        }
    }

    private fun args(vararg pairs: Pair<String, JsonValue>): Map<String, JsonValue> = mapOf(*pairs)

    @Test
    fun accessibilityRunsFirstForTapSwipeAndKey() {
        val a11y = FakeInput(true)
        val shell = FakeInput(true)
        val executor = InputExecutor({ a11y }, shell)

        val tap = executor.tap(args("x" to JsonValue.Num(540.0), "y" to JsonValue.Num(960.0)))
        assertTrue(tap.ok)
        assertEquals(InputExecutor.IMPL_ACCESSIBILITY, tap.implementation)
        assertEquals(listOf("tap:540,960"), a11y.calls)
        assertTrue(shell.calls.isEmpty())

        val swipe = executor.swipe(
            args(
                "x1" to JsonValue.Num(100.0), "y1" to JsonValue.Num(900.0),
                "x2" to JsonValue.Num(100.0), "y2" to JsonValue.Num(300.0),
                "duration_ms" to JsonValue.Num(300.0),
            ),
        )
        assertTrue(swipe.ok)
        assertEquals(InputExecutor.IMPL_ACCESSIBILITY, swipe.implementation)

        val key = executor.key(args("key" to JsonValue.Str("recents")))
        assertTrue(key.ok)
        assertEquals("key:recents", a11y.calls.last())
    }

    @Test
    fun shellFallbackRunsWhenAccessibilityIsUnavailableOrFails() {
        val shell = FakeInput(true)
        val notBound = InputExecutor({ null }, shell)
        val tap = notBound.tap(args("x" to JsonValue.Num(1.0), "y" to JsonValue.Num(2.0)))
        assertTrue(tap.ok)
        assertEquals(InputExecutor.IMPL_SHELL, tap.implementation)
        assertEquals(listOf("tap:1,2"), shell.calls)

        val failingA11y = FakeInput(false)
        val refused = InputExecutor({ failingA11y }, shell)
        val swipe = refused.swipe(
            args(
                "x1" to JsonValue.Num(1.0), "y1" to JsonValue.Num(2.0),
                "x2" to JsonValue.Num(3.0), "y2" to JsonValue.Num(4.0),
                "duration_ms" to JsonValue.Num(200.0),
            ),
        )
        assertTrue(swipe.ok)
        assertEquals(InputExecutor.IMPL_SHELL, swipe.implementation)
        assertEquals("accessibility action failed", swipe.summary)
        assertEquals(1, failingA11y.calls.size)
    }

    @Test
    fun withAccessibilityDisabledTheFallbackPathIsExercised() {
        // D60: Accessibility is off (the service is not bound, so the provider returns null);
        // every input action then goes to the shell connection.
        val shell = FakeInput(true)
        val executor = InputExecutor({ null }, shell)

        val tap = executor.tap(args("x" to JsonValue.Num(540.0), "y" to JsonValue.Num(1320.0)))
        assertTrue(tap.ok)
        assertEquals(InputExecutor.IMPL_SHELL, tap.implementation)
        assertEquals("accessibility service not bound", tap.summary)

        val key = executor.key(args("key" to JsonValue.Str("back")))
        assertTrue(key.ok)
        assertEquals(InputExecutor.IMPL_SHELL, key.implementation)
        assertEquals(listOf("tap:540,1320", "key:back"), shell.calls)
    }

    @Test
    fun bothPathsFailingReportsInputFailedAndNamesNone() {
        val executor = InputExecutor({ FakeInput(false) }, FakeInput(false))
        val out = executor.key(args("key" to JsonValue.Str("home")))
        assertFalse(out.ok)
        assertEquals("input_failed", out.errorCode)
        assertEquals(InputExecutor.IMPL_NONE, out.implementation)
    }

    @Test
    fun invalidArgumentsAreRejectedBeforeAnyActionRuns() {
        val a11y = FakeInput(true)
        val shell = FakeInput(true)
        val executor = InputExecutor({ a11y }, shell)

        val missing = executor.tap(args("x" to JsonValue.Num(10.0)))
        assertFalse(missing.ok)
        assertEquals("invalid_args", missing.errorCode)
        assertFalse(missing.summary?.contains("10") ?: false)
        assertNull(missing.implementation?.takeIf { it != InputExecutor.IMPL_NONE })

        val fractional = executor.tap(args("x" to JsonValue.Num(10.5), "y" to JsonValue.Num(20.0)))
        assertEquals("invalid_args", fractional.errorCode)
        val negative = executor.swipe(
            args(
                "x1" to JsonValue.Num(-1.0), "y1" to JsonValue.Num(2.0),
                "x2" to JsonValue.Num(3.0), "y2" to JsonValue.Num(4.0),
                "duration_ms" to JsonValue.Num(200.0),
            ),
        )
        assertEquals("invalid_args", negative.errorCode)
        val badKey = executor.key(args("key" to JsonValue.Str("menu")))
        assertEquals("invalid_args", badKey.errorCode)
        val extra = executor.tap(args("x" to JsonValue.Num(1.0), "y" to JsonValue.Num(2.0), "z" to JsonValue.Num(3.0)))
        assertEquals("invalid_args", extra.errorCode)
        assertTrue(a11y.calls.isEmpty())
        assertTrue(shell.calls.isEmpty())
    }
}
