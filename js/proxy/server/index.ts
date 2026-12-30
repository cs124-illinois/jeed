import { Request, Response, ServerStatus } from "@cs124/jeed-types"
import cors from "@koa/cors"
import Router from "@koa/router"
import hkdf from "@panva/hkdf"
import originalFetch from "isomorphic-fetch"
import { jwtDecrypt } from "jose"
import Koa, { Context } from "koa"
import koaBody from "koa-body"
import { MongoClient } from "mongodb"
import mongodbUri from "mongodb-uri"
import { String } from "runtypes"
import { Abandoned, addressKey, Limited, Limiter, Limits } from "./limiter"
import { Metrics } from "./metrics"

const BACKEND = String.check(process.env.JEED_SERVER)

// The request log is diagnostics, so it must never delay or fail a run. The client connects on first use rather than
// before the server listens, every operation gives up after MONGODB_TIMEOUT_MS, and at most MONGODB_MAX_IN_FLIGHT
// writes are pending at once: past that, entries are dropped rather than queued, so a stalled database cannot grow the
// heap without limit. Failures are counted in the status rather than thrown.
const MONGODB_TIMEOUT_MS = process.env.MONGODB_TIMEOUT_MS ? parseInt(process.env.MONGODB_TIMEOUT_MS) : 5000
const MONGODB_MAX_IN_FLIGHT = process.env.MONGODB_MAX_IN_FLIGHT ? parseInt(process.env.MONGODB_MAX_IN_FLIGHT) : 1000
const { database } = String.guard(process.env.MONGODB) ? mongodbUri.parse(process.env.MONGODB) : { database: undefined }
const collection = String.guard(process.env.MONGODB)
  ? new MongoClient(process.env.MONGODB, { timeoutMS: MONGODB_TIMEOUT_MS })
      .db(database)
      .collection(process.env.MONGODB_COLLECTION || "jeed")
  : undefined
const LOGGING = { inFlight: 0, logged: 0, failed: 0, dropped: 0 }
const metrics = new Metrics()
const countLogWrite = (outcome: "logged" | "failed" | "dropped") =>
  metrics.count("jeed_proxy_log_writes_total", "Request log writes, by outcome.", { outcome })
const logRequest = (entry: Record<string, unknown>) => {
  if (collection === undefined) {
    return
  }
  if (LOGGING.inFlight >= MONGODB_MAX_IN_FLIGHT) {
    LOGGING.dropped++
    countLogWrite("dropped")
    return
  }
  LOGGING.inFlight++
  collection
    .insertOne(entry)
    .then(() => {
      LOGGING.logged++
      countLogWrite("logged")
    })
    .catch((err) => {
      countLogWrite("failed")
      if (LOGGING.failed++ === 0 || LOGGING.failed % 100 === 0) {
        console.error(`Request log write failed (${LOGGING.failed} so far): ${err}`)
      }
    })
    .finally(() => {
      LOGGING.inFlight--
    })
}

const integer = (name: string, fallback: number) => {
  const value = process.env[name] ? parseInt(process.env[name] as string) : NaN
  return isNaN(value) ? fallback : value
}

// What this proxy tells the backend about itself and its requests. The backend knows callers and priority levels, not
// users, so deciding who gets which level happens here. Unset, nothing is sent and the backend applies its defaults.
const BACKEND_TOKEN = process.env.JEED_TOKEN
const PRIORITY_SIGNED_IN = process.env.PRIORITY_SIGNED_IN
const PRIORITY_SIGNED_OUT = process.env.PRIORITY_SIGNED_OUT
// A backend that knows this proxy by its token refuses any request that doesn't name a priority, so a proxy set up
// with a token and no priorities could never run anything. Better to say so at startup.
if (BACKEND_TOKEN && !(PRIORITY_SIGNED_IN && PRIORITY_SIGNED_OUT)) {
  console.error("JEED_TOKEN is set, so PRIORITY_SIGNED_IN and PRIORITY_SIGNED_OUT must be set too")
  process.exit(1)
}

// How long a run may take at the backend, queueing included, and how often to try again when the backend can't be
// reached at all or is on its way out. A backend that is merely busy is never retried.
const BACKEND_TIMEOUT_MS = integer("BACKEND_TIMEOUT_MS", 30000)
const BACKEND_ATTEMPTS = integer("BACKEND_ATTEMPTS", 3)
const BACKEND_RETRY_DELAY_MS = 250

