package com.dataproxy.network

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayInputStream

class GatewayProtocolTest {

    // ------------------------------------------------------------ endpoint

    @Test
    fun `parses tls and tcp urls`() {
        assertEquals(GatewayEndpoint(true, "phones.artemisrec.com", 443), GatewayEndpoint.parse(GatewayEndpoint.DEFAULT_URL))
        assertEquals(GatewayEndpoint(false, "10.0.0.5", 7000), GatewayEndpoint.parse(" tcp://10.0.0.5:7000/ "))
        assertEquals(GatewayEndpoint(false, "::1", 7000), GatewayEndpoint.parse("tcp://[::1]:7000"))
    }

    @Test
    fun `rejects urls the tunnel cannot use`() {
        listOf(
            "https://phones.artemisrec.com:443",
            "tls://phones.artemisrec.com",
            "tls://:443",
            "tls://host:0",
            "tls://host:70000",
            "tls://host:abc",
            "tls://user@host:443",
            "",
        ).forEach { assertNull(it, GatewayEndpoint.parse(it)) }
    }

    @Test
    fun `config problems are named`() {
        assertNull(gatewayConfigProblem(GatewayEndpoint.DEFAULT_URL, "abc_DEF-123"))
        assertEquals("no token set", gatewayConfigProblem(GatewayEndpoint.DEFAULT_URL, "  "))
        assertEquals("the token contains spaces", gatewayConfigProblem(GatewayEndpoint.DEFAULT_URL, "ab cd"))
        assertEquals("the URL must be tls://host:port", gatewayConfigProblem("phones.artemisrec.com", "abc"))
    }

    // ----------------------------------------------------------- handshake

    @Test
    fun `handshake lines`() {
        assertEquals("DPX1 CONTROL tok\n", GatewayHandshake.controlLine("tok"))
        assertEquals("DPX1 DATA 0123abcd\n", GatewayHandshake.dataLine("0123abcd"))
    }

    @Test
    fun `control reply OK carries phone id, session id and pool size`() {
        assertEquals(
            GatewayHandshake.ControlReply.Ok("12", "0123456789abcdef0123456789abcdef", 4),
            GatewayHandshake.parseControlReply("OK 12 0123456789abcdef0123456789abcdef 4"),
        )
    }

    @Test
    fun `control reply ERR keeps the reason`() {
        assertEquals(GatewayHandshake.ControlReply.Err("bad token"), GatewayHandshake.parseControlReply("ERR bad token"))
        assertEquals(
            GatewayHandshake.ControlReply.Err("refused without a reason"),
            GatewayHandshake.parseControlReply("ERR"),
        )
    }

    @Test
    fun `malformed control replies are errors, and the pool is bounded`() {
        assertTrue(GatewayHandshake.parseControlReply("OK 12 abc") is GatewayHandshake.ControlReply.Err)
        assertTrue(GatewayHandshake.parseControlReply("OK 12 abc four") is GatewayHandshake.ControlReply.Err)
        assertTrue(GatewayHandshake.parseControlReply("OK 12 abc -1") is GatewayHandshake.ControlReply.Err)
        assertTrue(GatewayHandshake.parseControlReply("HTTP/1.1 400 Bad Request") is GatewayHandshake.ControlReply.Err)
        assertEquals(
            GatewayHandshake.ControlReply.Ok("1", "s", GatewayHandshake.MAX_POOL_SIZE),
            GatewayHandshake.parseControlReply("OK 1 s 100000"),
        )
    }

    @Test
    fun `data replies`() {
        assertEquals(GatewayHandshake.DataReply.Ok, GatewayHandshake.parseDataReply("OK"))
        assertEquals(GatewayHandshake.DataReply.Err("stale session"), GatewayHandshake.parseDataReply("ERR stale session"))
        assertTrue(GatewayHandshake.parseDataReply("YES") is GatewayHandshake.DataReply.Err)
    }

    @Test
    fun `readLine stops at the newline and leaves the following bytes unread`() {
        val input = ByteArrayInputStream(byteArrayOf('O'.code.toByte(), 'K'.code.toByte(), '\r'.code.toByte(), '\n'.code.toByte(), 0x00.toByte(), 0x01.toByte()))
        assertEquals("OK", GatewayHandshake.readLine(input))
        assertEquals(0x00, input.read())
        assertEquals(0x01, input.read())
        assertNull(GatewayHandshake.readLine(input))
    }

