package edu.illinois.cs.cs125.jeed.server

import edu.illinois.cs.cs125.jeed.core.Sandbox.SandboxContainmentFailure
import io.kotest.core.spec.style.StringSpec
import io.kotest.matchers.shouldBe
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.setBody
import io.ktor.http.HttpStatusCode
import io.ktor.server.testing.testApplication

class TestContainmentFailure : StringSpec() {
    init {
        "should answer 503 and terminate when sandbox containment fails" {
            val originalRunJob = runJob
            val originalTerminate = terminateAfterContainmentFailure
            var terminated = false
            runJob = { throw SandboxContainmentFailure("failed to shut down thread group (test)") }
            terminateAfterContainmentFailure = { terminated = true }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    client.post("/") {
                        header("content-type", "application/json")
                        setBody("""{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}""")
                    }.also { response ->
                        response.status shouldBe HttpStatusCode.ServiceUnavailable
                    }
                }
                terminated shouldBe true
            } finally {
                runJob = originalRunJob
                terminateAfterContainmentFailure = originalTerminate
            }
        }
        "should not terminate on an ordinary failure" {
            val originalRunJob = runJob
            val originalTerminate = terminateAfterContainmentFailure
            var terminated = false
            runJob = { error("ordinary failure") }
            terminateAfterContainmentFailure = { terminated = true }
            try {
                testApplication {
                    application {
                        jeed()
                    }
                    client.post("/") {
                        header("content-type", "application/json")
                        setBody("""{"label": "test", "snippet": "int i = 0;", "tasks": [ "compile", "execute" ]}""")
                    }.also { response ->
                        response.status shouldBe HttpStatusCode.BadRequest
                    }
                }
                terminated shouldBe false
            } finally {
                runJob = originalRunJob
                terminateAfterContainmentFailure = originalTerminate
            }
        }
    }
}
