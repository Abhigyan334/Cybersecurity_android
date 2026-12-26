package dev.ldah.harness.relay

import dev.ldah.harness.audit.JsonValue
import java.util.concurrent.TimeUnit

/**
 * D58: `scrcpy_server_started` / `scrcpy_server_stopped` audit rows (D21).
 *
 * While a tunnel is open the harness polls the device's process list with its own shell
 * (`sh -c "ps -A -o USER,PID,NAME,ARGS"`, `/proc/<pid>/cmdline` is not needed because
 * `ARGS` carries the full command line). The Android 15 kernel comm is `app_process`, so
 * the match is on the argv token `com.genymobile.scrcpy.Server`, not on the comm name.
 *
 * One row each per tunnel session: `started` when the process first appears, `stopped`
 * when it disappears or the tunnel closes. `options_hash` follows D28 for scrcpy-server
 * events: SHA-256 of RFC 8785 `{"args":[...],"scrcpy_server_version":"<version>"}` built
 * from the observed argv (tokens after `com.genymobile.scrcpy.Server`).
 *
 * If the platform hides other-uid processes from an app (hidepid), the poll sees no
 * scrcpy-server and no rows are written; `LDAH_SCRCPY_POLL` logs the process count and
 * whether any other-uid process was visible so the reason is on record.
 */
