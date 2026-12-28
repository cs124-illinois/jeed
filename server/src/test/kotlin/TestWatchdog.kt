package edu.illinois.cs.cs125.jeed.server

import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldContain
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

private class FakeClock(var now: Long = 0)

private fun settings(slots: Int = 2) = Watchdog.Settings(
    slots = slots,
    allSlotsMS = 10_000,
    anyJobMS = 30_000,
    stallMS = 120_000,
    drainMinMS = 5_000,
    drainMaxMS = 25_000,
)

// Starts a tracked job that runs until the returned deferred completes.
private fun CoroutineScope.hold(watchdog: Watchdog): Pair<CompletableDeferred<Unit>, Job> {
    val release = CompletableDeferred<Unit>()
    val job = launch(start = CoroutineStart.UNDISPATCHED) { watchdog.track { release.await() } }
    return release to job
}

class TestWatchdog : StringSpec() {
    init {
        "should be ready when idle or busy with young jobs" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(), clock::now)
            watchdog.readiness().ready shouldBe true
            val (release, job) = hold(watchdog)
            clock.now = 9_000
            watchdog.readiness().also {
                it.ready shouldBe true
                it.running shouldBe 1
                it.oldestMS shouldBe 9_000
            }
            release.complete(Unit)
            job.join()
            watchdog.readiness().running shouldBe 0
        }
        "should stay ready while only some slots hold old jobs" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(slots = 2), clock::now)
            val (release, job) = hold(watchdog)
            clock.now = 11_000
            watchdog.readiness().ready shouldBe true
            release.complete(Unit)
            job.join()
        }
        "should not be ready when every slot holds a job older than the slot limit" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(slots = 2), clock::now)
            val (first, firstJob) = hold(watchdog)
            val (second, secondJob) = hold(watchdog)
            clock.now = 11_000
            watchdog.readiness().also {
                it.ready shouldBe false
                it.reason!! shouldContain "every slot"
            }
            first.complete(Unit)
            firstJob.join()
            watchdog.readiness().ready shouldBe true
            second.complete(Unit)
            secondJob.join()
        }
        "should not be ready when any job is older than the job limit" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(slots = 4), clock::now)
            val (release, job) = hold(watchdog)
            clock.now = 31_000
            watchdog.readiness().also {
                it.ready shouldBe false
                it.reason!! shouldContain "a job has run"
            }
            watchdog.check {} shouldBe false
            watchdog.draining shouldBe null
            release.complete(Unit)
            job.join()
        }
        "should drain on a stall and exit without waiting for the stalled job" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(), clock::now)
            var exits = 0
            val (release, job) = hold(watchdog)
            clock.now = 121_000
            watchdog.check { exits++ } shouldBe false
            watchdog.draining shouldBe Watchdog.DrainReason.STALL
            watchdog.readiness().also {
                it.ready shouldBe false
                it.draining shouldBe "STALL"
            }
            clock.now = 125_000
            watchdog.check { exits++ } shouldBe false
            exits shouldBe 0
            clock.now = 126_000
            watchdog.check { exits++ } shouldBe true
            exits shouldBe 1
            release.complete(Unit)
            job.join()
        }
        "should finish running jobs before exiting after SIGTERM" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(), clock::now)
            var exits = 0
            val (release, job) = hold(watchdog)
            watchdog.startDrain(Watchdog.DrainReason.SIGTERM) { exits++ } shouldBe true
            watchdog.readiness().ready shouldBe false
            clock.now = 6_000
            watchdog.check { error("not a stall") } shouldBe false
            release.complete(Unit)
            job.join()
            watchdog.check { error("not a stall") } shouldBe true
            exits shouldBe 1
        }
        "should keep serving during the minimum drain time" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(), clock::now)
            var exits = 0
            watchdog.startDrain(Watchdog.DrainReason.SIGTERM) { exits++ }
            clock.now = 4_999
            watchdog.check {} shouldBe false
            watchdog.track { "still served" } shouldBe "still served"
            clock.now = 5_000
            watchdog.check {} shouldBe true
            exits shouldBe 1
        }
        "should exit at the maximum drain time even with jobs running" {
            val clock = FakeClock()
            val watchdog = Watchdog(settings(), clock::now)
            var exits = 0
            val (release, job) = hold(watchdog)
            watchdog.startDrain(Watchdog.DrainReason.CONTAINMENT_FAILURE) { exits++ }
            clock.now = 24_999
            watchdog.check {} shouldBe false
            clock.now = 25_000
            watchdog.check {} shouldBe true
            exits shouldBe 1
            release.complete(Unit)
            job.join()
        }
        "should ignore a second drain" {
            val watchdog = Watchdog(settings(), FakeClock()::now)
            watchdog.startDrain(Watchdog.DrainReason.SIGTERM) {} shouldBe true
            watchdog.startDrain(Watchdog.DrainReason.STALL) {} shouldBe false
            watchdog.draining shouldBe Watchdog.DrainReason.SIGTERM
        }
        "should answer /ready from the watchdog" {
            val originalWatchdog = watchdog
            val originalRunJob = runJob
            val release = CompletableDeferred<Unit>()
            val started = CompletableDeferred<Unit>()
            watchdog = Watchdog(settings())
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
                    client.get("/ready").also { response ->
                        response.status shouldBe HttpStatusCode.OK
                        response.bodyAsText() shouldContain "\"ready\":true"
                    }
                    val request = launch {
                        client.post("/") {
                            header("content-type", "application/json")
                            setBody("""{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}""")
                        }.status shouldBe HttpStatusCode.BadRequest
                    }
                    started.await()
                    client.get("/ready").bodyAsText() shouldContain "\"running\":1"

                    watchdog.startDrain(Watchdog.DrainReason.SIGTERM) {}
                    client.get("/ready").also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                        response.bodyAsText() shouldContain "\"draining\":\"SIGTERM\""
                    }
                    client.get("/version").status shouldBe HttpStatusCode.OK
                    release.complete(Unit)
                    request.join()
                }
            } finally {
                watchdog = originalWatchdog
                runJob = originalRunJob
            }
        }
    }
}
