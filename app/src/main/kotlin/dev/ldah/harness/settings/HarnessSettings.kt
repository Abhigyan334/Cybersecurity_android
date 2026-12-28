package dev.ldah.harness.settings

import android.content.Context
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import dev.ldah.harness.transport.ShellTransportSetting
import java.io.File

/**
 * D86 (Slice 18): harness settings stored with the other harness settings
 * (`files/settings/settings.json`). The signalling URL is operator-editable, validated
 * (`wss://<host>[:port][/path]`, or `ws://127.0.0.1[:port][/path]` only) and has no default:
 * an empty value means P2P is not configured and arming is refused (fail closed).
 */
data class HarnessSettings(
    val signallingUrl: String? = null,
    // D115 (Slice 23): shell transport for unattended onboarding: auto | wireless | fixed (default auto).
    val shellTransport: ShellTransportSetting = ShellTransportSetting.AUTO,
)

sealed interface SignallingUrlCheck {
    data class Valid(val url: String) : SignallingUrlCheck
    data object Empty : SignallingUrlCheck
    data class Invalid(val code: String, val message: String) : SignallingUrlCheck
}

object SignallingUrl {
    private val HOST_RE = Regex("^[A-Za-z0-9]([A-Za-z0-9.-]*[A-Za-z0-9])?$")

    /** Validates and normalizes an operator-entered signalling URL. */
    fun validate(raw: String?): SignallingUrlCheck {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return SignallingUrlCheck.Empty
        if (text.any { it.isWhitespace() || it.code < 0x20 } || text.contains('@')) {
            return SignallingUrlCheck.Invalid("url_format", "URL must not contain spaces or userinfo")
        }
        val sep = text.indexOf("://")
        if (sep <= 0) return SignallingUrlCheck.Invalid("url_format", "URL needs a scheme")
        val scheme = text.substring(0, sep).lowercase()
        if (scheme != "wss" && scheme != "ws") {
            return SignallingUrlCheck.Invalid("url_scheme", "scheme must be wss:// (or ws:// to 127.0.0.1)")
        }
        val rest = text.substring(sep + 3)
        if (rest.isEmpty()) return SignallingUrlCheck.Invalid("url_format", "URL has no host")
        if (rest.contains('?') || rest.contains('#')) {
            return SignallingUrlCheck.Invalid("url_format", "URL must not contain a query or fragment")
        }
        val slash = rest.indexOf('/')
        val authority = if (slash >= 0) rest.substring(0, slash) else rest
        val path = if (slash >= 0) rest.substring(slash) else ""
        if (authority.isEmpty()) return SignallingUrlCheck.Invalid("url_format", "URL has no host")
        val colon = authority.lastIndexOf(':')
        val host = if (colon >= 0) authority.substring(0, colon) else authority
        val portText = if (colon >= 0) authority.substring(colon + 1) else null
        if (host.isEmpty() || !HOST_RE.matches(host)) {
            return SignallingUrlCheck.Invalid("url_host", "host is not valid")
        }
        if (portText != null) {
            val port = portText.toIntOrNull()
            if (port == null || port !in 1..65535) {
                return SignallingUrlCheck.Invalid("url_format", "port is not valid")
            }
        }
        if (scheme == "ws" && host != "127.0.0.1") {
            return SignallingUrlCheck.Invalid("ws_loopback_only", "ws:// is allowed only to 127.0.0.1; use wss://")
        }
        return SignallingUrlCheck.Valid("$scheme://$authority$path")
    }
}

class HarnessSettingsStore(private val file: File) {
    fun load(): HarnessSettings {
        if (!file.isFile) return HarnessSettings()
        val text = runCatching { file.readText() }.getOrNull() ?: return HarnessSettings()
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return HarnessSettings()
        val url = (obj.fields["signalling_url"] as? JsonValue.Str)?.value?.takeIf { it.isNotBlank() }
        val transport =
            ShellTransportSetting.fromWire((obj.fields["shell_transport"] as? JsonValue.Str)?.value)
                ?: ShellTransportSetting.AUTO
        return HarnessSettings(signallingUrl = url, shellTransport = transport)
    }

    fun save(settings: HarnessSettings) {
        runCatching {
            file.parentFile?.mkdirs()
            val fields = linkedMapOf<String, JsonValue>()
            settings.signallingUrl?.let { fields["signalling_url"] = JsonValue.Str(it) }
            fields["shell_transport"] = JsonValue.Str(settings.shellTransport.wire)
            file.writeText(Rfc8785.canonicalize(JsonValue.Obj(fields)))
        }
    }

    companion object {
        fun file(context: Context): File = File(File(context.filesDir, "settings"), "settings.json")
        fun load(context: Context): HarnessSettings = HarnessSettingsStore(file(context)).load()
    }
}
