# Changelog

## Unreleased

### Added

- `GET /metrics` on the proxy, in the Prometheus text format. `jeed_proxy_requests_total` counts
  requests by `user` (`signed_in` or `signed_out`) and `outcome` (`ok`, `refused`, `error`,
  `abandoned`). `jeed_proxy_refused_total` counts refusals by `user` and `reason`: `queue`, `rate` and
  `penalty` for the per-user limits, which no backend ever sees, then `backend_429`, `backend_503`,
  `timeout` and `misconfigured`. Also `jeed_proxy_log_writes_total` by outcome, and the gauges
  `jeed_proxy_limiter_keys` and `jeed_proxy_log_writes_in_flight`. No label carries an email or an
  address. Unlike `GET /`, it does not call the backend. Counters are per process.

## 2026.12.4

### Changed

- The server no longer guesses a request's priority. Once callers or `gate.levels` are configured, a
  request with no `X-Request-Priority` gets `400`. An unknown level name always gets `400`, and the
  body lists the valid names. A request above its caller's `maxPriority` gets `403`. It used to run
  such requests at a default, at the lowest level, and at the caller's maximum. A server with neither
  callers nor levels configured still runs a request that names no priority, at the highest level.
- The server checks a request in this order, the same as Questioner: draining (`503`), token (`401`),
  priority (`400` or `403`), then the request itself.
- A level in `gate.levels` with no `maxQueued` or no `maxWaitMS` never sheds for that reason.
- The proxy refuses to start with `JEED_TOKEN` set unless `PRIORITY_SIGNED_IN` and
  `PRIORITY_SIGNED_OUT` are set too. A backend refusal of its priority becomes a `502`, like a refused
  token.
- `/metrics` counts requests refused before the gate as `jeed_refused_total`, by caller and reason.

### Removed

- `GATE_DEFAULTPRIORITY`, and `defaultPriority` in a caller entry. A caller entry is now
  `{"name", "token", "maxPriority", "limits"}`.

## 2026.12.3

### Fixed

- A browser on another origin could not read `Retry-After` from the proxy, so `JeedError`'s
  `retryAfterSeconds` was always undefined there. The proxy now lists the header in
  `Access-Control-Expose-Headers` and repeats the wait as `retryAfterSeconds` in the JSON body of a
  refusal, and `@cs124/jeed-react` falls back to the body.

## 2026.12.2

### Added

- Admission control on the server. At most `GATE_SLOTS` jobs run at once (default: the sandbox pool
  size), and a job holds its slot from compilation through execution. The rest wait in one queue per
  priority level. By default there are two, `high` above `low`, and `low` may hold at most half the
  slots (`GATE_LOWMAXSLOTS`), which keeps the others free for `high`. A request arriving at a full
  queue, or still waiting after its level's limit, gets `503` with `Retry-After: 1` and a JSON body
  (`{"error":"shed","reason":"queue"|"wait","priority":...}`) instead of waiting forever. The limits
  are 64 queued and 10 s for `high` (`GATE_HIGHMAXQUEUED`, `GATE_HIGHMAXWAITMS`) and 16 queued and 3 s
  for `low` (`GATE_LOWMAXQUEUED`, `GATE_LOWMAXWAITMS`). `gate.levels` in `config.yaml` replaces the
  two with any ordered list of levels, each with `name`, `maxSlots`, `maxQueued` and `maxWaitMS`. The
  server knows only levels; which requests deserve which is up to its callers.
- Per-caller bearer tokens. `JEED_CALLERS` (JSON), or the file `JEED_CALLERS_FILE` names, lists
  callers as `{"name", "token", "maxPriority", "defaultPriority", "limits"}`. A request with
  `Authorization: Bearer <token>` runs as that caller. A caller is a frontend or proxy, not a person.
  Tokens must be at least 16 characters, only their hashes are kept, and they are never logged.
- The `X-Request-Priority` header. A request may ask for any level up to its caller's `maxPriority`,
  never above it, and gets the caller's `defaultPriority` when it doesn't ask. An unknown level gets
  the lowest.
- Once any caller is configured, a request with no token, or an unknown one, gets `401`. A server
  with no callers stays open, as before, and runs every request as `GATE_DEFAULTPRIORITY` (default
  `high`).
- Per-caller limits. A caller's `limits` (`timeout`, `maxExtraThreads`, `maxOutputLines`,
  `maxIOBytes`, `lineCountLimit`, `memoryTotalLimit`, `memoryAllocationLimit`) lower the server's
  `LIMITS_*` values for that caller's requests, as both default and cap. They can't raise them.
