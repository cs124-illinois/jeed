import { describe, expect, test } from "bun:test"
import { Abandoned, addressKey, Limited, Limiter, Limits } from "../server/limiter"

const limits: Limits = { running: 1, queued: 2, ratePerMinute: 30, burst: 10 }

// A job that runs until release() is called.
const held = () => {
  let release = () => {}
  const done = new Promise<string>((resolve) => {
    release = () => resolve("done")
  })
  return { job: () => done, release }
}
const tick = () => new Promise((resolve) => setTimeout(resolve, 0))
const refusal = async (promise: Promise<unknown>) => {
  try {
    await promise
  } catch (err) {
    return err as Limited
  }
  throw new Error("expected a refusal")
}

describe("limiter", () => {
  test("runs one request per key at a time and queues the rest in order", async () => {
    const limiter = new Limiter()
    const order: string[] = []
    const first = held()
    const running = limiter.run("u:a", limits, first.job)
    const second = limiter.run("u:a", limits, async () => order.push("second"))
    const third = limiter.run("u:a", limits, async () => order.push("third"))
    await tick()
    expect(order).toEqual([])
    first.release()
    await Promise.all([running, second, third])
    expect(order).toEqual(["second", "third"])
    expect(limiter.counts.admitted).toBe(3)
  })
  test("refuses a request past the queue limit", async () => {
    const limiter = new Limiter()
    const first = held()
    const all = [
      limiter.run("u:a", limits, first.job),
      limiter.run("u:a", limits, first.job),
      limiter.run("u:a", limits, first.job),
    ]
    const refused = await refusal(limiter.run("u:a", limits, first.job))
    expect(refused).toBeInstanceOf(Limited)
    expect(refused.reason).toBe("queue")
    expect(refused.retryAfterSeconds).toBe(1)
    first.release()
    await Promise.all(all)
  })
  test("keeps keys separate", async () => {
    const limiter = new Limiter()
    const first = held()
    const running = limiter.run("u:a", limits, first.job)
    expect(await limiter.run("u:b", limits, async () => "other")).toBe("other")
    first.release()
    await running
  })
  test("allows more at once when the limits say so", async () => {
    const limiter = new Limiter()
    const first = held()
    const anonymous: Limits = { running: 2, queued: 0, ratePerMinute: 60, burst: 20 }
    const all = [limiter.run("a:1.2.3.4", anonymous, first.job), limiter.run("a:1.2.3.4", anonymous, first.job)]
    expect((await refusal(limiter.run("a:1.2.3.4", anonymous, first.job))).reason).toBe("queue")
    first.release()
    await Promise.all(all)
  })
  test("limits the rate after the burst, and refills", async () => {
    let now = 0
    const limiter = new Limiter({ now: () => now })
    for (let i = 0; i < 10; i++) {
      await limiter.run("u:a", limits, async () => i)
    }
    const refused = await refusal(limiter.run("u:a", limits, async () => 0))
    expect(refused.reason).toBe("rate")
    expect(refused.retryAfterSeconds).toBe(2)
    now += 2000
    expect(await limiter.run("u:a", limits, async () => "refilled")).toBe("refilled")
    expect((await refusal(limiter.run("u:a", limits, async () => 0))).reason).toBe("rate")
  })
  test("refuses a key outright after too many refusals, then lets it back", async () => {
    let now = 0
    const limiter = new Limiter({ now: () => now, penaltyThreshold: 3, penaltyMS: 60_000 })
    const tight: Limits = { running: 1, queued: 0, ratePerMinute: 6000, burst: 100 }
    const first = held()
    const running = limiter.run("u:a", tight, first.job)
    for (let i = 0; i < 4; i++) {
      expect((await refusal(limiter.run("u:a", tight, first.job))).reason).toBe("queue")
    }
    first.release()
    await running
    const penalized = await refusal(limiter.run("u:a", tight, async () => 0))
    expect(penalized.reason).toBe("penalty")
    expect(penalized.retryAfterSeconds).toBe(60)
    expect(await limiter.run("u:b", tight, async () => "unaffected")).toBe("unaffected")
    now += 60_000
    expect(await limiter.run("u:a", tight, async () => "back")).toBe("back")
  })
  test("drops a waiter whose client goes away", async () => {
    const limiter = new Limiter()
    const first = held()
    const running = limiter.run("u:a", limits, first.job)
    const controller = new AbortController()
    let ran = false
    const waiting = limiter.run("u:a", limits, async () => (ran = true), controller.signal)
    controller.abort()
    await expect(waiting).rejects.toBeInstanceOf(Abandoned)
    const next = limiter.run("u:a", limits, async () => "next")
    first.release()
    await running
    expect(await next).toBe("next")
    expect(ran).toBe(false)
    expect(limiter.counts.abandoned).toBe(1)
  })
  test("frees the slot when a job fails", async () => {
    const limiter = new Limiter()
    await expect(
      limiter.run("u:a", limits, async () => {
        throw new Error("failed")
      }),
    ).rejects.toThrow("failed")
    expect(await limiter.run("u:a", limits, async () => "next")).toBe("next")
  })
  test("forgets idle keys but not busy ones", async () => {
    let now = 0
    const limiter = new Limiter({ now: () => now, idleMS: 1000 })
    const first = held()
    const running = limiter.run("u:busy", limits, first.job)
    await limiter.run("u:idle", limits, async () => 0)
    expect(limiter.size).toBe(2)
    now += 2000
    limiter.sweep()
    expect(limiter.size).toBe(1)
    first.release()
    await running
  })
})

describe("addressKey", () => {
  test("keeps IPv4 addresses whole", () => {
    expect(addressKey("192.0.2.7")).toBe("192.0.2.7")
    expect(addressKey("::ffff:192.0.2.7")).toBe("192.0.2.7")
  })
  test("groups IPv6 addresses by /64", () => {
    expect(addressKey("2001:db8:1:2:aaaa:bbbb:cccc:dddd")).toBe("2001:db8:1:2::/64")
    expect(addressKey("2001:0db8:0001:0002::1")).toBe("2001:db8:1:2::/64")
    expect(addressKey("2001:db8::1")).toBe("2001:db8:0:0::/64")
    expect(addressKey("2001:db8:1:3::1")).not.toBe(addressKey("2001:db8:1:2::1"))
    expect(addressKey("::1")).toBe("0:0:0:0::/64")
  })
})
