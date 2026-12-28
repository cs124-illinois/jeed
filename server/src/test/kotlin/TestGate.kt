package edu.illinois.cs.cs125.jeed.server

import io.github.nhubbard.konf.Config
import io.github.nhubbard.konf.source.yaml.yaml
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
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
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.Collections

private const val LONG_WAIT_MS = 60_000L

private fun gate(
    slots: Int = 4,
    lowSlots: Int = 2,
    highQueued: Int = 8,
    lowQueued: Int = 2,
    highWaitMS: Long = LONG_WAIT_MS,
    lowWaitMS: Long = LONG_WAIT_MS,
) = Gate(
    Gate.Settings(
        slots,
        listOf(
            Gate.Level(HIGH_PRIORITY, slots, highQueued, highWaitMS),
            Gate.Level(LOW_PRIORITY, lowSlots, lowQueued, lowWaitMS),
        ),
    ),
)

// Holds a slot, or waits for one, until the returned deferred completes. Records its label once it has the slot.
private class Holder(val release: CompletableDeferred<Unit>, val job: Job) {
    suspend fun finish() {
        release.complete(Unit)
        job.join()
    }
}

private fun CoroutineScope.hold(
    gate: Gate,
    priority: String,
    label: String = "",
    order: MutableList<String>? = null,
): Holder {
    val release = CompletableDeferred<Unit>()
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        gate.withSlot(priority) {
            order?.add(label)
            release.await()
        }
    }
    return Holder(release, job)
}

private fun Gate.of(name: String) = snapshot().levels.first { it.name == name }

private const val BODY = """{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}"""

private suspend fun ApplicationTestBuilder.submit(priority: String? = null): HttpResponse = client.post("/") {
    header("content-type", "application/json")
    priority?.also { header(REQUEST_PRIORITY_HEADER, it) }
    setBody(BODY)
}