- A request whose caller hangs up while it waits for a slot loses its place, so abandoned work doesn't
  run ahead of work somebody is waiting for. A job that has started runs on.
- `GET /metrics` on the server, in the Prometheus text format: requests by caller, priority and
  outcome (`jeed_requests_total`), queue wait and run time, running and queued jobs by priority,
  readiness, draining, the oldest job's age, unauthorized requests, cache-poisoning events, and JVM
  heap, threads and loaded classes.
- The proxy sends the backend a bearer token (`JEED_TOKEN`) and a priority level, set separately for
  signed-in and signed-out users (`PRIORITY_SIGNED_IN`, `PRIORITY_SIGNED_OUT`). Unset, it sends
  neither. It never forwards `Authorization` or `X-Request-Priority` from a browser.
- Per-user limits in the proxy, keyed by email for signed-in users and by client address (the /64
  for IPv6) for everyone else. A signed-in user may have 1 request at the backend and 2 waiting, at
  30 a minute after a burst of 10; a signed-out address 2, 8, 60 and 20 (`SIGNED_IN_*` and
  `SIGNED_OUT_*`: `RUNNING`, `QUEUED`, `RATE_PER_MINUTE`, `BURST`). Past a limit the proxy answers
  `429` with `Retry-After` and `{"error":"limited","reason":"queue"|"rate"|"penalty"}`. A key refused
  more than 20 times in a minute is refused outright for the next minute. `USER_LIMITS=off` disables
  all of it.
- The proxy takes the client address from the `X-Real-IP` header (`CLIENT_ADDRESS_HEADER`), which
  whatever sits in front of it must overwrite. It used the leftmost `X-Forwarded-For` entry, which
  the client controls.
- The proxy gives the backend `BACKEND_TIMEOUT_MS` (default 30000) and then answers `504`, and stops
  waiting when the browser disconnects.
- `JeedError` in `@cs124/jeed-react`. A failed run now throws it rather than the response text. It
  carries `status`, `retryAfterSeconds` and `reason`, and converts to a string as the text did.
- `GET /ready` on the server, a readiness check driven by a watchdog, separate from `/version`, which
  stays the liveness check. It fails with `503` when every slot is held by a job older than 10 s, when
  any job is older than 30 s, or while the server drains. The body reports the running jobs, the oldest
  job's age, the slot count and any drain. Point Kubernetes readiness probes here.
- The server drains before it exits. Draining fails readiness but keeps serving, since requests keep
  arriving until the pod leaves the Service's endpoints, and ends once at least 5 s have passed and no
  job is running, or after 25 s at the latest. A job running past 120 s starts a drain, and the server
  exits without waiting for it.
- Watchdog settings: `WATCHDOG_ALLSLOTSMS` (10000), `WATCHDOG_ANYJOBMS` (30000), `WATCHDOG_STALLMS`
  (120000), `WATCHDOG_DRAINMINMS` (5000) and `WATCHDOG_DRAINMAXMS` (25000). Its slot count is the
  gate's.

### Changed

- The proxy passes a backend's `429` and `503` through to the browser with `Retry-After` and the JSON
  body. It used to turn every backend failure into a `400`. A backend that refuses the proxy's token
  becomes a `502`.
- The proxy retries a run only when the backend can't be reached or is draining (`BACKEND_ATTEMPTS`,
  default 3), never when it is busy. `fetch-retry` is gone.
- `@cs124/jeed-react` no longer reports the server as disconnected after a `429` or `503`.
- Updated dependencies: Gradle 9.9.4, KSP 2.3.16, Ktor 3.6.3, Netty 4.2.22, Jackson 2.23.1, checkstyle
  14.6.0, handlebars 4.6.1, classgraph 4.8.202, kotest 6.3.0, kotlinter 6.0.0, and in the proxy
  `@koa/router` 16, the MongoDB driver 8, koa 3.3.1, jose 6.3.1 and Node 24.24.0. Kotlin stays at
  2.4.21, TypeScript at 5.9.3 (typescript-eslint doesn't support 7) and sass at 1.x (Next 15 needs
  its legacy API).
- Jobs run on their own threads (`jeed-job-N`), not on Netty's call threads. A long compile used to
  stall every other connection on the same event loop, health probes included.
