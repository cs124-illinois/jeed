# Shared Jeed Backend: Request Prioritization Design

Status: accepted as a design on 2026-12-27 and revised on 2026-12-28 (see The Backend and Proxy Split
below, which overrides the sections it names). Both sides are implemented in Jeed 2026.12.2. Geoff wants the shared pools in a new `cs1` namespace. Cluster-side
decisions (PriorityClasses, the `cs1` namespace, replica counts, alerts) belong to the fleet session;
this covers the request-level design inside Jeed and its proxy.

Four standalone fixes from this work shipped in Jeed 2026.12.1:

- The server exits on `SandboxContainmentFailure` after answering `503` (section 4).
- The server exits on `SIGTERM`. Its logging signal handlers had replaced the JVM's own, so
  Kubernetes killed it only after the termination grace period.
- The jeed-proxy survives MongoDB failures. It connects lazily, gives each log write a 5 s timeout,
  caps writes in flight at 1,000, and counts failures in its status. It also has a proxy-only
  `GET /health` and a 2 s timeout on the backend status fetch (External Dependencies, Health
  Probes).
- `Sandbox.release` stops a task's threads outside the global Sandbox lock (In-Process Callers).

Goal: replace the four per-site backends (cs124 ×2, learncs.online ×1, jeed.run ×1) with one shared
pair, without letting public traffic (learncs.online, jeed.run) interfere with course operations, and
without letting any single user, signed in or not, flood the backend (section 6).

Quizzes do not use the Jeed server: Geoff confirmed that "Jeed doesn't get used during quizzes,
just questioner." For Jeed, all cs124 traffic is therefore `course`, and learncs.online and jeed.run
are `public`.

## The Backend and Proxy Split

Geoff's decisions on 2026-12-28. Where a later section disagrees, this one wins.

**The principle.** The backend stays as close to stateless as it can and knows nothing about users,
accounts or sites. It offers mechanisms. A proxy decides who gets what. Anyone should be able to stand
up a backend with no configuration and put their own frontend in front of it by sending one header.

**The backend offers:**

- **Priority levels, not classes.** A small ordered list of levels, by default `high` and `low`, each
  with a slot cap, a queue limit and a wait limit. The names `course` and `public` were site policy
  and are gone from the backend. A request asks for a level with `X-Request-Priority` (it was
  `X-Request-Class`). Ordering alone isn't enough, because jobs can't be preempted, so levels need
  per-level settings and stay a short configured list, not an open-ended number. `gate.levels` in
  `config.yaml` replaces the default two.
- **A token per caller.** A caller is a proxy or frontend, never a person. The token sets how high a
  level that caller may ask for (`maxPriority`) and its execution
  limits. Once any caller is configured, a request with no token or an unknown one gets `401`, so a
  misconfigured caller fails loudly; this replaces "no token means `public`" in section 2. A backend
  with no callers configured is open.
  Every caller of a backend must therefore send its token before that backend gets a caller list.
- **Clear refusals.** `503` with `Retry-After` when it sheds or is draining a broken JVM.
- **Health endpoints.** `/ready` and `/version`.
- **Dropping abandoned work.** A request whose caller hangs up while it waits for a slot leaves the
  queue. A running job runs on.
- **Metrics.** `GET /metrics`, labelled by caller, priority and outcome.

**Nothing is guessed (Geoff, 2026-12-28).** Once callers or `gate.levels` are configured, a request
must name its priority: none is a `400`, an unknown name is a `400` that lists the valid ones, and one
above the caller's `maxPriority` is a `403`. `GATE_DEFAULTPRIORITY` and a caller's `defaultPriority`
are gone. A backend with nothing configured still runs a request that names no priority, at the
highest level, so it works out of the box. A request is checked in the order draining (`503`), token
(`401`), priority, then the request itself. Questioner 2026.12.5 follows the same rules. The one
difference is by design: a Jeed caller entry has execution `limits` and Questioner's doesn't.

The backend's only state is what is running and queued now, plus counters: in memory, gone on
restart, none of it per user.

**The proxy owns:**

- Sign-in and user identity, and the choice of level: cs124's proxy sends `high` for a signed-in
  student and `low` otherwise; learncs.online sends `low`.
- **Per-user limits, which move here from the backend.** Section 6's limits (running at once, queued,
  rate, burst, `429` with `Retry-After`, the penalty box) are enforced in `js/proxy`, keyed as section
  6 describes. The backend never sees a user key: **`X-User-Key`, `requireUserKey`, per-key queues and
  round-robin in the backend are dropped.** With each user held to one running request and a couple
  waiting at the proxy, no user can put more than about three requests into a backend queue, so FIFO
  within a level is fair enough. The limits are per proxy replica, as the backend's would have been
  per pod.
- Sending the token and level, stripping those headers from browsers, a timeout on the backend call,
  aborting on disconnect, and passing `429` and `503` through.

**What this costs.** jeed.run's API calls its backend directly, so it needs its own limiter or relies
on the `low` cap. Anything holding a token that bypasses a proxy gets no per-user limit, only its
level's cap. The header names shared with Questioner (`X-Request-Class`, `X-User-Key`) no longer
apply to Jeed; Geoff wants the same split relayed to Questioner.

**Implemented in `js/proxy` (`limiter.ts`, `index.ts`).** The proxy is configured with `JEED_TOKEN`,
`PRIORITY_SIGNED_IN` and `PRIORITY_SIGNED_OUT`; cs124 sets `high` and `low`, learncs.online `low` for
both. It keys signed-in users by email and everyone else by `X-Real-IP`, answers `429` past a limit,
passes the backend's `429` and `503` through, answers `504` after `BACKEND_TIMEOUT_MS` and `502` when
the backend refuses its token, and retries only an unreachable or draining backend. In a test with
the real backend and proxy, one address sending 14 one-second runs at once got 10 served and 4
refused with `429`, while another user's run finished in 0.7 s.

