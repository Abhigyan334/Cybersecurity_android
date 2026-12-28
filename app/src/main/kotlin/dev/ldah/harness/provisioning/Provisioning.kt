package dev.ldah.harness.provisioning

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.settings.SignallingUrl
import dev.ldah.harness.settings.SignallingUrlCheck
import dev.ldah.harness.transport.Base32
import java.io.FileNotFoundException

/**
 * D104 (Slice 22): build-time provisioning file `assets/ldah_provisioning.json`.
 *
 * Fields: `signalling_url` (existing URL validation), `inventory_id` (128-bit base32, 26
 * lowercase characters) and `mode` ("attended" | "unattended"); optional `indicator`
 * ("on" | "off", default off, D108); optional `ice_servers` (D127, absent = one public
 * STUN entry).
 *
 * D124 (Slice 24): two more optional strings:
 * - `handoff_label`: the filename the exported installer is given (default: the package
 *   name, `dev.ldah.harness`, exported as `dev.ldah.harness.apk`).
 * - `invite_text`: the message that goes into the share sheet
 *   (default: [ProvisioningStore.DEFAULT_INVITE_TEXT]).
 * Both are validated; invalid values fail closed with a code. Absent values use defaults.
 *
 * - absent  -> today's behaviour exactly (manual settings, arm code, attended).
 * - present -> the settings screen shows the values read-only.
 * - invalid -> fail closed: unattended mode is refused with a clear on-device message.
 *
 * The file carries no secret that could run a console; inventory_id only names a room.
 */
enum class ProvisioningMode(val wire: String) {
    ATTENDED("attended"),
    UNATTENDED("unattended"),
    ;

    companion object {
        fun fromWire(value: String?): ProvisioningMode? = entries.firstOrNull { it.wire == value }
    }
}

/** D127 (Slice 25): one ICE server entry from provisioning (STUN/TURN; credentials optional). */
data class ProvisioningIceServer(
    val urls: List<String>,
    val username: String? = null,
    val credential: String? = null,
)

data class Provisioning(
    val signallingUrl: String,
    val inventoryId: String,
    val inventoryIdBytes: ByteArray,
    val mode: ProvisioningMode,
    val indicatorOn: Boolean,
    // D124 (Slice 24): hand-off additions; absent values are the defaults below.
    val handoffLabel: String = ProvisioningStore.DEFAULT_HANDOFF_LABEL,
    val inviteText: String = ProvisioningStore.DEFAULT_INVITE_TEXT,
    // D127 (Slice 25): ICE servers; absent means one public STUN entry.
    val iceServers: List<ProvisioningIceServer> = ProvisioningStore.defaultIceServers(),
)

sealed interface ProvisioningLoad {
    data object Absent : ProvisioningLoad
    data class Valid(val provisioning: Provisioning) : ProvisioningLoad
    data class Invalid(val code: String, val message: String) : ProvisioningLoad
}

object ProvisioningStore {
    const val ASSET = "ldah_provisioning.json"
    const val INVENTORY_CHARS = 26
    const val INVENTORY_BYTES = 16
    private val INVENTORY_RE = Regex("^[a-z2-7]{26}$")

    /** D124: default hand-off filename label (the package name). */
    const val DEFAULT_HANDOFF_LABEL = "dev.ldah.harness"

    /** D124: default invite text for the share sheet. */
    const val DEFAULT_INVITE_TEXT =
        "Install LDAH on this device, then turn on Accessibility for LDAH to finish setup."

