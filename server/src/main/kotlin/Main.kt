@file:Suppress("MatchingDeclarationName")

package edu.illinois.cs.cs125.jeed.server

import com.beyondgrader.resourceagent.Agent
import com.beyondgrader.resourceagent.StaticFailureDetection
import edu.illinois.cs.cs125.jeed.core.Sandbox.SandboxContainmentFailure
import edu.illinois.cs.cs125.jeed.core.VERSION
import edu.illinois.cs.cs125.jeed.core.configureJeedLogging
import edu.illinois.cs.cs125.jeed.core.getStackTraceAsString
import edu.illinois.cs.cs125.jeed.core.parseLogLevel
import edu.illinois.cs.cs125.jeed.core.serializers.JeedJson
import edu.illinois.cs.cs125.jeed.core.warm
import io.github.nhubbard.konf.source.json.toJson
import io.github.oshai.kotlinlogging.KotlinLogging
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.Application
import io.ktor.server.application.ApplicationCall
import io.ktor.server.application.call
import io.ktor.server.application.install
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.netty.NettyApplicationCall
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.request.receive
import io.ktor.server.response.respond
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import io.netty.channel.ChannelFutureListener
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import sun.misc.Signal
import sun.misc.SignalHandler
import java.lang.management.ManagementFactory
import java.time.Instant
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import java.util.logging.Level
import kotlin.system.exitProcess

@Suppress("UNUSED")
val logger = KotlinLogging.logger {}

private val statusLogIntervalMs = System.getenv("STATUS_LOG_INTERVAL_MS")?.toLongOrNull() ?: 300000L // 5 minutes

// Jeed's own logger used to sit at info, which logs a line on every request and a status dump every
// five minutes. Both it and everything else default to warn now, and either can be moved by
// environment variable, using an SLF4J level name (TRACE, DEBUG, INFO, WARN, ERROR) or a
// java.util.logging one.
private const val JEED_LOG_LEVEL_VARIABLE = "JEED_LOG_LEVEL"
private const val ROOT_LOG_LEVEL_VARIABLE = "JEED_ROOT_LOG_LEVEL"
private val DEFAULT_LOG_LEVEL: Level = Level.WARNING

private fun logLevel(variable: String) = System.getenv(variable)?.let { parseLogLevel(it) } ?: DEFAULT_LOG_LEVEL

// Separate from logLevel above, since a complaint about a bad setting only shows up once logging is
// configured, which needs the levels first.
private fun warnAboutUnusableLogLevels() = listOf(JEED_LOG_LEVEL_VARIABLE, ROOT_LOG_LEVEL_VARIABLE).forEach { variable ->
    val setting = System.getenv(variable) ?: return@forEach
    if (parseLogLevel(setting) == null) {
        logger.warn { """Ignoring $variable="$setting": not a log level, so using WARN""" }
    }
}

private val requestCounter = AtomicLong(0)
private val startTime = Instant.now()

val currentStatus = Status()

internal var gate = Gate(Gate.Settings(configuration[GateConfig.slots], configuration.gateLevels()))

// On a server with nothing configured, a request that names no priority runs at the highest level. Configuring
// the levels, like configuring callers, means every request has to name one.
internal var callers = gate.settings.levels.map { it.name }.let { levels ->
    val openDefault = levels.first().takeIf { configuration[GateConfig.levels].isEmpty() }
    Callers(Callers.configured(), levels, Caller(Callers.ANONYMOUS, levels.first(), openDefault))
}

// Admitted jobs run here, not on Netty's call threads, where a long compile would stall every other
// connection on the same event loop, health probes included. The gate admits no more jobs than there are
// threads. Execution suspends while the sandbox runs the task, so a thread is only busy during compilation.
private val jobThreadCount = AtomicInteger(0)
private val jobDispatcher = Executors.newFixedThreadPool(gate.settings.slots) { runnable ->
    Thread(runnable, "jeed-job-${jobThreadCount.incrementAndGet()}").apply { isDaemon = true }
}.asCoroutineDispatcher()

internal var watchdog = Watchdog(
    Watchdog.Settings(
        slots = gate.settings.slots,
        allSlotsMS = configuration[WatchdogConfig.allSlotsMS],
        anyJobMS = configuration[WatchdogConfig.anyJobMS],
        stallMS = configuration[WatchdogConfig.stallMS],
        drainMinMS = configuration[WatchdogConfig.drainMinMS],
        drainMaxMS = configuration[WatchdogConfig.drainMaxMS],
    ),
)

const val REQUEST_PRIORITY_HEADER = Callers.PRIORITY_HEADER
private const val RETRY_AFTER_SECONDS = 1
private const val REFUSED_HELP = "Requests refused before reaching the gate, by caller and reason."