// Per-user limits: signed-in users by email, everyone else by client address. USER_LIMITS=off disables them.
const USER_LIMITS = process.env.USER_LIMITS !== "off"
const SIGNED_IN_LIMITS: Limits = {
  running: integer("SIGNED_IN_RUNNING", 1),
  queued: integer("SIGNED_IN_QUEUED", 2),
  ratePerMinute: integer("SIGNED_IN_RATE_PER_MINUTE", 30),
  burst: integer("SIGNED_IN_BURST", 10),
}
// Looser, since a classroom or a campus can share one address.
const SIGNED_OUT_LIMITS: Limits = {
  running: integer("SIGNED_OUT_RUNNING", 2),
  queued: integer("SIGNED_OUT_QUEUED", 8),
  ratePerMinute: integer("SIGNED_OUT_RATE_PER_MINUTE", 60),
  burst: integer("SIGNED_OUT_BURST", 20),
}
const limiter = new Limiter()
setInterval(() => limiter.sweep(), 60_000).unref()

// The header that carries the client's address. Whatever sits in front of this proxy must overwrite it, never pass
// on what the client sent, or a client can pick a new address for every request. Koa's own ctx.request.ip takes the
// leftmost X-Forwarded-For entry, which the client controls, so it is only the fallback.
const CLIENT_ADDRESS_HEADER = (process.env.CLIENT_ADDRESS_HEADER || "x-real-ip").toLowerCase()
const clientAddress = (ctx: Context): string => {
  const header = ctx.request.headers[CLIENT_ADDRESS_HEADER]
  const value = Array.isArray(header) ? header[0] : header
  return value?.trim() || ctx.request.ip
}

const REFUSED = { limited: 0, backend429: 0, backend503: 0, timedOut: 0, unauthorized: 0 }

// How long the status endpoint waits for the backend. Without a limit a hung backend hangs this proxy's own status.
const STATUS_TIMEOUT_MS = process.env.STATUS_TIMEOUT_MS ? parseInt(process.env.STATUS_TIMEOUT_MS) : 2000
const STATUS_RETRY_DELAY_MS = 1000
const validDomains = process.env.VALID_DOMAINS?.split(",").map((s) => s.trim())

const router = new Router<Record<string, unknown>, { email?: string }>()

const audience = process.env.GOOGLE_CLIENT_IDS?.split(",").map((s) => s.trim())

const PORT = process.env.PORT || 8888

const STATUS = Object.assign(
  {
    backend: BACKEND,
    what: "jeed",
    started: new Date(),
    heartbeat: undefined as unknown as Date,
    port: PORT,
  },
  audience ? { audience } : null,
  { mongoDB: collection !== undefined, logging: LOGGING },
  { token: BACKEND_TOKEN !== undefined, userLimits: USER_LIMITS, limiter: limiter.counts, refused: REFUSED },
)
const fetchBackendStatus = async () => {
  const controller = new AbortController()
  const timer = setTimeout(() => controller.abort(), STATUS_TIMEOUT_MS)
  try {
    const response = await originalFetch(BACKEND, { signal: controller.signal })
    return response.status === 200 ? ServerStatus.check(await response.json()) : undefined
  } catch (err) {
    return undefined
  } finally {
    clearTimeout(timer)
  }
}
const getStatus = async (retries = 0) => {
  for (let attempt = 0; ; attempt++) {
    const status = await fetchBackendStatus()
    if (status !== undefined) {
      return { ...STATUS, status }
    }
    if (attempt >= retries) {
      return { ...STATUS }
    }
    await new Promise((resolve) => setTimeout(resolve, STATUS_RETRY_DELAY_MS))
  }
}

router.get("/", async (ctx: Context) => {
  ctx.body = await getStatus()
})
// For Kubernetes probes: answers from this proxy alone, so a slow or hung backend cannot take the proxy out of
// rotation or get it restarted.
router.get("/health", async (ctx: Context) => {
  ctx.body = { ok: true }
})
// For Prometheus. Requests this proxy refuses for a per-user limit never reach a backend, so this is the only place
// they are counted. Like /health, it answers from this proxy alone.
router.get("/metrics", async (ctx: Context) => {
  ctx.type = "text/plain; version=0.0.4; charset=utf-8"
  ctx.body = metrics.render([
    { name: "jeed_proxy_limiter_keys", help: "Users and addresses the limiter is tracking.", value: limiter.size },
    { name: "jeed_proxy_log_writes_in_flight", help: "Request log writes pending.", value: LOGGING.inFlight },
  ])
})
// A refusal to hand to the browser as it is: its status, when to try again, and a JSON body saying why.
class Refusal extends Error {
  constructor(
    readonly status: number,
    readonly retryAfterSeconds: number | undefined,
    readonly body: unknown,
  ) {
    super(`refused (${status})`)
  }
}
const sleep = (ms: number) => new Promise((resolve) => setTimeout(resolve, ms))

