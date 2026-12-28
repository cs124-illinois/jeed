package edu.illinois.cs.cs125.jeed.server

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable

/**
 * Admission control: at most [Settings.slots] jobs run at once, and the rest wait in one queue per class.
 *
 * A job holds its slot for its whole run, compilation included. When a slot frees, the first waiter of the
 * highest class that is under its own cap gets it. Jobs can't be preempted, so ordering alone would still let
 * a lower class fill every slot just before higher-class work arrives. Each class therefore has a cap on the
 * slots it may hold ([ClassSettings.maxSlots]), which keeps the remainder free for the classes above it.
 *
 * Nothing waits forever. A request arriving at a full queue, or still waiting after [ClassSettings.maxWaitMS],
 * is shed with [Shed], which the server answers with `503`.
 */
class Gate(val settings: Settings) {
    /** One request class. [Settings.classes] lists them highest priority first. */
    data class ClassSettings(val name: String, val maxSlots: Int, val maxQueued: Int, val maxWaitMS: Long) {
        init {
            require(name.isNotBlank()) { "a class needs a name" }
            require(maxSlots > 0) { "class $name: maxSlots must be positive" }
            require(maxQueued >= 0) { "class $name: maxQueued can't be negative" }
            require(maxWaitMS > 0) { "class $name: maxWaitMS must be positive" }
        }
    }

    data class Settings(val slots: Int, val classes: List<ClassSettings>, val defaultClass: String) {
        init {
            require(slots > 0) { "slots must be positive" }
            require(classes.isNotEmpty()) { "the gate needs at least one class" }
            require(classes.map { it.name }.distinct().size == classes.size) { "class names must be unique" }
            require(classes.any { it.name == defaultClass }) { "default class $defaultClass is not a class" }
        }
    }

    enum class ShedReason { QUEUE, WAIT }

    class Shed(val requestClass: String, val reason: ShedReason) : Exception("shed ($requestClass, ${reason.name.lowercase()})")

    @Serializable
    data class ClassSnapshot(val name: String, val running: Int, val queued: Int, val admitted: Long, val shed: Long)

    @Serializable
    data class Snapshot(val slots: Int, val running: Int, val classes: List<ClassSnapshot>)

    private class Waiter(val granted: CompletableDeferred<Unit> = CompletableDeferred())

    private class ClassState(val settings: ClassSettings) {
        var running = 0
        val queue = ArrayDeque<Waiter>()
        var admitted = 0L
        var shed = 0L
    }

    private val states = settings.classes.map { ClassState(it) }
    private val byName = states.associateBy { it.settings.name }
    private val defaultIndex = settings.classes.indexOfFirst { it.name == settings.defaultClass }
    private var running = 0

    /**
     * The class a request runs as. It may ask for any class at or below the default, never above it, and gets
     * the default when it doesn't ask. An unknown name gets the lowest class.
     */
    fun classFor(requested: String?): String {
        if (requested.isNullOrBlank()) {
            return settings.defaultClass
        }
        val index = settings.classes.indexOfFirst { it.name.equals(requested.trim(), ignoreCase = true) }
        return when {
            index == -1 -> settings.classes.last().name
            index < defaultIndex -> settings.defaultClass
            else -> settings.classes[index].name
        }
    }

    /** Runs [block] holding a slot, waiting for one if need be. Throws [Shed] instead of waiting too long. */
    suspend fun <T> withSlot(requestClass: String, block: suspend () -> T): T {
        val state = byName[requestClass] ?: error("unknown class $requestClass")
        acquire(state)
        try {
            return block()
        } finally {
            release(state)
        }
    }

    private fun ClassState.hasRoom() = running < settings.maxSlots && this@Gate.running < this@Gate.settings.slots

    private fun ClassState.take() {
        running++
        this@Gate.running++
        admitted++
    }

    private suspend fun acquire(state: ClassState) {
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
            withTimeout(state.settings.maxWaitMS) { waiter.granted.await() }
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

    private fun release(state: ClassState) {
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

    @Synchronized
    fun snapshot() = Snapshot(
        settings.slots,
        running,
        states.map { ClassSnapshot(it.settings.name, it.running, it.queue.size, it.admitted, it.shed) },
    )
}