/** The body of a `503`: `shed` when the gate turned the request away, `draining` when the server is on its way out. */
@Serializable
data class Unavailable(val error: String, val reason: String, val priority: String? = null)

private suspend fun ApplicationCall.respondUnavailable(body: Unavailable) {
    response.headers.append(HttpHeaders.RetryAfter, RETRY_AFTER_SECONDS.toString())
    respond(HttpStatusCode.ServiceUnavailable, body)
}

/** Why a request's work was cancelled: its caller closed the connection. */
class CallerLeft : CancellationException("the caller closed the connection")

internal val abandonedCounter = AtomicLong(0)

internal var metrics = Metrics()

/**
 * Calls [action] if the caller's connection closes, and returns a function that stops watching. Only the
 * Netty engine can tell; elsewhere, as under the test engine, it does nothing. Tests replace it.
 */
internal var whenCallerLeaves: (ApplicationCall, () -> Unit) -> (() -> Unit) = { call, action ->
    val channel = ((call as? RoutingCall)?.pipelineCall?.engineCall as? NettyApplicationCall)?.context?.channel()
    if (channel == null) {
        {}
    } else {
        val listener = ChannelFutureListener { action() }
        channel.closeFuture().addListener(listener);
        { channel.closeFuture().removeListener(listener) }
    }
}

private fun drainAndExit(reason: Watchdog.DrainReason) {
    watchdog.startDrain(reason) { exitProcess(-1) }
}

// Seams for tests: how a checked request runs, and how the server stops after a containment failure.
internal var runJob: suspend (Request) -> Response = { it.run() }
internal var terminateAfterContainmentFailure: () -> Unit = { drainAndExit(Watchdog.DrainReason.CONTAINMENT_FAILURE) }

private fun getMemoryInfo(): String {
    val runtime = Runtime.getRuntime()
    val memoryBean = ManagementFactory.getMemoryMXBean()
    val heapUsage = memoryBean.heapMemoryUsage
    val nonHeapUsage = memoryBean.nonHeapMemoryUsage
    val mb = 1024 * 1024

    return buildString {
        append("heap=${heapUsage.used / mb}MB/${heapUsage.max / mb}MB")
        append(", nonHeap=${nonHeapUsage.used / mb}MB")
        append(", runtime.total=${runtime.totalMemory() / mb}MB")
        append(", runtime.free=${runtime.freeMemory() / mb}MB")
    }
}

private fun getThreadInfo(): String {
    val threadBean = ManagementFactory.getThreadMXBean()
    return "threads=${threadBean.threadCount}, peak=${threadBean.peakThreadCount}, daemon=${threadBean.daemonThreadCount}"
}

private fun getClassLoaderInfo(): String {
    val classBean = ManagementFactory.getClassLoadingMXBean()
    return "loadedClasses=${classBean.loadedClassCount}, totalLoaded=${classBean.totalLoadedClassCount}, unloaded=${classBean.unloadedClassCount}"
}

private fun getGCInfo(): String {
    val gcBeans = ManagementFactory.getGarbageCollectorMXBeans()
    return gcBeans.joinToString(", ") { gc ->
        "${gc.name}: count=${gc.collectionCount}, time=${gc.collectionTime}ms"
    }
}

private fun logDetailedStatus(reason: String) {
    val uptimeSeconds = java.time.Duration.between(startTime, Instant.now()).seconds
    logger.info {
        "STATUS [$reason] uptime=${uptimeSeconds}s, requests=${requestCounter.get()}, " +
            getMemoryInfo() + ", " + getThreadInfo() + ", " + getClassLoaderInfo()
    }
    logger.info { "GC: ${getGCInfo()}" }
}

private fun setupSignalHandlers() {
    // Signal.handle replaces the JVM's own handler, which is what starts an orderly exit. Keep the
    // previous handlers and call them after logging, so the server still stops. SIGTERM, which is how
    // Kubernetes stops a pod, drains first; SIGINT stops at once.
    val previousHandlers = mutableMapOf<String, SignalHandler>()
    val handler: (Signal) -> Unit = { signal ->
        logger.error { "SIGNAL RECEIVED: ${signal.name} (${signal.number})" }
        logDetailedStatus("SIGNAL-${signal.name}")

        // Log thread dump on termination signal
        logger.error { "Thread dump on ${signal.name}:" }
        Thread.getAllStackTraces().forEach { (thread, stackTrace) ->
            if (stackTrace.isNotEmpty()) {
                logger.error { "  ${thread.name} (${thread.state}): ${stackTrace.firstOrNull()}" }
            }
        }
        val exit = { previousHandlers[signal.name]?.takeIf { it != SignalHandler.SIG_IGN }?.handle(signal) }
        if (signal.name == "TERM") {
            watchdog.startDrain(Watchdog.DrainReason.SIGTERM) { exit() }
        } else {
            exit()
        }
    }

    try {
        for (name in listOf("TERM", "INT")) {
            previousHandlers[name] = Signal.handle(Signal(name), handler)
        }
        logger.info { "Signal handlers registered for SIGTERM and SIGINT" }
    } catch (e: Exception) {
        logger.warn { "Could not register signal handlers: ${e.message}" }
    }
}

