package edu.illinois.cs.cs125.jeed.server

import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

private val watchdogLogger = KotlinLogging.logger {}

/**
 * Watches the jobs a server is running, decides whether it should take new traffic, and drains it before exit.
 *
 * The rule is shared with Questioner. A job is timed from the moment it starts running, so compilation counts.
 * Readiness fails when every slot is held by a job older than [Settings.allSlotsMS], or when any job is older
 * than [Settings.anyJobMS]. That targets a stalled pod, not a slow job: one legitimate long Kotlin compile
 * doesn't pull the pod, and the replicas can't all drop out together on ordinary slow work. A job older than
 * [Settings.stallMS] starts a drain. Liveness never depends on any of this.
 *
 * Draining fails readiness but keeps serving, since requests keep arriving until Kubernetes removes the pod
 * from its endpoints. It ends, and [exit] is called, once at least [Settings.drainMinMS] have passed and no job
 * is running except stalled ones, which will never finish, or after [Settings.drainMaxMS] at the latest.
 */
class Watchdog(
    val settings: Settings,
    private val clockMS: () -> Long = { TimeUnit.NANOSECONDS.toMillis(System.nanoTime()) },
) {
    data class Settings(
        val slots: Int,
        val allSlotsMS: Long = DEFAULT_ALL_SLOTS_MS,
        val anyJobMS: Long = DEFAULT_ANY_JOB_MS,
        val stallMS: Long = DEFAULT_STALL_MS,
        val drainMinMS: Long = DEFAULT_DRAIN_MIN_MS,
        val drainMaxMS: Long = DEFAULT_DRAIN_MAX_MS,
    ) {
        init {
            require(slots > 0) { "slots must be positive" }
            require(allSlotsMS in 1..anyJobMS && anyJobMS <= stallMS) {
                "watchdog thresholds must satisfy 0 < allSlotsMS <= anyJobMS <= stallMS"
            }
            require(drainMinMS in 0..drainMaxMS) { "drain times must satisfy 0 <= drainMinMS <= drainMaxMS" }
        }
    }

    /** Why the server is draining. [refusesNewWork] marks a JVM too broken to give new requests to. */
    enum class DrainReason(val description: String, val refusesNewWork: Boolean = false) {
        SIGTERM("received SIGTERM"),
        STALL("a job has run past the stall limit"),
        CONTAINMENT_FAILURE("the sandbox could not stop a task's threads", refusesNewWork = true),
        CACHE_POISONING("a failed static initialization may have poisoned the class cache", refusesNewWork = true),
    }

    @Serializable
    data class Readiness(
        val ready: Boolean,
        val reason: String? = null,
        val running: Int,
        val oldestMS: Long?,
        val slots: Int,
        val draining: String? = null,
    )

    private class Drain(val reason: DrainReason, val startedMS: Long, val exit: () -> Unit)

    private val nextJob = AtomicLong(0)
    private val running = ConcurrentHashMap<Long, Long>()

    @Volatile
    private var drain: Drain? = null

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    val draining: DrainReason?
        get() = drain?.reason

    /** Runs [block] as a tracked job. */
    suspend fun <T> track(block: suspend () -> T): T {
        val id = nextJob.incrementAndGet()
        running[id] = clockMS()
        try {
            return block()
        } finally {
            running.remove(id)
        }
    }

    private fun ages(now: Long = clockMS()) = running.values.map { now - it }

    fun readiness(): Readiness {
        val ages = ages()
        val oldest = ages.maxOrNull()
        val current = drain
        val reason = when {
            current != null -> "draining: ${current.reason.description}"

            oldest != null && oldest > settings.anyJobMS -> "a job has run for over ${settings.anyJobMS} ms"

            ages.count { it > settings.allSlotsMS } >= settings.slots ->
                "every slot is held by a job older than ${settings.allSlotsMS} ms"

            else -> null
        }
        return Readiness(
            ready = reason == null,
            reason = reason,
            running = ages.size,
            oldestMS = oldest,
            slots = settings.slots,
            draining = current?.reason?.name,
        )
    }

    /**
     * Starts draining, if a drain isn't already under way, and calls [exit] when it ends. Returns whether this
     * call started it.
     */
    @Synchronized
    fun startDrain(reason: DrainReason, exit: () -> Unit): Boolean {
        if (drain != null) {
            watchdogLogger.warn { "Already draining (${drain?.reason}); ignoring ${reason.name}" }
            return false
        }
        drain = Drain(reason, clockMS(), exit)
        watchdogLogger.error { "Draining before exit: ${reason.description}" }
        return true
    }

    /**
     * One watchdog pass: starts a drain on a stall, and ends a drain that is done. Returns whether the drain
     * ended, in which case its exit has been called.
     */
    fun check(exitOnStall: () -> Unit): Boolean {
        val now = clockMS()
        if (drain == null && ages(now).any { it > settings.stallMS }) {
            startDrain(DrainReason.STALL, exitOnStall)
        }
        val current = drain ?: return false
        val elapsed = now - current.startedMS
        val unfinished = ages(now).count { it <= settings.stallMS }
        val done = (elapsed >= settings.drainMinMS && unfinished == 0) || elapsed >= settings.drainMaxMS
        if (!done) {
            return false
        }
        watchdogLogger.error {
            "Drain finished after $elapsed ms (${current.reason.name}), " +
                "${running.size} job(s) still running, $unfinished not stalled; exiting"
        }
        current.exit()
        return true
    }

    /** Runs [check] every [intervalMS] until a drain ends. */
    fun start(intervalMS: Long = DEFAULT_CHECK_INTERVAL_MS, exitOnStall: () -> Unit) {
        scope.launch {
            while (isActive) {
                @Suppress("TooGenericExceptionCaught")
                val ended = try {
                    check(exitOnStall)
                } catch (e: Exception) {
                    watchdogLogger.error(e) { "Watchdog check failed" }
                    false
                }
                if (ended) {
                    break
                }
                delay(intervalMS)
            }
        }
    }

    companion object {
        const val DEFAULT_ALL_SLOTS_MS = 10_000L
        const val DEFAULT_ANY_JOB_MS = 30_000L
        const val DEFAULT_STALL_MS = 120_000L

        // Requests keep arriving for a few seconds after SIGTERM, until the endpoint removal reaches every
        // node. The maximum stays under Kubernetes' default 30 s termination grace period.
        const val DEFAULT_DRAIN_MIN_MS = 5_000L
        const val DEFAULT_DRAIN_MAX_MS = 25_000L
        const val DEFAULT_CHECK_INTERVAL_MS = 1_000L
    }
}