**Rollout order for a backend that gets a caller list:** deploy the proxies with `JEED_TOKEN` first
(a backend without a caller list ignores it), then give the backend `JEED_CALLERS`. **Checked on the live cluster by the fleet session (2026-12-28):** requests from outside to
cloud.learncs.online and cloud.cs124.org with a forged `X-Real-IP` and `X-Forwarded-For` reached the
proxy pods with `X-Real-IP` overwritten by the true client address, and the forged value leftmost in
`X-Forwarded-For`. So keying on `X-Real-IP` is sound for outside traffic. Its limits: jeed.run's API
path was checked by reading nginx's config only; a pod inside the cluster can call a proxy's Service
with any `X-Real-IP`, since the NetworkPolicies cover the backends and not the proxies; and users
behind one NAT address share a key. The cluster's MongoDB is 9.0.9, and the proxy's driver 8 wrote
its request logs to a local 9.0.9 server without error.

In the sections below, read `course` as `high`, `public` as `low`, and `X-Request-Class` as
`X-Request-Priority`.

## How a Backend Handles Concurrency Today

There is no admission control, no caller identity and no priority. Work runs in two stages:

1. **Everything except execution runs on Netty's call threads.** `POST /` calls `Request.run()`
   directly in the Ktor handler. Snippet parsing, `javac`/`kotlinc` compilation, ktlint, complexity,
   features and mutations are all blocking calls on that thread. Ktor 3.6's Netty engine defaults
   `callGroupSize` to `availableProcessors()` (checked in the 3.6.2 bytecode). Inside a container that
   is the CPU limit, or the node's CPU count when there is no limit. Each connection is pinned to one
   call event loop, so a long Kotlin compile also stalls every other request queued on that loop:
   head-of-line blocking, not just a smaller pool.
2. **Execution goes to the sandbox pool.** `Sandbox.execute` submits to a fixed thread pool of
   `JEED_MAX_THREAD_POOL_SIZE` threads (default `availableProcessors()`). It has an unbounded FIFO
   queue, and the handler suspends while waiting, which frees the call thread. The execution timeout
   (`Executor`, Sandbox.kt around line 503) starts when the task *begins* running, so queueing never
   causes a timeout. It only adds latency.

Two serializing locks exist: checkstyle runs one at a time (`Semaphore(1)`); ktlint is effectively
unlimited (1024) unless `JEED_LOCK_KTLINT` is set.

**When saturated, nothing is ever rejected.** Requests pile up in Netty's event loops and the sandbox
queue, and latency grows without bound. The proxy's `fetch` has no timeout, so it waits too. The
ingress timeout eventually cuts the browser off, but the backend still finishes the abandoned work,
which deepens the backlog. Concurrent Kotlin compiles are the likeliest route to heap exhaustion at
`-Xmx450m`. A cs124 request arriving behind a burst of learncs.online Kotlin compiles waits in the same
FIFO as everything else.

The proxy offers no protection either. Its rate limit is one request per 10 ms per IP
(`RATE_LIMIT_MS` default), which does not limit anything in practice. It decrypts the NextAuth cookie
only to log the email, and never requires it.

## Proposed Design

### 1. Admission Control With Per-Class Reservation

Add a priority-aware admission gate in `Main.kt`, in front of `job.run()`, and run admitted jobs on a
dedicated dispatcher instead of the Netty call threads:

- **N concurrent job slots** (config, default = sandbox pool size). A job holds its slot from
  compilation through execution. N ≤ `JEED_MAX_THREAD_POOL_SIZE` keeps the sandbox queue near empty,
  so the gate becomes the only queue that matters.
- **Classes, highest first: `course`, `public`.** When a slot frees, the highest-class waiter
  gets it. The gate takes an ordered list of classes from config, so Questioner's copy of this
  design can add `quiz` above `course` without code changes; the Jeed server doesn't need it.
- **Reservation, not just ordering.** Jobs can't be preempted, and a Kotlin compile can take a second
  or more. Strict ordering alone would therefore still let public work fill every slot just before a
  burst of course traffic. So each class gets a cap on slots it may hold: `public` ≤ N/2,
  `course` ≤ N. That keeps half the slots free for course work at all times.
- **Fair within a class.** Inside each class the gate queues per user key and serves keys round-robin,
  not FIFO, with a per-key concurrency limit. Section 6 covers this.
- **Shedding, lowest first.** Each class gets a maximum queue length and a maximum queue wait. Past
  either, the request gets `503` with `Retry-After` instead of waiting forever. Public sheds early
  (16 queued per pod, 3 s) and course late (64 queued per pod, 10 s, and an alert). The course
  figures are sized for a discussion section all pressing Run at once (see Term-Time Load below),
  which drains in about a second.
- **Running off the event loops** also removes the head-of-line blocking described above, which on
  its own improves tail latency today.

This is a few hundred lines in `server/`: a small weighted gate built on coroutine `Mutex` and
`CompletableDeferred`, plus config and tests. It needs no change in `core/`.

**Implemented, not yet released (`Gate.kt`),** with levels named `high` and `low`. Within a level the
queue is FIFO, and stays that way now that per-user limits live in the proxy. In a test on the real server with two slots, 40 simultaneous public Kotlin
compiles and 6 course requests gave: all 6 course requests answered within 0.9 s, 11 public requests
served and 29 shed with `503` at 3 s, and 25 of 25 `/version` probes answered within 13 ms.

### 2. Where the Class Comes From: Per-Caller Tokens

The backend should not trust a class claimed in a request header by itself. Instead:

- **Backend config maps a bearer token to a caller:**
  `{name: "learncs", maxClass: public, limits: {...}}`, set from a Kubernetes Secret
  (`config.yaml` or env). Each site's proxy holds its own token and sends
  `Authorization: Bearer <token>`.