- `SIGTERM` drains the server before it exits, so requests in flight during a rollout finish instead
  of failing. `SIGINT` still exits at once.
- A sandbox containment failure, and a cache-poisoning exit with `SHUTDOWN_ON_CACHE_POISONING` set,
  drain the server instead of exiting at once, so other requests in flight finish. New requests
  during such a drain get `503` with `Retry-After: 1` and `{"error":"draining",...}`, since that JVM
  is broken.

### Removed

- The proxy's `RATE_LIMIT_MS` limit of one request per 10 ms per address, which limited nothing. The
  per-user limits replace it.

## 2026.12.1

### Fixed

- The server now exits when the sandbox cannot stop a finished task's threads. It answers that
  request with `503`, and exits so the pod restarts. `SandboxContainmentFailure` is a `Throwable`,
  not an `Exception`, so it used to escape the request handler as a `500` while the server kept
  serving. The task's unstoppable threads kept running, and its class loader stayed loaded, for
  the life of the JVM.
- `Sandbox.release` now stops a task's threads outside the global `Sandbox` lock. Stopping threads
  that resist can take seconds, up to about 26 s with four extra threads. Until now no other task in
  the JVM could start or finish during that time.
- The server now exits on `SIGTERM` and `SIGINT`. Its signal handlers, which log status and a
  thread dump, replaced the JVM's own handlers instead of running before them. The server ignored
  the signal, so Kubernetes killed it only when the termination grace period ran out.
- The proxy no longer exits when a MongoDB request-log write fails. The write's rejection was
  unhandled, and the proxy's `unhandledRejection` handler exits. The proxy also no longer waits for
  MongoDB before it starts listening, which made it crash-loop for as long as MongoDB was
  unreachable. Log writes now time out after `MONGODB_TIMEOUT_MS` (default 5000). At most
  `MONGODB_MAX_IN_FLIGHT` (default 1000) are pending, and entries past that are dropped. Failures
  are counted under `logging` in the proxy's status rather than thrown.
- The proxy's status endpoint (`GET /`) now gives up on the backend after `STATUS_TIMEOUT_MS`
  (default 2000) instead of hanging with it.

### Added

- `GET /health` on the proxy, which answers from the proxy alone, for Kubernetes probes. Probing
  `GET /` made a slow backend take the proxy out of rotation, and a hung one got it restarted.

## 2026.12.0

### Changed

- Updated KSP to 2.3.15, checkstyle to 14.5.0, classgraph to 4.8.201, Ktor to 3.6.2, kotlinter to
  5.7.1 and Gradle to 9.9.3.
- Kotlin stays at 2.4.21. Kotlin 2.5.0 is out, but ktlint 1.8.0, still the latest release, is
  binary-incompatible with its compiler: two `KtStubElementTypes` fields changed type and
  `KtStubElementType` is gone, which breaks ktlint checking, formatting and the Kotlin mutater.

## 2026.11.1

### Security

- The server image now runs as an unprivileged user, uid and gid 10001, instead of root. Student
  code runs on threads inside the server's JVM, so before this a sandbox escape landed as root with
  root's capabilities. Jeed writes nothing to disk, and the image runs unchanged with a read-only
  root filesystem, all capabilities dropped and `no-new-privileges`, given a writable `/tmp` (the
  JVM keeps its hsperfdata there, and Jeed creates an empty `/tmp/jeed-cache` even with the disk
  cache off). Deployments can set `runAsNonRoot: true` and `readOnlyRootFilesystem: true`.
- The proxy image now runs as the base image's `node` user, uid 1000, instead of root.

### Fixed

- `JeedFileManager`'s copy constructor now copies the file map instead of sharing it. A cache hit
  hands out the cached file manager itself, so calling `replaceClass` or `addClass` on a copy of one
  rewrote the cached entry, and later compilations of the same source got the rewritten classes.
  Questioner hit this in production: mutant classes rewritten for testing were served back to
  student submissions that matched a mutant, which then failed with "missing a method".

### Changed

- Updated Gradle to 9.9.2.

## 2026.11.0

### Security

- The server image now starts the JVM with `-XX:-UseBASE64Intrinsics`, as a guard against
  CVE-2026-114938 ("Java4Shell"), a reported heap overflow in HotSpot's AVX-512 Base64 decode
  routine on x86. Code submitted to the sandbox can call `java.util.Base64` directly, and the
  overflow happens in native code below the sandbox. The flag is on the `java` command line, not in
  `JAVA_OPTS`, so a deployment that sets `JAVA_OPTS` keeps it.

