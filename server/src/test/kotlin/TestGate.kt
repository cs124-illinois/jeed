package edu.illinois.cs.cs125.jeed.server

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
    publicSlots: Int = 2,
    courseQueued: Int = 8,
    publicQueued: Int = 2,
    courseWaitMS: Long = LONG_WAIT_MS,
    publicWaitMS: Long = LONG_WAIT_MS,
    defaultClass: String = COURSE_CLASS,
) = Gate(
    Gate.Settings(
        slots,
        listOf(
            Gate.ClassSettings(COURSE_CLASS, slots, courseQueued, courseWaitMS),
            Gate.ClassSettings(PUBLIC_CLASS, publicSlots, publicQueued, publicWaitMS),
        ),
        defaultClass,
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
    requestClass: String,
    label: String = "",
    order: MutableList<String>? = null,
): Holder {
    val release = CompletableDeferred<Unit>()
    val job = launch(start = CoroutineStart.UNDISPATCHED) {
        gate.withSlot(requestClass) {
            order?.add(label)
            release.await()
        }
    }
    return Holder(release, job)
}

private fun Gate.of(name: String) = snapshot().classes.first { it.name == name }

private const val BODY = """{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}"""

private suspend fun ApplicationTestBuilder.submit(requestClass: String? = null): HttpResponse = client.post("/") {
    header("content-type", "application/json")
    requestClass?.also { header(REQUEST_CLASS_HEADER, it) }
    setBody(BODY)
}

class TestGate : StringSpec() {
    init {
        "should clamp the requested class to the default" {
            gate(defaultClass = COURSE_CLASS).also {
                it.classFor(null) shouldBe COURSE_CLASS
                it.classFor("") shouldBe COURSE_CLASS
                it.classFor("course") shouldBe COURSE_CLASS
                it.classFor(" Public ") shouldBe PUBLIC_CLASS
                it.classFor("quiz") shouldBe PUBLIC_CLASS
            }
            gate(defaultClass = PUBLIC_CLASS).also {
                it.classFor(null) shouldBe PUBLIC_CLASS
                it.classFor("course") shouldBe PUBLIC_CLASS
                it.classFor("public") shouldBe PUBLIC_CLASS
            }
        }
        "should run up to the slot count and queue the rest" {
            val gate = gate(slots = 2)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val first = hold(gate, COURSE_CLASS, "first", order)
            val second = hold(gate, COURSE_CLASS, "second", order)
            val third = hold(gate, COURSE_CLASS, "third", order)
            gate.snapshot().running shouldBe 2
            gate.of(COURSE_CLASS).queued shouldBe 1
            order shouldContainExactly listOf("first", "second")
            first.finish()
            third.finish()
            second.finish()
            order shouldContainExactly listOf("first", "second", "third")
            gate.snapshot().running shouldBe 0
        }
        "should keep slots free for course work" {
            val gate = gate(slots = 4, publicSlots = 2)
            val publics = (1..3).map { hold(gate, PUBLIC_CLASS) }
            gate.of(PUBLIC_CLASS).running shouldBe 2
            gate.of(PUBLIC_CLASS).queued shouldBe 1
            val courses = (1..2).map { hold(gate, COURSE_CLASS) }
            gate.of(COURSE_CLASS).running shouldBe 2
            gate.of(COURSE_CLASS).queued shouldBe 0
            (courses + publics).forEach { it.finish() }
        }
        "should let course work use every slot" {
            val gate = gate(slots = 4, publicSlots = 2)
            val courses = (1..4).map { hold(gate, COURSE_CLASS) }
            gate.of(COURSE_CLASS).running shouldBe 4
            val public = hold(gate, PUBLIC_CLASS)
            gate.of(PUBLIC_CLASS).queued shouldBe 1
            courses.first().finish()
            gate.of(PUBLIC_CLASS).running shouldBe 1
            (courses.drop(1) + public).forEach { it.finish() }
        }
        "should serve a waiting course request before a waiting public one" {
            val gate = gate(slots = 1, publicSlots = 1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val running = hold(gate, PUBLIC_CLASS, "running", order)
            val public = hold(gate, PUBLIC_CLASS, "public", order)
            val course = hold(gate, COURSE_CLASS, "course", order)
            running.finish()
            course.finish()
            public.finish()
            order shouldContainExactly listOf("running", "course", "public")
        }
        "should serve a class in arrival order" {
            val gate = gate(slots = 1)
            val order = Collections.synchronizedList(mutableListOf<String>())
            val holders = listOf("a", "b", "c", "d").map { hold(gate, COURSE_CLASS, it, order) }
            holders.forEach { it.finish() }
            order shouldContainExactly listOf("a", "b", "c", "d")
        }
        "should shed when the queue is full" {
            val gate = gate(slots = 1, publicSlots = 1, publicQueued = 2)
            val holders = (1..3).map { hold(gate, PUBLIC_CLASS) }
            shouldThrow<Gate.Shed> { gate.withSlot(PUBLIC_CLASS) {} }.also {
                it.reason shouldBe Gate.ShedReason.QUEUE
                it.requestClass shouldBe PUBLIC_CLASS
            }
            gate.of(PUBLIC_CLASS).shed shouldBe 1
            // The course queue is separate.
            val course = hold(gate, COURSE_CLASS)
            gate.of(COURSE_CLASS).queued shouldBe 1
            // The course request gets the slot first, so it has to finish before the queued public ones can.
            (listOf(holders.first(), course) + holders.drop(1)).forEach { it.finish() }
        }
        "should shed a request that waits too long" {
            val gate = gate(slots = 1, publicSlots = 1, publicWaitMS = 100)
            val running = hold(gate, PUBLIC_CLASS)
            shouldThrow<Gate.Shed> { gate.withSlot(PUBLIC_CLASS) {} }.reason shouldBe Gate.ShedReason.WAIT
            gate.of(PUBLIC_CLASS).also {
                it.queued shouldBe 0
                it.shed shouldBe 1
                it.running shouldBe 1
            }
            running.finish()
            gate.withSlot(PUBLIC_CLASS) { "admitted" } shouldBe "admitted"
        }
        "should drop a waiter whose caller goes away" {
            val gate = gate(slots = 1)
            val running = hold(gate, COURSE_CLASS)
            val waiting = hold(gate, COURSE_CLASS)
            gate.of(COURSE_CLASS).queued shouldBe 1
            waiting.job.cancelAndJoin()
            gate.of(COURSE_CLASS).queued shouldBe 0
            running.finish()
            gate.snapshot().running shouldBe 0
        }
        "should free the slot when a job fails" {
            val gate = gate(slots = 1)
            shouldThrow<IllegalStateException> { gate.withSlot(COURSE_CLASS) { error("failed") } }
            gate.snapshot().running shouldBe 0
            gate.withSlot(COURSE_CLASS) { "next" } shouldBe "next"
        }
        "should never run more jobs than slots under load" {
            val gate = gate(slots = 3, publicSlots = 1, courseQueued = 1000, publicQueued = 1000)
            var most = 0
            var mostPublic = 0
            val lock = Any()
            (1..200).map { i ->
                async {
                    gate.withSlot(if (i % 2 == 0) COURSE_CLASS else PUBLIC_CLASS) {
                        gate.snapshot().also { snapshot ->
                            synchronized(lock) {
                                most = maxOf(most, snapshot.running)
                                mostPublic = maxOf(mostPublic, snapshot.classes.first { it.name == PUBLIC_CLASS }.running)
                            }
                        }
                        delay(1)
                    }
                }
            }.forEach { it.await() }
            most shouldBe 3
            mostPublic shouldBe 1
            gate.snapshot().also { snapshot ->
                snapshot.running shouldBe 0
                snapshot.classes.sumOf { it.admitted } shouldBe 200
            }
        }
        "should answer 503 with Retry-After when the server sheds" {
            val originalGate = gate
            val originalRunJob = runJob
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            gate = gate(slots = 1, publicSlots = 1, publicQueued = 0)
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
                    submit("public").also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.headers["Retry-After"] shouldBe "1"
                        response.bodyAsText().also {
                            it shouldContain "\"error\":\"shed\""
                            it shouldContain "\"reason\":\"queue\""
                            it shouldContain "\"requestClass\":\"public\""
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
