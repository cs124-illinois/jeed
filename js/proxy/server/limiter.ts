// Per-user limits. The backend knows nothing about users, so this is where one user is kept from crowding out the
// rest: a few requests running at once, a short queue behind them, and a rate as a backstop against a tight loop of
// cheap requests. State is in memory and per process, so with several replicas each enforces its own share.

export interface Limits {
  running: number // requests one key may have at the backend at once
  queued: number // requests that may wait behind those
  ratePerMinute: number // sustained rate
  burst: number // how many may arrive at once before the rate applies
}

export type LimitReason = "queue" | "rate" | "penalty"

export class Limited extends Error {
  constructor(
    readonly reason: LimitReason,
    readonly retryAfterSeconds: number,
  ) {
    super(`limited (${reason})`)
  }
}

export class Abandoned extends Error {
  constructor() {
    super("abandoned")
  }
}

export interface LimiterOptions {
  // A key refused more than penaltyThreshold times within penaltyWindowMS is refused outright for penaltyMS. Refusals
  // cost nothing, so a client that ignores Retry-After stops reaching the queue at all.
  penaltyThreshold?: number
  penaltyWindowMS?: number
  penaltyMS?: number
  idleMS?: number // how long an idle key is remembered
  now?: () => number
}

interface Waiter {
  start: () => void
  abandon: () => void
}

interface KeyState {
  running: number
  queue: Waiter[]
  tokens: number
  tokensAt: number
  refusals: number[]
  penaltyUntil: number
  seen: number
}

export class Limiter {
  private readonly keys = new Map<string, KeyState>()
  private readonly penaltyThreshold: number
  private readonly penaltyWindowMS: number
  private readonly penaltyMS: number
  private readonly idleMS: number
  private readonly now: () => number
  readonly counts = { admitted: 0, queue: 0, rate: 0, penalty: 0, abandoned: 0 }

  constructor(options: LimiterOptions = {}) {
    this.penaltyThreshold = options.penaltyThreshold ?? 20
    this.penaltyWindowMS = options.penaltyWindowMS ?? 60_000
    this.penaltyMS = options.penaltyMS ?? 60_000
    this.idleMS = options.idleMS ?? 10 * 60_000
    this.now = options.now ?? Date.now
  }

  get size() {
    return this.keys.size
  }

  // Runs job for key within limits, waiting behind the key's other requests if need be. Throws Limited when the
  // request is refused, and Abandoned when signal aborts while it waits.
  async run<T>(key: string, limits: Limits, job: () => Promise<T>, signal?: AbortSignal): Promise<T> {
    const state = this.admit(key, limits)
    if (state.running < limits.running) {
      state.running++
    } else {
      await this.wait(state, signal)
    }
    this.counts.admitted++
    try {
      return await job()
    } finally {
      this.release(state)
    }
  }

  // Forgets keys that have been idle long enough that nothing about them still matters.
  sweep() {
    const now = this.now()
    for (const [key, state] of this.keys) {
      if (
        state.running === 0 &&
        state.queue.length === 0 &&
        state.penaltyUntil <= now &&
        now - state.seen > this.idleMS
      ) {
        this.keys.delete(key)
      }
    }
  }

  private admit(key: string, limits: Limits): KeyState {
    const now = this.now()
    let state = this.keys.get(key)
    if (state === undefined) {
      state = { running: 0, queue: [], tokens: limits.burst, tokensAt: now, refusals: [], penaltyUntil: 0, seen: now }
      this.keys.set(key, state)
    }
    state.seen = now
    if (state.penaltyUntil > now) {
      this.counts.penalty++
      throw new Limited("penalty", Math.ceil((state.penaltyUntil - now) / 1000))
    }
    state.tokens = Math.min(limits.burst, state.tokens + ((now - state.tokensAt) * limits.ratePerMinute) / 60_000)
    state.tokensAt = now
    if (state.tokens < 1) {
      const wait = Math.ceil(((1 - state.tokens) * 60) / limits.ratePerMinute)
      throw this.refuse(state, "rate", Math.max(1, wait), now)
    }
    if (state.running >= limits.running && state.queue.length >= limits.queued) {
      throw this.refuse(state, "queue", 1, now)
    }
    state.tokens -= 1
    return state
  }

  private refuse(state: KeyState, reason: "queue" | "rate", retryAfterSeconds: number, now: number) {
    this.counts[reason]++
    state.refusals = state.refusals.filter((at) => now - at < this.penaltyWindowMS)
    state.refusals.push(now)
    if (state.refusals.length > this.penaltyThreshold) {
      state.penaltyUntil = now + this.penaltyMS
      state.refusals = []
    }
    return new Limited(reason, retryAfterSeconds)
  }

  private wait(state: KeyState, signal?: AbortSignal) {
    return new Promise<void>((resolve, reject) => {
      if (signal?.aborted) {
        this.counts.abandoned++
        return reject(new Abandoned())
      }
      const onAbort = () => waiter.abandon()
      const waiter: Waiter = {
        start: () => {
          signal?.removeEventListener("abort", onAbort)
          resolve()
        },
        abandon: () => {
          const index = state.queue.indexOf(waiter)
          if (index !== -1) {
            state.queue.splice(index, 1)
            this.counts.abandoned++
            reject(new Abandoned())
          }
        },
      }
      state.queue.push(waiter)
      signal?.addEventListener("abort", onAbort, { once: true })
    })
  }

  private release(state: KeyState) {
    const next = state.queue.shift()
    if (next !== undefined) {
      // The slot passes straight to the next waiter, so running doesn't change.
      next.start()
    } else {
      state.running--
    }
  }
}

// The key a client address is limited under. One IPv6 host can hold a whole /64, so those share a key.
export const addressKey = (address: string): string => {
  const mapped = address.match(/^::ffff:(\d+\.\d+\.\d+\.\d+)$/i)
  if (mapped) {
    return mapped[1]
  }
  if (!address.includes(":")) {
    return address
  }
  const [head, tail] = address.toLowerCase().split("::")
  const headParts = head ? head.split(":") : []
  const tailParts = tail ? tail.split(":") : []
  const missing = address.includes("::") ? Math.max(0, 8 - headParts.length - tailParts.length) : 0
  const parts = [...headParts, ...new Array(missing).fill("0"), ...tailParts].map((part) =>
    part.replace(/^0+(?=.)/, ""),
  )
  return `${parts.slice(0, 4).join(":")}::/64`
}