### Changed

- Updated google-java-format to 2.0.0, classgraph to 4.8.200, kotlinx-serialization to 1.13.0,
  checkstyle to 14.4.0, Ktor to 3.6.1, Netty to 4.2.21, Jackson to 2.23.0, Kotest to 6.2.7, KSP to
  2.3.14, JaCoCo to 0.8.16, ASM to 9.11.1, kotlin-logging to 8.0.7, Caffeine to 3.3.1, handlebars to
  4.5.8, java-diff-utils to 4.18, the javaagent-test plugin to 0.13.0, the Gradle versions plugin to
  0.67.0 and Gradle to 9.9.1.

## 2026.10.1

### Fixed

- Checkstyle no longer crashes on nested blocks, such as a stray `{ ... }` after a statement. The
  beginner-friendly `AvoidNestedBlocks` message added in 2026.1 contained a literal `{}`, which
  checkstyle's `MessageFormat` rejects, so the check threw and Jeed reported the whole stack trace
  as a single error on line 1. The custom messages for `SimplifyBooleanReturn`, `ArrayTypeStyle` and
  `UpperEll` also lost their single quotes to `MessageFormat`; all four are now escaped and render
  as written.

### Changed

- Updated Kotlin to 2.4.21 (with `externals/kotlin` at the matching tag), ASM to 9.11, classgraph to
  4.8.197, the Gradle versions plugin to 0.65.0 and Gradle to 9.8.1.

## 2026.10.0

### Fixed

- Compiling Java that javac treats as an unnamed class (top-level methods or fields, accepted as a
  preview feature on Java 21) no longer throws a `NullPointerException` when an error message names
  that class, such as `int f() { return this; }`. Jeed formatted diagnostics after javac had
  finished and disposed its name table, and printing an unnamed class's name needs that table. It
  now formats each one as javac reports it, so these submissions fail with a normal
  `CompilationFailed`. `Results.diagnostics` holds the new `ReportedDiagnostic` rather than javac's
  `Diagnostic`.

## 2026.9.6

Everything since 2026.9.2, the last version to reach Maven Central and Docker Hub. 2026.9.3 through
2026.9.5 have their own entries below but were never published, so their changes ship here as well.

### Added

- `parseLogLevel` in `jeed-core`, which turns an SLF4J or `java.util.logging` level name into the
  `java.util.logging.Level` to hand `configureJeedLogging`.

### Changed

- The server's own logger now sits at warn rather than info, dropping the two lines it wrote on
  every request and the status dump it wrote every five minutes. `JEED_LOG_LEVEL` moves it back,
  and `JEED_ROOT_LOG_LEVEL` does the same for every other library's logger; both take an SLF4J
  level name (`TRACE`, `DEBUG`, `INFO`, `WARN`, `ERROR`) or a `java.util.logging` one, and a value
  that is neither is reported and ignored rather than silently dropping the level to warn.

## 2026.9.5

### Changed

- The JS packages now take their version from the backend, which is set in one place. They had been
  bumped by hand to match it and drifted: the backend reached 2026.9.5 with every package still on
  2026.9.1, and neither the npm packages nor the proxy image were published in between. `./gradlew
  syncJsVersions` writes the version into each `package.json`, including the exact versions they
  depend on one another at, and `check`, `publish` and `:server:dockerPush` fail until they agree.
- Updated KSP to 2.3.12. Nothing else on the Java or Kotlin side had moved: Gradle, Kotlin, ktlint,
  checkstyle, kotest, ktor, ASM, caffeine, classgraph and the rest are already on their latest
  releases.

### Security

Rebuilding the published images from this release clears every known critical and high advisory
against them. Both were scanned with Docker Scout on 2026-09-11: before is the image Docker Hub
serves, after is this release built locally.

| image | before | after |
| --- | --- | --- |
| `cs124/jeed` | 1 critical, 0 high | none |
| `cs124/jeed-proxy` | 6 critical, 53 high | none |

- netty moves to 4.2.18 through its BOM. ktor 3.5.2, the newest release, pins netty 4.2.16, which
  carries CVE-2026-75595 (critical) and CVE-2026-75596, both fixed in 4.2.17. Drop the BOM once a
  ktor release ships a fixed netty.
- `jeed-core` now publishes plexus-utils 4.1.0 as a dependency. 2026.9.1 pinned it with a forced
  resolution, which fixes only this build, so anything depending on `jeed-core` still resolved 3.1.1
  through plexus-container-default and carried CVE-2025-67030.
