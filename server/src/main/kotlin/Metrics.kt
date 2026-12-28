package edu.illinois.cs.cs125.jeed.server

import java.lang.management.ManagementFactory
import java.util.concurrent.ConcurrentSkipListMap
import java.util.concurrent.atomic.DoubleAdder

/**
 * Counters for `GET /metrics`, in the Prometheus text format. Labels are callers, priority levels and outcomes,
 * all short fixed lists, so the number of series stays bounded.
 */
class Metrics {
    private class Series(val help: String, val type: String) {
        val values = ConcurrentSkipListMap<String, DoubleAdder>()
    }

    private val series = ConcurrentSkipListMap<String, Series>()

    private fun labels(labels: Array<out Pair<String, String>>) = if (labels.isEmpty()) {
        ""
    } else {
        labels.joinToString(",", "{", "}") { (name, value) ->
            "$name=\"${value.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", " ")}\""
        }
    }

    /** Adds [amount] to a counter. */
    fun add(name: String, help: String, amount: Double, vararg labels: Pair<String, String>) {
        series.computeIfAbsent(name) { Series(help, "counter") }
            .values.computeIfAbsent(labels(labels)) { DoubleAdder() }.add(amount)
    }

    fun count(name: String, help: String, vararg labels: Pair<String, String>) = add(name, help, 1.0, *labels)

    /** One finished request: its outcome, and how long it waited for a slot and ran. */
    fun request(caller: String, priority: String, outcome: String, waitMS: Long? = null, runMS: Long? = null) {
        val who = arrayOf("caller" to caller, "priority" to priority)
        count("jeed_requests_total", "Requests, by caller, priority and outcome.", *who, "outcome" to outcome)
        if (waitMS != null) {
            add("jeed_queue_wait_seconds_sum", "Time admitted requests waited for a slot.", waitMS / MS_PER_SECOND, *who)
            count("jeed_queue_wait_seconds_count", "Admitted requests.", *who)
        }
        if (runMS != null) {
            add("jeed_run_seconds_sum", "Time requests held a slot.", runMS / MS_PER_SECOND, *who)
            count("jeed_run_seconds_count", "Requests that held a slot.", *who)
        }
    }

    fun render(gate: Gate, watchdog: Watchdog, callers: Callers): String = buildString {
        fun gauge(name: String, help: String, vararg values: Pair<String, Number>) {
            append("# HELP $name $help\n# TYPE $name gauge\n")
            values.forEach { (labels, value) -> append("$name$labels $value\n") }
        }
        series.forEach { (name, entry) ->
            append("# HELP $name ${entry.help}\n# TYPE $name ${entry.type}\n")
            entry.values.forEach { (labels, value) -> append("$name$labels ${value.sum()}\n") }
        }
        val snapshot = gate.snapshot()
        fun perLevel(value: (Gate.LevelSnapshot) -> Number) = snapshot.levels.map { "{priority=\"${it.name}\"}" to value(it) }.toTypedArray()
        gauge("jeed_slots", "Jobs that may run at once.", "" to snapshot.slots)
        gauge("jeed_running", "Jobs holding a slot, by priority.", *perLevel { it.running })
        gauge("jeed_queued", "Requests waiting for a slot, by priority.", *perLevel { it.queued })
        val readiness = watchdog.readiness()
        gauge("jeed_ready", "Whether the server reports ready.", "" to if (readiness.ready) 1 else 0)
        gauge("jeed_draining", "Whether the server is draining before exit.", "" to if (readiness.draining != null) 1 else 0)
        gauge("jeed_oldest_job_seconds", "Age of the oldest running job.", "" to (readiness.oldestMS ?: 0) / MS_PER_SECOND)
        gauge("jeed_unauthorized_total", "Requests refused for a missing or unknown token.", "" to callers.refusedCount)
        val memory = ManagementFactory.getMemoryMXBean().heapMemoryUsage
        gauge("jeed_jvm_heap_used_bytes", "Heap in use.", "" to memory.used)
        gauge("jeed_jvm_heap_max_bytes", "Largest heap the JVM will use.", "" to memory.max)
        gauge("jeed_jvm_threads", "Live threads.", "" to ManagementFactory.getThreadMXBean().threadCount)
        gauge(
            "jeed_jvm_loaded_classes",
            "Classes currently loaded.",
            "" to ManagementFactory.getClassLoadingMXBean().loadedClassCount,
        )
    }

    companion object {
        private const val MS_PER_SECOND = 1000.0
    }
}
