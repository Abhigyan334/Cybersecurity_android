package dev.ldah.harness.onboarding

import android.content.Context
import dev.ldah.harness.R
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue

/**
 * Label/id phrasebook (D47b). AOSP Settings labels and resource ids live in
 * res/raw/phrasebook_aosp_wireless_debugging.json, not hard-coded in Kotlin.
 */
data class Phrasebook(
    val id: String,
    val version: Int,
    val settingsPackage: String,
    val screenTitle: String,
    val screenContentDesc: String,
    val switchLabel: String,
    val labels: Map<String, String>,
    val ids: Map<String, String>,
    val regexes: Map<String, String>,
) {
    fun label(key: String): String = labels[key] ?: error("phrasebook label missing: $key")
    fun viewId(key: String): String = ids[key] ?: error("phrasebook id missing: $key")
    fun regex(key: String): Regex = Regex(regexes[key] ?: error("phrasebook regex missing: $key"))

    companion object {
        const val LABEL_DEVELOPER_OPTIONS = "developer_options"
        const val LABEL_USE_DEVELOPER_OPTIONS = "use_developer_options"
        const val LABEL_USB_DEBUGGING = "usb_debugging"
        const val LABEL_WIRELESS_DEBUGGING = "wireless_debugging"
        const val LABEL_USE_WIRELESS_DEBUGGING = "use_wireless_debugging"
        const val LABEL_PAIR_WITH_CODE = "pair_with_code"
        const val LABEL_PAIR_WITH_QR = "pair_with_qr"
        const val LABEL_ALLOW_DIALOG_TITLE = "allow_dialog_title"
        const val LABEL_ALWAYS_ALLOW = "always_allow"
        const val LABEL_ALLOW = "allow"
        const val LABEL_IP_ADDRESS_AND_PORT = "ip_address_and_port"
        const val LABEL_SETTINGS_GEAR = "settings_gear"

        const val ID_TITLE = "title"
        const val ID_SUMMARY = "summary"
        const val ID_SWITCH_BAR = "switch_bar"
        const val ID_SWITCH_TEXT = "switch_text"
        const val ID_SWITCH_WIDGET = "switch_widget"
        const val ID_RECYCLER_VIEW = "recycler_view"
        const val ID_PAIRING_CODE = "pairing_code"
        const val ID_IP_ADDR = "ip_addr"

        const val REGEX_PAIRING_CODE = "pairing_code"
        const val REGEX_HOST_PORT = "host_port"

        fun load(context: Context): Phrasebook =
            context.resources.openRawResource(R.raw.phrasebook_aosp_wireless_debugging)
                .bufferedReader(Charsets.UTF_8)
                .use { parse(it.readText()) }

        fun parse(json: String): Phrasebook {
            val root = JsonParser.parse(json) as? JsonValue.Obj
                ?: error("phrasebook must be a JSON object")
            val screen = root.obj("screen")
            return Phrasebook(
                id = root.str("id"),
                version = (root.num("version")).toInt(),
                settingsPackage = root.str("settings_package"),
                screenTitle = screen.str("title"),
                screenContentDesc = screen.str("content_desc"),
                switchLabel = screen.str("switch_label"),
                labels = root.obj("labels").stringMap(),
                ids = root.obj("ids").stringMap(),
                regexes = root.obj("regex").stringMap(),
            )
        }

        private fun JsonValue.Obj.obj(key: String): JsonValue.Obj =
            fields[key] as? JsonValue.Obj ?: error("phrasebook field '$key' must be an object")

        private fun JsonValue.Obj.str(key: String): String =
            (fields[key] as? JsonValue.Str)?.value ?: error("phrasebook field '$key' must be a string")

        private fun JsonValue.Obj.num(key: String): Double =
            (fields[key] as? JsonValue.Num)?.value ?: error("phrasebook field '$key' must be a number")

        private fun JsonValue.Obj.stringMap(): Map<String, String> =
            fields.mapValues { (k, v) ->
                (v as? JsonValue.Str)?.value ?: error("phrasebook entry '$k' must be a string")
            }
    }
}