    const val HANDOFF_LABEL_MAX = 64
    const val INVITE_TEXT_MAX = 500
    private val HANDOFF_LABEL_RE = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,63}$")

    /** D127 (Slice 25): public STUN entry applied when provisioning has no ice_servers. */
    const val DEFAULT_ICE_URL = "stun:stun.cloudflare.com:3478"
    const val ICE_MAX_ENTRIES = 8
    const val ICE_MAX_URLS = 8
    const val ICE_SECRET_MAX = 512
    private val ICE_SCHEMES = setOf("stun", "stuns", "turn", "turns")

    /** D127: the default ICE list: one public STUN entry (no account, no credential). */
    fun defaultIceServers(): List<ProvisioningIceServer> =
        listOf(ProvisioningIceServer(listOf(DEFAULT_ICE_URL)))

    fun load(context: Context): ProvisioningLoad {
        val text = try {
            context.assets.open(ASSET).use { it.readBytes().toString(Charsets.UTF_8) }
        } catch (e: FileNotFoundException) {
            return ProvisioningLoad.Absent
        } catch (t: Throwable) {
            return ProvisioningLoad.Invalid("asset_error", "Provisioning file could not be read.")
        }
        return parse(text)
    }

    fun parse(text: String): ProvisioningLoad {
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull()
            ?: return ProvisioningLoad.Invalid("malformed", "Provisioning file is not a JSON object.")
        val fields = obj.fields
        val urlRaw = (fields["signalling_url"] as? JsonValue.Str)?.value
            ?: return ProvisioningLoad.Invalid("url_missing", "Provisioning file has no signalling_url.")
        val url = when (val check = SignallingUrl.validate(urlRaw)) {
            is SignallingUrlCheck.Valid -> check.url
            else -> return ProvisioningLoad.Invalid("url_invalid", "Provisioning signalling_url failed validation.")
        }
        val inventoryId = (fields["inventory_id"] as? JsonValue.Str)?.value
            ?: return ProvisioningLoad.Invalid("inventory_missing", "Provisioning file has no inventory_id.")
        if (!INVENTORY_RE.matches(inventoryId)) {
            return ProvisioningLoad.Invalid("inventory_format", "inventory_id must be 26 lowercase base32 characters.")
        }
        val inventoryBytes = Base32.decode(inventoryId, Base32.LOWER)
            ?: return ProvisioningLoad.Invalid("inventory_format", "inventory_id is not valid base32.")
        if (inventoryBytes.size != INVENTORY_BYTES) {
            return ProvisioningLoad.Invalid("inventory_format", "inventory_id must encode 128 bits.")
        }
        val mode = ProvisioningMode.fromWire((fields["mode"] as? JsonValue.Str)?.value)
            ?: return ProvisioningLoad.Invalid("mode_invalid", "mode must be attended or unattended.")
        val indicator = when (val raw = fields["indicator"]) {
            null -> false
            is JsonValue.Bool -> raw.value
            is JsonValue.Str -> when (raw.value.lowercase()) {
                "on" -> true
                "off" -> false
                else -> return ProvisioningLoad.Invalid("indicator_invalid", "indicator must be on or off.")
            }
            else -> return ProvisioningLoad.Invalid("indicator_invalid", "indicator must be on or off.")
        }
        // D124: handoff_label - optional filename label, validated, default package name.
        val handoffLabel = when (val raw = fields["handoff_label"]) {
            null -> DEFAULT_HANDOFF_LABEL
            is JsonValue.Str -> raw.value.takeIf { HANDOFF_LABEL_RE.matches(it) }
                ?: return ProvisioningLoad.Invalid(
                    "handoff_label_invalid",
                    "handoff_label must be 1-64 characters of letters, digits, '.', '_' or '-' and start with a letter or digit.",
                )
            else -> return ProvisioningLoad.Invalid("handoff_label_invalid", "handoff_label must be a string.")
        }
        // D124: invite_text - optional share-sheet message, validated, default message.
        val inviteText = when (val raw = fields["invite_text"]) {
            null -> DEFAULT_INVITE_TEXT
            is JsonValue.Str -> raw.value.takeIf { validInviteText(it) }
                ?: return ProvisioningLoad.Invalid(
                    "invite_text_invalid",
                    "invite_text must be 1-$INVITE_TEXT_MAX printable characters.",
                )
            else -> return ProvisioningLoad.Invalid("invite_text_invalid", "invite_text must be a string.")
        }
        // D127: ice_servers - optional array of {urls, username?, credential?}; absent means
        // one public STUN entry. Invalid fails closed with ice_servers_invalid.
        val iceServers = when (val raw = fields["ice_servers"]) {
            null -> defaultIceServers()
            is JsonValue.Arr -> parseIceServers(raw) ?: return ProvisioningLoad.Invalid(
                "ice_servers_invalid",
                "ice_servers must be 1-$ICE_MAX_ENTRIES entries of {urls, username?, credential?} with stun, stuns, turn or turns URLs.",
            )
            else -> return ProvisioningLoad.Invalid("ice_servers_invalid", "ice_servers must be an array.")
        }
        return ProvisioningLoad.Valid(
            Provisioning(
                signallingUrl = url,
                inventoryId = inventoryId,
                inventoryIdBytes = inventoryBytes,
                mode = mode,
                indicatorOn = indicator,
                handoffLabel = handoffLabel,
                inviteText = inviteText,
                iceServers = iceServers,
            ),
        )
    }

    /** D127: strict ice_servers parse. Unknown keys, bad URLs or non-string secrets fail closed. */
    private fun parseIceServers(arr: JsonValue.Arr): List<ProvisioningIceServer>? {
        if (arr.items.isEmpty() || arr.items.size > ICE_MAX_ENTRIES) return null
        val out = ArrayList<ProvisioningIceServer>()
        for (item in arr.items) {
            val o = item as? JsonValue.Obj ?: return null
            val rawUrls = o.fields["urls"]
            val urls = when (rawUrls) {
                is JsonValue.Str -> listOf(rawUrls.value)
                is JsonValue.Arr -> rawUrls.items.map { (it as? JsonValue.Str)?.value ?: return null }
                else -> return null
            }
            if (urls.isEmpty() || urls.size > ICE_MAX_URLS) return null
            val clean = ArrayList<String>()
            for (u in urls) {
                val url = u.trim()
                if (!validIceUrl(url)) return null
                clean.add(url)
            }
            var username: String? = null
            var credential: String? = null
            for ((key, value) in o.fields) {
                if (key == "urls") continue
                if (key != "username" && key != "credential") return null
                val s = (value as? JsonValue.Str)?.value ?: return null
                if (s.length > ICE_SECRET_MAX || s.any { ch -> ch.code < 0x20 || ch.code == 0x7f }) return null
                if (key == "username") username = s else credential = s
            }
            out.add(ProvisioningIceServer(clean, username, credential))
        }
        return out
    }

    private fun validIceUrl(url: String): Boolean {
        if (url.isEmpty() || url.length > 256) return false
        val colon = url.indexOf(':')
        if (colon <= 0) return false
        val scheme = url.substring(0, colon).lowercase()
        if (scheme !in ICE_SCHEMES) return false
        val rest = url.substring(colon + 1)
        if (rest.isEmpty()) return false
        return rest.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }
    }

    /** D124: non-blank, at most 500 chars, no control characters except newline. */
    private fun validInviteText(text: String): Boolean {
        if (text.isBlank() || text.length > INVITE_TEXT_MAX) return false
        return text.none { ch -> ch != '\n' && (ch.code < 0x20 || ch.code == 0x7f) }
    }
}
