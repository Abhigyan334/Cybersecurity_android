package dev.ldah.harness.relay

import android.content.Context
import android.util.Log
import dev.ldah.harness.HarnessGuardrails
import dev.ldah.harness.commands.AccessibilityInput
import dev.ldah.harness.commands.CommandDispatcher
import dev.ldah.harness.commands.InputExecutor
import dev.ldah.harness.commands.ShellInput
import dev.ldah.harness.enrollment.EnrollmentLoad
import dev.ldah.harness.persistence.HarnessAccessibilityService
import java.util.concurrent.atomic.AtomicReference

/**
 * D55: starts the relay channel on a worker thread. Called by the debug-only
 * RelayDebugActivity (or any in-app trigger).
 *
 * Config: release uses the hard-coded constants; debug reads the app-private
 * `files/relay/config.json` so CI can pin a per-run certificate and relay key.
 * Without a provisioned config the channel stays off (fail closed).
 */
object RelayRunner {
    const val TAG = "LdahRelay"

    @Volatile
    private var started = false

    fun start(context: Context) {
        synchronized(this) {
            if (started) return
            started = true
        }
        val app = context.applicationContext ?: context
        Thread({
            val log: (String) -> Unit = { line -> Log.i(TAG, line) }
            try {
                val config = RelayConfigStore.load(app)
                log(
                    "LDAH_RELAY_CONFIG endpoint=${config.endpoint} provisioned=${config.isProvisioned()} " +
                        "device_port=${config.devicePort} heartbeat_ms=${config.heartbeatMs}",
                )
                if (!config.isProvisioned()) {
                    log("LDAH_RELAY_DISABLED reason=not_provisioned")
                    return@Thread
                }
                val guard = HarnessGuardrails.init(app)
                val record = (guard.enrollment as? EnrollmentLoad.Enrolled)?.record
                val deviceId = record?.deviceId ?: guard.asset
                val deviceClass = guard.deviceClass.name
                val publicKey = Ed25519Keys.publicKeyFromSpki(config.relayPublicKeySpki)
                log("LDAH_RELAY_KEY_LOADED signing_key_id=${config.signingKeyId}")
                val audit = RelayAudit(guard.ledger, deviceId, guard.campaignId, guard.hostName)
                val clientRef = AtomicReference<RelayClient?>(null)
                // D58: poll for scrcpy-server while a tunnel is open.
                val scrcpyWatcher = ScrcpyServerWatcher(audit = audit, log = log)
                val tunnel = RelayTunnel(
                    audit = audit,
                    gate = guard.scopeGate,
                    devicePort = config.devicePort,
                    sendBinary = { bytes -> clientRef.get()?.sendBinary(bytes) },
                    sendText = { text -> clientRef.get()?.sendText(text) },
                    log = log,
                    scrcpyWatcher = scrcpyWatcher,
                )
                // D59: the input family goes through the single command dispatcher (scope gate).
                val inputExecutor = InputExecutor(
                    accessibility = { HarnessAccessibilityService.instance?.let { AccessibilityInput(it) } },
                    shell = ShellInput(),
                )
                val dispatcher = CommandDispatcher(
                    ledger = guard.ledger,
                    gate = guard.scopeGate,
                    deviceId = deviceId,
                    campaignId = guard.campaignId,
                    actorId = guard.hostName,
                    executors = InputExecutor.handlers(inputExecutor),
                )
                val client = RelayClient(
                    config = config,
                    publicKey = publicKey,
                    info = RelayClient.RegisterInfo(
                        deviceId = deviceId,
                        assetTag = guard.asset,
                        deviceClass = deviceClass,
                        campaignId = guard.campaignId,
                    ),
                    audit = audit,
                    tunnel = tunnel,
                    dispatcher = dispatcher,
                    log = log,
                )
                clientRef.set(client)
                log("LDAH_RELAY_START device_id=$deviceId asset_tag=${guard.asset} device_class=$deviceClass campaign=${guard.campaignId}")
                client.runForever()
            } catch (t: Throwable) {
                log("LDAH_RELAY_FAIL error=${t.javaClass.simpleName} detail=${t.message ?: ""}")
            }
        }, "ldah-relay").start()
    }
}
