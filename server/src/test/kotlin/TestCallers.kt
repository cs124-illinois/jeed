package edu.illinois.cs.cs125.jeed.server

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.kotest.matchers.string.shouldNotContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.ApplicationTestBuilder
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File

private const val HIGH_TOKEN = "high-token-0123456789"
private const val LOW_TOKEN = "low-token-0123456789"
private const val LIMITED_TOKEN = "limited-token-0123456789"

private val levels = listOf(HIGH_PRIORITY, LOW_PRIORITY)

private fun anonymous(defaultPriority: String? = HIGH_PRIORITY) = Caller(Callers.ANONYMOUS, HIGH_PRIORITY, defaultPriority)

private fun callers(anonymousPriority: String = LOW_PRIORITY) = Callers(
    listOf(
        CallerConfig("cs124", HIGH_TOKEN, maxPriority = HIGH_PRIORITY),
        CallerConfig("learncs", LOW_TOKEN, maxPriority = LOW_PRIORITY),
        CallerConfig(
            "limited",
            LIMITED_TOKEN,
            maxPriority = HIGH_PRIORITY,
            limits = CallerLimits(timeout = 50, maxExtraThreads = 0),
        ),
    ),
    levels,
    anonymous(anonymousPriority),
)

private suspend fun ApplicationTestBuilder.submit(
    token: String? = null,
    priority: String? = if (token == LOW_TOKEN) LOW_PRIORITY else HIGH_PRIORITY,
    body: String = """{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}""",
): HttpResponse = client.post("/") {
    header("content-type", "application/json")
    token?.also { header("Authorization", "Bearer $it") }
    priority?.also { header(REQUEST_PRIORITY_HEADER, it) }
    setBody(body)
}

