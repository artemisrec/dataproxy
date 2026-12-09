package com.dataproxy.network

import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.io.InputStream

/**
 * The wire format of the DPX1 call-in gateway protocol, see
 * docs/gateway-protocol.md. Pure parsing and encoding, no sockets, so it is
 * testable on the JVM. [GatewayTunnel] does the I/O.
 */

/** A parsed gateway URL: `tls://host:port` (production) or `tcp://host:port` (tests). */
data class GatewayEndpoint(val tls: Boolean, val host: String, val port: Int) {
    companion object {
        const val DEFAULT_URL = "tls://phones.artemisrec.com:443"

        /** Null when [url] is not `tls://host:port` or `tcp://host:port`. */
        fun parse(url: String): GatewayEndpoint? {
            val trimmed = url.trim()
            val tls = when {
                trimmed.startsWith("tls://") -> true
                trimmed.startsWith("tcp://") -> false
                else -> return null
            }
            val rest = trimmed.substringAfter("://").trimEnd('/')
            val colon = rest.lastIndexOf(':')
            if (colon <= 0) return null
            val host = rest.substring(0, colon).removePrefix("[").removeSuffix("]")
            val port = rest.substring(colon + 1).toIntOrNull()?.takeIf { it in 1..65535 } ?: return null
            if (host.isEmpty() || host.any { it.isWhitespace() || it == '/' || it == '@' }) return null
            return GatewayEndpoint(tls, host, port)
        }
    }
}

/**
 * Why the tunnel cannot start with these settings, or null when it can.
 * The token goes on the handshake line, so it must be one word.
 */
fun gatewayConfigProblem(url: String, token: String): String? = when {
    GatewayEndpoint.parse(url) == null -> "the URL must be tls://host:port"
    token.isBlank() -> "no token set"
    token.trim().any { it.isWhitespace() } -> "the token contains spaces"
    else -> null
}

/** The plain-text first line of each connection, and the gateway's answer. */
object GatewayHandshake {
    const val VERSION = "DPX1"

    /** Pool sizes above this are clamped; the default is 4, so this is a sanity bound only. */
    const val MAX_POOL_SIZE = 32

    fun controlLine(token: String) = "$VERSION CONTROL $token\n"
    fun dataLine(sessionId: String) = "$VERSION DATA $sessionId\n"

    /**
     * `DPX1 ENROLL <enroll_key> <token> <name>\n`. Carries the shared enroll
     * key, so callers must never log the result; use [GatewayEnrollment]'s
     * redacted toString for anything printable.
     */
    fun enrollLine(enrollKey: String, token: String, name: String) =
        "$VERSION ENROLL $enrollKey $token $name\n"

    sealed interface EnrollReply {
        data class Ok(val phoneId: String) : EnrollReply
        data class Err(val reason: String) : EnrollReply
    }

    /** `OK <phone_id>` or `ERR <reason>`; anything else is an Err. */
    fun parseEnrollReply(line: String): EnrollReply {
        if (line.startsWith("ERR")) return EnrollReply.Err(errReason(line))
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size != 2 || parts[0] != "OK") return EnrollReply.Err("malformed reply: ${line.take(80)}")
        return EnrollReply.Ok(parts[1])
    }

    sealed interface ControlReply {
        data class Ok(val phoneId: String, val sessionId: String, val poolSize: Int) : ControlReply
        data class Err(val reason: String) : ControlReply
    }

    sealed interface DataReply {
        data object Ok : DataReply
        data class Err(val reason: String) : DataReply
    }

    /** `OK <phone_id> <session_id> <pool_size>` or `ERR <reason>`; anything else is an Err. */
    fun parseControlReply(line: String): ControlReply {
        if (line.startsWith("ERR")) return ControlReply.Err(errReason(line))
        val parts = line.trim().split(' ').filter { it.isNotEmpty() }
        if (parts.size != 4 || parts[0] != "OK") return ControlReply.Err("malformed reply: ${line.take(80)}")
        val pool = parts[3].toIntOrNull()?.takeIf { it >= 0 }
            ?: return ControlReply.Err("malformed pool size: ${parts[3].take(20)}")
        return ControlReply.Ok(parts[1], parts[2], pool.coerceAtMost(MAX_POOL_SIZE))
    }

    /** `OK` or `ERR <reason>`; anything else is an Err. */
    fun parseDataReply(line: String): DataReply = when {
        line.trim() == "OK" -> DataReply.Ok
        line.startsWith("ERR") -> DataReply.Err(errReason(line))
        else -> DataReply.Err("malformed reply: ${line.take(80)}")
    }

    private fun errReason(line: String): String =
        line.removePrefix("ERR").trim().ifEmpty { "refused without a reason" }

    /**
     * Read one `\n`-terminated ASCII line, a byte at a time.
     *
     * Deliberately unbuffered: on a data connection the bytes after the
     * gateway's `OK\n` are keepalives, then the claim byte and the SOCKS5
     * client's own bytes. A buffered reader would swallow those, and the
     * socket is later handed to Socks5Connection, which must see them.
     *
     * Null on EOF before any byte; IOException on a line longer than [max].
     */
    fun readLine(input: InputStream, max: Int = 512): String? {
        val sb = StringBuilder()
        while (true) {
            val b = input.read()
            if (b < 0) return if (sb.isEmpty()) null else throw IOException("connection closed mid-line")
            if (b == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= max) throw IOException("line too long")
            sb.append(b.toChar())
        }
    }
}

