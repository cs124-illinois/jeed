import { Request, Response, ServerStatus } from "@cs124/jeed-types"
import cors from "@koa/cors"
import Router from "@koa/router"
import hkdf from "@panva/hkdf"
import retryBuilder from "fetch-retry"
import originalFetch from "isomorphic-fetch"
import { jwtDecrypt } from "jose"
import Koa, { Context } from "koa"
import koaBody from "koa-body"
import ratelimit from "koa-ratelimit"
import { MongoClient } from "mongodb"
import mongodbUri from "mongodb-uri"
import { String } from "runtypes"

const fetch = retryBuilder(originalFetch)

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
const logRequest = (entry: Record<string, unknown>) => {
  if (collection === undefined) {
    return
  }
  if (LOGGING.inFlight >= MONGODB_MAX_IN_FLIGHT) {
    LOGGING.dropped++
    return
  }
  LOGGING.inFlight++
  collection
    .insertOne(entry)
    .then(() => {
      LOGGING.logged++
    })
    .catch((err) => {
      if (LOGGING.failed++ === 0 || LOGGING.failed % 100 === 0) {
        console.error(`Request log write failed (${LOGGING.failed} so far): ${err}`)
      }
    })
    .finally(() => {
      LOGGING.inFlight--
    })
}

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
router.post("/", async (ctx: Context) => {
  const start = new Date()
  const request = Request.check(ctx.request.body)
  let response: Response
  try {
    response = await fetch(BACKEND, {
      method: "POST",
      headers: {
        "Content-Type": "application/json",
      },
      body: JSON.stringify(request),
    }).then(async (r) => {
      if (r.status === 200) {
        return Response.check(await r.json())
      } else {
        throw await r.text()
      }
    })
    // eslint-disable-next-line @typescript-eslint/no-explicit-any
  } catch (err: any) {
    logRequest({
      succeeded: false,
      ...request,
      start,
      end: new Date(),
      ip: ctx.request.ip,
      err,
      ...(String.guard(process.env.SEMESTER) && { semester: process.env.SEMESTER }),
      ...(ctx.email && { email: ctx.email }),
      ...(ctx.request.origin && { origin: ctx.request.origin }),
    })
    return ctx.throw(400, err)
  }
  ctx.body = response
  logRequest({
    succeeded: true,
    ...response,
    start,
    end: new Date(),
    ip: ctx.request.ip,
    ...(String.guard(process.env.SEMESTER) && { semester: process.env.SEMESTER }),
    ...(ctx.email && { email: ctx.email }),
    ...(ctx.request.origin && { origin: ctx.request.origin }),
  })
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

const db = new Map()
const server = new Koa({ proxy: true })
  .use(async (ctx: Koa.Context, next: Koa.Next) => {
    // eslint-disable-next-line no-useless-catch
    try {
      await next()
      if (ctx.request.path !== "/" && ctx.request.path !== "/health") {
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
    }),
  )
  .use(
    ratelimit({
      driver: "memory",
      db: db,
      duration: process.env.RATE_LIMIT_MS ? parseInt(process.env.RATE_LIMIT_MS) : 10,
      headers: {
        remaining: "Rate-Limit-Remaining",
        reset: "Rate-Limit-Reset",
        total: "Rate-Limit-Total",
      },
      max: 1,
      whitelist: (ctx) => ctx.request.method === "GET",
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
