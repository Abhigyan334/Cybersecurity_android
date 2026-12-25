package dev.ldah.harness.enrollment

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import java.io.File

/** Device class used by the scope gate (D52 A, D52 C). UNENROLLED is a runtime default, never stored. */
enum class DeviceClass {
    LAB_INFRA,
    TEST_TARGET,
    UNENROLLED,
}

data class LabNetwork(val ssid: String, val bssid: String? = null)

/**
 * Enrollment record (D52 A). Loaded and validated against enrollment.schema.json on
 * startup. Stored app-private at `files/enrollment/record.json`.
 *
 * The record contains NO SECRETS. Sealing at rest (D23) is deferred to the vault slice.
 */
data class EnrollmentRecord(
    val enrollmentId: String,
    val deviceId: String,
    val deviceClass: DeviceClass,
    val campaignId: String,
    val labNetworks: List<LabNetwork>,
    val enrolledAt: String,
    val assetTag: String?,
)

/** Result of loading the enrollment record (D52 A). */
sealed interface EnrollmentLoad {
    data class Enrolled(val record: EnrollmentRecord) : EnrollmentLoad

    /** Missing or invalid record: the harness runs in the safe default. */
    data class SafeDefault(val reason: String) : EnrollmentLoad {
        val deviceClass: DeviceClass get() = DeviceClass.UNENROLLED
    }
}

/**
 * Validates a parsed JSON value against enrollment.schema.json (draft 5).
 * Pure Kotlin, no Android or third-party dependency.
 */
object EnrollmentValidator {
    private val UUID_PATTERN =
        Regex("^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
    private val ASSET_TAG_PATTERN = Regex("^[A-Za-z0-9._-]+$")
    private val BSSID_PATTERN = Regex("^([0-9A-Fa-f]{2}:){5}[0-9A-Fa-f]{2}$")
    private val DATE_TIME_PATTERN =
        Regex("^\\d{4}-\\d{2}-\\d{2}T\\d{2}:\\d{2}:\\d{2}(\\.\\d+)?(Z|[+-]\\d{2}:\\d{2})$")
    private val REQUIRED_KEYS = listOf(
        "enrollment_id", "device_id", "device_class", "campaign_id", "lab_networks", "enrolled_at",
    )
    private val ALLOWED_KEYS = (REQUIRED_KEYS + "asset_tag").toSet()

    fun validate(value: JsonValue): EnrollmentLoad {
        val obj = value as? JsonValue.Obj ?: return EnrollmentLoad.SafeDefault("not_an_object")
        val fields = obj.fields
        val unknown = fields.keys - ALLOWED_KEYS
        if (unknown.isNotEmpty()) return EnrollmentLoad.SafeDefault("unknown_fields:${unknown.sorted()}")
        val missing = REQUIRED_KEYS.firstOrNull { it !in fields }
        if (missing != null) return EnrollmentLoad.SafeDefault("missing_$missing")

        val enrollmentId = (fields["enrollment_id"] as? JsonValue.Str)?.value
            ?.takeIf { UUID_PATTERN.matches(it) }
            ?: return EnrollmentLoad.SafeDefault("bad_enrollment_id")
        val deviceId = (fields["device_id"] as? JsonValue.Str)?.value
            ?.takeIf { it.isNotBlank() }
            ?: return EnrollmentLoad.SafeDefault("bad_device_id")
        val assetTag = if ("asset_tag" in fields) {
            (fields["asset_tag"] as? JsonValue.Str)?.value
                ?.takeIf { ASSET_TAG_PATTERN.matches(it) }
                ?: return EnrollmentLoad.SafeDefault("bad_asset_tag")
        } else {
            null
        }
        val deviceClass = when ((fields["device_class"] as? JsonValue.Str)?.value) {
            "LAB_INFRA" -> DeviceClass.LAB_INFRA
            "TEST_TARGET" -> DeviceClass.TEST_TARGET
            else -> return EnrollmentLoad.SafeDefault("bad_device_class")
        }
        val campaignId = (fields["campaign_id"] as? JsonValue.Str)?.value
            ?.takeIf { it.isNotBlank() }
            ?: return EnrollmentLoad.SafeDefault("bad_campaign_id")
        val enrolledAt = (fields["enrolled_at"] as? JsonValue.Str)?.value
            ?.takeIf { DATE_TIME_PATTERN.matches(it) }
            ?: return EnrollmentLoad.SafeDefault("bad_enrolled_at")
        val networks = validateNetworks(fields["lab_networks"] as? JsonValue.Arr)
            ?: return EnrollmentLoad.SafeDefault("bad_lab_networks")

        return EnrollmentLoad.Enrolled(
            EnrollmentRecord(
                enrollmentId = enrollmentId,
                deviceId = deviceId,
                deviceClass = deviceClass,
                campaignId = campaignId,
                labNetworks = networks,
                enrolledAt = enrolledAt,
                assetTag = assetTag,
            ),
        )
    }

    private fun validateNetworks(arr: JsonValue.Arr?): List<LabNetwork>? {
        if (arr == null) return null
        if (arr.items.size > 8) return null
        val out = ArrayList<LabNetwork>()
        for (item in arr.items) {
            val obj = item as? JsonValue.Obj ?: return null
            if (obj.fields.keys.any { it != "ssid" && it != "bssid" }) return null
            val ssid = (obj.fields["ssid"] as? JsonValue.Str)?.value
                ?.takeIf { it.isNotEmpty() && it.length <= 32 }
                ?: return null
            val bssid = if ("bssid" in obj.fields) {
                (obj.fields["bssid"] as? JsonValue.Str)?.value
                    ?.takeIf { BSSID_PATTERN.matches(it) }
                    ?: return null
            } else {
                null
            }
            out.add(LabNetwork(ssid, bssid))
        }
        return out
    }
}

/** Loads the app-private enrollment record `files/enrollment/record.json` (D52 A). */
object EnrollmentStore {
    private const val DIR = "enrollment"
    private const val FILE_NAME = "record.json"

    fun file(context: Context): File = File(File(context.filesDir, DIR), FILE_NAME)

    fun load(context: Context): EnrollmentLoad = load(file(context))

    fun load(file: File): EnrollmentLoad {
        if (!file.isFile) return EnrollmentLoad.SafeDefault("record_missing")
        val text = runCatching { file.readText() }.getOrElse { return EnrollmentLoad.SafeDefault("record_unreadable") }
        val parsed = runCatching { JsonParser.parse(text) }.getOrElse { return EnrollmentLoad.SafeDefault("invalid_json") }
        return EnrollmentValidator.validate(parsed)
    }
}
