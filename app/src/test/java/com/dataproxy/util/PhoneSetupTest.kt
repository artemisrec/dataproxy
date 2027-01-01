package com.dataproxy.util

import com.dataproxy.network.CommandResult
import com.dataproxy.network.Shell
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.IOException

class PhoneSetupTest {

    private val pkg = "com.dataproxy.debug"

    /** A phone whose state only changes through [shell], like the real one. */
    private class FakePhone(
        var radios: String? = "cell,bluetooth,uwb,wifi,wimax",
        override val sdk: Int = 34,
    ) : PhoneReads {
        var secure = false
        var notifications = false
        var battery = false
        var assistant = false
        /** Whether our assistant services are enabled, and every change of it. */
        var components = false
        val componentChanges = mutableListOf<Boolean>()
        val commands = mutableListOf<List<String>>()

        /** Answers for commands starting with the key, instead of doing them. */
        val broken = mutableMapOf<String, () -> CommandResult>()

        override fun isAssistant() = assistant
        override fun hasSecureSettings() = secure
        override fun airplaneRadios() = radios
        override fun notificationsAllowed() = notifications
        override fun batteryExempt() = battery

        val shell = Shell { command ->
            commands += command
            val text = command.joinToString(" ")
            broken.entries.firstOrNull { text.startsWith(it.key) || text.endsWith(it.key) }
                ?.let { return@Shell it.value() }
            when {
                text.startsWith("cmd role add-role-holder") -> {
                    check(components) { "Android refuses a role to disabled services" }
                    assistant = true
                }
                text.endsWith("WRITE_SECURE_SETTINGS") -> secure = true
                text.endsWith("POST_NOTIFICATIONS") -> notifications = true
                text.startsWith("settings put global airplane_mode_radios") -> radios = command[4]
                text.startsWith("cmd deviceidle whitelist") -> battery = true
                else -> error("unexpected command: $text")
            }
            CommandResult(0, "")
        }
    }

    private fun setup(phone: FakePhone, pause: suspend (Long) -> Unit = {}) = PhoneSetup(
        phone.shell, phone, pkg,
        enableAssistant = { phone.components = it; phone.componentChanges += it },
        pause = pause,
    )

    // ----------------------------------------------------------- the radio list

    @Test
    fun `wifi is removed wherever it stands and the rest keeps its order`() {
        assertEquals("cell,bluetooth", withoutWifi("wifi,cell,bluetooth"))
        assertEquals("cell,bluetooth", withoutWifi("cell,bluetooth,wifi"))
        assertEquals("cell,bluetooth,nfc", withoutWifi("cell,bluetooth,wifi,nfc"))
        assertEquals("", withoutWifi("wifi"))
        assertEquals("cell,bluetooth", withoutWifi("cell,bluetooth"))
        assertEquals("", withoutWifi(""))
        assertEquals("cell, bluetooth", withoutWifi("cell, wifi , bluetooth"))
        assertEquals("  ", withoutWifi("  "))
        assertEquals("cell,wifi_direct", withoutWifi("cell,wifi_direct,wifi"))
    }

    @Test
    fun `a missing list counts as wifi switching off, an empty one does not`() {
        assertFalse(keepsWifi(null))
        assertFalse(keepsWifi("wifi"))
        assertFalse(keepsWifi("cell, wifi"))
        assertTrue(keepsWifi(""))
        assertTrue(keepsWifi("  "))
        assertTrue(keepsWifi("cell,bluetooth"))
    }

    // ------------------------------------------------------------------- setup

    @Test
    fun `every step runs through the shell and succeeds`() = runTest {
        val phone = FakePhone()

        val failures = setup(phone).run()

        assertEquals(emptyMap<SetupStep, String>(), failures)
        assertEquals(
            listOf(
                listOf("cmd", "role", "add-role-holder", "android.app.role.ASSISTANT", pkg),
                listOf("pm", "grant", pkg, "android.permission.WRITE_SECURE_SETTINGS"),
                listOf("settings", "put", "global", "airplane_mode_radios", "cell,bluetooth,uwb,wimax"),
                listOf("pm", "grant", pkg, "android.permission.POST_NOTIFICATIONS"),
                listOf("cmd", "deviceidle", "whitelist", "+$pkg"),
            ),
            phone.commands,
        )
    }

    @Test
    fun `a failing step keeps its reason and stops none of the others`() = runTest {
        val phone = FakePhone()
        phone.broken["settings put"] = { throw IOException("Shizuku went away") }

        val failures = setup(phone).run()

        assertEquals(mapOf(SetupStep.WifiRadios to "Shizuku went away"), failures)
        assertTrue(phone.secure && phone.notifications && phone.battery)
        assertEquals("cell,bluetooth,uwb,wifi,wimax", phone.radios)
    }

    @Test
    fun `exit code 0 is not enough when the phone reads back unchanged`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd deviceidle"] = { CommandResult(0, "") }
        phone.broken["WRITE_SECURE_SETTINGS"] = { CommandResult(255, "SecurityException: no") }

        val failures = setup(phone).run()

