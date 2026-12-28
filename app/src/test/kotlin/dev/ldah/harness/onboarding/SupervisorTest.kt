package dev.ldah.harness.onboarding

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

/** D110-D116 (Slice 23): onboarding supervisor state machine, preconditions, backoff and store. */
class SupervisorTest {
    private val okEnv = OnboardingEnv(
        provisioned = true,
        unattended = true,
        accessibilityBound = true,
        sessionActive = false,
        onboardingRunning = false,
        wifiConnected = true,
        unlocked = true,
        screenOn = true,
    )
    private val now = 1_000_000_000L

    @Test
    fun allPreconditionsHoldStartsAnAttempt() {
        val decision = SupervisorPolicy.decide(now, okEnv, SupervisorRecord(), "network_available")
        assertEquals(SupervisorPolicy.Decision.Attempt("network_available"), decision)
    }

    @Test
    fun eachPreconditionFailureHasItsOwnReason() {
        assertNull(SupervisorPolicy.preconditionFailure(okEnv))
        assertEquals("not_provisioned", SupervisorPolicy.preconditionFailure(okEnv.copy(provisioned = false)))
        assertEquals("not_unattended", SupervisorPolicy.preconditionFailure(okEnv.copy(unattended = false)))
        assertEquals("already_running", SupervisorPolicy.preconditionFailure(okEnv.copy(onboardingRunning = true)))
        assertEquals("session_active", SupervisorPolicy.preconditionFailure(okEnv.copy(sessionActive = true)))
        assertEquals("accessibility_not_bound", SupervisorPolicy.preconditionFailure(okEnv.copy(accessibilityBound = false)))
        assertEquals("no_wifi", SupervisorPolicy.preconditionFailure(okEnv.copy(wifiConnected = false)))
        assertEquals("device_locked", SupervisorPolicy.preconditionFailure(okEnv.copy(unlocked = false)))
        assertEquals("screen_off", SupervisorPolicy.preconditionFailure(okEnv.copy(screenOn = false)))
    }

    @Test
    fun lockedDeviceWithWifiUpWaitsWithoutAttempt() {
        val locked = okEnv.copy(unlocked = false, screenOn = false)
        val decision = SupervisorPolicy.decide(now, locked, SupervisorRecord(), "user_present")
        assertEquals(SupervisorPolicy.Decision.Wait("device_locked"), decision)
    }

    @Test
    fun noWifiWaitsWithoutAttempt() {
        val offline = okEnv.copy(wifiConnected = false)
        val decision = SupervisorPolicy.decide(now, offline, SupervisorRecord(), "network_lost")
        assertEquals(SupervisorPolicy.Decision.Wait("no_wifi"), decision)
    }

    @Test
    fun doneStateNeverAttemptsAgain() {
        val done = SupervisorRecord(state = SupervisorState.DONE, doneAtMs = now - 1000)
        assertEquals(SupervisorPolicy.Decision.Done, SupervisorPolicy.decide(now, okEnv, done, "start"))
        // A precondition failure still reports the wait reason first (D111).
        assertEquals(
            SupervisorPolicy.Decision.Wait("no_wifi"),
            SupervisorPolicy.decide(now, okEnv.copy(wifiConnected = false), done, "start"),
        )
    }

    @Test
    fun activeSessionBlocksAttempt() {
        val decision = SupervisorPolicy.decide(now, okEnv.copy(sessionActive = true), SupervisorRecord(), "start")
        assertEquals(SupervisorPolicy.Decision.Wait("session_active"), decision)
    }

    @Test
    fun backoffLadderIsExponentialCappedAt30Minutes() {
        assertEquals(60_000L, SupervisorPolicy.backoffMs(1))
        assertEquals(120_000L, SupervisorPolicy.backoffMs(2))
        assertEquals(240_000L, SupervisorPolicy.backoffMs(3))
        assertEquals(480_000L, SupervisorPolicy.backoffMs(4))
        assertEquals(960_000L, SupervisorPolicy.backoffMs(5))
        assertEquals(1_800_000L, SupervisorPolicy.backoffMs(6))
        assertEquals(1_800_000L, SupervisorPolicy.backoffMs(9))
    }

    @Test
    fun oneAttemptPer30MinutesFloorApplies() {
        assertEquals(30 * 60_000L, SupervisorPolicy.ATTEMPT_SPACING_MS)
        assertEquals(now + 1_800_000L, SupervisorPolicy.nextAllowedAtMs(now, 1))
        assertEquals(now + 1_800_000L, SupervisorPolicy.nextAllowedAtMs(now, 6))
        val waiting = SupervisorRecord(
            state = SupervisorState.BACKOFF,
            consecutiveFailures = 1,
            nextAttemptAtMs = now + 60_000L,
        )
        assertEquals(SupervisorPolicy.Decision.Hold("backoff"), SupervisorPolicy.decide(now, okEnv, waiting, "start"))
        assertEquals(
            SupervisorPolicy.Decision.Attempt("start"),
            SupervisorPolicy.decide(now + 60_000L, okEnv, waiting, "start"),
        )
    }

