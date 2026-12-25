package dev.ldah.harness.audit

import android.content.Context
import java.io.File

/** Append-only file sink: one canonical JSON row per line. No update or delete method. */
class FileAuditRowSink(private val file: File) : AuditRowSink {
    override fun append(canonicalRowJson: String) {
        file.parentFile?.mkdirs()
        file.appendText(canonicalRowJson + "\n")
    }
}

/** Durable local audit log in app-private storage. Resumes the hash chain from disk. */
object LocalAuditLog {
    fun open(context: Context): AuditLedger {
        val file = File(File(context.filesDir, AUDIT_DIR), LEDGER_FILE)
        val rows = if (file.isFile) {
            file.readLines().filter { it.isNotBlank() }.map { line ->
                JsonParser.parse(line) as? JsonValue.Obj ?: error("audit row is not a JSON object")
            }
        } else {
            emptyList()
        }
        return AuditLedger(FileAuditRowSink(file), NoopOriginSigner(), rows)
    }

    private const val AUDIT_DIR = "audit"
    private const val LEDGER_FILE = "ledger.jsonl"
}
