package edu.illinois.cs.cs125.jeed.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * Admission control: at most [Settings.slots] jobs run at once, and the rest wait in one queue per level.
 *
 * A job holds its slot for its whole run, compilation included. When a slot frees, the first waiter of the
 * highest level that is under its own cap gets it. Jobs can't be preempted, so ordering alone would still let
 * a lower level fill every slot just before higher-level work arrives. Each level therefore has a cap on the
 * slots it may hold ([Level.maxSlots]), which keeps the remainder free for the levels above it.
 *
 * Nothing waits forever. A request arriving at a full queue, or still waiting after [Level.maxWaitMS],
 * is shed with [Shed], which the server answers with `503`.
 */
class Gate(val settings: Settings) {
    /** One request level. [Settings.levels] lists them highest priority first. */
    data class Level(val name: String, val maxSlots: Int, val maxQueued: Int, val maxWaitMS: Long) {
        init {
            require(name.isNotBlank()) { "a level needs a name" }
            require(maxSlots > 0) { "level $name: maxSlots must be positive" }
            require(maxQueued >= 0) { "level $name: maxQueued can't be negative" }
            require(maxWaitMS > 0) { "level $name: maxWaitMS must be positive" }
        }
    }

    data class Settings(val slots: Int, val levels: List<Level>) {
        init {
            require(slots > 0) { "slots must be positive" }
            require(levels.isNotEmpty()) { "the gate needs at least one level" }
            require(levels.map { it.name }.distinct().size == levels.size) { "level names must be unique" }
        }
    }

    enum class ShedReason { QUEUE, WAIT }

    class Shed(val priority: String, val reason: ShedReason) : Exception("shed ($priority, ${reason.name.lowercase()})")

    @Serializable
    data class LevelSnapshot(val name: String, val running: Int, val queued: Int, val admitted: Long, val shed: Long)

    @Serializable
    data class Snapshot(val slots: Int, val running: Int, val levels: List<LevelSnapshot>)

    private class Waiter(val granted: CompletableDeferred<Unit> = CompletableDeferred())

    private class LevelState(val settings: Level) {
        var running = 0
        val queue = ArrayDeque<Waiter>()
        var admitted = 0L
        var shed = 0L
    }

    private val states = settings.levels.map { LevelState(it) }
    private val byName = states.associateBy { it.settings.name }
    private var running = 0

    /** Runs [block] holding a slot, waiting for one if need be. Throws [Shed] instead of waiting too long. */
    suspend fun <T> withSlot(priority: String, block: suspend () -> T): T {
        val state = byName[priority] ?: error("unknown level $priority")
        acquire(state)
        try {
            return block()
        } finally {
            release(state)
        }
    }

    private fun LevelState.hasRoom() = running < settings.maxSlots && this@Gate.running < this@Gate.settings.slots

    private fun LevelState.take() {
        running++
        this@Gate.running++
        admitted++
    }

    private suspend fun acquire(state: LevelState) {
        val waiter = synchronized(this) {
            if (state.queue.isEmpty() && state.hasRoom()) {
                state.take()
                return
            }
            if (state.queue.size >= state.settings.maxQueued) {
                state.shed++
                throw Shed(state.settings.name, ShedReason.QUEUE)
            }
            Waiter().also { state.queue.addLast(it) }
        }
        @Suppress("TooGenericExceptionCaught")
        try {
            if (state.settings.maxWaitMS == UNLIMITED_WAIT_MS) {
                waiter.granted.await()
            } else {
                withTimeout(state.settings.maxWaitMS) { waiter.granted.await() }
            }
        } catch (e: Throwable) {
            // Timed out, or the caller went away. Either the waiter is still queued and leaves, or a slot was
            // granted in the meantime and has to be handed on.
            val wasQueued = synchronized(this) { state.queue.remove(waiter) }
            if (!wasQueued) {
                withContext(NonCancellable) { release(state) }
            }
            if (e is TimeoutCancellationException) {
                synchronized(this) { state.shed++ }
                throw Shed(state.settings.name, ShedReason.WAIT)
            }
            throw e
        }
    }

    private fun release(state: LevelState) {
        val granted = synchronized(this) {
            state.running--
            running--
            buildList {
                while (true) {
                    val next = states.firstOrNull { it.queue.isNotEmpty() && it.hasRoom() } ?: break
                    next.take()
                    add(next.queue.removeFirst())
                }
            }
        }
        granted.forEach { it.granted.complete(Unit) }
    }

    companion object {
        /** For a level that never sheds because its queue is too long, or because a request waited too long. */
        const val UNLIMITED_QUEUE = Int.MAX_VALUE
        const val UNLIMITED_WAIT_MS = Long.MAX_VALUE
    }

    @Synchronized
    fun snapshot() = Snapshot(
        settings.slots,
        running,
        states.map { LevelSnapshot(it.settings.name, it.running, it.queue.size, it.admitted, it.shed) },
    )
}