class TestGate : StringSpec() {
    init {
        "should default to a high and a low level, with low held to half the slots" {
            Config { addSpec(GateConfig) }.from.yaml.string("gate:\n  slots: 6").gateLevels().also { levels ->
                levels.map { it.name } shouldContainExactly listOf(HIGH_PRIORITY, LOW_PRIORITY)
                levels.map { it.maxSlots } shouldContainExactly listOf(6, 3)
            }
            Config { addSpec(GateConfig) }.from.yaml.string("gate:\n  slots: 1").gateLevels().last().maxSlots shouldBe 1
        }
        "should take other levels from the configuration" {
            val config = Config { addSpec(GateConfig) }.from.yaml.string(
                """
gate:
  slots: 8
  levels:
    - name: quiz
    - name: course
      maxSlots: 6
      maxQueued: 64
      maxWaitMS: 10000
    - name: public
      maxSlots: 2
      maxQueued: 16
      maxWaitMS: 3000
                """.trim(),
            )
            config.gateLevels() shouldContainExactly listOf(
                Gate.Level("quiz", 8, Gate.UNLIMITED_QUEUE, Gate.UNLIMITED_WAIT_MS),
                Gate.Level("course", 6, 64, 10_000),
                Gate.Level("public", 2, 16, 3_000),
            )
        }
        "should run up to the slot count and queue the rest" {
            val gate = gate(slots = 2)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val first = hold(gate, HIGH_PRIORITY, "first", order)
            val second = hold(gate, HIGH_PRIORITY, "second", order)
            val third = hold(gate, HIGH_PRIORITY, "third", order)
            gate.snapshot().running shouldBe 2
            gate.of(HIGH_PRIORITY).queued shouldBe 1
            order shouldContainExactly listOf("first", "second")
            first.finish()
            third.finish()
            second.finish()
            order shouldContainExactly listOf("first", "second", "third")
            gate.snapshot().running shouldBe 0
        }
        "should keep slots free for high work" {
            val gate = gate(slots = 4, lowSlots = 2)
            val lows = (1..3).map { hold(gate, LOW_PRIORITY) }
            gate.of(LOW_PRIORITY).running shouldBe 2
            gate.of(LOW_PRIORITY).queued shouldBe 1
            val highs = (1..2).map { hold(gate, HIGH_PRIORITY) }
            gate.of(HIGH_PRIORITY).running shouldBe 2
            gate.of(HIGH_PRIORITY).queued shouldBe 0
            (highs + lows).forEach { it.finish() }
        }
        "should let high work use every slot" {
            val gate = gate(slots = 4, lowSlots = 2)
            val highs = (1..4).map { hold(gate, HIGH_PRIORITY) }
            gate.of(HIGH_PRIORITY).running shouldBe 4
            val low = hold(gate, LOW_PRIORITY)
            gate.of(LOW_PRIORITY).queued shouldBe 1
            highs.first().finish()
            gate.of(LOW_PRIORITY).running shouldBe 1
            (highs.drop(1) + low).forEach { it.finish() }
        }
        "should serve a waiting high request before a waiting low one" {
            val gate = gate(slots = 1, lowSlots = 1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val running = hold(gate, LOW_PRIORITY, "running", order)
            val low = hold(gate, LOW_PRIORITY, "low", order)
            val high = hold(gate, HIGH_PRIORITY, "high", order)
            running.finish()
            high.finish()
            low.finish()
            order shouldContainExactly listOf("running", "high", "low")
        }
        "should serve a level in arrival order" {
            val gate = gate(slots = 1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val holders = listOf("a", "b", "c", "d").map { hold(gate, HIGH_PRIORITY, it, order) }
            holders.forEach { it.finish() }
            order shouldContainExactly listOf("a", "b", "c", "d")
        }
        "should never shed at a level with no limits" {
            val gate = Gate(
                Gate.Settings(1, listOf(Gate.Level("exam", 1, Gate.UNLIMITED_QUEUE, Gate.UNLIMITED_WAIT_MS))),
            )
            val holders = (1..50).map { hold(gate, "exam") }
            gate.of("exam").also {
                it.running shouldBe 1
                it.queued shouldBe 49
                it.shed shouldBe 0
            }
            holders.forEach { it.finish() }
            gate.of("exam").admitted shouldBe 50
        }
        "should shed when the queue is full" {
            val gate = gate(slots = 1, lowSlots = 1, lowQueued = 2)
            val holders = (1..3).map { hold(gate, LOW_PRIORITY) }
            shouldThrow<Gate.Shed> { gate.withSlot(LOW_PRIORITY) {} }.also {
                it.reason shouldBe Gate.ShedReason.QUEUE
                it.priority shouldBe LOW_PRIORITY
            }
            gate.of(LOW_PRIORITY).shed shouldBe 1
            // The high queue is separate.
            val high = hold(gate, HIGH_PRIORITY)
            gate.of(HIGH_PRIORITY).queued shouldBe 1
            // The high request gets the slot first, so it has to finish before the queued low ones can.
            (listOf(holders.first(), high) + holders.drop(1)).forEach { it.finish() }
        }
        "should shed a request that waits too long" {
            val gate = gate(slots = 1, lowSlots = 1, lowWaitMS = 100)
            val running = hold(gate, LOW_PRIORITY)
            shouldThrow<Gate.Shed> { gate.withSlot(LOW_PRIORITY) {} }.reason shouldBe Gate.ShedReason.WAIT
            gate.of(LOW_PRIORITY).also {
                it.queued shouldBe 0
                it.shed shouldBe 1
                it.running shouldBe 1
            }
            running.finish()
            gate.withSlot(LOW_PRIORITY) { "admitted" } shouldBe "admitted"
        }
        "should drop a waiter whose caller goes away" {
            val gate = gate(slots = 1)
            val running = hold(gate, HIGH_PRIORITY)
            val waiting = hold(gate, HIGH_PRIORITY)
            gate.of(HIGH_PRIORITY).queued shouldBe 1
            waiting.job.cancelAndJoin()
            gate.of(HIGH_PRIORITY).queued shouldBe 0
            running.finish()
            gate.snapshot().running shouldBe 0
        }
        "should free the slot when a job fails" {
            val gate = gate(slots = 1)
            shouldThrow<IllegalStateException> { gate.withSlot(HIGH_PRIORITY) { error("failed") } }
            gate.snapshot().running shouldBe 0
            gate.withSlot(HIGH_PRIORITY) { "next" } shouldBe "next"
        }
        "should never run more jobs than slots under load" {
            val gate = gate(slots = 3, lowSlots = 1, highQueued = 1000, lowQueued = 1000)
            var most = 0
            var mostLow = 0
            val lock = Any()
            (1..200).map { i ->
                async {
                    gate.withSlot(if (i % 2 == 0) HIGH_PRIORITY else LOW_PRIORITY) {
                        gate.snapshot().also { snapshot ->
                            synchronized(lock) {
                                most = maxOf(most, snapshot.running)
                                mostLow = maxOf(mostLow, snapshot.levels.first { it.name == LOW_PRIORITY }.running)
                            }
                        }
                        delay(1)
                    }
                }
            }.forEach { it.await() }
            most shouldBe 3
            mostLow shouldBe 1
            gate.snapshot().also { snapshot ->
                snapshot.running shouldBe 0
                snapshot.levels.sumOf { it.admitted } shouldBe 200
            }
        }
        "should answer 503 with Retry-After when the server sheds" {
            val originalGate = gate
            val originalRunJob = runJob
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            gate = gate(slots = 1, lowSlots = 1, lowQueued = 0)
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
                    val running = launch { submit().status shouldBe HttpStatusCode.BadRequest }
                    started.await()
                    submit("low").also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.headers["Retry-After"] shouldBe "1"
                        response.bodyAsText().also {
                            it shouldContain "\"error\":\"shed\""
                            it shouldContain "\"reason\":\"queue\""
                            it shouldContain "\"priority\":\"low\""
                        }
                    }
                    // Health checks never wait on the gate.
                    client.get("/version").status shouldBe HttpStatusCode.OK
                    client.get("/ready").status shouldBe HttpStatusCode.OK
                    release.complete(Unit)
                    running.join()
                }
            } finally {
                gate = originalGate
                runJob = originalRunJob
            }
        }
        "should drop a queued request when its caller leaves, and keep serving" {
            val originalGate = gate
            val originalRunJob = runJob
            val originalWhenCallerLeaves = whenCallerLeaves
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            val leave = CompletableDeferred<() -> Unit>()
            var runs = 0
            gate = gate(slots = 1)
            runJob = {
                runs++
                started.complete(Unit)
                release.await()
                error("done")
            }
            // The first request to register is the one that will be running; the second is the one that leaves.
            var watched = 0
            whenCallerLeaves = { _, action ->
                if (++watched == 2) {
                    leave.complete(action)
                }
                {}
            }
            val abandonedBefore = abandonedCounter.get()
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    val running = launch { submit().status shouldBe HttpStatusCode.BadRequest }
                    started.await()
                    val queued = launch { submit() }
                    val hangUp = leave.await()
                    while (gate.of(HIGH_PRIORITY).queued == 0) {
                        delay(10)
                    }
                    hangUp()
                    while (gate.of(HIGH_PRIORITY).queued != 0) {
                        delay(10)
                    }
                    release.complete(Unit)
                    running.join()
                    queued.join()
                }
                runs shouldBe 1
                abandonedCounter.get() shouldBe abandonedBefore + 1
                gate.snapshot().running shouldBe 0
            } finally {
                gate = originalGate
                runJob = originalRunJob
                whenCallerLeaves = originalWhenCallerLeaves
            }
        }
        "should run jobs off the calling thread" {
            val originalRunJob = runJob
            var thread = ""
            runJob = {
                thread = Thread.currentThread().name
                error("done")
            }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    submit().status shouldBe HttpStatusCode.BadRequest
                }
                thread shouldContain "jeed-job-"
            } finally {
                runJob = originalRunJob
            }
        }
        "should refuse new work while draining a broken server but not after SIGTERM" {
            val originalWatchdog = watchdog
            val originalRunJob = runJob
            runJob = { error("ran") }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    watchdog = Watchdog(originalWatchdog.settings)
                    watchdog.startDrain(Watchdog.DrainReason.SIGTERM) {}
                    submit().status shouldBe HttpStatusCode.BadRequest

                    watchdog = Watchdog(originalWatchdog.settings)
                    watchdog.startDrain(Watchdog.DrainReason.CACHE_POISONING) {}
                    submit().also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.headers["Retry-After"] shouldBe "1"
                        response.bodyAsText() shouldContain "\"error\":\"draining\""
                    }
                }
            } finally {
                watchdog = originalWatchdog
                runJob = originalRunJob
            }
        }
    }
}
