package dev.ldah.harness.audit

/**
 * Origin signature hook for the audit ledger (slice 4).
 * The real origin key is provisioned in the enrolment slice.
 */
interface OriginSigner {
    val keyId: String
    fun sign(payload: ByteArray): ByteArray
}

/** No-op signer for tests and for the pre-enrolment build. Produces an empty signature. */
class NoopOriginSigner : OriginSigner {
    override val keyId: String = "noop"
    override fun sign(payload: ByteArray): ByteArray = ByteArray(0)
}
