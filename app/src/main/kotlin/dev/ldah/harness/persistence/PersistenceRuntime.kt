package dev.ldah.harness.persistence

import android.content.Context
import android.os.Handler
import android.os.Looper
import dev.ldah.harness.session.KeepAliveService
import java.util.concurrent.CopyOnWriteArrayList

/**
 * D71: process-wide persistence state (disarm flag, guard budget) and the disarm listeners.
 *
 * [disarm] is the single stop path for `disarm_persistence`, release and campaign end: it marks
 * the persisted state disarmed, notifies the listeners (guard, self-heal loop, watchdog) and
 * stops the keep-alive foreground service after the command result had time to leave.
 * Enrollment, pairing and the ADB session stay.
 */
object PersistenceRuntime {
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    @Volatile private var store: PersistenceConfigStore? = null
    @Volatile private var config: PersistenceConfig = PersistenceConfig()

    /** Incremented on every guard config change and disarm; the guard resets its budget on a change. */
    @Volatile
    var configGeneration: Long = 0L
        private set

    @Synchronized
    fun init(context: Context): PersistenceConfig {
        val app = context.applicationContext ?: context
        if (store == null) {
            val created = PersistenceConfigStore(PersistenceConfigStore.file(app))
            store = created
            config = created.load()
        }
        return config
    }

    fun config(context: Context): PersistenceConfig = init(context)

    fun isDisarmed(context: Context): Boolean = init(context).disarmed

    @Synchronized
    fun updateGuardConfig(context: Context, budgetMs: Long?, maxBlocks: Int?): PersistenceConfig {
        val current = init(context)
        val next = current.copy(
            guardBudgetMs = (budgetMs ?: current.guardBudgetMs)
                .coerceIn(PersistenceConfig.MIN_GUARD_BUDGET_MS, PersistenceConfig.MAX_GUARD_BUDGET_MS),
            guardMaxBlocks = (maxBlocks ?: current.guardMaxBlocks)
                .coerceIn(PersistenceConfig.MIN_GUARD_MAX_BLOCKS, PersistenceConfig.MAX_GUARD_MAX_BLOCKS),
        )
        config = next
        store?.save(next)
        configGeneration += 1
        return next
    }

    fun addDisarmListener(listener: (String) -> Unit) {
        listeners.addIfAbsent(listener)
    }

    fun removeDisarmListener(listener: (String) -> Unit) {
        listeners.remove(listener)
    }

    /** D71 F: suspends guards, self-heal, the keep-alive FGS and the watchdog (all stop conditions). */
    @Synchronized
    fun disarm(context: Context, reason: String) {
        val app = context.applicationContext ?: context
        val current = init(app)
        if (!current.disarmed) {
            val next = current.copy(disarmed = true)
            config = next
            store?.save(next)
        }
        configGeneration += 1
        for (listener in listeners) runCatching { listener(reason) }
        // Let the signed command result leave before the foreground service goes away.
        runCatching {
            Handler(Looper.getMainLooper()).postDelayed({ KeepAliveService.stop(app) }, 800L)
        }
    }
}