- **A request may ask for a class (`X-Request-Class`), but the backend clamps it to the token's
  `maxClass`.** A public caller can't claim a higher class, whatever it sends, and a stolen
  learncs.online token is still capped at `public`. cs124's proxy sends `course` only for signed-in
  requests and `public` for the rest (section 6). A request without the header gets the token's
  `defaultClass`. The header name and both fields are shared with Questioner.
- **No token means `public`** with the most restrictive limits. That keeps the rollout
  backward-compatible and means a mistake fails safe.
- **Proxies overwrite, never forward.** Each proxy strips any incoming `X-Request-Class`,
  `X-User-Key` or `Authorization` from the browser and sets its own. This is a small change to
  `js/proxy`.
- A NetworkPolicy that limits the backend Service to the proxies is good defense in depth, but
  tokens shouldn't depend on it.

**Implemented, not yet released (`Callers.kt`).** The list comes from `JEED_CALLERS` (JSON) or the
file `JEED_CALLERS_FILE` names, kept out of the main configuration because that is logged at startup.
Only token hashes are kept. **Geoff's decision (2026-12-28), which replaces "no token means `public`"
above: once any caller is configured, a request with no token or an unknown one gets `401`,** so a
misconfigured caller fails loudly instead of quietly running as `public`. A server with no callers
configured stays open and runs a request that names no priority at the highest level, which keeps
today's per-site backends unchanged. The rollout order follows from that: every caller of a backend
must send its token before that backend gets a caller list. Health probes need no token. Per-caller `limits` (section 3) are implemented too: they lower
the server's `LIMITS_*` values for that caller, as default and cap.

I rejected separate ports per class. They give the same trust model as tokens, but every new site or
class means a new port, Service and probe, and the server would need multiple Netty connectors.

### 3. Per-Site Settings Become Per-Caller Caps

None of the per-site differences prevents sharing a deployment:

- **Execution timeout and `maxExtraThreads`** are already per-request. The server values
  (`LIMITS_EXECUTION_TIMEOUT`, `LIMITS_EXECUTION_MAXEXTRATHREADS`, and so on) act as both defaults and
  caps: `Request.check()` rejects any request above them. Moving those caps from server config onto
  the caller entry (`limits` in the token map) gives jeed.run its 100 ms / 2 threads and cs124 its
  4 threads from the same pod. The same works for output lines, IO bytes and plugin memory limits.
- **The compilation cache** (`JEED_COMPILATION_CACHE_SIZE`, MB) is process-wide and keyed on source
  and arguments, so tenants can share it safely. The cross-request mutation bug that once made shared
  cache entries dangerous was fixed in 2026.11.1 (the `JeedFileManager` copy constructor). A shared
  pod probably wants a larger cache than 32 MB, since it holds every site's hot set.
- **Version pinning:** jeed.run is on 2026.11.1. The only differences in 2026.12.0 are dependency
  updates, with no API or behaviour change, so pinning gives jeed.run nothing and it can move to the
  current release.

### 4. Memory Sizing and Cache Poisoning

**Sizing:** today the heap (`-Xmx450m`) is under a third of the 1536Mi limit. That's plausible for
Jeed, whose non-heap use is large: the embedded Kotlin compiler's classes in metaspace, a class loader
per compiled submission, code cache and thread stacks. But I can't confirm the ratio without data.
For a shared pod, the right order is:

1. Measure working set and heap under term-time load.
2. Pick the concurrency N that the heap can absorb (Kotlin compiles are the big allocators).
3. Size from N, rather than raising the limit and hoping.

The cluster data below changes this: every pod's peak working set is 920–950 MiB, whatever its
load. learncs.online, nearly idle, peaks at 921 MiB and cs124 at 949 MiB. Memory is therefore almost
all fixed footprint, not load. A shared pod is closer to one backend's footprint than to the sum of
three, and today's 1536Mi / `-Xmx450m` leaves about 590 MiB of headroom that load barely touches.

So start two shared pods at the current sizing: 3Gi in total, against 6Gi for the four Jeed pods
today. Raise the limit only if the shared pods' working set or GC time says to, and set N=4 to match
the node's CPUs. Adding a JVM metrics endpoint (heap, GC, metaspace, plus the per-class queue metrics
below) is still part of this work, since today the default `WARN` logging hides even the periodic
STATUS lines.

**Cache poisoning is a real argument for keeping tenants apart, and the design must answer it.**
`SHUTDOWN_ON_CACHE_POISONING` exits the process when submitted code makes a shared class's static
initializer fail. That class would otherwise stay broken JVM-wide for every later request. In a
shared pod:

- A public user who can trigger it, deliberately or not, restarts the pod and kills every tenant's
  in-flight requests, cs124's included.
- With two replicas, repeating the trigger could keep both cycling.

Mitigations, in order of value:

1. **Drain instead of exit:** on detection, fail readiness and stop admitting work. Let in-flight jobs
   finish (they are bounded by the execution timeout), then exit. This is a small change in `Main.kt`
   that turns a crash into a rolling restart. It's worth doing whether or not sites are consolidated.
   Implemented, not yet released (`Watchdog.kt`): draining keeps serving, because requests arrive
   until the pod leaves the endpoints, and exits once at least 5 s have passed with no job running,
   or after 25 s. SIGTERM, a containment failure, cache poisoning and a stall all drain.
   **Containment failures need the same treatment.** `SandboxContainmentFailure` extends
   `Throwable`, not `Exception`, and the `POST /` handler used to catch only `Exception`, so the
   failure escaped to Ktor, which answered `500` and kept serving with the task's unstoppable threads
   and class loader left behind (see the release notes under In-Process Callers). The server now
   catches it, answers `503` and exits (2026.12.1), and now drains first (unreleased). Questioner
   2026.12.1 halts on it the same way.
   **A watchdog for stalls, using the same rule as Questioner.** Time each job from the moment it
   gets its slot, so compilation counts. Readiness fails only when every slot is held by a job older
   than 10 s, or when any job is older than 30 s. A job past 120 s triggers drain and exit. Liveness
   never fails on this. The rule targets a stalled pod, not a slow job: a legitimate 15 s Kotlin
   compile (the Fall 2026 maximum) doesn't pull the pod, and both replicas can't drop out together
   on ordinary slow work, which would leave the Service with no endpoints. This needs a readiness
   endpoint separate from `/version`, which stays as the liveness check. Implemented, not yet
   released, as `GET /ready`. A job is timed from the moment it gets its slot, and the slot count
   is the gate's (`GATE_SLOTS`). During a containment-failure or cache-poisoning drain, new requests
   get `503` with `Retry-After`, because that JVM is broken; after SIGTERM or a stall they are still
   served. Questioner differs on purpose: it halts at once on cache poisoning, since its results are
   stored grades.
   The 10 s readiness stage keeps new requests off a stalled pod, but requests already on it wait out
   their caller's timeout, because no caller retries elsewhere. cs124's committed callers (47777e4cc,
   not deployed) wait 45 s (servers/questioner, then `503`) and 60 s (questionable grading, then the
   answer is saved unscored with no attempt recorded), and neither retries. A short caller timeout
   with one retry on another pod is proposed, not agreed. The same holds for the jeed-proxy and
   Jeed's other callers.