        assertEquals(
            mapOf(
                SetupStep.SecureSettings to
                    "Android did not apply it (exit code 255, SecurityException: no)",
                SetupStep.Battery to "Android did not apply it (exit code 0, no output)",
            ),
            failures,
        )
    }

    @Test
    fun `an error exit does not count when the phone reads back done`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd deviceidle"] = {
            phone.battery = true
            CommandResult(1, "warning")
        }

        assertEquals(emptyMap<SetupStep, String>(), setup(phone).run())
    }

    @Test
    fun `running it again runs no command`() = runTest {
        val phone = FakePhone()
        val setup = setup(phone)
        setup.run()
        phone.commands.clear()

        assertEquals(emptyMap<SetupStep, String>(), setup.run())

        assertEquals(emptyList<List<String>>(), phone.commands)
        assertEquals("cell,bluetooth,uwb,wimax", phone.radios)
        assertEquals(listOf(true), phone.componentChanges)
        assertTrue(phone.assistant && phone.components)
    }

    // --------------------------------------------------------------- assistant

    @Test
    fun `a refused role disables the assistant services again after 5 s`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd role"] = { CommandResult(255, "java.lang.RuntimeException: Failed") }
        var waited = 0L

        val failures = setup(phone) { waited += it }.run()

        assertEquals(
            mapOf(
                SetupStep.Assistant to
                    "Android did not apply it (exit code 255, java.lang.RuntimeException: Failed)",
            ),
            failures,
        )
        assertEquals(5_000L, waited)
        assertEquals(listOf(true, false), phone.componentChanges)
        assertFalse(phone.components)
        assertTrue(phone.secure && phone.notifications && phone.battery)
    }

    @Test
    fun `a role Android applies late still counts`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd role"] = { CommandResult(0, "") }
        var waited = 0L

        val failures = setup(phone) {
            waited += it
            if (waited >= 3_000L) phone.assistant = true
        }.run()

        assertEquals(emptyMap<SetupStep, String>(), failures)
        assertEquals(3_000L, waited)
        assertTrue(phone.components)
    }

    @Test
    fun `a role command that cannot run disables the services again`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd role"] = { throw IOException("Shizuku went away") }

        val failures = setup(phone).run()

        assertEquals(mapOf(SetupStep.Assistant to "Shizuku went away"), failures)
        assertFalse(phone.components)
    }

    @Test
    fun `setup cut off while waiting for the role disables the services again`() = runTest {
        val phone = FakePhone()
        phone.broken["cmd role"] = { CommandResult(0, "") }

        val cut = runCatching { setup(phone) { throw CancellationException("left the screen") }.run() }

        assertTrue(cut.exceptionOrNull() is CancellationException)
        assertFalse(phone.components)
    }

    @Test
    fun `holding the role already, the services are left as they are`() = runTest {
        val phone = FakePhone().apply { assistant = true; components = true }

        setup(phone).run()

        assertEquals(emptyList<Boolean>(), phone.componentChanges)
        assertTrue(phone.commands.none { "role" in it })
    }

    @Test
    fun `a missing radio list is not written and the step says why`() = runTest {
        val phone = FakePhone(radios = null)

        val failures = setup(phone).run()

        assertEquals(
            mapOf(SetupStep.WifiRadios to "this phone has no airplane mode radio list, nothing was changed"),
            failures,
        )
        assertEquals(null, phone.radios)
        assertTrue(phone.commands.none { it.first() == "settings" })
    }

    @Test
    fun `below Android 13 there is no notification permission to grant`() = runTest {
        val phone = FakePhone(sdk = 32)

        assertEquals(emptyMap<SetupStep, String>(), setup(phone).run())

        assertTrue(phone.commands.none { "android.permission.POST_NOTIFICATIONS" in it })
    }

    // ------------------------------------------------------------- self-repair

    private fun repair(phone: FakePhone, write: (String) -> Unit = { phone.radios = it }) =
        repairAirplaneRadios(phone, write) {}

    @Test
    fun `repair takes wifi out again when the permission is held`() {
        val phone = FakePhone(radios = "cell,wifi,bluetooth").apply { secure = true }

        repair(phone)

        assertEquals("cell,bluetooth", phone.radios)
        assertEquals(emptyList<List<String>>(), phone.commands)
    }

    @Test
    fun `repair writes nothing without the permission, without wifi or without a list`() {
        var writes = 0
        val count: (String) -> Unit = { writes++ }

        repair(FakePhone(radios = "cell,wifi"), count)
        for (radios in listOf("cell,bluetooth", "", "  ", null)) {
            repair(FakePhone(radios = radios).apply { secure = true }, count)
        }

        assertEquals(0, writes)
    }

    @Test
    fun `repair never throws`() {
        val logged = mutableListOf<String>()
        val phone = FakePhone().apply { secure = true }

        repairAirplaneRadios(phone, { throw SecurityException("no") }) { logged += it }

        assertEquals(1, logged.size)
        assertTrue(logged[0], logged[0].contains("SecurityException: no"))
    }
}