    // ---------------------------------------------------------------- json

    @Test
    fun `hello encodes absent values as explicit nulls`() {
        val o = JSONObject(GatewayCodec.encode(GatewayMessage.Hello("1.4", null, null, null, null)))
        assertEquals("hello", o.getString("type"))
        assertEquals("1.4", o.getString("app_version"))
        listOf("public_ip", "carrier", "tech", "last_rotation").forEach {
            assertTrue("$it present", o.has(it))
            assertTrue("$it null", o.isNull(it))
        }
    }

    @Test
    fun `every message round-trips`() {
        val report = RotationReport(3, "1.1.1.1", "2.2.2.2", 2, 12.5)
        listOf(
            GatewayMessage.Ping,
            GatewayMessage.Pong,
            GatewayMessage.Hello("1.4", "1.2.3.4", "Hallon", "4G", report),
            GatewayMessage.Hello("1.4", null, null, null, null),
            GatewayMessage.Rotate(7),
            GatewayMessage.RotateStarted(7),
            GatewayMessage.RotateRefused(7, RotationGate.BUSY),
            GatewayMessage.RotateResult(report),
            GatewayMessage.RotateResult(RotationReport(8, error = "mobile data did not come back")),
        ).forEach { assertEquals(it, GatewayCodec.decode(GatewayCodec.encode(it))) }
    }

    @Test
    fun `decodes what the gateway sends`() {
        assertEquals(GatewayMessage.Rotate(42), GatewayCodec.decode("""{"type":"rotate","id":42}"""))
        assertEquals(GatewayMessage.Ping, GatewayCodec.decode("""{"type":"ping","extra":true}"""))
    }

    @Test
    fun `rotate_result carries the ControlServer fields`() {
        val o = JSONObject(GatewayCodec.encode(GatewayMessage.RotateResult(RotationReport(5, "1.1.1.1", "2.2.2.2", 1, 9.0))))
        assertEquals("rotate_result", o.getString("type"))
        assertEquals(5, o.getInt("id"))
        assertEquals("1.1.1.1", o.getString("old_ip"))
        assertEquals("2.2.2.2", o.getString("new_ip"))
        assertEquals(1, o.getInt("attempts"))
        assertEquals(9.0, o.getDouble("seconds"), 0.0)
        assertTrue(!o.has("error"))
    }

    @Test
    fun `unknown types are kept apart so they can be ignored`() {
        assertEquals(GatewayMessage.Unknown("stats"), GatewayCodec.decode("""{"type":"stats","rx":1}"""))
    }

    @Test
    fun `malformed lines decode to null`() {
        listOf(
            "not json",
            "[]",
            """{"id":1}""",
            """{"type":"rotate"}""",
            """{"type":"rotate","id":"x"}""",
            """{"type":"hello"}""",
        ).forEach { assertNull(it, GatewayCodec.decode(it)) }
    }

    @Test
    fun `rotation results map to the GET rotate texts`() {
        assertEquals(
            RotationReport(1, "1.1.1.1", "2.2.2.2", 2, 3.5),
            RotationReport.of(1, IpRotator.Result.Rotated("1.1.1.1", "2.2.2.2", 2, 3_500L)),
        )
        assertEquals(
            RotationReport(1, "1.1.1.1", "1.1.1.1", 3, 1.0, "the carrier handed back the same IP"),
            RotationReport.of(1, IpRotator.Result.Unchanged("1.1.1.1", 3, 1_000L)),
        )
        assertEquals(
            RotationReport(1, error = "Shizuku is not running"),
            RotationReport.of(1, IpRotator.Result.NotReady("Shizuku is not running")),
        )
        assertEquals(
            RotationReport(1, error = "mobile data did not come back"),
            RotationReport.of(1, IpRotator.Result.NoMobileData),
        )
    }

    // ---------------------------------------------------------- enrollment

    @Test
    fun `enroll line is key, token, name`() {
        assertEquals(
            "DPX1 ENROLL the-key tok pixel-4-3f9c21\n",
            GatewayHandshake.enrollLine("the-key", "tok", "pixel-4-3f9c21"),
        )
    }

