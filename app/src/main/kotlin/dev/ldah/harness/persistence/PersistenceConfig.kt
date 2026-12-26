package dev.ldah.harness.persistence

import dev.ldah.harness.audit.JsonParser
import dev.ldah.harness.audit.JsonValue
import dev.ldah.harness.audit.Rfc8785
import java.io.File

/**
 * D71: persisted persistence-layer state (`files/persistence/state.json`).
 *
 * - `disarmed`: set by `disarm_persistence` (D8 destructive, two approvals) and by the other
 *   stop conditions (release, campaign end). Enrollment, pairing and the ADB session stay.
 * - `guardBudgetMs` / `guardMaxBlocks`: uninstall-dialog block budget (D22 §0(b)); the default
 *   duration is 5 minutes and can be configured so CI can use a short one.
 */
data class PersistenceConfig(
    val disarmed: Boolean = false,
    val guardBudgetMs: Long = DEFAULT_GUARD_BUDGET_MS,
    val guardMaxBlocks: Int = DEFAULT_GUARD_MAX_BLOCKS,
) {
    companion object {
        const val DEFAULT_GUARD_BUDGET_MS = 300_000L
        const val DEFAULT_GUARD_MAX_BLOCKS = 3
        const val MIN_GUARD_BUDGET_MS = 500L
        const val MAX_GUARD_BUDGET_MS = 600_000L
        const val MIN_GUARD_MAX_BLOCKS = 1
        const val MAX_GUARD_MAX_BLOCKS = 20
    }
}

/** Pure file store for [PersistenceConfig]. */
class PersistenceConfigStore(private val file: File) {
    fun load(): PersistenceConfig {
        if (!file.isFile) return PersistenceConfig()
        val text = runCatching { file.readText() }.getOrNull() ?: return PersistenceConfig()
        val obj = runCatching { JsonParser.parse(text) as? JsonValue.Obj }.getOrNull() ?: return PersistenceConfig()
        val fields = obj.fields
        val disarmed = (fields["disarmed"] as? JsonValue.Bool)?.value ?: false
        val budget = (fields["guard_budget_ms"] as? JsonValue.Num)?.value?.toLong()
            ?.coerceIn(PersistenceConfig.MIN_GUARD_BUDGET_MS, PersistenceConfig.MAX_GUARD_BUDGET_MS)
            ?: PersistenceConfig.DEFAULT_GUARD_BUDGET_MS
        val maxBlocks = (fields["guard_max_blocks"] as? JsonValue.Num)?.value?.toInt()
            ?.coerceIn(PersistenceConfig.MIN_GUARD_MAX_BLOCKS, PersistenceConfig.MAX_GUARD_MAX_BLOCKS)
            ?: PersistenceConfig.DEFAULT_GUARD_MAX_BLOCKS
        return PersistenceConfig(disarmed, budget, maxBlocks)
    }

    fun save(config: PersistenceConfig) {
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(
                Rfc8785.canonicalize(
                    JsonValue.Obj(
                        linkedMapOf(
                            "disarmed" to JsonValue.Bool(config.disarmed),
                            "guard_budget_ms" to JsonValue.Num(config.guardBudgetMs.toDouble()),
                            "guard_max_blocks" to JsonValue.Num(config.guardMaxBlocks.toDouble()),
                        ),
                    ),
                ),
            )
        }
    }

    companion object {
        fun file(context: android.content.Context): File =
            File(File(context.filesDir, "persistence"), "state.json")
    }
}