/**
 * One finished rotation as the gateway sees it. The same fields and error
 * texts as the phone's own `GET /rotate` (see
 * [com.dataproxy.control.ControlServer]), which builds its body from this too.
 */
data class RotationReport(
    val id: Int,
    val oldIp: String? = null,
    val newIp: String? = null,
    val attempts: Int? = null,
    val seconds: Double? = null,
    val error: String? = null,
) {
    /** Puts the result fields (not `id`) into [body]; absent ones are left out. */
    fun writeFields(body: JSONObject): JSONObject {
        oldIp?.let { body.put("old_ip", it) }
        newIp?.let { body.put("new_ip", it) }
        attempts?.let { body.put("attempts", it) }
        seconds?.let { body.put("seconds", it) }
        error?.let { body.put("error", it) }
        return body
    }

    fun toJson(): JSONObject =
        writeFields(JSONObject().put("type", "rotate_result").put("id", id))

    companion object {
        fun of(id: Int, result: IpRotator.Result): RotationReport = when (result) {
            is IpRotator.Result.Rotated -> RotationReport(
                id, result.oldIp, result.newIp, result.attempts, result.millis / 1000.0,
            )
            is IpRotator.Result.Unchanged -> RotationReport(
                id, result.ip, result.ip, result.attempts, result.millis / 1000.0,
                error = "the carrier handed back the same IP",
            )
            is IpRotator.Result.NotReady -> RotationReport(id, error = result.reason)
            IpRotator.Result.NoMobileData -> RotationReport(id, error = "mobile data did not come back")
            is IpRotator.Result.AirplaneStuck ->
                RotationReport(id, error = AirplaneRestorer.stuckMessage(result.reason))
        }

        fun fromJson(o: JSONObject): RotationReport = RotationReport(
            id = o.getInt("id"),
            oldIp = o.optStringOrNull("old_ip"),
            newIp = o.optStringOrNull("new_ip"),
            attempts = if (o.has("attempts") && !o.isNull("attempts")) o.getInt("attempts") else null,
            seconds = if (o.has("seconds") && !o.isNull("seconds")) o.getDouble("seconds") else null,
            error = o.optStringOrNull("error"),
        )
    }
}

/** The control connection's JSON messages, one object per line. */
sealed interface GatewayMessage {
    data object Ping : GatewayMessage
    data object Pong : GatewayMessage
    data class Hello(
        val appVersion: String,
        val publicIp: String?,
        val carrier: String?,
        val tech: String?,
        val lastRotation: RotationReport?,
    ) : GatewayMessage
    data class Rotate(val id: Int) : GatewayMessage
    data class RotateStarted(val id: Int) : GatewayMessage
    data class RotateRefused(val id: Int, val error: String) : GatewayMessage
    data class RotateResult(val report: RotationReport) : GatewayMessage
    /** A type this build does not know. Ignored, for forward compatibility. */
    data class Unknown(val type: String) : GatewayMessage
}

object GatewayCodec {

    /** One JSON object, without the trailing newline. */
    fun encode(message: GatewayMessage): String = when (message) {
        GatewayMessage.Ping -> JSONObject().put("type", "ping")
        GatewayMessage.Pong -> JSONObject().put("type", "pong")
        is GatewayMessage.Hello -> JSONObject()
            .put("type", "hello")
            .put("app_version", message.appVersion)
            // put(key, null) removes the key; the protocol wants explicit nulls.
            .put("public_ip", message.publicIp ?: JSONObject.NULL)
            .put("carrier", message.carrier ?: JSONObject.NULL)
            .put("tech", message.tech ?: JSONObject.NULL)
            .put("last_rotation", message.lastRotation?.toJson() ?: JSONObject.NULL)
        is GatewayMessage.Rotate -> JSONObject().put("type", "rotate").put("id", message.id)
        is GatewayMessage.RotateStarted -> JSONObject().put("type", "rotate_started").put("id", message.id)
        is GatewayMessage.RotateRefused -> JSONObject()
            .put("type", "rotate_refused").put("id", message.id).put("error", message.error)
        is GatewayMessage.RotateResult -> message.report.toJson()
        is GatewayMessage.Unknown -> JSONObject().put("type", message.type)
    }.toString()

