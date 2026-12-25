package dev.ldah.harness.audit

/**
 * Append-only local audit store (slice 4).
 *
 * Rows are appended, never mutated. The ledger assigns seq, prev_hash, this_hash,
 * ingest_status = "pending" and relay_chain = null. It has no update or delete path.
 * The relay later assigns seq/prev_hash/this_hash on its own ledger; on the local row,
 * ingest_status and relay_chain are local envelope fields and are excluded from hashing.
 */
class AuditLedger(
    private val sink: AuditRowSink,
    private val signer: OriginSigner = NoopOriginSigner(),
    initialRows: List<JsonValue.Obj> = emptyList(),
    requireValidInitialRows: Boolean = true,
) {
    private val entries = ArrayList(initialRows)

    init {
        if (initialRows.isNotEmpty()) {
            val check = AuditChain.verify(initialRows)
            if (requireValidInitialRows) {
                require(check.valid) { "cannot resume ledger: ${check.reason} at seq ${check.brokenAtSeq}" }
            }
        }
    }

    /** Number of appended rows. */
    val size: Int
        @Synchronized get() = entries.size

    /** this_hash of the newest row, or null when the ledger is empty. */
    val lastHash: String?
        @Synchronized get() = entries.lastOrNull()?.let { row ->
            (row.fields[AuditChain.FIELD_THIS_HASH] as? JsonValue.Str)?.value
        }

    /** Copy of the rows in append order. */
    @Synchronized
    fun rows(): List<JsonValue.Obj> = entries.toList()

    /**
     * Appends one row. [fields] must not carry seq, prev_hash, this_hash,
     * ingest_status or relay_chain; the ledger sets them.
     * Returns the full appended row.
     */
    @Synchronized
    fun append(fields: JsonValue.Obj): JsonValue.Obj {
        val reserved = setOf(
            AuditChain.FIELD_SEQ,
            AuditChain.FIELD_PREV_HASH,
            AuditChain.FIELD_THIS_HASH,
            AuditChain.FIELD_INGEST_STATUS,
            AuditChain.FIELD_RELAY_CHAIN,
        )
        val clash = fields.fields.keys.intersect(reserved)
        require(clash.isEmpty()) { "ledger-assigned fields must not be passed: $clash" }

        val seq = entries.size + 1
        val prevHash = lastHash
        val base = LinkedHashMap(fields.fields)
        base[AuditChain.FIELD_SEQ] = JsonValue.Num(seq.toDouble())
        base[AuditChain.FIELD_PREV_HASH] = if (prevHash == null) JsonValue.Null else JsonValue.Str(prevHash)

        val hash = AuditChain.thisHash(prevHash, JsonValue.Obj(base))
        val full = LinkedHashMap(base)
        full[AuditChain.FIELD_THIS_HASH] = JsonValue.Str(hash)
        full[AuditChain.FIELD_INGEST_STATUS] = JsonValue.Str(STATUS_PENDING)
        full[AuditChain.FIELD_RELAY_CHAIN] = JsonValue.Null

        val row = JsonValue.Obj(full)
        val encoded = Rfc8785.canonicalize(row)
        sink.append(encoded)
        entries.add(row)
        return row
    }

    /** Signer wired for the enrolment slice; unused until the real key exists. */
    val originSignerKeyId: String
        get() = signer.keyId

    companion object {
        const val STATUS_PENDING = "pending"
        const val STATUS_ACCEPTED = "accepted"
    }
}

/** Append-only sink. One canonical JSON document per append. No update or delete method. */
interface AuditRowSink {
    fun append(canonicalRowJson: String)
}

/** In-memory sink for tests and for local use before the durable store exists. */
class InMemoryAuditRowSink : AuditRowSink {
    private val lines = ArrayList<String>()
    override fun append(canonicalRowJson: String) {
        lines.add(canonicalRowJson)
    }

    fun lines(): List<String> = lines.toList()
}