2. **Rate-alert on poisoning events per caller,** so a repeat offender shows up in metrics.
3. **If poisoning turns out to be frequent in practice, fall back to two pools:** a course pool
   (cs124) and a public pool (learncs.online and jeed.run). That gives up some of the consolidation
   but keeps public faults away from course work. Measure before deciding.

### 5. Observability

Expose Prometheus metrics labelled by caller and class: queue depth, queue wait, run time, admitted
and shed counts, per-user limited counts (section 6), poisoning events, plus the JVM metrics above.
The alerts that matter are "any `course` request waited more than X s or was shed" and "per-user
limiting in a class exceeded Y a minute."

### 6. Per-User Abuse Protection

**Revised 2026-12-28: these limits are enforced in the proxy, not the backend** (see The Backend and
Proxy Split). The threat, the key derivation, the client-address rules and the limit values below
still stand. The decision paragraph, the `X-User-Key` header, `requireUserKey` and round-robin in the
backend do not.

The threat Geoff named is a signed-in student, or an agent driving their account, flooding the
backend, most likely by mistake: a retry loop or a misunderstood instruction rather than an attack.
Class priority doesn't stop it. One cs124 user is `course` traffic, and could hold every course slot
and starve the rest of the class. Anonymous public traffic has the same problem one level down.

**Decision: per-user fair queueing in the Jeed server, keyed by an opaque header the trusted proxies
set.** The proxies supply identity, which only they know, and the backend enforces the limits. That
gives every site one implementation and one set of metrics, and a site can't get the limits wrong
by forgetting them. The proxies don't need to enforce per-user limits themselves.

**The key.**

- Each proxy sets `X-User-Key`, overwriting anything the browser sent. The name and meaning are
  shared with Questioner, so a proxy that calls both backends derives the key once and sends the
  same value to each:
  - Signed in: `u:` plus a keyed hash of the email (HMAC with a proxy secret). The backend never
    sees the address, but the key stays stable, so repeat offenders show up in logs.
  - Signed out: `a:` plus the client address as the edge saw it. For IPv6 the proxy uses the /64,
    since one host can hold a whole /64.
- The backend namespaces keys by caller (`learncs/u:…`), so one site's keys can't collide with or
  impersonate another's.
- **Missing keys during migration.** A per-token `requireUserKey` flag, shared with Questioner,
  lets callers move one at a time. While it is false, keyless requests are exempt from the per-key
  limits but still subject to the class caps and shedding, and are counted
  (`jeed_keyless_total{caller, class}`), so a caller that hasn't migrated shows up in metrics.
  Putting them all in one shared bucket would instead throttle every user of an unmigrated site as
  if they were one student. Once the flag is true, a keyless request gets a `400`, so a proxy
  regression shows up at once. Turn it on for every token before relying on per-user protection.
- **`course` requires a signed-in user.** cs124's proxy sends `course` only when the NextAuth cookie
  decrypts, and `public` otherwise. Otherwise a flooding client could drop its cookie and fall back
  to a per-address key that is still `course`. Today the proxy decrypts the cookie only to log the
  email and never requires it, so this is the one new behaviour in cs124's proxy.
- **The client address must come from the edge, not the client.** The chain is browser →
  frontend-01 nginx (TLS ends there) → HAProxy (TCP, adds nothing) → Traefik → proxy pod. nginx
  *appends* to `X-Forwarded-For` and *overwrites* `X-Real-IP` with the real client address. Traefik
  keeps both from its trusted peers and appends frontend-01. So at the pod, `X-Forwarded-For` is
  `[whatever the client sent], real client, frontend-01`. The proxy runs Koa with `proxy: true`, and
  `ctx.request.ip` takes the leftmost entry, which the client controls: today a client can mint a new
  address per request.
  - **Recommended: key on `X-Real-IP`.** nginx sets it, the client can't, and it doesn't depend on
    counting hops, so adding or removing a hop later can't silently break it.
  - Alternative: Koa's `maxIpsCount: 2`, which takes the second entry from the right. It works today
    but breaks if the hop count changes.
  - Overwriting `X-Forwarded-For` in nginx on the four hostnames, as conversationalprogramming.org
    already does, would make even the default Koa behaviour safe. That's good defense in depth, but
    not required if the proxies read `X-Real-IP`.
  - **Verify before relying on it:** send one request with a forged `X-Forwarded-For` and
    `X-Real-IP` through the public hostname to a header-echo endpoint, and check that the pod sees
    the real address in `X-Real-IP`. That confirms Traefik passes nginx's value unchanged.
  - Pod-to-pod calls bypass the edge entirely. NetworkPolicies limiting who can reach the proxies and
    backends, plus the per-caller bearer token, cover that path. A pod that can forge `X-User-Key`
    must also hold a caller token, and is then capped at that caller's class.

