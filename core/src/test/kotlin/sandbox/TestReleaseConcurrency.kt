package edu.illinois.cs.cs125.jeed.core.sandbox

import edu.illinois.cs.cs125.jeed.core.Sandbox
import edu.illinois.cs.cs125.jeed.core.haveCompleted
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.longs.shouldBeLessThan
import io.kotest.matchers.should
import io.kotest.matchers.shouldBe
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class TestReleaseConcurrency :
    StringSpec({
        "should let other tasks start and finish while one task's threads are being stopped" {
            val slowReleaseStarted = CountDownLatch(1)
            val slowReleaseMayFinish = CountDownLatch(1)
            Sandbox.beforeThreadGroupShutdown = {
                // Only the first release stalls, standing in for a task whose threads resist stopping
                if (slowReleaseStarted.count > 0) {
                    slowReleaseStarted.countDown()
                    slowReleaseMayFinish.await(10, TimeUnit.SECONDS)
                }
            }
            try {
                coroutineScope {
                    val slow = async(Dispatchers.IO) {
                        Sandbox.execute(executionArguments = Sandbox.ExecutionArguments(timeout = 1000)) { 1 }
                    }
                    slowReleaseStarted.await(10, TimeUnit.SECONDS) shouldBe true

                    // Before the release ran outside the Sandbox lock, this blocked until the slow release finished
                    val started = System.nanoTime()
                    val fast = Sandbox.execute(executionArguments = Sandbox.ExecutionArguments(timeout = 1000)) { 2 }
                    val fastMillis = (System.nanoTime() - started) / 1000 / 1000
                    slowReleaseMayFinish.countDown()

                    fast should haveCompleted()
                    fast.returned shouldBe 2
                    fastMillis shouldBeLessThan 5000L

                    val slowResult = slow.await()
                    slowResult should haveCompleted()
                    slowResult.returned shouldBe 1
                }
            } finally {
                slowReleaseMayFinish.countDown()
                Sandbox.beforeThreadGroupShutdown = null
            }
        }
    })