const runOnBackend = async (request: Request, priority: string | undefined, signal: AbortSignal): Promise<Response> => {
  for (let attempt = 1; ; attempt++) {
    let r: globalThis.Response
    try {
      r = await originalFetch(BACKEND, {
        method: "POST",
        headers: {
          "Content-Type": "application/json",
          ...(BACKEND_TOKEN && { Authorization: `Bearer ${BACKEND_TOKEN}` }),
          ...(priority && { "X-Request-Priority": priority }),
        },
        body: JSON.stringify(request),
        signal,
      })
    } catch (err) {
      // The backend couldn't be reached, as during a rollout. Worth another try unless time is up.
      if (signal.aborted || attempt >= BACKEND_ATTEMPTS) {
        throw err
      }
      await sleep(BACKEND_RETRY_DELAY_MS)
      continue
    }
    if (r.status === 200) {
      return Response.check(await r.json())
    }
    const text = await r.text()
    if (r.status === 429 || r.status === 503) {
      let body: { error?: string } = { error: "unavailable" }
      try {
        body = JSON.parse(text)
      } catch (err) {
        //
      }
      // A draining backend is leaving, so another one may well take this. A busy one gets no retry: that would only
      // add load.
      if (r.status === 503 && body.error === "draining" && attempt < BACKEND_ATTEMPTS && !signal.aborted) {
        await sleep(BACKEND_RETRY_DELAY_MS)
        continue
      }
      const retryAfter = parseInt(r.headers.get("retry-after") || "")
      throw new Refusal(r.status, isNaN(retryAfter) ? 1 : retryAfter, body)
    }
    if (r.status === 401 || r.status === 403) {
      // 401: the backend doesn't know this proxy's token. 403: the priority asked for is above what the token allows.
      // Either way this proxy is set up wrong, which is nothing the browser can fix.
      console.error(`The backend refused this proxy (${r.status}): ${text}. Check JEED_TOKEN and PRIORITY_*.`)
      throw new Refusal(502, undefined, { error: "misconfigured" })
    }
    throw text
  }
}