**Limits, applied by the admission gate per key within each class.**

| | `course` (signed-in student) | `public`, signed in | `public`, anonymous (per address) |
| --- | --- | --- | --- |
| Running at once | 1 | 1 | 2 |
| Queued behind that | 2 | 1 | 8 |
| Sustained rate | 30 a minute | 30 a minute | 60 a minute |
| Burst | 10 | 10 | 20 |

- **Concurrency is the primary limit, rate the backstop.** A per-key limit of one running job adapts
  to cost: a key sending slow Kotlin compiles gets fewer done than one sending fast Java snippets,
  which a rate limit can't do. The rate limit catches a tight loop of cheap requests that the
  concurrency limit lets through one at a time.
- **Round-robin among keys** (deficit round-robin, or simply one job per key per turn) replaces FIFO
  inside each class. A key with a full queue then delays other users by at most one job each turn,
  not by its whole backlog.
- **The rates come from Fall 2026** (see Term-Time Load below). Normal cs124 Jeed use is at most 8
  runs a minute per student at p99, and 17 per ten minutes. Even Questioner course work, which is
  busier per student, peaked at 25 in a minute. The only minutes above that were script-like bursts from single
  signed-in users: 181, 130, 125, 83 and 79 runs in a minute. At 30 a minute with a burst of 10,
  each of those would have been limited, and no ordinary minute would. The earlier placeholder of
  60 would have let the 79 and 83 cases mostly through.
- **Concurrency alone wouldn't have stopped those bursts.** A Java run takes about 15 ms (p50), so
  a script running one at a time can still do several a second. The rate limit is what catches
  them, which is why both limits exist.
- **There are no term-time figures for learncs.online or jeed.run**, so signed-in public users get
  the course rate. Anonymous users are keyed by address, so their limits are looser to allow for
  NAT (below). These numbers are per-caller config, like the execution limits in section 3, and
  can change without a release.
- **State is per pod.** With two replicas, one key can hold one running job in each, or 2 of 8 slots,
  and gets up to twice the rate. That's acceptable, and avoids shared state such as Redis. Divide the
  rates by the replica count if the limits must be exact.
- **Campus NAT.** Anonymous users behind one address share a key. In Fall 2026, cs124's busiest
  single address was a first-week discussion section: about 200 runs in ten minutes and 900 in an
  hour, all legitimate. Hence the looser anonymous limits: 2 running, 8 queued and 60 a minute.
  That's still enough to hold back a script. A lab full of signed-out learncs.online users can still
  hit those limits. Signing in gets each person their own key, and the public class cap contains
  the damage either way.
- **Abandoned requests leave the queue.** When the proxy's `fetch` times out or the browser
  disconnects, the call coroutine is cancelled and the gate drops the waiter instead of running work
  nobody will read. Because queued jobs count against the key, an agent that times out and retries
  meets `429` instead of stacking work behind its abandoned requests.

**What a limited caller gets back.**

- **`429 Too Many Requests` with `Retry-After`** and a JSON body naming the limit (`concurrency`,
  `queue`, `rate` or `penalty`). That's distinct from the `503` a shed request gets (section 1),
  whose body says `shed` and which means the backend is overloaded, not that this user is over their
  limit. `Retry-After` is the time until the next rate token, or one second for concurrency and queue
  limits. Agentic drivers and HTTP clients commonly honour 429 with `Retry-After`, so a well-behaved
  driver backs off by itself.
- **A penalty box for drivers that ignore it:** a key that collects more than, say, 20 `429`s in a
  minute is refused outright for the next minute. Refusals are cheap (no compile, no slot), so even an
  agent that never backs off costs almost nothing.
- **Metrics:** `jeed_limited_total{caller, class, reason}` and the penalty-box count, with an alert
  on a sustained limited rate per class. Keys stay out of metric labels to keep cardinality bounded.
  The backend logs the hashed key of each penalty-boxed user at `WARN`, rate-limited, so the course
  staff can find the account through the proxy's MongoDB request log, which already records the email.

**Edge backstop on frontend-01: yes, for the public hostnames.** A per-address nginx limit on `POST`
to the Jeed routes stops pure volume before it reaches the cluster or a proxy, which matters most for
anonymous traffic. Set it generously, so it only catches loops that the backend would refuse anyway.
On cloud.learncs.online and jeed.run:

```nginx
limit_req_zone $binary_remote_addr zone=jeed:10m rate=5r/s;
# in the Jeed POST locations:
limit_req zone=jeed burst=30 nodelay;
limit_req_status 429;
```

That's 300 requests a minute per address, five times the signed-in backend limit, so it never
triggers before the backend's own limits for one person.

**cloud.cs124.org needs a looser limit: `rate=20r/s burst=100`.** Campus NAT puts many signed-in
students behind few addresses. In Fall 2026, one address legitimately sent about 200 runs in ten
minutes and 900 in an hour (a discussion section). At p99, an address sent 15 a minute. The
public setting of burst 30 could refuse some of a section of 40 all pressing Run in the same
second. Burst 100 clears that. 20 a second is about 60 times the busiest legitimate address's
hourly average. The 181-a-minute script got past it: that's 3 a second, so stopping it is the
backend's per-user rate limit's job. Every cs124 Jeed request that matters is signed in and limited
per user, so the edge limit there only needs to catch a runaway loop.

Leave `GET` unlimited (static assets, status checks). The proxy's existing `koa-ratelimit`
(one request per 10 ms per address, and per proxy replica) then adds nothing, and can be removed
once the backend limits are in place.

**Questioner** can use the same scheme: an opaque user key from its caller, per-key concurrency and
rate in its in-process limiter, round-robin within each class, and `429` with `Retry-After` when a
user is over the limit.

**Implementation size:** this adds per-key queues, a token bucket per key (evicted when idle, with
Caffeine), the penalty box and the `429` path to the gate in section 1. That's a few hundred lines,
still all in `server/` plus the proxy changes below, and nothing in `core/`.

