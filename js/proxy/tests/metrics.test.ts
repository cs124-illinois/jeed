import { expect, test } from "bun:test"
import { Metrics } from "../server/metrics"

test("renders counters by label, then gauges", () => {
  const metrics = new Metrics()
  const help = "Requests refused."
  metrics.count("jeed_proxy_refused_total", help, { user: "signed_out", reason: "rate" })
  metrics.count("jeed_proxy_refused_total", help, { reason: "rate", user: "signed_out" })
  metrics.count("jeed_proxy_refused_total", help, { user: "signed_in", reason: "queue" })
  metrics.count("jeed_proxy_a_total", "No labels.")
  expect(metrics.render([{ name: "jeed_proxy_limiter_keys", help: "Keys.", value: 3 }])).toBe(
    [
      "# HELP jeed_proxy_a_total No labels.",
      "# TYPE jeed_proxy_a_total counter",
      "jeed_proxy_a_total 1",
      "# HELP jeed_proxy_refused_total Requests refused.",
      "# TYPE jeed_proxy_refused_total counter",
      'jeed_proxy_refused_total{reason="queue",user="signed_in"} 1',
      'jeed_proxy_refused_total{reason="rate",user="signed_out"} 2',
      "# HELP jeed_proxy_limiter_keys Keys.",
      "# TYPE jeed_proxy_limiter_keys gauge",
      "jeed_proxy_limiter_keys 3",
      "",
    ].join("\n"),
  )
})

test("escapes label values", () => {
  const metrics = new Metrics()
  metrics.count("x_total", "X.", { reason: 'a"b\\c\nd' })
  expect(metrics.render()).toContain('x_total{reason="a\\"b\\\\c d"} 1')
})
