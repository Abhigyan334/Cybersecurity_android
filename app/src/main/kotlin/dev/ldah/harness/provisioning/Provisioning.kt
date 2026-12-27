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
 * ("on" | "off", default off, D108).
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

data class Provisioning(
    val signallingUrl: String,
    val inventoryId: String,
    val inventoryIdBytes: ByteArray,
    val mode: ProvisioningMode,
    val indicatorOn: Boolean,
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
        return ProvisioningLoad.Valid(
            Provisioning(
                signallingUrl = url,
                inventoryId = inventoryId,
                inventoryIdBytes = inventoryBytes,
                mode = mode,
                indicatorOn = indicator,
            ),
        )
    }
}
