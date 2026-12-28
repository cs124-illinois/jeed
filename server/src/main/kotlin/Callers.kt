package edu.illinois.cs.cs125.jeed.server

import edu.illinois.cs.cs125.jeed.core.serializers.JeedJson
import io.github.oshai.kotlinlogging.KotlinLogging
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicLong

private val callersLogger = KotlinLogging.logger {}

/**
 * Caps a caller puts on its requests. Each can only lower the server's own limit, never raise it, and like
 * the server's it is both the default and the most a request may ask for. A null leaves the server's limit.
 */
@Serializable
data class CallerLimits(
    val timeout: Long? = null,
    val maxExtraThreads: Int? = null,
    val maxOutputLines: Int? = null,
    val maxIOBytes: Int? = null,
    val lineCountLimit: Long? = null,
    val memoryTotalLimit: Long? = null,
    val memoryAllocationLimit: Long? = null,
)

/**
 * Who sent a request. Never holds the token. A configured caller has no [defaultPriority]: each of its requests
 * must say what priority it wants. Only the anonymous caller of an open server has one.
 */
data class Caller(
    val name: String,
    val maxPriority: String,
    val defaultPriority: String? = null,
    val limits: CallerLimits = CallerLimits(),
)

/** One entry of the caller list, as configured. */
@Serializable
data class CallerConfig(
    val name: String,
    val token: String,
    val maxPriority: String,
    val limits: CallerLimits = CallerLimits(),
) {
    // The token must not reach a log.
    override fun toString() = "CallerConfig(name=$name, maxPriority=$maxPriority, limits=$limits)"
}

/** A request whose priority the server won't accept, and the HTTP status that says so. */
class PriorityRefused(val status: Int, message: String) : Exception(message)

/**
 * Maps a request's bearer token to its [Caller]. Once any caller is configured, a request without a token, or
 * with one that matches no caller, is refused. With none configured the server is open, and every request is
 * [anonymous]. Only hashes of the tokens are kept.
 *
 * [levels] are the gate's, highest first. A caller's level is a ceiling: the token decides how high a request
 * may go, and nothing the request says can lift it above that.
 */
class Callers(configs: List<CallerConfig>, private val levels: List<String>, val anonymous: Caller) {
    private val byTokenHash: Map<String, Caller>
    private val refused = AtomicLong(0)

    /** Whether requests need a token. */
    val required: Boolean
        get() = byTokenHash.isNotEmpty()

    val names: List<String>
        get() = byTokenHash.values.map { it.name }

    val refusedCount: Long
        get() = refused.get()

    init {
        fun rank(name: String, what: String) = levels.indexOf(name).also {
            require(it != -1) { "$what: $name is not a level (${levels.joinToString()})" }
        }
        require(rank(anonymous.defaultPriority ?: anonymous.maxPriority, "anonymous") >= rank(anonymous.maxPriority, "anonymous")) {
            "anonymous: defaultPriority can't be above maxPriority"
        }
        require(configs.map { it.name }.distinct().size == configs.size) { "caller names must be unique" }
        require(configs.map { it.token }.distinct().size == configs.size) { "caller tokens must be unique" }
        byTokenHash = configs.associate { config ->
            require(config.name.isNotBlank() && config.name != anonymous.name) { "caller name ${config.name} is not usable" }
            require(config.token.length >= MIN_TOKEN_LENGTH) {
                "caller ${config.name}: token must be at least $MIN_TOKEN_LENGTH characters"
            }
            rank(config.maxPriority, config.name)
            hash(config.token) to Caller(config.name, config.maxPriority, limits = config.limits)
        }
    }

    /** The caller for an `Authorization` header value, or null for a request to refuse. */
    fun resolve(authorization: String?): Caller? {
        if (!required) {
            return anonymous
        }
        val token = authorization?.trim()?.takeIf { it.startsWith(BEARER, ignoreCase = true) }
            ?.substring(BEARER.length)?.trim()
        val caller = token?.takeIf { it.isNotEmpty() }?.let { byTokenHash[hash(it)] }
        if (caller == null) {
            val count = refused.incrementAndGet()
            if (count == 1L || count % REFUSED_LOG_EVERY == 0L) {
                val problem = if (token.isNullOrEmpty()) "no bearer token" else "an unknown bearer token"
                callersLogger.warn { "Refused a request with $problem ($count refused so far)" }
            }
        }
        return caller
    }

    /**
     * The level a request from [caller] runs as, which is the one it asked for. Nothing is guessed: a request
     * that names no level, when its caller has no default, or names one that doesn't exist, is a bad request,
     * and one that asks above its caller's maximum is forbidden. A caller that is set up wrong then finds out
     * at once, where quietly running it at some other level would hide the mistake.
     */
    @Throws(PriorityRefused::class)
    fun priorityFor(caller: Caller, requested: String?): String {
        if (requested.isNullOrBlank()) {
            return caller.defaultPriority ?: throw PriorityRefused(
                BAD_REQUEST,
                "$PRIORITY_HEADER is required (one of: ${levels.joinToString()})",
            )
        }
        val index = levels.indexOfFirst { it.equals(requested.trim(), ignoreCase = true) }
        if (index == -1) {
            throw PriorityRefused(BAD_REQUEST, "$PRIORITY_HEADER ${requested.trim()} is not one of: ${levels.joinToString()}")
        }
        if (index < levels.indexOf(caller.maxPriority)) {
            throw PriorityRefused(
                FORBIDDEN,
                "$PRIORITY_HEADER ${levels[index]} is above this caller's maximum (${caller.maxPriority})",
            )
        }
        return levels[index]
    }

    companion object {
        const val ANONYMOUS = "anonymous"
        const val PRIORITY_HEADER = "X-Request-Priority"
        private const val BAD_REQUEST = 400
        private const val FORBIDDEN = 403
        const val MIN_TOKEN_LENGTH = 16
        private const val BEARER = "Bearer "
        private const val REFUSED_LOG_EVERY = 1000L

        private fun hash(token: String) = MessageDigest.getInstance("SHA-256").digest(token.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Parses a JSON list of callers. */
        fun parse(json: String): List<CallerConfig> = JeedJson.decodeFromString(ListSerializer(CallerConfig.serializer()), json)

        /**
         * Reads the caller list from `JEED_CALLERS` (JSON) and from the file `JEED_CALLERS_FILE` names, for a
         * mounted Secret. Kept out of the server's main configuration, which is logged at startup.
         */
        fun configured(environment: (String) -> String? = System::getenv): List<CallerConfig> {
            val inline = environment("JEED_CALLERS")?.takeIf { it.isNotBlank() }?.let { parse(it) } ?: listOf()
            val fromFile = environment("JEED_CALLERS_FILE")?.takeIf { it.isNotBlank() }?.let { parse(File(it).readText()) } ?: listOf()
            return inline + fromFile
        }
    }
}