class TestCallers : StringSpec() {
    init {
        "should map a bearer token to its caller" {
            val callers = callers()
            callers.resolve("Bearer $HIGH_TOKEN")?.name shouldBe "cs124"
            callers.resolve("bearer  $LOW_TOKEN ")?.name shouldBe "learncs"
            callers.names shouldContainExactly listOf("cs124", "learncs", "limited")
        }
        "should refuse a missing or unknown token once callers are configured" {
            val callers = callers()
            callers.required shouldBe true
            callers.resolve(null) shouldBe null
            callers.resolve("") shouldBe null
            callers.resolve("Basic $HIGH_TOKEN") shouldBe null
            callers.resolve(HIGH_TOKEN) shouldBe null
            callers.resolve("Bearer not-a-token-0123456789") shouldBe null
            callers.resolve("Bearer ${HIGH_TOKEN}x") shouldBe null
            callers.refusedCount shouldBe 6
        }
        "should accept every request while no callers are configured" {
            val callers = Callers(listOf(), levels, anonymous(HIGH_PRIORITY))
            callers.required shouldBe false
            callers.resolve(null)?.name shouldBe Callers.ANONYMOUS
            callers.resolve("Bearer $HIGH_TOKEN")?.name shouldBe Callers.ANONYMOUS
            callers.priorityFor(callers.anonymous, null) shouldBe HIGH_PRIORITY
            callers.priorityFor(callers.anonymous, "low") shouldBe LOW_PRIORITY
            callers.priorityFor(callers.anonymous, "high") shouldBe HIGH_PRIORITY
            callers.refusedCount shouldBe 0

            // With the levels configured but no callers, the server is still open, but a request must name a level.
            Callers(listOf(), levels, anonymous(null)).also {
                shouldThrow<PriorityRefused> { it.priorityFor(it.anonymous, null) }.status shouldBe 400
                it.priorityFor(it.anonymous, "high") shouldBe HIGH_PRIORITY
            }
            shouldThrow<PriorityRefused> { callers.priorityFor(callers.anonymous, "quiz") }.status shouldBe 400
        }
        "should run a request at the priority it asks for, and refuse one it may not have" {
            val callers = callers()
            val high = callers.resolve("Bearer $HIGH_TOKEN")!!
            callers.priorityFor(high, "high") shouldBe HIGH_PRIORITY
            callers.priorityFor(high, " Low ") shouldBe LOW_PRIORITY

            val low = callers.resolve("Bearer $LOW_TOKEN")!!
            callers.priorityFor(low, "low") shouldBe LOW_PRIORITY
            shouldThrow<PriorityRefused> { callers.priorityFor(low, "high") }.also {
                it.status shouldBe 403
                it.message!! shouldContain "above this caller's maximum (low)"
            }
            for (missing in listOf(null, "", "  ")) {
                shouldThrow<PriorityRefused> { callers.priorityFor(high, missing) }.also {
                    it.status shouldBe 400
                    it.message!! shouldContain "X-Request-Priority is required"
                }
            }
            shouldThrow<PriorityRefused> { callers.priorityFor(high, "quiz") }.also {
                it.status shouldBe 400
                it.message!! shouldContain "not one of: high, low"
            }
        }
        "should reject a bad caller list" {
            fun build(vararg configs: CallerConfig) = Callers(configs.toList(), levels, anonymous())
            shouldThrow<IllegalArgumentException> { build(CallerConfig("a", "short", HIGH_PRIORITY)) }
            shouldThrow<IllegalArgumentException> { build(CallerConfig("a", HIGH_TOKEN, "quiz")) }
            shouldThrow<IllegalArgumentException> {
                build(CallerConfig("a", HIGH_TOKEN, HIGH_PRIORITY), CallerConfig("a", LOW_TOKEN, HIGH_PRIORITY))
            }
            shouldThrow<IllegalArgumentException> {
                build(CallerConfig("a", HIGH_TOKEN, HIGH_PRIORITY), CallerConfig("b", HIGH_TOKEN, HIGH_PRIORITY))
            }
            shouldThrow<IllegalArgumentException> { build(CallerConfig(Callers.ANONYMOUS, HIGH_TOKEN, HIGH_PRIORITY)) }
        }
        "should read the caller list from the environment and a file without printing tokens" {
            val file = File.createTempFile("callers", ".json").apply { deleteOnExit() }
            file.writeText("""[{"name": "learncs", "token": "$LOW_TOKEN", "maxPriority": "low"}]""")
            val environment = mapOf(
                "JEED_CALLERS" to
                    """[{"name": "cs124", "token": "$HIGH_TOKEN", "maxPriority": "high",
                        "limits": {"timeout": 200, "maxExtraThreads": 4}}]""",
                "JEED_CALLERS_FILE" to file.path,
            )
            val configs = Callers.configured { environment[it] }
            configs.map { it.name } shouldContainExactly listOf("cs124", "learncs")
            configs.first().limits shouldBe CallerLimits(timeout = 200, maxExtraThreads = 4)
            configs.toString() shouldNotContain HIGH_TOKEN
            Callers.configured { null } shouldBe listOf()
            Callers(configs, levels, anonymous()).resolve("Bearer $HIGH_TOKEN")?.also {
                it.maxPriority shouldBe HIGH_PRIORITY
                it.defaultPriority shouldBe null
            }
        }
        "should run a request in its caller's level" {
            val originalGate = gate
            val originalCallers = callers
            val originalRunJob = runJob
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            // One slot and no low queue: once a job is running, low requests are shed and high ones wait.
            gate = Gate(
                Gate.Settings(
                    1,
                    listOf(Gate.Level(HIGH_PRIORITY, 1, 8, 60_000), Gate.Level(LOW_PRIORITY, 1, 0, 60_000)),
                ),
            )
            callers = callers()
            runJob = {
                started.complete(Unit)
                release.await()
                error("done")
            }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    val running = launch { submit(HIGH_TOKEN).status shouldBe HttpStatusCode.BadRequest }
                    started.await()
                    suspend fun shedAsLow(token: String?) = submit(token, "low").also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.bodyAsText() shouldContain "\"priority\":\"low\""
                    }
                    shedAsLow(LOW_TOKEN)
                    shedAsLow(HIGH_TOKEN)
                    shedAsLow(LIMITED_TOKEN)
                    for (token in listOf(null, "unknown-token-0123456789")) {
                        submit(token, "high").also { response ->
                            response.status shouldBe HttpStatusCode.Unauthorized
                            response.headers["WWW-Authenticate"] shouldBe "Bearer"
                        }
                    }
                    // Nothing is guessed: no priority and an unknown one are bad requests, and one above the
                    // caller's maximum is forbidden. None of them reaches the gate.
                    submit(HIGH_TOKEN, priority = null).also { response ->
                        response.status shouldBe HttpStatusCode.BadRequest
                        response.bodyAsText() shouldContain "X-Request-Priority is required"
                    }
                    submit(HIGH_TOKEN, "quiz").also { response ->
                        response.status shouldBe HttpStatusCode.BadRequest
                        response.bodyAsText() shouldContain "not one of"
                    }
                    submit(LOW_TOKEN, "high").also { response ->
                        response.status shouldBe HttpStatusCode.Forbidden
                        response.bodyAsText() shouldContain "above this caller's maximum"
                    }
                    gate.snapshot().levels.sumOf { it.queued } shouldBe 0

                    val waiting = launch { submit(HIGH_TOKEN).status shouldBe HttpStatusCode.BadRequest }
                    while (gate.snapshot().levels.first().queued == 0) {
                        delay(10)
                    }
                    release.complete(Unit)
                    running.join()
                    waiting.join()
                }
            } finally {
                gate = originalGate
                callers = originalCallers
                runJob = originalRunJob
            }
        }
        "should report metrics by caller and priority" {
            val originalCallers = callers
            val originalRunJob = runJob
            val originalMetrics = metrics
            callers = callers()
            metrics = Metrics()
            runJob = { error("done") }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    submit(HIGH_TOKEN).status shouldBe HttpStatusCode.BadRequest
                    submit(LOW_TOKEN).status shouldBe HttpStatusCode.BadRequest
                    submit(LOW_TOKEN).status shouldBe HttpStatusCode.BadRequest
                    submit(null).status shouldBe HttpStatusCode.Unauthorized
                    client.get("/metrics").also { response ->
                        response.status shouldBe HttpStatusCode.OK
                        response.bodyAsText().also {
                            it shouldContain """jeed_requests_total{caller="cs124",priority="high",outcome="failed"} 1.0"""
                            it shouldContain """jeed_requests_total{caller="learncs",priority="low",outcome="failed"} 2.0"""
                            it shouldContain """jeed_queue_wait_seconds_count{caller="learncs",priority="low"} 2.0"""
                            it shouldContain """jeed_queued{priority="low"} 0"""
                            it shouldContain "jeed_unauthorized_total 1"
                            it shouldContain "jeed_ready 1"
                            it shouldContain "# TYPE jeed_requests_total counter"
                            it shouldNotContain HIGH_TOKEN
                        }
                    }
                }
            } finally {
                callers = originalCallers
                runJob = originalRunJob
                metrics = originalMetrics
            }
        }
        "should apply a caller's limits as defaults and caps" {
            val originalCallers = callers
            val originalRunJob = runJob
            var timeout: Long? = null
            callers = callers()
            runJob = { request ->
                timeout = request.arguments.execution.timeout
                error("done")
            }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    submit(LIMITED_TOKEN).status shouldBe HttpStatusCode.BadRequest
                    timeout shouldBe 50

                    timeout = null
                    submit(HIGH_TOKEN).status shouldBe HttpStatusCode.BadRequest
                    timeout shouldBe configuration[Limits.Execution.timeout]

                    timeout = null
                    submit(
                        LIMITED_TOKEN,
                        body = """{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ],
                            "arguments": {"execution": {"timeout": 60}}}""",
                    ).also { response ->
                        response.status shouldBe HttpStatusCode.BadRequest
                        response.bodyAsText() shouldContain "too long"
                    }
                    timeout shouldBe null
                }
            } finally {
                callers = originalCallers
                runJob = originalRunJob
            }
        }
    }
}
