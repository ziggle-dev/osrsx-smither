package io.osrsx.plugins.skilling

import io.osrsx.api.platform.BreakManager
import io.osrsx.api.PluginContext
import io.osrsx.api.scene.SceneEntity
import io.osrsx.api.get
import io.osrsx.plugin.PluginLog
import io.osrsx.script.StagedScriptBuilder
import io.osrsx.util.Rng

/**
 * The shared per-pass scaffolding every smither ladder needs, expressed as LEADING [StagedScriptBuilder]
 * stages + a before-each side effect instead of a hand-rolled loop — this REPLACES the old `SmitherLoop`
 * (and its Routine-guard port).
 *
 * Declared FIRST in the core stagedScript, so these guard stages match in priority order BEFORE either
 * domain substage runs its own readState — a heavy / side-effecting child pass (an inventory read, a
 * `gearUp()` that banks a hammer) never fires while logged out or on a break:
 *
 *   login → coordination-yield → stop-target → break → auto-dialogue → antiban-idle
 *
 * The always-run upkeep — input-lock maintenance + run-energy management + [beforeEachExtra] — is the
 * [StagedScriptBuilder.beforeEach] hook, gated on being logged in. Input-lock is plugin *policy* (a config
 * toggle), so it lives HERE in the plugin, not in the SDK base. [beforeEachExtra] is where the Blast Furnace
 * refreshes its camera hold EVERY pass (including break / idle passes) so the lease can't lapse mid-run.
 *
 * Stage predicates run on the client thread (the script pump) and stay pure reads; the blocking work
 * (the login flow, run toggling, dialogue clicks) goes through `act { }` onto the actuator drain. The old
 * stop-target guard's `NO_LOOP` return maps to the plugin stop contract via [requestStop].
 *
 * NOTE — the auto-dialogue stage uses `canContinue()` (a "click to continue" prompt), NOT `inDialogue()`: the
 * Blast Furnace ladder drives its OWN option menus (the coffer's Deposit prompt, the foreman's Yes/No fee),
 * so a blanket `inDialogue()` guard would fire on those menus and consume the pass — deadlocking the very
 * option menus a stage is waiting on. `canContinue()` only fires on continue prompts (e.g. a level-up), which
 * both ladders DO want auto-advanced; this matches the old `SmitherLoop` behaviour verbatim.
 */
fun <S> StagedScriptBuilder<S>.smitherPrologue(
    ctx: PluginContext,
    lockInput: () -> Boolean,
    stopReason: () -> String?,
    /** The plugin's stop contract ([io.osrsx.plugin.Plugin.requestStop]) — the old NO_LOOP self-stop. */
    requestStop: () -> Unit,
    /** Status sink (the old routine-level status label) — surfaces the chosen guard on the overlay. */
    status: (String) -> Unit = {},
    beforeEachExtra: () -> Unit = {},
) {
    beforeEach {
        if (ctx.login().isLoggedIn()) {
            val want = lockInput()
            if (want && !ctx.input().isLocked()) ctx.input().lock()
            else if (!want && ctx.input().isLocked()) ctx.input().unlock()
            act("manage-run") { ctx.walker().local.manageRun() }
            beforeEachExtra()
        }
    }
    stage("login", { !ctx.login().isLoggedIn() }) {
        status("login")
        act("login") { ctx.login().login() }
        park(1500)
    }
    stage("yielding", { ctx.coordination().shouldYield() }) { status("yielding"); park(Rng.uniform(1200, 2000)) }
    stage("stopping", { stopReason() != null }) {
        status("stopping")
        PluginLog("smither").i("stopping — ${stopReason()}")
        if (ctx.input().isLocked()) ctx.input().unlock()
        requestStop()
        park(600)
    }
    stage("break", { ctx.services().get<BreakManager>()?.onBreak() == true }) { status("break"); park(Rng.uniform(2000, 5000)) }
    stage("dialogue", { ctx.dialogues().canContinue() }) {
        status("dialogue")
        act("dialogue") { ctx.dialogues().continueAuto() }
        park(Rng.uniform(600, 1000))
    }
    stage("idle", { Rng.chance(IDLE_CHANCE) }) { status("idle"); park(Rng.uniform(IDLE_MIN_MS, IDLE_MAX_MS)) }
}

private const val IDLE_CHANCE = 0.03
private const val IDLE_MIN_MS = 1500L
private const val IDLE_MAX_MS = 4000L

/**
 * Debounced "still busy at the anvil" gate (was `SmitherLoop.stillWorking`): the smithing animation dips to
 * idle for a beat between hammer swings (each item is several game ticks), so a bare not-animating would look
 * like the batch finished and make the routine re-click the anvil mid-batch. Reads busy while animating, and
 * for up to [debounceMs] after idle first appears — only a sustained idle (batch actually done) reads as
 * not-working.
 */
class IdleGate(private val ctx: PluginContext, private val defaultDebounceMs: Long = 600L) {
    private var idleSinceMs = 0L

    fun isAnimating(): Boolean = (ctx.players().localPlayer()?.animation ?: IDLE) != IDLE

    fun stillBusy(debounceMs: Long = defaultDebounceMs): Boolean {
        if (isAnimating()) { idleSinceMs = 0L; return true }
        if (idleSinceMs == 0L) idleSinceMs = System.currentTimeMillis()
        return System.currentTimeMillis() - idleSinceMs < debounceMs
    }

    private companion object { const val IDLE = -1 }
}

/** Can we stand next to [entity] and interact with it? (was `SmitherLoop.canReach`.) */
fun PluginContext.canReach(entity: SceneEntity): Boolean {
    val tile = entity.tile() ?: return false
    return terrain().canReachToInteract(tile)
}