### Proxy Changes, Summarized

- Send the caller token, and strip client-supplied class, user and authorization headers.
- Set `X-Request-Class`: cs124 sends `course` for signed-in requests and `public` otherwise.
- Set `X-User-Key` to an opaque key for the signed-in user, or to the client address (section 6).
- Add a request timeout to the backend `fetch`, abort it when the browser disconnects, and pass
  `429` and `503` with `Retry-After` through to the browser rather than masking them as `400`.
- Never retry a `429` automatically, in the proxy or the frontend. Show it to the user instead.
- Make the MongoDB request log unable to block or fail a run (next section).

### External Dependencies on the Request Path

**The Jeed server has none.** It doesn't use MongoDB, makes no network calls and does no auth
lookups. It reads `config.yaml` only at startup. The only I/O on the request path is logging to
stdout, which writes synchronously, plus the optional disk compilation cache. That cache is off by
default (`JEED_USE_DISK_CACHE`) and off in production, and if it's turned on, it should live on
local `emptyDir`, never on networked storage. As for logging: At the default `WARN` level that's a few lines per request at
most, and the pipe buffer absorbs a short stall in the container runtime. Caller tokens (section 2)
should be loaded at startup and on Secret change, never looked up per request, to keep it that way.

### Health Probes

Questioner uses the same split. `GET /` and `GET /version` stay unconditional `200`s that never take
a slot and never touch anything slow. A new `GET /ready` reflects the watchdog and drain state
(section 4) and becomes the Kubernetes readiness probe. `/version` stays the liveness probe.

- **Today, even `/version` can fail under load.** Both endpoints are cheap: `/` reads in-memory
  counters, and `/version` returns a constant. But they run on the same Netty call event loops as
  compilation (see How a Backend Handles Concurrency Today). A probe connection that lands on a loop
  busy with a 2 s Kotlin compile waits behind it, past the default 1 s probe timeout. If every loop
  is busy for longer than the failure threshold, liveness fails and Kubernetes restarts a pod that
  is only busy. Moving admitted jobs onto their own dispatcher (section 1) fixes this, and the
  probes and `/ready` should stay on the event loops, never behind the gate.
- **The jeed-proxy's own `GET /` calls the backend.** It does `fetch(BACKEND)` with no timeout,
  awaits it, and returns the proxy's status. The fetch catches errors, but a hung backend leaves
  the request hanging. If any probe points at the proxy's `/`, a stalled backend takes the proxy
  out too, and with one shared backend, every site's proxy at once. The proxy has no `/version`
  route, so a `/version` probe on it would always get `404`. Caller work in `js/proxy`: add a cheap
  `/health` or `/version` that answers from the proxy alone, point the probes there, and give
  the backend status fetch in `GET /` a timeout of a second or two.
- **Other Jeed callers** (learncs.online's proxy, jeed.run's API) live outside this repo. The same
  rule applies to them: a caller's probes check only the caller, or call the backend with a short
  timeout and stay ready when that fails.

**Live probes (December 2026, from the fleet session):**

| Deployment | Liveness | Readiness | Startup |
| --- | --- | --- | --- |
| jeed-backend (cs124, learncsonline, runjeed) | `GET /version`, timeout 1 s, period 8 s, threshold 4 | `GET /version`, timeout 1 s, period 8 s, threshold 1 | `GET /version`, period 4 s, threshold 30 |
| jeed-frontend (cs124, learncsonline; the jeed-proxy) | `GET /`, timeout 2 s, period 8 s, threshold 4 | `GET /`, timeout 2 s, period 8 s, threshold 1 | none |
| runjeed api-deployment | none | none | none |

Consequences today:

- **Backends:** with a readiness threshold of 1 and a 1 s timeout, one `/version` probe stuck behind
  a Kotlin compile takes the pod out of rotation for at least 8 s. Four in a row, about 32 s,
  restart it.
- **Proxies:** their probes call `/`, which calls the backend with no timeout. One backend response
  slower than 2 s takes the proxy out of rotation, and a hung backend restarts it after about 32 s.
  cs124 runs a single jeed-frontend pod, so that's an outage of cs124's Jeed. With a shared backend,
  it would hit every site's proxy at once.