    @Test
    fun failureRecordsBackoffAndNextAttempt() {
        val start = now - 40_000L
        val record = SupervisorRecord(
            state = SupervisorState.CURTAIN,
            attemptTimesMs = listOf(start),
        )
        val result = SupervisorPolicy.afterFailure(now, record, start, "walk_failed")
        val updated = result.first
        assertFalse(result.second)
        assertEquals(SupervisorState.BACKOFF, updated.state)
        assertEquals(1, updated.consecutiveFailures)
        assertEquals(start + SupervisorPolicy.ATTEMPT_SPACING_MS, updated.nextAttemptAtMs)
        assertEquals("walk_failed", updated.lastWaitReason)
    }

    @Test
    fun sixthAttemptIn24hHitsTheCapAndWritesBackoffCount() {
        val times = (0 until 6).map { now - (6 - it) * 10 * 60_000L }
        val record = SupervisorRecord(state = SupervisorState.CURTAIN, attemptTimesMs = times)
        val result = SupervisorPolicy.afterFailure(now, record, times.last(), "walk_failed")
        assertTrue(result.second)
        assertEquals(SupervisorState.BACKOFF, result.first.state)
        assertEquals(times.min() + SupervisorPolicy.DAY_MS, result.first.nextAttemptAtMs)
        assertEquals(
            SupervisorPolicy.Decision.Hold("attempts_24h"),
            SupervisorPolicy.decide(now, okEnv, result.first, "periodic_job"),
        )
    }

    @Test
    fun sixAttemptsInWindowBlockUntilTheOldestExpires() {
        val old = now - SupervisorPolicy.DAY_MS + 1_000L
        val times = listOf(old) + (1 until 6).map { now - 60_000L * (6 - it) }
        val record = SupervisorRecord(state = SupervisorState.BACKOFF, attemptTimesMs = times)
        assertEquals(
            SupervisorPolicy.Decision.Hold("attempts_24h"),
            SupervisorPolicy.decide(now, okEnv, record, "start"),
        )
        assertEquals(
            SupervisorPolicy.Decision.Attempt("start"),
            SupervisorPolicy.decide(old + SupervisorPolicy.DAY_MS + 1L, okEnv, record, "start"),
        )
    }

    @Test
    fun attemptsInWindowDropsEntriesOlderThan24h() {
        val times = listOf(now - SupervisorPolicy.DAY_MS - 1, now - 1_000L, now + 5_000L)
        assertEquals(listOf(now - 1_000L), SupervisorPolicy.attemptsInWindow(times, now))
    }

    @Test
    fun walkGuardAbortsOnDeadlineAndEnvironment() {
        var abort: String? = null
        val guard = WalkGuard(deadlineElapsedMs = 90_000L, clock = { 10_000L }, envAbort = { abort })
        assertNull(guard.abortReason())
        abort = "device_locked"
        assertEquals("device_locked", guard.abortReason())
        abort = null
        val expired = WalkGuard(deadlineElapsedMs = 90_000L, clock = { 90_000L }, envAbort = { null })
        assertEquals("timeout", expired.abortReason())
        assertNull(WalkGuard.NEVER.abortReason())
    }

    @Test
    fun walkLimitsMatchTheDecisions() {
        assertEquals(90_000L, SupervisorPolicy.WALK_MAX_MS)
        assertEquals(120_000L, SupervisorPolicy.CURTAIN_MAX_MS)
        assertEquals(6, SupervisorPolicy.MAX_ATTEMPTS_24H)
        assertEquals(15 * 60_000L, SupervisorPolicy.PERIODIC_JOB_MS)
    }

    @Test
    fun storeRoundTripPersistsStateAcrossReload() {
        val dir = File.createTempFile("ldah-onboarding", "").let { file ->
            file.delete()
            file.mkdirs()
            file
        }
        val store = SupervisorStore(File(dir, "state.json"))
        assertEquals(SupervisorRecord(), store.load())
        val record = SupervisorRecord(
            state = SupervisorState.DONE,
            doneAtMs = now,
            consecutiveFailures = 0,
            nextAttemptAtMs = 0,
            attemptTimesMs = listOf(now - 1000L, now),
            lastWaitReason = null,
            transport = "fixed",
            transportPort = 5555,
            transportDecided = true,
        )
        store.save(record)
        assertEquals(record, store.load())
        val reloaded = store.load()
        assertTrue(reloaded.transportDecided)
        assertEquals("fixed", reloaded.transport)
        assertEquals(5555, reloaded.transportPort)
        assertEquals(SupervisorState.DONE, reloaded.state)
        dir.deleteRecursively()
    }
}