private fun setupShutdownHook() {
    Runtime.getRuntime().addShutdownHook(
        Thread {
            logger.error { "SHUTDOWN HOOK TRIGGERED" }
            logDetailedStatus("SHUTDOWN")
        },
    )
    logger.info { "Shutdown hook registered" }
}

@Suppress("ComplexMethod", "LongMethod")
fun Application.jeed() {
    install(ContentNegotiation) {
        json(JeedJson)
    }
    // Start status logger in the application's coroutine scope
    launch {
        while (true) {
            delay(statusLogIntervalMs)
            logDetailedStatus("PERIODIC")
        }
    }
    routing {
        get("/") {
            call.respond(currentStatus.update())
        }
        get("/version") {
            call.respond(VERSION)
        }
        get("/metrics") {
            call.respondText(metrics.render(gate, watchdog, callers))
        }
        // Readiness, separate from /version, which stays the liveness check. See Watchdog.
        get("/ready") {
            val readiness = watchdog.readiness()
            call.respond(if (readiness.ready) HttpStatusCode.OK else HttpStatusCode.ServiceUnavailable, readiness)
        }
        post("/") {
            val requestId = requestCounter.incrementAndGet()
            val requestStart = System.currentTimeMillis()
            logger.info { "REQUEST $requestId: started" }

            // Checked in this order, the same as Questioner: draining, token, priority, then the request itself.
            // After a containment failure or cache poisoning this JVM is broken. Finish what is running, but
            // send new work elsewhere.
            watchdog.draining?.takeIf { it.refusesNewWork }?.also { reason ->
                logger.warn { "REQUEST $requestId: refused while draining (${reason.name})" }
                metrics.count("jeed_refused_total", REFUSED_HELP, "caller" to "unknown", "reason" to "draining")
                call.respondUnavailable(Unavailable("draining", reason.name.lowercase()))
                return@post
            }
            val caller = callers.resolve(call.request.headers[HttpHeaders.Authorization])
            if (caller == null) {
                call.response.headers.append(HttpHeaders.WWWAuthenticate, "Bearer")
                call.respondText("A valid bearer token is required", status = HttpStatusCode.Unauthorized)
                return@post
            }
            val priority = try {
                callers.priorityFor(caller, call.request.headers[REQUEST_PRIORITY_HEADER])
            } catch (e: PriorityRefused) {
                logger.warn { "REQUEST $requestId: refused (${caller.name}): ${e.message}" }
                metrics.count("jeed_refused_total", REFUSED_HELP, "caller" to caller.name, "reason" to "priority_${e.status}")
                call.respondText(e.message ?: "priority refused", status = HttpStatusCode.fromValue(e.status))
                return@post
            }

            val parseStart = System.currentTimeMillis()
            val job = try {
                call.receive<Request>().check(caller.limits)
            } catch (e: Exception) {
                logger.warn { "REQUEST $requestId: parse failed after ${System.currentTimeMillis() - parseStart}ms" }
                logger.warn { e.getStackTraceAsString() }
                call.respondText(e.message ?: e.toString(), status = HttpStatusCode.BadRequest)
                return@post
            }
            val parseTime = System.currentTimeMillis() - parseStart

            var waitTime: Long? = null
            var slotStart: Long? = null
            fun record(outcome: String) = metrics.request(
                caller.name,
                priority,
                outcome,
                waitTime,
                slotStart?.let { System.currentTimeMillis() - it },
            )
            try {
                val runStart = System.currentTimeMillis()
                // A caller that hangs up while its request waits for a slot loses its place, so abandoned work
                // doesn't run ahead of work somebody is still waiting for. A job that has started runs on.
                val result = coroutineScope {
                    val work = async {
                        gate.withSlot(priority) {
                            slotStart = System.currentTimeMillis()
                            waitTime = slotStart - runStart
                            // Not cancellable: the sandbox can't abandon a task part-way, and the slot has to
                            // stay held for as long as the work really runs.
                            withContext(NonCancellable + jobDispatcher) { watchdog.track { runJob(job) } }
                        }
                    }
                    val stopWatching = whenCallerLeaves(call) { work.cancel(CallerLeft()) }
                    try {
                        work.await()
                    } finally {
                        stopWatching()
                    }
                }
                val runTime = System.currentTimeMillis() - runStart
                currentStatus.lastRequest = Instant.now()
                record("ok")

                val respondStart = System.currentTimeMillis()
                call.respond(result)
                val respondTime = System.currentTimeMillis() - respondStart

                val totalTime = System.currentTimeMillis() - requestStart
                logger.info {
                    "REQUEST $requestId: completed in ${totalTime}ms " +
                        "(parse=${parseTime}ms, run=${runTime}ms, respond=${respondTime}ms)"
                }

                val staticInitFailures = StaticFailureDetection.pollStaticInitializationFailures()
                if (staticInitFailures.isNotEmpty()) {
                    val failedClasses = staticInitFailures.map { it.clazz }
                    logger.warn { "Execution detected failed static initializations: $failedClasses" }
                    metrics.count("jeed_cache_poisoning_total", "Failed static initializations detected.", "caller" to caller.name)
                    if (System.getenv("SHUTDOWN_ON_CACHE_POISONING") != null) {
                        logger.error { "Terminating due to cache poisoning" }
                        drainAndExit(Watchdog.DrainReason.CACHE_POISONING)
                    }
                }
            } catch (e: CallerLeft) {
                abandonedCounter.incrementAndGet()
                record("abandoned")
                logger.info { "REQUEST $requestId: caller left after ${System.currentTimeMillis() - requestStart}ms" }
            } catch (e: Gate.Shed) {
                record("shed_${e.reason.name.lowercase()}")
                logger.warn { "REQUEST $requestId: shed after ${System.currentTimeMillis() - requestStart}ms: ${e.message}" }
                call.respondUnavailable(Unavailable("shed", e.reason.name.lowercase(), e.priority))
            } catch (e: SandboxContainmentFailure) {
                // The sandbox could not stop the task's threads. They keep running for the life of the JVM, holding
                // CPU and their class loader, and nothing will try again. SandboxContainmentFailure is a Throwable, not
                // an Exception, so without this it would escape to Ktor as a 500 and the pod would keep serving.
                record("containment_failure")
                logger.error { "REQUEST $requestId: sandbox containment failed, terminating: ${e.message}" }
                logger.error { e.getStackTraceAsString() }
                call.respondText(
                    "Sandbox containment failed; this server is restarting",
                    status = HttpStatusCode.ServiceUnavailable,
                )
                terminateAfterContainmentFailure()
            } catch (e: Exception) {
                record("failed")
                val totalTime = System.currentTimeMillis() - requestStart
                logger.warn { "REQUEST $requestId: failed after ${totalTime}ms" }
                logger.warn { e.getStackTraceAsString() }
                call.respondText(e.message ?: e.toString(), status = HttpStatusCode.BadRequest)
            }
        }
    }
}