- The proxy fix 2026.9.1 describes never reached Docker Hub: nothing was pushed after 2025.12.4,
  which still carries every advisory counted above. The proxy now builds on node 24.21.0, and both
  images are pushed with `--pull --no-cache`, so each release resolves the base image and its OS
  packages afresh instead of reusing an `apk upgrade` layer cached by an earlier one. The proxy's
  build context also ignores `.env` files.

## 2026.9.4

### Changed

- Kotlin moved to 2.4.20, which deletes the legacy K2 CLI pipeline `Kompile.kt` compiled through, so
  it now composes the phased CLI pipeline that replaced it. The frontend phase cannot be called as a
  phase—it collects its sources by walking source roots through the local filesystem—so the project
  environment, library list and sessions are composed from its public members, and the fir2ir and
  backend phases are then called directly. Sources go in as in-memory text through the light tree
  rather than as PSI files, which is the compiler's default and the only mode the backend phase
  accepts for them. Diagnostics keep their line and column numbers, a parse failure still stops
  before anything is resolved, and nothing on the path opens a file for writing: the phase that
  writes class files is never invoked. The one regression is that diagnostics reported during the
  backend phases—`CONFLICTING_JVM_DECLARATIONS`, `ACCIDENTAL_OVERRIDE`, `INLINE_CALL_CYCLE` and the
  rest of `JvmBackendErrors`—now arrive without a line or column, because the compiler only computes
  positions for those against a file that exists on disk. They still count as errors, and frontend
  diagnostics, which are nearly all of them, are unaffected.
- ktlint 1.8.0 does not initialize on Kotlin 2.4.20, so Jeed now carries a patched copy of the one
  ktlint file that breaks. ktlint builds its PSI file factory from a bare `CompilerConfiguration()`,
  and 2.4.20 changed `KotlinCoreEnvironment.configureProjectEnvironment` to read the compiler
  extensions off the configuration, which throws `IllegalStateException: Extensions storage is not
  registered` unless the configuration came from `CompilerConfiguration.create`. Nothing in Jeed can
  reach the configuration ktlint constructs, so `core/src/main/kotlin/KtlintKotlinCompiler.kt` is a
  copy of ktlint's file under ktlint's own package that builds the configuration the new way and is
  otherwise unchanged apart from `MockProject`, whose Kotlin metadata names a supertype 2.4.20 no
  longer shades into `kotlin-compiler-embeddable`. Jeed's classes precede dependency jars on the
  classpath, so this copy loads and the one in the jar does not. The server's shaded jar needed that
  ordering spelled out, since a jar has no first-wins rule and the JDK hands back the last of two
  entries sharing a name—`shadowJar` now resolves duplicates under ktlint's `core.api` package in
  favour of the first and then checks the jar it produced, since that ordering is not something any
  test on a classpath can see. All of this is temporary, and upstream has already fixed it in
  ktlint/ktlint#3289: the bootstrap there drops `KotlinCoreEnvironment` for
  `KotlinCoreProjectEnvironment`, which cannot fail this way. That is in no 1.x release and ships
  first in 2.0.0, which also moves the coordinates to `io.github.ktlint`. Delete the file, its guard
  test and the `shadowJar` clause on the way to either.
- Top-level declarations in a Kotlin source whose name carries a directory now land in the class
  `kotlinc` puts them in. `com/example/Util.kt` produces `com.example.UtilKt` where Jeed used to
  produce `com.example.Com_example_UtilKt`, because it handed the compiler the whole source name as
  the file's *name*, a field that for a file on disk only ever holds the last segment, and the
  directory got mangled into the class name. Stock `kotlinc` produces `com.example.UtilKt` on 2.4.10
  and on 2.4.20 alike, so this is Jeed catching up with the compiler rather than the compiler
  changing. It has a corollary: two sources sharing a last segment and declaring no
  package—`a/Main.kt` and `b/Main.kt`—now fail with the same duplicate JVM class name error
  `kotlinc` gives them, where the mangled names used to hide the clash. Only the file facade moves;
  a class takes its name from its declaration, not from the file. Anything reading generated facade
  names sees the new ones, `byClass` coverage keys included.
