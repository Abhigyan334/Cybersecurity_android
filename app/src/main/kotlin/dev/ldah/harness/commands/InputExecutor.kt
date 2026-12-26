package dev.ldah.harness.commands

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.pairing.AssetIdentity
import dev.ldah.harness.pairing.SealedKeyStore
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/** One input subsystem: Accessibility gestures or the shell `input` command. */
interface InputActions {
    fun tap(x: Int, y: Int): Boolean
    fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean
    fun key(key: String): Boolean
}

/**
 * D59 input family handler (actions `input.tap`, `input.swipe`, `input.key`).
 *
 * Accessibility first: `dispatchGesture` for tap/swipe, `performGlobalAction` for
 * back / home / recents. Shell `input` is the fallback. The outcome names what ran
 * (`implementation`: `accessibility`, `shell` or `none`) so the ledger row records it.
 * Arguments are validated and hashed, never stored or logged.
 */
class InputExecutor(
    private val accessibility: () -> InputActions?,
    private val shell: InputActions,
) {
    fun tap(args: Map<String, JsonValue>): ExecutionOutcome {
        val x = intArg(args, "x", 0, MAX_COORD) ?: return invalid("x, y")
        val y = intArg(args, "y", 0, MAX_COORD) ?: return invalid("x, y")
        if (args.keys != setOf("x", "y")) return invalid("x, y")
        return run({ it.tap(x, y) }, { it.tap(x, y) })
    }

    fun swipe(args: Map<String, JsonValue>): ExecutionOutcome {
        val keys = setOf("x1", "y1", "x2", "y2", "duration_ms")
        val x1 = intArg(args, "x1", 0, MAX_COORD) ?: return invalid("x1, y1, x2, y2, duration_ms")
        val y1 = intArg(args, "y1", 0, MAX_COORD) ?: return invalid("x1, y1, x2, y2, duration_ms")
        val x2 = intArg(args, "x2", 0, MAX_COORD) ?: return invalid("x1, y1, x2, y2, duration_ms")
        val y2 = intArg(args, "y2", 0, MAX_COORD) ?: return invalid("x1, y1, x2, y2, duration_ms")
        val duration = intArg(args, "duration_ms", 0, MAX_DURATION_MS) ?: return invalid("x1, y1, x2, y2, duration_ms")
        if (args.keys != keys) return invalid("x1, y1, x2, y2, duration_ms")
        return run(
            { it.swipe(x1, y1, x2, y2, duration.coerceAtLeast(1)) },
            { it.swipe(x1, y1, x2, y2, duration) },
        )
    }

    fun key(args: Map<String, JsonValue>): ExecutionOutcome {
        val key = (args["key"] as? JsonValue.Str)?.value
        if (key == null || key !in KEYS || args.keys != setOf("key")) return invalid("key (back | home | recents)")
        return run({ it.key(key) }, { it.key(key) })
    }

    private fun run(
        accessibilityAction: (InputActions) -> Boolean,
        shellAction: (InputActions) -> Boolean,
    ): ExecutionOutcome {
        val a11y = runCatching { accessibility() }.getOrNull()
        if (a11y != null && runCatching { accessibilityAction(a11y) }.getOrDefault(false)) {
            return ExecutionOutcome(ok = true, implementation = IMPL_ACCESSIBILITY)
        }
        if (runCatching { shellAction(shell) }.getOrDefault(false)) {
            return ExecutionOutcome(
                ok = true,
                implementation = IMPL_SHELL,
                summary = if (a11y == null) "accessibility service not bound" else "accessibility action failed",
            )
        }
        return ExecutionOutcome(
            ok = false,
            errorCode = "input_failed",
            implementation = IMPL_NONE,
            summary = if (a11y == null) "accessibility service not bound; shell input failed" else "accessibility action failed; shell input failed",
        )
    }

    private fun invalid(expected: String): ExecutionOutcome =
        ExecutionOutcome(false, "invalid_args", IMPL_NONE, "expected $expected")

    private fun intArg(args: Map<String, JsonValue>, key: String, min: Int, max: Int): Int? {
        val n = (args[key] as? JsonValue.Num)?.value ?: return null
        if (n != n.toLong().toDouble()) return null
        val v = n.toLong()
        if (v < min || v > max) return null
        return v.toInt()
    }

    companion object {
        const val ACTION_TAP = "input.tap"
        const val ACTION_SWIPE = "input.swipe"
        const val ACTION_KEY = "input.key"
        val ACTIONS = setOf(ACTION_TAP, ACTION_SWIPE, ACTION_KEY)
        val KEYS = setOf("back", "home", "recents")

        const val IMPL_ACCESSIBILITY = "accessibility"
        const val IMPL_SHELL = "shell"
        const val IMPL_NONE = "none"

        private const val MAX_COORD = 20_000
        private const val MAX_DURATION_MS = 60_000

        /** Handlers keyed by action name for [CommandDispatcher.withExecutors]. */
        fun handlers(executor: InputExecutor): Map<String, CommandHandler> = mapOf(
            ACTION_TAP to CommandHandler { args -> executor.tap(args) },
            ACTION_SWIPE to CommandHandler { args -> executor.swipe(args) },
            ACTION_KEY to CommandHandler { args -> executor.key(args) },
        )
    }
}

