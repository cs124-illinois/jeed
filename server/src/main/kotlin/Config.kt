package edu.illinois.cs.cs125.jeed.server

import edu.illinois.cs.cs125.jeed.core.Sandbox
import edu.illinois.cs.cs125.jeed.core.SourceExecutionArguments
import edu.illinois.cs.cs125.jeed.core.serializers.PermissionJson
import edu.illinois.cs.cs125.jeed.core.server.PluginArguments
import io.github.nhubbard.konf.Config
import io.github.nhubbard.konf.ConfigSpec
import io.github.nhubbard.konf.source.yaml.yaml
import java.io.File

const val DEFAULT_PORT = 8888

object TopLevel : ConfigSpec("") {
    val port by optional(DEFAULT_PORT)
}

object Limits : ConfigSpec() {
    object Execution : ConfigSpec() {
        val timeout by optional(Sandbox.ExecutionArguments.DEFAULT_TIMEOUT)
        val permissions by optional(
            SourceExecutionArguments.REQUIRED_PERMISSIONS.toList().map { permission ->
                PermissionJson(
                    klass = permission.javaClass.name,
                    name = permission.name ?: "",
                    actions = permission.actions,
                )
            },
        )
        val maxExtraThreads by optional(Sandbox.ExecutionArguments.DEFAULT_MAX_EXTRA_THREADS)
        val maxOutputLines by optional(Sandbox.ExecutionArguments.DEFAULT_MAX_OUTPUT_LINES)
        val maxIOBytes by optional(Sandbox.ExecutionArguments.DEFAULT_MAX_IO_BYTES)

        object ClassLoaderConfiguration : ConfigSpec() {
            val whitelistedClasses by optional(Sandbox.ClassLoaderConfiguration.DEFAULT_WHITELISTED_CLASSES)
            val blacklistedClasses by optional(Sandbox.ClassLoaderConfiguration.DEFAULT_BLACKLISTED_CLASSES)
            val unsafeExceptions by optional(Sandbox.ClassLoaderConfiguration.DEFAULT_UNSAFE_EXCEPTIONS)
            val blacklistedMethods by optional(Sandbox.ClassLoaderConfiguration.DEFAULT_BLACKLISTED_METHODS)
        }
    }

    object Disassembly : ConfigSpec() {
        private const val DEFAULT_DISASSEMBLY_MAX_BYTES = 50 * 1024
        val maxBytes by optional(DEFAULT_DISASSEMBLY_MAX_BYTES)
    }

    object Plugins : ConfigSpec() {
        val lineCountLimit by optional(PluginArguments.DEFAULT_LINE_COUNT_LIMIT)
        val memoryTotalLimit by optional(PluginArguments.DEFAULT_MEMORY_TOTAL_LIMIT)
        val memoryAllocationLimit by optional(PluginArguments.DEFAULT_MEMORY_ALLOCATION_LIMIT)
    }
}

// The sandbox pool's size. More slots than that would only move the queue into the sandbox.
@Suppress("TooGenericExceptionCaught")
private val defaultSlots = Runtime.getRuntime().availableProcessors().let { processors ->
    try {
        minOf(processors, System.getenv("JEED_MAX_THREAD_POOL_SIZE").toInt())
    } catch (_: Exception) {
        processors
    }
}

private const val DEFAULT_HIGH_MAX_QUEUED = 64
private const val DEFAULT_HIGH_MAX_WAIT_MS = 10_000L
private const val DEFAULT_LOW_MAX_QUEUED = 16
private const val DEFAULT_LOW_MAX_WAIT_MS = 3_000L

const val HIGH_PRIORITY = "high"
const val LOW_PRIORITY = "low"

/**
 * One priority level in `gate.levels`. A [maxSlots] of zero means every slot. A level with no [maxQueued] or
 * no [maxWaitMS] never sheds for that reason, which suits work that must not be turned away, such as an exam.
 */
data class LevelConfig(val name: String = "", val maxSlots: Int = 0, val maxQueued: Int? = null, val maxWaitMS: Long? = null)

// The server knows priority levels, not who deserves them: that is up to whatever calls it. By default there
// are two, high and low, and low may hold at most half the slots, which keeps the rest free for high.
// `levels`, highest first, replaces them with any others.
//
// A server with neither callers nor `levels` configured runs a request that names no priority at the highest
// level, so a bare server works with nothing sent. Once either is configured, every request must name one.
object GateConfig : ConfigSpec("gate") {
    val slots by optional(defaultSlots)

    val highMaxQueued by optional(DEFAULT_HIGH_MAX_QUEUED)
    val highMaxWaitMS by optional(DEFAULT_HIGH_MAX_WAIT_MS)
    val lowMaxSlots by optional(0)
    val lowMaxQueued by optional(DEFAULT_LOW_MAX_QUEUED)
    val lowMaxWaitMS by optional(DEFAULT_LOW_MAX_WAIT_MS)
    val levels by optional(listOf<LevelConfig>())
}

/** The gate's levels, highest first, from a configuration. */
fun Config.gateLevels(): List<Gate.Level> {
    val slots = this[GateConfig.slots]
    val configured = this[GateConfig.levels]
    if (configured.isNotEmpty()) {
        return configured.map { level ->
            Gate.Level(
                level.name,
                maxSlots = level.maxSlots.takeIf { it > 0 }?.coerceAtMost(slots) ?: slots,
                maxQueued = level.maxQueued ?: Gate.UNLIMITED_QUEUE,
                maxWaitMS = level.maxWaitMS ?: Gate.UNLIMITED_WAIT_MS,
            )
        }
    }
    return listOf(
        Gate.Level(HIGH_PRIORITY, slots, this[GateConfig.highMaxQueued], this[GateConfig.highMaxWaitMS]),
        Gate.Level(
            LOW_PRIORITY,
            maxSlots = this[GateConfig.lowMaxSlots].takeIf { it > 0 }?.coerceAtMost(slots) ?: (slots / 2).coerceAtLeast(1),
            maxQueued = this[GateConfig.lowMaxQueued],
            maxWaitMS = this[GateConfig.lowMaxWaitMS],
        ),
    )
}

object WatchdogConfig : ConfigSpec("watchdog") {
    val allSlotsMS by optional(Watchdog.DEFAULT_ALL_SLOTS_MS)
    val anyJobMS by optional(Watchdog.DEFAULT_ANY_JOB_MS)
    val stallMS by optional(Watchdog.DEFAULT_STALL_MS)
    val drainMinMS by optional(Watchdog.DEFAULT_DRAIN_MIN_MS)
    val drainMaxMS by optional(Watchdog.DEFAULT_DRAIN_MAX_MS)
}

val configuration = Config {
    addSpec(TopLevel)
    addSpec(Limits)
    addSpec(GateConfig)
    addSpec(WatchdogConfig)
}.let {
    if (File("config.yaml").exists() && File("config.yaml").length() > 0) {
        it.from.yaml.file("config.yaml")
    } else {
        it
    }
}.from.env()
