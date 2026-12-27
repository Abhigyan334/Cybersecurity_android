package dev.ldah.harness.p2p

import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.relay.Ed25519Pure
import dev.ldah.harness.transport.Base32
import dev.ldah.harness.transport.HkdfSha256
import java.security.MessageDigest

/** D105/D106/D107 (Slice 22): presence (the doorbell) constants and pure helpers. */
object PresenceProtocol {
    const val PROTOCOL = "ldah/presence/1"
    const val FRAME_TYPE = "presence"
    const val KNOCK_TRANSCRIPT_PREFIX = "ldah/p2p/1|knock/presence/v1"
    const val INTERVAL_MS = 30_000L
    const val BACKOFF_MIN_MS = 1_000L
    const val BACKOFF_MAX_MS = 60_000L
    const val ROSTER_GREY_MS = 90_000L
    const val ROSTER_REMOVE_MS = 15 * 60_000L
    const val KNOCK_MIN_WINDOW_MIN = 1
    const val KNOCK_MAX_WINDOW_MIN = 30
    const val KNOCK_DEFAULT_WINDOW_MIN = 5

    /** D105: device_id = first 8 hex of SHA-256(device public key). Nothing else is sent. */
    fun deviceId(publicKey: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(publicKey).joinToString("") { "%02x".format(it) }.take(8)

    /** D105: reconnect backoff 1, 2, 4, ... 60 s (attempt 1 -> 1 s). */
    fun backoffMs(attempt: Int): Long {
        val shift = (attempt - 1).coerceIn(0, 10)
        return (BACKOFF_MIN_MS shl shift).coerceAtMost(BACKOFF_MAX_MS)
    }

    /** D106: console-supplied window minutes clamped to [1, 30]. */
    fun clampWindowMinutes(requested: Double?): Int {
        val value = requested?.takeIf { it.isFinite() }?.toInt() ?: KNOCK_DEFAULT_WINDOW_MIN
        return value.coerceIn(KNOCK_MIN_WINDOW_MIN, KNOCK_MAX_WINDOW_MIN)
    }
}

/**
 * D105: presence room = base32(HKDF-SHA256(inventory_id, "ldah/presence/v1", 16)), lowercase
 * base32 without padding (26 characters), the same room id shape the signalling service uses.
 */
object PresenceRoom {
    const val INFO = "ldah/presence/v1"
    const val BYTES = 16

    fun derive(inventoryIdBytes: ByteArray): String {
        require(inventoryIdBytes.size == 16) { "inventory_id must be 16 bytes" }
        val okm = HkdfSha256.derive(
            ikm = inventoryIdBytes,
            salt = ByteArray(0),
            info = INFO.toByteArray(Charsets.UTF_8),
            length = BYTES,
        )
        return Base32.encode(okm, Base32.LOWER)
    }
}

/**
 * D106 (room v3): unattended session room, one per device in the inventory:
 * base32(HKDF-SHA256(inventory_id || device_id, "ldah/p2p/room/v3", 16)).
 * The attended room v2 (arm code + seat key) is unchanged.
 */
object SessionRoomV3 {
    const val INFO = "ldah/p2p/room/v3"
    const val BYTES = 16
    private val DEVICE_ID_RE = Regex("^[0-9a-f]{8}$")

    fun derive(inventoryIdBytes: ByteArray, deviceId: String): String {
        require(inventoryIdBytes.size == 16) { "inventory_id must be 16 bytes" }
        require(DEVICE_ID_RE.matches(deviceId)) { "device_id must be 8 lowercase hex characters" }
        val ikm = inventoryIdBytes + deviceId.toByteArray(Charsets.US_ASCII)
        val okm = HkdfSha256.derive(
            ikm = ikm,
            salt = ByteArray(0),
            info = INFO.toByteArray(Charsets.UTF_8),
            length = BYTES,
        )
        return Base32.encode(okm, Base32.LOWER)
    }
}

/**
 * D106: the console knocks in the presence room naming a device_id and a window length.
 * The knock is signed by the enrolled seat key over
 *
 *     "ldah/p2p/1|knock/presence/v1|<presence_room>|<device_id>" || nonce
 *
 * Binding the device_id into the transcript stops a knock for one device from being
 * replayed against another device in the same presence room.
 */
object PresenceKnock {
    fun transcript(presenceRoom: String, deviceId: String, nonce: ByteArray): ByteArray {
        require(nonce.size in 16..64) { "knock nonce must be 16..64 bytes" }
        val prefix = "${PresenceProtocol.KNOCK_TRANSCRIPT_PREFIX}|$presenceRoom|$deviceId"
        return prefix.toByteArray(Charsets.UTF_8) + nonce
    }

    fun verify(
        seatPublicKey: ByteArray,
        presenceRoom: String,
        deviceId: String,
        nonce: ByteArray,
        signature: ByteArray,
    ): Boolean = Ed25519Pure.verify(seatPublicKey, transcript(presenceRoom, deviceId, nonce), signature)
}

/** D105: the presence frame, canonical JSON: { device_id, state, protocol, room, type }. */
object PresenceFrame {
    fun build(presenceRoom: String, deviceId: String, state: String): String {
        require(state == "idle" || state == "busy") { "presence state must be idle or busy" }
        return Rfc8785.canonicalize(
            JsonValue.Obj(
                linkedMapOf(
                    "type" to JsonValue.Str(PresenceProtocol.FRAME_TYPE),
                    "room" to JsonValue.Str(presenceRoom),
                    "device_id" to JsonValue.Str(deviceId),
                    "state" to JsonValue.Str(state),
                    "protocol" to JsonValue.Str(PresenceProtocol.PROTOCOL),
                ),
            ),
        )
    }

    fun bye(presenceRoom: String, deviceId: String, reason: String): String =
        Rfc8785.canonicalize(
            JsonValue.Obj(
                linkedMapOf(
                    "type" to JsonValue.Str("bye"),
                    "room" to JsonValue.Str(presenceRoom),
                    "device_id" to JsonValue.Str(deviceId),
                    "reason" to JsonValue.Str(reason),
                ),
            ),
        )
}