    @Test
    fun `enroll replies`() {
        assertEquals(GatewayHandshake.EnrollReply.Ok("12"), GatewayHandshake.parseEnrollReply("OK 12"))
        assertEquals(GatewayHandshake.EnrollReply.Err("name taken"), GatewayHandshake.parseEnrollReply("ERR name taken"))
        assertEquals(GatewayHandshake.EnrollReply.Err("revoked"), GatewayHandshake.parseEnrollReply("ERR revoked"))
        assertTrue(GatewayHandshake.parseEnrollReply("OK") is GatewayHandshake.EnrollReply.Err)
        assertTrue(GatewayHandshake.parseEnrollReply("OK 1 2") is GatewayHandshake.EnrollReply.Err)
        assertTrue(GatewayHandshake.parseEnrollReply("HTTP/1.1 400") is GatewayHandshake.EnrollReply.Err)
    }

    @Test
    fun `the enroll key never shows in toString`() {
        val e = GatewayEnrollment("super-secret-key", "pixel-4-3f9c21", object : PhoneIdStore {
            override var phoneId: String? = null
        })
        assertTrue(!e.toString().contains("super-secret-key"))
        assertTrue(e.toString().contains("pixel-4-3f9c21"))
    }

    @Test
    fun `device names are derived from model and android id`() {
        assertEquals("pixel-4-3f9c21", GatewayIdentity.deviceName("Pixel 4", "ab12cd3f9c21"))
        assertEquals("sm-g991b-3f9c21", GatewayIdentity.deviceName("SM-G991B", "0000000000-3F9C21"))
        assertEquals("galaxy-s21-5g-3f9c21", GatewayIdentity.deviceName("  Galaxy  S21 (5G)! ", "3f9c21"))
        // Short or missing ids and odd models still give a valid name.
        assertEquals("phone-000000", GatewayIdentity.deviceName("", null))
        assertEquals("phone-0abc12", GatewayIdentity.deviceName("###", "abc12"))
    }

    @Test
    fun `long models are cut to 40 characters and keep the id suffix`() {
        val name = GatewayIdentity.deviceName("A".repeat(80) + " Pro", "0123456789abcdef")
        assertEquals(40, name.length)
        assertTrue(name.endsWith("-abcdef"))
        assertTrue(Regex("[a-z0-9-]{1,40}").matches(name))
        // A cut that lands on a dash drops the dash.
        val cut = GatewayIdentity.deviceName("a".repeat(32) + "-b", "000000")
        assertEquals("a".repeat(32) + "-000000", cut)
    }

    @Test
    fun `tokens are 43 chars of base64url and differ`() {
        val a = GatewayIdentity.newToken()
        val b = GatewayIdentity.newToken()
        assertEquals(43, a.length)
        assertTrue(Regex("[A-Za-z0-9_-]{43}").matches(a))
        assertTrue(a != b)
    }

    @Test
    fun `enrollment mode follows the key and the switch`() {
        assertEquals(GatewayIdentity.Mode.NO_KEY, GatewayIdentity.mode("", null, "", ""))
        assertEquals(GatewayIdentity.Mode.NO_KEY, GatewayIdentity.mode("", false, "self", "self"))
        assertEquals(GatewayIdentity.Mode.SELF, GatewayIdentity.mode("k", null, "", ""))
        assertEquals(GatewayIdentity.Mode.SELF, GatewayIdentity.mode("k", false, "self", "self"))
        assertEquals(GatewayIdentity.Mode.MANUAL, GatewayIdentity.mode("k", true, "typed", "self"))
        assertEquals(GatewayIdentity.Mode.ADOPT_TYPED, GatewayIdentity.mode("k", null, "typed", ""))
    }

    // ------------------------------------------------------------- backoff

    @Test
    fun `backoff is 1, 2, 4, then every 5 seconds, and resets`() {
        val b = Backoff()
        assertEquals(listOf(1_000L, 2_000L, 4_000L, 5_000L, 5_000L, 5_000L), List(6) { b.next() })
        b.reset()
        assertEquals(1_000L, b.next())
    }
}