- Type-checking `when` expressions keep the bytecode shape they have always had. 2.4.20 generates
  them as an `invokedynamic` to `java.lang.runtime.SwitchBootstraps.typeSwitch` once the JVM target
  is 21, which is Jeed's default on JDK 21. That runs correctly in the sandbox, but it moves the
  whole dispatch onto the line of the `when` subject, so a `when` with no `else` reports its
  unreachable default as a missed branch on that line and the `LAST_WHEN_ENTRY` coverage adjustment
  has nothing left to match. Jeed sets the generation scheme back to the chain of type checks rather
  than hand students a missed line for exhaustive code.
- Dropped `-XXLanguage:+RangeUntilOperator` from the Kotlin compiler arguments. It has done nothing
  since Kotlin 1.8 made the feature stable.
- The Kotlin compiler source is a Git submodule at `externals/kotlin`, pinned to the tag Jeed
  embeds. It is reference only—never built and on no classpath—and is not fetched unless asked for
  with `git submodule update --init --depth 1 externals/kotlin`. `Kompile.kt` composes compiler
  internals that have no documentation beyond their source, so the exact source is kept alongside.

### Tests

- A recording `SecurityManager` now pins the property the in-memory pipeline exists to preserve: a
  compilation records no filesystem write or delete on the calling thread, for Kotlin and for mixed
  sources. It has to warm up with a throwaway compilation first, since the first cache lookup
  initializes the disk cache, which creates its directory under `java.io.tmpdir`.
- Also new: that a syntax error stops before resolution rather than dragging follow-on unresolved
  references along with it, that a warning in a source with Windows line endings still reports the
  right line and column, that a type-checking `when` executes in the sandbox and carries no
  `SwitchBootstraps` bootstrap, and that a source name carrying a directory produces the file facade
  class the last segment of that name implies.
- `TestKtLint` pins where `KtlintKotlinCompiler` is loaded from. The patched copy only takes effect
  because of classpath ordering, and nothing else would notice if that ordering changed—the jar's
  copy would simply load and every ktlint call would fail again—so the test reads the class's code
  source and fails if it points into `ktlint-rule-engine-core`.

## 2026.9.3

### Changed

- Updated classgraph to 4.8.195. Kotlin stays at 2.4.10: 2.4.20 removes the legacy K2 CLI
  pipeline that `Kompile.kt` compiles through, which needs a port to the phased pipeline that
  replaced it rather than a version bump.
- The bytecode rewriter's ASM visitors moved out of `Sandbox.kt` into `SandboxRewriter.kt`, the
  repeated line handling in the output capture was consolidated, and the two longest methods were
  split. No API or behaviour change: `Sandbox.RewriteBytecode` in particular keeps its name, since
  that name is emitted into every class the sandbox rewrites and cached in that form.

### Fixed

- `Sandbox.stop()` now restores the host's `System.in`. `start()` replaces it with the stream that
  routes reads to the running task and saves the original, but `stop()` only ever put `System.out`
  and `System.err` back, so once the sandbox had been stopped anything reading `System.in` outside a
  task failed with "Non-confined tasks should not use System.in".
- How deeply nested a program could be before parsing failed with "Code is too complicated to
  determine complexity" depended on the host's thread stack size and on what the JIT had compiled
  so far, since interpreted and C1-compiled frames are larger than C2 frames. Under the server's
  `-Xss256k` a few dozen chained else-ifs were enough when the JVM was busy, which is also why two
  tests failed only during full runs. Parsing, snippet transformation, complexity, feature and
  mutation analysis, and line counting now run on threads with a fixed 16MB stack, so the limit is
  Jeed's own and does not move, and the parse-tree walks those analyses perform no longer recurse.
  The Java parser also reports an overflow the way the Kotlin one already did, rather than
  letting the error escape.

### Tests

- Sandbox coverage went from 86% of lines and 67% of branches to 94% and 75%. What had no test
  before: every `require` in `ExecutionArguments` and `ClassLoaderConfiguration`, including the
  rejection of an error that can never be safe; the guards that fire when an embedder gets the
  protocol wrong, being `autoStart`, confining one class loader in two tasks at once, and nesting
  `redirectOutput` or `hardLimitOutput`; the four `SandboxControl` members that clear a timeout or
  set both at once; `maxIOBytes`; the `System.err` half of the stream-replacement checks and the
  warning for a jansi stream installed before the sandbox starts; every hook on `SandboxPlugin`,
  three of which had no implementation in this repository at all; `notify()` in rewritten bytecode;
  and the `JEED_DEBUG_OUTPUT_LEAKS` reporting, which is now reachable from a test.