    /** Null when [line] is not a JSON object with a string `type`, or a known type lacks a field. */
    fun decode(line: String): GatewayMessage? = try {
        val o = JSONObject(line)
        when (val type = o.getString("type")) {
            "ping" -> GatewayMessage.Ping
            "pong" -> GatewayMessage.Pong
            "hello" -> GatewayMessage.Hello(
                appVersion = o.getString("app_version"),
                publicIp = o.optStringOrNull("public_ip"),
                carrier = o.optStringOrNull("carrier"),
                tech = o.optStringOrNull("tech"),
                lastRotation = o.optJSONObject("last_rotation")?.let(RotationReport::fromJson),
            )
            "rotate" -> GatewayMessage.Rotate(o.getInt("id"))
            "rotate_started" -> GatewayMessage.RotateStarted(o.getInt("id"))
            "rotate_refused" -> GatewayMessage.RotateRefused(o.getInt("id"), o.optStringOrNull("error") ?: "")
            "rotate_result" -> GatewayMessage.RotateResult(RotationReport.fromJson(o))
            else -> GatewayMessage.Unknown(type)
        }
    } catch (e: JSONException) {
        null
    }
}

/** 1 s, 2 s, 4 s, then every 5 s; [reset] after a connection got through. */
class Backoff(private val stepsMs: List<Long> = DEFAULT_STEPS_MS) {
    private var attempt = 0

    fun next(): Long = stepsMs[attempt.coerceAtMost(stepsMs.lastIndex)].also { attempt++ }

    fun reset() { attempt = 0 }

    companion object {
        val DEFAULT_STEPS_MS = listOf(1_000L, 2_000L, 4_000L, 5_000L)
    }
}

/** Where the phone remembers the id the gateway gave it at enrollment. */
interface PhoneIdStore {
    var phoneId: String?
}

/**
 * Self-enrollment settings for [GatewayTunnel], present only when an enroll
 * key is compiled in and the token is the self-generated one. The key is a
 * shared secret, so [toString] never shows it.
 */
class GatewayEnrollment(val key: String, val name: String, val store: PhoneIdStore) {
    override fun toString() = "GatewayEnrollment(name=$name, key=<redacted>)"
}

/** The phone's own identity for enrollment: its token and its name. */
object GatewayIdentity {
    const val TOKEN_BYTES = 32
    const val NAME_MAX = 40
    private const val SUFFIX_LEN = 6
    private val NAME_PATTERN = Regex("[a-z0-9-]{1,40}")

    enum class Mode {
        /** No enroll key compiled in: the manual path only, ENROLL is never sent. */
        NO_KEY,
        /** The user typed the token (`gateway_token_manual`): ENROLL is skipped. */
        MANUAL,
        /** A token typed before enrollment existed, the switch never set: treated as MANUAL and remembered so. */
        ADOPT_TYPED,
        /** The phone's own token: ENROLL while no phone id is remembered. */
        SELF,
    }

    /** [manualPref] is null while `gateway_token_manual` was never set. */
    fun mode(key: String, manualPref: Boolean?, token: String, selfToken: String): Mode = when {
        key.isEmpty() -> Mode.NO_KEY
        manualPref == true -> Mode.MANUAL
        manualPref == null && token.trim().isNotEmpty() && token.trim() != selfToken -> Mode.ADOPT_TYPED
        else -> Mode.SELF
    }

    /** 32 random bytes, base64url without padding: 43 characters. */
    fun newToken(random: java.security.SecureRandom = java.security.SecureRandom()): String {
        val bytes = ByteArray(TOKEN_BYTES).also(random::nextBytes)
        return java.util.Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
    }

    /**
     * `[a-z0-9-]{1,40}`: the lowercased model with runs of other characters
     * turned into '-', then '-' and the last 6 hex chars of ANDROID_ID, cut
     * to 40 characters (the model part gives way, the suffix stays), e.g.
     * `pixel-4-3f9c21`.
     */
    fun deviceName(model: String?, androidId: String?): String {
        val suffix = (androidId ?: "").lowercase().filter { it in '0'..'9' || it in 'a'..'f' }
            .takeLast(SUFFIX_LEN).padStart(SUFFIX_LEN, '0')
        val base = (model ?: "").lowercase()
            .replace(Regex("[^a-z0-9]+"), "-").trim('-')
            .take(NAME_MAX - 1 - SUFFIX_LEN).trimEnd('-')
            .ifEmpty { "phone" }
        return "$base-$suffix".also { check(NAME_PATTERN.matches(it)) }
    }
}

/** `optString` turns JSON null into the text "null"; this keeps it null. */
private fun JSONObject.optStringOrNull(key: String): String? =
    if (!has(key) || isNull(key)) null else getString(key)