**Caller work.** The manifests live in the app repos (cs124's `k8s/manifests`, learncs.online's,
jeed.run's), so the probe changes are theirs, with Geoff's approval.

1. **Now, manifests only, on all three jeed-backends:** raise the probe `timeoutSeconds` to 3 and
   the readiness `failureThreshold` to 2. A single slow probe on a busy event loop then stops
   flapping pods out of rotation. This is a stopgap until jobs move off the event loops.
2. **jeed-frontend (both sites):** once `js/proxy` has a proxy-only health route, point liveness and
   readiness at it, add a startup probe, and run two replicas on cs124.
3. **jeed-backend, after the server changes:** readiness on `/ready`, threshold 2. Liveness stays on
   `/version`.
4. **runjeed api-deployment:** add liveness and readiness probes that check only the API itself.

**The jeed-proxy (`js/proxy`) logs every run to MongoDB, and a MongoDB outage crashes it.** Each
`POST /` calls `collection.insertOne(...)` after it answers, without awaiting it and without a
`.catch`. Hence:

- **Hung primary disk** (as on 2026-10-12): the insert never settles. The response has already
  gone, so runs aren't delayed, but pending inserts pile up in the driver for as long as the stall
  lasts.
- **Insert error:** the rejection is unhandled, and the proxy's `unhandledRejection` handler calls
  `process.exit(-1)`. The first failed log write kills the proxy, along with every run in flight
  through it. The driver retries a write once by default, which absorbs a single ordinary election.
  So the crash needs a write that fails twice: no primary for longer than the 30 s server-selection
  timeout, or an error that isn't retryable. No proxy restarted in the 30 days to 2026-12-27, which
  included a 52 s disk stall, step-downs and an election. The bug is real in the code but rare in
  practice.
- **Startup:** the proxy awaits the MongoDB connection before it starts listening. If MongoDB is
  unreachable, that rejects after the driver's 30 s server-selection timeout, and the same handler
  exits again. So during an outage the proxy crash-loops, and cs124's Jeed is down for as long as
  MongoDB is, plus the restart backoff.

The run log is diagnostics. It should never block or fail a run:

1. Catch every insert's rejection and count it in a metric instead of exiting.
2. Bound the driver's wait with `timeoutMS` (the 7.x driver supports it) of a few seconds, plus
   `w: 1`.
3. Cap inserts in flight, say at 1,000, and drop log entries beyond that, so a stall can't grow the
   heap without limit.
4. Start listening without waiting for MongoDB, and connect in the background.

The `unhandledRejection` exit itself can stay as a backstop for real bugs, once log writes no longer
reach it. With the fleet's new storage watchdog, a hung disk now becomes a mongod exit within about
60 s, followed by an election. A hang that pends silently becomes an outage the driver can see. A
quick election is absorbed by the retry, but an election that takes longer than 30 s, or a second
failure, hits the crash path. Fix it on its merits, ideally before the next long storage outage.

## Notes for In-Process Callers (Questioner)

Questioner calls Jeed's core in-process and plans its own limiter. These answers apply to it, and to
the Jeed server's gate above.

**Timeouts are wall-clock.** `ExecutionArguments.timeout` is measured with `System.nanoTime()` from
when the task's thread starts (Sandbox.kt around line 503), not from submission. A CPU-time limit
exists (`cpuTimeoutNS`, polled every `pollIntervalMS`, default 10 ms), but it is off by default
(`DEFAULT_CPU_TIMEOUT = 0`) and must be lower than the wall-clock timeout, so it can only shorten
runs, never excuse a slow one. Task threads run at `Thread.MIN_PRIORITY` and the pool threads at
`MAX_PRIORITY`, but on Linux HotSpot ignores Java thread priorities unless run with
`-XX:ThreadPriorityPolicy`, so priority does not protect anything in practice. Wall-clock timeouts
are therefore directly sensitive to CPU contention and GC pauses from neighbouring work in the same
JVM. Two mitigations:

- Keep concurrent runs at or below the CPU count. Admission control does that.
- Reserve slots, so a high-priority run doesn't share cores with a burst of public runs.

Each `TaskResults` also carries safepoint time (`totalSafetime`) and CPU time, which a caller can
use to recognise a timeout caused by contention rather than by the code itself.

**Internal sections that serialize work, regardless of admission order:**

- **Sandbox thread pool:** a fixed pool of `JEED_MAX_THREAD_POOL_SIZE` threads (default = CPUs)
  with an unbounded FIFO queue. If a caller admits more concurrent executions than the pool has
  threads, the excess queues FIFO inside Jeed, and the caller's ordering is lost. Keep total admitted
  executions ≤ the pool size, or raise the pool size to match the permits.
- **`Sandbox.confine` and `Sandbox.release` are `@Synchronized` on the global `Sandbox` object.**
  `release` stops the finished task's threads while holding that lock, retrying up to 257 times
  with 20 ms joins per surviving thread. Normally that takes microseconds. But a task whose threads
  resist stopping can hold the lock for seconds, and during that time no other execution in the JVM
  can start or finish. It's rare, but it is a cross-tenant interference point. Narrowing that lock
  would be worthwhile hardening for a shared JVM.
  - **Bound:** 257 attempts × (live threads) × 20 ms join. Live threads are at most
    `maxExtraThreads + 1`, so about 5 s at the default 0 and about 26 s at 4. One release cannot
    reach minutes. Back-to-back bad tasks queue behind each other on the lock, though.
  - **The worse failure is what happens after the loop gives up.** `release` throws
    `SandboxContainmentFailure` with the task's threads still running, and without unregistering its
    class loader. Nothing tries again. Those threads keep running for the life of the JVM: a spinning
    one holds a core, and Linux ignores their `MIN_PRIORITY`. A few of them on a 4-core pod starve
    every later compile and run, and its heap fills with leaked class loaders. Health checks still
    pass, because the HTTP handlers still answer. A shared pod should treat a containment failure
    like cache poisoning: fail readiness, drain and exit (section 4).
- **Checkstyle** is serialized: a fair, FIFO `Semaphore(1)`. **ktlint** is effectively unlimited
  (1024) unless `JEED_LOCK_KTLINT` is set.
- **javac and kotlinc** have no Jeed-level lock and run on the caller's thread, concurrently. The
  compilation cache is lock-free Caffeine, and writes happen asynchronously on `Dispatchers.IO`.

**Cancellation:**

- **Execution:** cancelling the coroutine that awaits `Sandbox.execute` does *not* stop the task. It
  runs on to its own timeout. The machinery to stop one early exists: the executor's
  `setTimeoutMS` moves its wall-clock deadline, and the timeout path already interrupts, cancels
  and stops the thread group. So clean cancellation means exposing that, which is a small change in
  `core`.
- **Compilation:** cancelling a compile is harder. javac has no cancellation API beyond throwing
  from a `TaskListener`. kotlinc's pipeline checks
  `ProgressIndicatorAndCompilationCanceledStatus.checkCanceled()` between phases, so a registered
  cancel status could stop it at phase boundaries.

**Compilation cache size:** `JEED_COMPILATION_CACHE_SIZE` is in **megabytes, not entries.** The
Caffeine weigher counts each entry's class-file bytes (`JeedFileManager.size`), so the production
value of 32 means about 32 MB of bytecode. A typical student submission compiles to a few KB, so that
is thousands of entries. Retained heap is somewhat higher than the weight, because entries also hold
the map, messages and object overhead, which the weigher doesn't count. A heap histogram under load
would pin the real ratio.

## Cluster Data (December 2026)

Supplied by the fleet session from Prometheus (30 days, covering the end of Fall 2026 from about
11-27) and pod configuration.

- **CPU: no request or limit on any Jeed or Questioner backend pod.** Nodes have 4 CPUs (16 workers,
  8 GB each), so `availableProcessors()` is 4. Call threads, sandbox pool and the proposed N are all
  4, and the pods share those cores with whatever else the node runs. Neighbouring pods' CPU use
  feeds straight into wall-clock execution timeouts. The shared pod should get a **CPU request of one
  core**, so the scheduler reserves it, but **no CPU limit**. (Nodes have 3.4 allocatable cores, and
  two-core requests would fit only about half of them.) A request sets the pod's share under
  contention: on a saturated node, one core shared by four concurrent runs is about a quarter core
  each. That is enough for 100 ms student runs, but it is the first thing to raise if term-time
  timeouts appear. On no limit: CFS quota throttling stalls
  a pod for the rest of each 100 ms period, which is exactly the length of an execution timeout.
- **CPU use is tiny.** 5-minute rate, p99 / max in cores: cs124 0.10 / 0.34, learncs.online
  0.03 / 0.15, jeed.run 0.02 / 0.25. Combined, the three use well under one core even at peak. The
  admission gate is insurance against bursts, not a fix for steady load.
- **Memory:** peak working set cs124 949 MiB, learncs.online 921, jeed.run 925, against a 1536Mi
  limit. No restarts and no OOM kills on any Jeed backend in 30 days. See section 4.
- **Cache poisoning:** `SHUTDOWN_ON_CACHE_POISONING=true` on all three, and it did not fire in 30
  days (zero restarts). That lowers the weight of the isolation argument in section 4 without
  removing it, since the trigger is reachable by public code. Draining instead of exiting is still
  worth doing.
- **Timeout caps are identical.** Only jeed.run sets `LIMITS_EXECUTION_TIMEOUT` (100), and the other
  two inherit the same 100 ms default. The only per-site difference is `maxExtraThreads`: 4 for
  cs124 and learncs.online, 2 for jeed.run. Per-caller limits reduce to that one value.

- **Request rates, break only (frontend access logs, 2026-12-13 to 12-27, no deadlines or quizzes):**
  `POST /jeed/*` on cloud.cs124.org: 60 in 14 days, peak minute 6. On cloud.learncs.online: 2,208,
  5 to 270 a day, peak minute 31, peak hour 69. jeed.run has no edge access log. Traefik shows 99
  GETs and zero POSTs in the last 24 hours, so it is idle as a Jeed caller. Outside term,
  learncs.online is by far the larger Jeed user, the direction of the worry. Even its peak minute is
  about 0.5 requests a second, though. At a second or so per Kotlin request, that averages well under
  one of the four slots, so the public cap (N/2 = 2) only binds when a burst lands within the same
  few seconds. That is the case the gate exists for.

## Term-Time Load and Pod Count (Fall 2026)

From the cs124 session, using the jeed-proxy's MongoDB request log for 2026-08-24 to 12-17, about
1,280 students. These are aggregates only. Durations are wall time measured at the proxy, so they
include compilation and any queueing.

- **Volume:** 217,859 runs through cloud.cs124.org/jeed, 99.8% signed in, 79% Java and 21% Kotlin.
  The busiest days were in the first two weeks, about 9,500 runs each.
- **Rate per active minute:** p50 3, p95 12, p99 19, maximum 181. The busiest five-minute windows
  averaged 29 to 39 a minute. The three busiest minutes were each a single signed-in user running a
  script (section 6).
- **Duration (ms):** overall p50 22, p95 401, p99 983, maximum 15,432. Java p50 15, p99 233. Kotlin
  p50 197, p95 934, p99 2,079.
- **Per student:** p99 8 a minute, p99 17 per ten minutes.
- **Per address:** p99 15 a minute. Maximum 210 per ten minutes and 888 an hour, both from a
  first-week discussion section.
- **learncs.online:** break-time only, 2,208 runs in two weeks, peak minute 31. There are no figures
  for learncs.online or jeed.run in term.

**Two shared pods at N = 4 are ample on load. The second is there for availability.** The heaviest
sustained minute combines cs124's busiest five-minute window (39 a minute) with learncs.online's
busiest break minute (31), about 70 a minute, or 1.2 runs a second. The mean run is around 0.1 to
0.15 s, given p50 22 ms and p95 401 ms, so the average is about 0.2 jobs running against 8 slots.
Even if every run took the p99 time of about a second, that is barely over one slot.

The case that matters is a burst. Forty students in a section pressing Run in the same second make
about 4 slot-seconds of work at the Java and Kotlin mix above. Eight slots clear that in about half
a second, and a single pod in about a second. That is why course's shed limits (64 queued per pod,
10 s) sit far above anything ordinary traffic produces. They leave room for one pod to be down, such
as a rolling restart or a cache-poisoning drain (section 4), and still absorb a whole section.

So don't add pods for load. Add them only if CPU contention shows up in execution timeouts, which the
1-core request and the metrics in section 5 will show. Revisit if learncs.online's term traffic turns
out much larger than its break traffic.

**What the jeed-proxy does with a 429 or 503 today:** it's `js/proxy` in this repo. Any non-200
answer from the backend becomes a `400` to the browser, carrying the backend's body, and is logged
as `succeeded: false`. The POST doesn't retry on HTTP status. `fetch-retry`'s default retries only
on network errors, up to 3 times. So today it doesn't retry a `429` automatically, but it hides the
code from the browser. Passing `429` and `503` through with `Retry-After` is in the proxy changes
above.

Still outstanding:

1. A header-echo check that the proxy pods see nginx's `X-Real-IP` unchanged when the client
   forges it (section 6).
2. Term-time figures for learncs.online and jeed.run, from next term's metrics.
3. How cs124's other callers of Jeed's frontends treat a `429` or `503`. That's on the cs124 side,
   and the "never auto-retried" requirement depends on it.