- `RedirectingPrintStream` overrides the whole `PrintStream` API so that nothing falls through to
  the stream that writes nowhere, and 23 of those overrides had never been called by a test. One
  now exercises all of them and pins the output. Note that it is not a strong test of any single
  override, since the inherited implementations funnel back through the ones that remain.

## 2026.9.2

### Added

- The sandbox now checks, before and after every task, that `System.out` and `System.err` are still
  the streams it installed, and probes any replacement to see whether it still forwards to them. A
  host that replaces or wraps them after the sandbox has started sends every sandboxed print through
  its replacement. A wrapper that forwards still captures correctly but also copies the output
  wherever the wrapper goes, which is how sandboxed output can turn up in a server's own logs; each
  distinct one is logged once as a warning, or fails the task when `Sandbox.failOnReplacedStreams`
  or `JEED_FAIL_ON_REPLACED_STREAMS=true` is set. A replacement that does not forward means nothing
  sandboxed code prints can be captured at all, so the task always fails with
  `Sandbox.SandboxOutputStreamsReplaced`. jansi's `AnsiConsole.systemInstall()` is the known case:
  its streams write to the file descriptor directly, and ktor 3.5's `CallLogging` plugin calls it
  whenever colours are enabled.
- The sandbox warns at start when `System.out` or `System.err` is already one of jansi's streams,
  since output it routes to the host will then bypass anything capturing `System.out`.

### Where the capture boundary is

The sandbox captures output by owning the `System.out` and `System.err` streams and routing each
write by the thread that made it. Anything that writes below those streams is outside its reach:
native console libraries such as jansi, JNI, or a child process with inherited descriptors. The
checks above detect the case where the streams themselves are displaced; they cannot see writes that
never pass through them.
- `JEED_DEBUG_OUTPUT_LEAKS` reports writes that reach the host's stdout or stderr through the
  sandbox's redirect, which is where writes from threads outside any confined thread group end up.
  With the value `true`, every such write while a task is running is reported; with any other
  value, every write containing that text is reported whether or not a task is running. Each
  distinct call site is reported once, with the writing thread, its thread group and its stack, and
  a banner is printed when the sandbox starts naming the class loader that loaded `Sandbox`, the
  streams it captured, and any child processes. Everything is written through three tagged routes,
  the captured host stdout, the captured host stderr, and the process's real stderr descriptor,
  since a test harness such as Gradle's shows only some of these on its console. Off by default,
  since each reported write pays for a stack walk.

### Fixed

- `jeed-core` no longer prints `kotlin-logging: initializing... active logger factory: ...` to the
  host process's stdout the first time it creates a logger. kotlin-logging 8 turns that startup
  line on by default; Jeed now turns it off unless the embedder has set the library's own
  `kotlin-logging.logStartupMessage` system property or `KOTLIN_LOGGING_STARTUP_MESSAGE`
  environment variable.

### Tests

- Added a regression test that runs sandboxed code through every printing path (plain output,
  student threads, static initializers, parallel streams against a warm common pool, Kotlin and
  coroutines, stdin echo, trusted-task redirection, concurrent tasks, and a task killed
  mid-print) with the real stdout and stderr captured underneath the sandbox, and checks that
  nothing sandboxed reaches them.
- Added server tests that do the same through HTTP, on both the ktor test engine and Netty, after
  an earlier execution in the same JVM, including a handler shaped the way questioner drives jeed:
  several executions per request under `redirectOutput`, a reference solution loaded outside the
  sandbox, and the server's plugins attached.

## 2026.9.1

Everything since 2026.4.0, the last version published to Maven Central. 2026.9.0 was an
intermediate version that reached Docker Hub but not Maven Central, so its changes are folded in
here.

### Breaking

**Container execution has been removed.** Jeed could run compiled code inside a Docker container
rather than the in-process sandbox. That path had been broken for some time: the
`cs124/jeed-containerrunner` image stopped tracking Jeed's version in March 2025, while the default
image name interpolated the current version, so it had been resolving to a tag that did not exist.

- `Task.cexecute` and the `cexecution` request and response fields are gone from the HTTP API.
  `cexecute` is no longer an accepted task.
- `ContainerExecutionArguments`, `ContainerExecutionResults` and `checkDockerEnabled` are gone from
  `jeed-core`, along with `withTempDir`, `eject`, `isInside`, `runCommand` and `StreamGobbler`,
  which existed only to support it.