/** D59 primary path: Accessibility gestures (tap / swipe) and global actions (key). */
class AccessibilityInput(private val service: AccessibilityService) : InputActions {
    override fun tap(x: Int, y: Int): Boolean {
        val path = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, TAP_MS))
            .build()
        return dispatch(gesture)
    }

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean {
        val path = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val gesture = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(path, 0L, durationMs.coerceAtLeast(1).toLong()))
            .build()
        return dispatch(gesture)
    }

    override fun key(key: String): Boolean {
        val action = when (key) {
            "back" -> AccessibilityService.GLOBAL_ACTION_BACK
            "home" -> AccessibilityService.GLOBAL_ACTION_HOME
            "recents" -> AccessibilityService.GLOBAL_ACTION_RECENTS
            else -> return false
        }
        return runCatching { service.performGlobalAction(action) }.getOrDefault(false)
    }

    private fun dispatch(gesture: GestureDescription): Boolean {
        val latch = CountDownLatch(1)
        val completed = AtomicBoolean(false)
        val accepted = runCatching {
            service.dispatchGesture(
                gesture,
                object : AccessibilityService.GestureResultCallback() {
                    override fun onCompleted(gestureDescription: GestureDescription?) {
                        completed.set(true)
                        latch.countDown()
                    }

                    override fun onCancelled(gestureDescription: GestureDescription?) {
                        latch.countDown()
                    }
                },
                null,
            )
        }.getOrDefault(false)
        if (!accepted) return false
        return latch.await(GESTURE_TIMEOUT_MS, TimeUnit.MILLISECONDS) && completed.get()
    }

    private companion object {
        const val TAP_MS = 50L
        const val GESTURE_TIMEOUT_MS = 3_000L
    }
}

/**
 * D60 fallback path: the shell `input` command through the Kadb shell connection (UID 2000),
 * not from the app process (the app uid cannot inject input: INJECT_EVENTS).
 *
 * The harness holds its own paired ADB key (D46, [SealedKeyStore]) and dials the device
 * loopback ADB port (D21). Commands are built from validated integers and fixed key
 * names only, so nothing from the request reaches the shell as text.
 */
class KadbShellInput(
    private val context: Context,
    private val asset: String,
    private val port: Int,
    private val log: (String) -> Unit = {},
) : InputActions {
    private val configured = java.util.concurrent.atomic.AtomicBoolean(false)

    override fun tap(x: Int, y: Int): Boolean = shell("input tap $x $y")

    override fun swipe(x1: Int, y1: Int, x2: Int, y2: Int, durationMs: Int): Boolean =
        shell("input swipe $x1 $y1 $x2 $y2 ${durationMs.coerceAtLeast(1)}")

    override fun key(key: String): Boolean {
        val code = when (key) {
            "back" -> "KEYCODE_BACK"
            "home" -> "KEYCODE_HOME"
            "recents" -> "KEYCODE_APP_SWITCH"
            else -> return false
        }
        return shell("input keyevent $code")
    }

    private fun shell(command: String): Boolean = runCatching {
        ensureIdentity()
        Kadb.create("127.0.0.1", port).use { kadb ->
            val response = kadb.shell(command)
            if (response.exitCode != 0) {
                log("LDAH_SHELL_INPUT_FAILED exit=${response.exitCode} verb=${command.split(' ').take(2).joinToString(" ")}")
            }
            response.exitCode == 0
        }
    }.getOrElse { t ->
        log("LDAH_SHELL_INPUT_FAILED error=${t.javaClass.simpleName}")
        false
    }

    private fun ensureIdentity() {
        if (configured.get()) return
        synchronized(this) {
            if (configured.get()) return
            KadbCert.configure(
                store = SealedKeyStore(context),
                policy = KadbCertPolicy(subject = KadbCertPolicy.Subject(cn = AssetIdentity.hostName(asset))),
            )
            configured.set(true)
        }
    }
}
