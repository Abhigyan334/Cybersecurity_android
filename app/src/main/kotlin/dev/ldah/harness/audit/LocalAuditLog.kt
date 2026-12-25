package dev.ldah.harness.audit

import android.content.Context
import java.io.File
import java.util.UUID

/** Append-only file sink: one canonical JSON row per line. No update or delete method. */
class FileAuditRowSink(private val file: File) : AuditRowSink {
    override fun append(canonicalRowJson: String) {
        file.parentFile?.mkdirs()
        file.appendText(canonicalRowJson + "\n")
    }
}

/** Result of loading and verifying the ledger on startup (D52 B). */
data class LedgerLoad(val ledger: AuditLedger, val check: AuditChain.Check, val healthy: Boolean)

/**
 * Durable local audit log in app-private storage. Resumes the hash chain from disk.
 * The file survives process death and reboot, and it has no update or delete path.
 */
object LocalAuditLog {
    private const val AUDIT_DIR = "audit"
    private const val LEDGER_FILE = "ledger.jsonl"

    fun file(context: Context): File = File(File(context.filesDir, AUDIT_DIR), LEDGER_FILE)

    fun readRows(file: File): List<JsonValue.Obj> = if (file.isFile) {
        file.readLines().filter { it.isNotBlank() }.map { line ->
            JsonParser.parse(line) as? JsonValue.Obj ?: error("audit row is not a JSON object")
        }
    } else {
        emptyList()
    }

    /** Opens the ledger and requires a valid chain. Throws on a broken chain. */
    fun open(context: Context): AuditLedger =
        AuditLedger(FileAuditRowSink(file(context)), NoopOriginSigner(), readRows(file(context)))

    /**
     * D52 B: load and verify on startup. Recomputes the chain from row 0.
     *
     * A broken chain (or an unreadable file) appends an `audit_chain_broken` row and
     * returns healthy = false. The scope gate then refuses to arm any capture family
     * until the chain is repaired. Rows are only appended, never changed.
     */
    fun loadAndVerify(
        file: File,
        deviceId: String?,
        campaignId: String,
        actorId: String,
        commandId: String = UUID.randomUUID().toString(),
    ): LedgerLoad {
        var parseError: Throwable? = null
        val rows = try {
            readRows(file)
        } catch (t: Throwable) {
            parseError = t
            emptyList()
        }
        val check = if (parseError != null) {
            AuditChain.Check(false, null, "ledger_unreadable: ${parseError.javaClass.simpleName}")
        } else {
            AuditChain.verify(rows)
        }
        val ledger = AuditLedger(
            sink = FileAuditRowSink(file),
            signer = NoopOriginSigner(),
            initialRows = rows,
            requireValidInitialRows = false,
        )
        if (!check.valid) {
            val after = LinkedHashMap<String, JsonValue>()
            check.brokenAtSeq?.let { after["broken_at_seq"] = JsonValue.Num(it.toDouble()) }
            check.reason?.let { after["reason"] = JsonValue.Str(it) }
            ledger.append(
                AuditRows.build(
                    commandId = commandId,
                    deviceId = deviceId,
                    campaignId = campaignId,
                    eventType = "audit_chain_broken",
                    action = "audit.chain_verify",
                    commandFamily = "validation",
                    actorId = actorId,
                    status = "failed",
                    errorCode = "chain_broken",
                    after = after,
                ),
            )
        }
        return LedgerLoad(ledger, check, check.valid)
    }

    fun openAndVerify(context: Context, deviceId: String?, campaignId: String, actorId: String): LedgerLoad =
        loadAndVerify(file(context), deviceId, campaignId, actorId)
}
