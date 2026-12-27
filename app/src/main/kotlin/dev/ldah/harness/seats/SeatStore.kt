package dev.ldah.harness.seats

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.io.File

/**
 * D87 (Slice 18): local seat registry on the harness, enrolled without a relay.
 * Stored app-private at `files/seats/seats.json`. The record holds the seat public key
 * only (never a private key or seed): seat id, public key (base64), key base32 form,
 * 4-character checksum, status (active | revoked), enrollment time and the approval ids.
 */
data class SeatRecord(
    val seatId: String,
    val publicKeyBase64: String,
    val keyBase32: String,
    val checksum: String,
    val status: String,
    val enrolledAt: String,
    val approvalRefs: List<String> = emptyList(),
) {
    val active: Boolean get() = status == "active"
}

class SeatStore(private val file: File) {
    fun load(): List<SeatRecord> {
        if (!file.isFile) return emptyList()
        val text = runCatching { file.readText() }.getOrNull() ?: return emptyList()
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return emptyList()
        val items = (obj.fields["seats"] as? JsonValue.Arr)?.items ?: return emptyList()
        val out = ArrayList<SeatRecord>()
        for (item in items) {
            val o = item as? JsonValue.Obj ?: continue
            val f = o.fields
            fun str(key: String): String? = (f[key] as? JsonValue.Str)?.value
            val seatId = str("seat_id")?.takeIf { it.isNotEmpty() } ?: continue
            val pub = str("public_key")?.takeIf { it.isNotEmpty() } ?: continue
            val status = str("status") ?: "active"
            val refs = (f["approval_refs"] as? JsonValue.Arr)?.items
                ?.mapNotNull { (it as? JsonValue.Str)?.value } ?: emptyList()
            out.add(
                SeatRecord(
                    seatId = seatId,
                    publicKeyBase64 = pub,
                    keyBase32 = str("key_base32") ?: "",
                    checksum = str("key_checksum") ?: "",
                    status = status,
                    enrolledAt = str("enrolled_at") ?: "",
                    approvalRefs = refs,
                ),
            )
        }
        return out
    }

    fun save(seats: List<SeatRecord>) {
        runCatching {
            file.parentFile?.mkdirs()
            val arr = JsonValue.Arr(
                seats.map { s ->
                    JsonValue.Obj(
                        linkedMapOf(
                            "seat_id" to JsonValue.Str(s.seatId),
                            "public_key" to JsonValue.Str(s.publicKeyBase64),
                            "key_base32" to JsonValue.Str(s.keyBase32),
                            "key_checksum" to JsonValue.Str(s.checksum),
                            "status" to JsonValue.Str(s.status),
                            "enrolled_at" to JsonValue.Str(s.enrolledAt),
                            "approval_refs" to JsonValue.Arr(s.approvalRefs.map { JsonValue.Str(it) }),
                        ),
                    )
                },
            )
            file.writeText(Rfc8785.canonicalize(JsonValue.Obj(linkedMapOf("seats" to arr))))
        }
    }

    fun active(): List<SeatRecord> = load().filter { it.active }

    companion object {
        fun file(context: Context): File = File(File(context.filesDir, "seats"), "seats.json")
        fun pendingFile(context: Context): File = File(File(context.filesDir, "seats"), "pending.json")
    }
}