router.post("/", async (ctx: Context) => {
  const start = new Date()
  const request = Request.check(ctx.request.body)
  const ip = clientAddress(ctx)
  const logged = () => ({
    start,
    end: new Date(),
    ip,
    ...(String.guard(process.env.SEMESTER) && { semester: process.env.SEMESTER }),
    ...(ctx.email && { email: ctx.email }),
    ...(ctx.request.origin && { origin: ctx.request.origin }),
  })

  // Stop when the browser goes away or the backend takes too long, so abandoned work doesn't hold a place in line.
  const controller = new AbortController()
  let timedOut = false
  const timer = setTimeout(() => {
    timedOut = true
    controller.abort()
  }, BACKEND_TIMEOUT_MS)
  const onClose = () => {
    if (!ctx.res.writableFinished) {
      controller.abort()
    }
  }
  ctx.res.on("close", onClose)

  const signedIn = typeof ctx.email === "string" && ctx.email.length > 0
  const key = signedIn ? `u:${ctx.email.trim().toLowerCase()}` : `a:${addressKey(ip)}`
  const priority = signedIn ? PRIORITY_SIGNED_IN : PRIORITY_SIGNED_OUT
  const run = () => runOnBackend(request, priority, controller.signal)
  const user = signedIn ? "signed_in" : "signed_out"
  const finished = (outcome: "ok" | "refused" | "error" | "abandoned") =>
    metrics.count("jeed_proxy_requests_total", "Requests, by whether the user was signed in and outcome.", {
      user,
      outcome,
    })
  const refused = (reason: string) => {
    finished("refused")
    metrics.count("jeed_proxy_refused_total", "Requests refused, by whether the user was signed in and reason.", {
      user,
      reason,
    })
  }

  let response: Response
  try {
    response = USER_LIMITS
      ? await limiter.run(key, signedIn ? SIGNED_IN_LIMITS : SIGNED_OUT_LIMITS, run, controller.signal)
      : await run()
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
  } catch (err: any) {
    let refusal: Refusal | undefined
    if (err instanceof Limited) {
      REFUSED.limited++
      refused(err.reason)
      refusal = new Refusal(429, err.retryAfterSeconds, { error: "limited", reason: err.reason })
    } else if (err instanceof Refusal) {
      if (err.status === 429) {
        REFUSED.backend429++
        refused("backend_429")
      } else if (err.status === 503) {
        REFUSED.backend503++
        refused("backend_503")
      } else {
        REFUSED.unauthorized++
        refused("misconfigured")
      }
      refusal = err
    } else if (timedOut) {
      REFUSED.timedOut++
      refused("timeout")
      refusal = new Refusal(504, undefined, { error: "timeout" })
    } else if (err instanceof Abandoned || controller.signal.aborted) {
      // The browser left. Nobody is there to answer.
      finished("abandoned")
      return
    }
    if (refusal !== undefined) {
      // A refusal carries no request body in the log: under a flood that is exactly what would fill it.
      logRequest({ succeeded: false, status: refusal.status, err: refusal.body, label: request.label, ...logged() })
      if (refusal.retryAfterSeconds !== undefined) {
        ctx.set("Retry-After", refusal.retryAfterSeconds.toString())
      }
      ctx.status = refusal.status
      // The body repeats the wait, for a client that can't read the header.
      ctx.body =
        refusal.retryAfterSeconds !== undefined && typeof refusal.body === "object" && refusal.body !== null
          ? { ...refusal.body, retryAfterSeconds: refusal.retryAfterSeconds }
          : refusal.body
      return
    }
    finished("error")
    logRequest({ succeeded: false, ...request, err, ...logged() })
    return ctx.throw(400, err)
  } finally {
    clearTimeout(timer)
    ctx.res.off("close", onClose)
  }
  ctx.body = response
  finished("ok")
  logRequest({ succeeded: true, ...response, ...logged() })
})

const ENCRYPTION_KEY =
  process.env.SECRET && hkdf("sha256", process.env.SECRET, "", "NextAuth.js Generated Encryption Key", 32)

const decryptToken = async (ctx: Koa.Context, next: Koa.Next) => {
  const encryptionKey = await ENCRYPTION_KEY
  if (encryptionKey === undefined || ctx.email) {
    return await next()
  }
  const cookieName = process.env.SECURE_COOKIE ? "__Secure-next-auth.session-token" : "next-auth.session-token"
  const token = ctx.cookies.get(cookieName)
  if (token) {
    try {
      const {
        payload: { email },
      } = await jwtDecrypt(token, encryptionKey as Uint8Array, { clockTolerance: 15 })
      ctx.email = email
    } catch (err) {
      //
    }
  }
  await next()
}

const server = new Koa({ proxy: true })
  .use(async (ctx: Koa.Context, next: Koa.Next) => {
    // eslint-disable-next-line no-useless-catch
    try {
      await next()
      if (!["/", "/health", "/metrics"].includes(ctx.request.path)) {
        STATUS.heartbeat = new Date()
      }
    } catch (err) {
      throw err
    }
  })
  .use(
    cors({
      origin: (ctx) => {
        if (
          !ctx.headers.origin ||
          (validDomains &&
            !validDomains.includes(ctx.headers.origin) &&
            !validDomains.includes(ctx.headers.origin.split(".").slice(-2).join(".")))
        ) {
          return ""
        } else {
          return ctx.headers.origin
        }
      },
      maxAge: 86400,
      credentials: true,
      // Retry-After isn't one of the headers a cross-origin page may read unless it is exposed.
      exposeHeaders: ["Retry-After"],
    }),
  )
  .use(decryptToken)
  .use(koaBody({ jsonLimit: "8mb" }))
  .use(router.routes())
  .use(router.allowedMethods())

Promise.resolve().then(async () => {
  console.log("Restart")
  getStatus(process.env.STARTUP_RETRY_COUNT ? parseInt(process.env.STARTUP_RETRY_COUNT) : 32).then((s) => {
    console.log(s)
  })
  server.listen(process.env.PORT || 8888)
  server.on("error", (err) => {
    console.error(err)
  })
})
process.on("uncaughtException", (err) => {
  console.error(err)
})
process.on("unhandledRejection", (err) => {
  console.error(err)
  process.exit(-1)
})