- The `Limits.Cexecution` server configuration section is gone; remove it from any `config.yaml`
  that sets it.
- `ContainerExecutionArguments`, `ContainerExecutionResults` and the `cexecution` fields are gone
  from `@cs124/jeed-types`.
- The `cs124/jeed-containerrunner` image has been deleted from Docker Hub.
- `JEED_DOCKER_DISABLED` no longer does anything.

**`jeed-core` no longer brings a logging backend.** logback has been replaced by `slf4j-jdk14`,
which routes SLF4J into `java.util.logging`. Embedders who relied on logback arriving transitively
through `jeed-core` will get no output until they add a backend of their own, or call
`configureJeedLogging` to install Jeed's. SLF4J itself is unchanged and still required.

**`KompilationArguments.useK2` is ignored.** Kotlin 2.4 removed the K1 compiler, so there is no
longer another frontend to select. The property is retained so that existing requests carrying it
still deserialize, but setting it to `false` has no effect.

**kotlin-logging moved.** `jeed-core` now exposes `io.github.oshai:kotlin-logging` rather than the
abandoned `io.github.microutils` coordinates, and version 8 removed the logging overloads that take
a value in favour of the lambda form.

### Added

- A `publish` task that uploads core and server to Maven Central and then closes and releases the
  staging repository, in that order.
- `JeedLogFormatter` and `configureJeedLogging` in `jeed-core`, for `java.util.logging` output
  matching the format Jeed used to produce through logback.
- JaCoCo coverage reporting for core and server, via `./gradlew jacocoTestReport`.

### Changed

- Kotlin 2.3.20 to 2.4.10, and Kotlin compilation now runs on the K2 pipeline. Kotlin 2.4 removed
  K1, and the entry point Jeed had been using ran the classic frontend regardless of the `useK2`
  flag, so this is a real change of frontend rather than a version bump.
- Compiler arguments are now actually applied. The `-opt-in` flags Jeed passes had never reached
  the compiler, so experimental APIs behaved as though they were not opted into.
- `-Xcontext-receivers` has been dropped, since Kotlin 2.4 rejects it outright in favour of context
  parameters.
- Unused-variable warnings are reported again. Kotlin 2.4 moved them behind the extra checkers, so
  Jeed now requests those explicitly rather than losing a warning class in the upgrade. This also
  enables K2's other extra checkers, which count as errors for callers using `allWarningsAsErrors`.
- Dependency updates, notably ktor 3.4.2 to 3.5.2, checkstyle 13.4.0 to 14.1.0, kotest 6.1.10 to
  6.2.4, google-java-format 1.35.0 to 1.36.1, jacoco 0.8.14 to 0.8.15, asm 9.9.1 to 9.10.1,
  coroutines and serialization to 1.11.0, libcs1 to 2026.9.0, and Gradle 9.4.1 to 9.7.1.

### Fixed

- Kotlin warnings were not being reported at all. The compiler arguments were never applied, so the
  settings the checkers consult were never derived from them.
- Top-level Kotlin declarations from a previous compilation could not be resolved. Jeed's in-memory
  classpath reported a bare file name as its path, and the compiler attributes a library file to a
  module by prefix-matching that path, so Kotlin metadata was attributed to no module and silently
  dropped. Classes still resolved, because those go through the Java class finder, which is why
  only top-level declarations were affected.
- The shaded server jar was dropping service providers. Five `META-INF/services` files collide with
  different contents across the classpath, and only one of each survived, so which logging backend
  the server used and whether jackson registered both of its modules came down to jar ordering.
- checkstyle ships `slf4j-simple`, which landed a second SLF4J binding in the server jar and ignores
  logging configuration. It is now excluded.

### Security

Rebuilding the published images from this release clears every known critical and high advisory
against them.

| image | before | after |
| --- | --- | --- |
| `cs124/jeed` | 0 critical, 22 high | none |
| `cs124/jeed-proxy` | 6 critical, 53 high | none |
| `cs124/jeed-containerrunner` | 6 critical, 67 high | image deleted |

- `cs124/jeed-proxy` moves to a current Alpine base and drops the npm, npx, yarn and corepack CLIs,
  which the image never used and which were the source of every npm-ecosystem advisory against it.
- Transitive dependencies that ship advisories and have no newer release to upgrade to are now
  pinned: jackson to 2.22.2 through its BOM, gson to 2.14.0, and plexus-utils to 4.1.0.
