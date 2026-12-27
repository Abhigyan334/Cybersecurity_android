package dev.ldah.harness.devoptions

import android.content.Context
import android.content.pm.ApplicationInfo
import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import java.io.File

/**
 * D86 (Slice 18): the developer-options gate, the same off-by-default pattern as the relay's
 * `--test-hooks` flag. Debug-only hooks (the debug P2P entry activity and the debug P2P config
 * store) work only in a debuggable build where `files/devoptions/options.json` contains
 * `{"enabled": true}`. Release builds always return false.
 */
object DeveloperOptions {
    private const val DIR = "devoptions"
    private const val NAME = "options.json"

    fun file(context: Context): File = File(File(context.filesDir, DIR), NAME)

    fun isEnabled(context: Context): Boolean {
        val app = context.applicationContext ?: context
        if ((app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return false
        val f = file(app)
        if (!f.isFile) return false
        val text = runCatching { f.readText() }.getOrNull() ?: return false
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return false
        return (obj.fields["enabled"] as? JsonValue.Bool)?.value == true
    }
}