fun main(@Suppress("unused") unused: Array<String>) {
    // Before anything logs.
    configureJeedLogging(
        jeedLevel = logLevel(JEED_LOG_LEVEL_VARIABLE),
        rootLevel = logLevel(ROOT_LOG_LEVEL_VARIABLE),
    )
    warnAboutUnusableLogLevels()

    logger.info { "Jeed server starting..." }
    logger.info { "JVM: ${System.getProperty("java.version")} (${System.getProperty("java.vendor")})" }
    logger.info { "Max heap: ${Runtime.getRuntime().maxMemory() / 1024 / 1024}MB" }
    logger.info { Status().toJson() }
    logger.info { configuration.toJson.toText() }
    logger.info {
        if (callers.required) {
            "Callers: ${callers.names.joinToString()}; requests need a token"
        } else {
            "No callers configured; a request that names no priority " +
                (callers.anonymous.defaultPriority?.let { "runs as $it" } ?: "is refused")
        }
    }

    setupSignalHandlers()
    setupShutdownHook()
    watchdog.start { exitProcess(-1) }

    Agent.activate(countLines = false, redirectFiles = false)
    StaticFailureDetection.recordingFailedClasses = true

    runBlocking {
        try {
            warm(2, failLint = false)
        } catch (e: Exception) {
            logger.error { "Warm failed, restarting: $e" }
            exitProcess(-1)
        }
    }

    logDetailedStatus("STARTUP-COMPLETE")
    logger.info { "Periodic status logging every ${statusLogIntervalMs / 1000}s (set STATUS_LOG_INTERVAL_MS to change)" }

    embeddedServer(Netty, port = configuration[TopLevel.port], module = Application::jeed).start(true)
}
