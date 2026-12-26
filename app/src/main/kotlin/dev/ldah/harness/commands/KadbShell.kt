package dev.ldah.harness.commands

import android.content.Context
import com.flyfishxu.kadb.Kadb
import com.flyfishxu.kadb.cert.KadbCert
import com.flyfishxu.kadb.cert.KadbCertPolicy
import dev.ldah.harness.pairing.AssetIdentity
import dev.ldah.harness.pairing.SealedKeyStore
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/** One shell call result: exit code and combined output. */
data class ShellResult(val exitCode: Int, val output: String)

/** Shell connection abstraction: runs one command as the shell user (UID 2000). */
fun interface ShellConnection {
    fun exec(command: String): ShellResult?
}

/**
 * D60/D63: the Kadb shell connection to the device loopback ADB port (D21), using the
 * harness paired key (D46, [SealedKeyStore]). Commands run in the Kadb shell session
 * (UID 2000), never in the app process (the app uid cannot inject input or read
 * other-package state: INJECT_EVENTS, hidepid).
 */
class KadbShell(
    private val context: Context,
    private val asset: String,
    private val port: Int,
    private val log: (String) -> Unit = {},
) : ShellConnection, ShellTransfer {
    private val configured = AtomicBoolean(false)

    override fun exec(command: String): ShellResult? = runCatching {
        ensureIdentity()
        Kadb.create("127.0.0.1", port).use { kadb ->
            val response = kadb.shell(command)
            ShellResult(response.exitCode, response.allOutput)
        }
    }.getOrElse { t ->
        log("LDAH_SHELL_FAILED error=${t.javaClass.simpleName} verb=${command.split(' ').take(2).joinToString(" ")}")
        null
    }

    /**
     * D70 A: push a verified APK to a path the UID-2000 shell can read (/data/local/tmp),
     * over the same paired-key ADB connection. Returns false on any failure.
     */
    override fun push(file: File, remotePath: String): Boolean = runCatching {
        ensureIdentity()
        Kadb.create("127.0.0.1", port).use { kadb -> kadb.push(file, remotePath) }
        true
    }.getOrElse { t ->
        log("LDAH_SHELL_PUSH_FAILED error=${t.javaClass.simpleName}")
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
