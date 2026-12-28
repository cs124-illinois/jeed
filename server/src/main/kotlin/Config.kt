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

private const val DEFAULT_COURSE_MAX_QUEUED = 64
private const val DEFAULT_COURSE_MAX_WAIT_MS = 10_000L
private const val DEFAULT_PUBLIC_MAX_QUEUED = 16
private const val DEFAULT_PUBLIC_MAX_WAIT_MS = 3_000L

const val COURSE_CLASS = "course"
const val PUBLIC_CLASS = "public"

// Classes are course, then public. Public may hold at most half the slots unless publicMaxSlots says
// otherwise, which keeps the rest free for course work.
object GateConfig : ConfigSpec("gate") {
    val slots by optional(defaultSlots)

    // Requests are this class unless they ask for a lower one with X-Request-Class.
    val defaultClass by optional(COURSE_CLASS)
    val courseMaxQueued by optional(DEFAULT_COURSE_MAX_QUEUED)
    val courseMaxWaitMS by optional(DEFAULT_COURSE_MAX_WAIT_MS)
    val publicMaxSlots by optional(0)
    val publicMaxQueued by optional(DEFAULT_PUBLIC_MAX_QUEUED)
    val publicMaxWaitMS by optional(DEFAULT_PUBLIC_MAX_WAIT_MS)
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