class ScrcpyServerWatcher(
    private val audit: RelayAudit,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val probe: () -> String? = { defaultPsProbe() },
    private val log: (String) -> Unit,
) {
    data class Observation(
        val user: String?,
        val pid: String,
        val comm: String?,
        val version: String,
        val args: List<String>,
    ) {
        fun afterState(): Map<String, JsonValue> {
            val out = LinkedHashMap<String, JsonValue>()
            pid.toLongOrNull()?.let { out["pid"] = JsonValue.Num(it.toDouble()) }
            user?.let { out["user"] = JsonValue.Str(it) }
            comm?.let { out["comm"] = JsonValue.Str(it) }
            out["scrcpy_server_version"] = JsonValue.Str(version)
            out["matched"] = JsonValue.Str(MARKER)
            return out
        }
    }

    private class Session(val command: VerifiedCommand) {
        @Volatile var active = true
        var thread: Thread? = null
        var started = false
        var stopped = false
        var observed: Observation? = null
        var polls = 0
    }

    private val lock = Any()

    @Volatile
    private var session: Session? = null

    fun onTunnelOpened(command: VerifiedCommand) {
        val current = Session(command)
        synchronized(lock) { session = current }
        val thread = Thread({ pollLoop(current) }, "ldah-scrcpy-watch").apply { isDaemon = true }
        current.thread = thread
        thread.start()
    }

    /** Drops the poll thread and writes `scrcpy_server_stopped` if the server was seen. */
    fun onTunnelClosed(command: VerifiedCommand, reason: String) {
        val current = synchronized(lock) {
            val s = session
            if (s != null && s.command.sessionId == command.sessionId) {
                session = null
                s
            } else {
                null
            }
        } ?: return
        current.active = false
        current.thread?.interrupt()
        synchronized(current) {
            if (current.started && !current.stopped) {
                current.stopped = true
                writeStopped(current, current.observed, reason)
            }
        }
        log(
            "LDAH_SCRCPY_POLL_SUMMARY session=${current.command.sessionId} polls=${current.polls} " +
                "scrcpy_seen=${if (current.started) "yes" else "no"}",
        )
    }

    private fun pollLoop(current: Session) {
        var first = true
        while (current.active && !Thread.currentThread().isInterrupted) {
            val output = runCatching { probe() }.getOrNull()
            val observation = parse(output)
            current.polls += 1
            if (first) {
                first = false
                val lines = output.orEmpty().lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toList()
                val sample = lines.take(6).joinToString(" | ").take(260)
                log(
                    "LDAH_SCRCPY_POLL session=${current.command.sessionId} ps_lines=${lines.size} " +
                        "scrcpy=${observation?.pid ?: "none"} sample=$sample",
                )
            }
            synchronized(current) {
                if (!current.active) return
                if (observation != null && !current.started) {
                    current.started = true
                    current.observed = observation
                    val optionsHash = audit.scrcpyOptionsHash(observation.args, observation.version)
                    audit.scrcpyServerStarted(
                        command = current.command,
                        optionsHash = optionsHash,
                        observation = observation.afterState(),
                    )
                    log(
                        "LDAH_SCRCPY_SERVER_STARTED session=${current.command.sessionId} pid=${observation.pid} " +
                            "user=${observation.user ?: "?"} comm=${observation.comm ?: "?"} version=${observation.version}",
                    )
                } else if (observation == null && current.started && !current.stopped) {
                    current.stopped = true
                    val startedObs = current.observed ?: return
                    val optionsHash = audit.scrcpyOptionsHash(startedObs.args, startedObs.version)
                    audit.scrcpyServerStopped(
                        command = current.command,
                        optionsHash = optionsHash,
                        observation = startedObs.afterState(),
                        reason = "process_gone",
                    )
                    log("LDAH_SCRCPY_SERVER_STOPPED session=${current.command.sessionId} reason=process_gone")
                }
            }
            try {
                Thread.sleep(pollIntervalMs)
            } catch (e: InterruptedException) {
                return
            }
        }
    }

    private fun writeStopped(current: Session, observation: Observation?, reason: String) {
        val seen = observation ?: return
        val optionsHash = audit.scrcpyOptionsHash(seen.args, seen.version)
        audit.scrcpyServerStopped(
            command = current.command,
            optionsHash = optionsHash,
            observation = seen.afterState(),
            reason = reason,
        )
        log("LDAH_SCRCPY_SERVER_STOPPED session=${current.command.sessionId} reason=$reason")
    }

    companion object {
        const val MARKER = "com.genymobile.scrcpy.Server"
        const val DEFAULT_POLL_INTERVAL_MS = 750L
        private const val PS_COMMAND = "ps -A -o USER,PID,NAME,ARGS 2>/dev/null || ps -A"

        /** Default probe: `sh -c "ps -A -o USER,PID,NAME,ARGS"` (full argv), plain `ps -A` fallback. */
        fun defaultPsProbe(): String? = runCatching {
            val process = ProcessBuilder("sh", "-c", PS_COMMAND).redirectErrorStream(true).start()
            try {
                val output = process.inputStream.bufferedReader().use { it.readText() }
                process.waitFor(3, TimeUnit.SECONDS)
                output
            } finally {
                runCatching { process.destroy() }
            }
        }.getOrNull()

        /**
         * Finds the scrcpy-server process in `ps` output. The line is
         * `USER PID NAME ARGS...` (for example `shell 5449 sh sh -c ... app_process / com.genymobile.scrcpy.Server 5.0 max_size=992 ...`).
         * Tokens after the marker are the scrcpy-server version and its argument strings.
         */
        fun parse(output: String?): Observation? {
            if (output.isNullOrBlank()) return null
            for (raw in output.lineSequence()) {
                val line = raw.trim()
                if (!line.contains(MARKER)) continue
                val tokens = line.split(Regex("\\s+"))
                val markerIndex = tokens.indexOfFirst { it.contains(MARKER) }
                if (markerIndex < 0) continue
                val before = tokens.subList(0, markerIndex)
                val pid = before.firstOrNull { it.toLongOrNull() != null } ?: continue
                val pidIndex = before.indexOf(pid)
                val user = if (pidIndex > 0) before[0] else null
                val comm = if (pidIndex == 1 && tokens.size > 2) {
                    tokens[2]
                } else {
                    before.lastOrNull()?.takeIf { it != "/" }
                }
                val after = tokens.drop(markerIndex + 1)
                val version = after.firstOrNull() ?: continue
                val args = after.drop(1)
                return Observation(user = user, pid = pid, comm = comm, version = version, args = args)
            }
            return null
        }
    }
}
