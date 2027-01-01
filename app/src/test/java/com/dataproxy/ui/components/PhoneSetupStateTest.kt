package com.dataproxy.ui.components

import com.dataproxy.network.GatewayStatus
import com.dataproxy.network.ShizukuStatus
import com.dataproxy.util.SetupStep
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class PhoneSetupStateTest {

    private val connected = GatewayStatus.Connected("3", 2)

    private val done = PhoneSetupFacts(
        gatewayEnabled = true,
        assistant = true,
        wasAssistant = true,
        shizuku = ShizukuStatus.Ready,
        allowedBefore = true,
        restartedSinceShizuku = false,
        wifiStaysOn = true,
        secureSettings = true,
        notifications = true,
        battery = true,
        gateway = connected,
        selfEnrolled = true,
    )

    private val untouched = done.copy(
        assistant = false,
        wasAssistant = false,
        shizuku = ShizukuStatus.NotRunning,
        allowedBefore = false,
        wifiStaysOn = false,
        secureSettings = false,
        notifications = false,
        battery = false,
    )

    /** A restart: Shizuku is off. */
    private val restarted = done.copy(shizuku = ShizukuStatus.NotRunning, restartedSinceShizuku = true)

    /** Somebody picked another assistant app. */
    private val replaced = restarted.copy(assistant = false)

    private fun state(facts: PhoneSetupFacts) = phoneSetupState(facts)!!

    private fun PhoneSetupState.row(title: String) = rows.single { it.title == title }

    private fun PhoneSetupState.ipChange() = row("IP change")
    private fun PhoneSetupState.shizuku() = row("Shizuku")
    private fun PhoneSetupState.permission() = row("Shizuku permission")
    private fun PhoneSetupState.wifi() = row("Wi-Fi during IP change")
    private fun PhoneSetupState.gateway() = row("Gateway")

    @Test
    fun `no card unless the gateway is switched on`() {
        assertNull(phoneSetupState(done.copy(gatewayEnabled = false)))
    }

    @Test
    fun `new phone`() {
        val card = state(untouched)

        assertEquals(true, card.alert)
        assertEquals("Start Shizuku once, then DataProxy does the rest.", card.subtitle)
        assertEquals(SetupRowState("IP change", false, "Not set up yet"), card.ipChange())
        assertEquals(SetupRowState("Shizuku", false, "Not running", ShizukuAction.Open), card.shizuku())
        assertEquals(
            SetupRowState("Shizuku permission", false, "Choose \"Allow all the time\""),
            card.permission(),
        )
        assertEquals(
            SetupRowState("Wi-Fi during IP change", false, "Turns off, the phone can lose the gateway"),
            card.wifi(),
        )
        assertEquals(SetupRowState("Gateway", true, "Connected as phone 3"), card.gateway())
        assertNull(card.button)
        assertEquals("IP change", card.rows.first().title)
        assertEquals(5, card.rows.size)
    }

    @Test
    fun `Shizuku not installed offers its download`() {
        val card = state(untouched.copy(shizuku = ShizukuStatus.NotInstalled))

        assertEquals(
            SetupRowState("Shizuku", false, "Not installed", ShizukuAction.Download),
            card.shizuku(),
        )
        assertNull(card.button)
    }

    @Test
    fun `not allowed yet asks, and the button waits`() {
        val card = state(untouched.copy(shizuku = ShizukuStatus.NotAllowed(refused = false)))

        assertEquals(true, card.alert)
        assertEquals("2 of 5 ready", card.subtitle)
        assertEquals(ShizukuAction.Allow, card.permission().action)
        assertEquals(SetupButton.Disabled, card.button)
    }

    @Test
    fun `refused opens Shizuku instead of asking`() {
        val card = state(untouched.copy(shizuku = ShizukuStatus.NotAllowed(refused = true)))

        assertEquals(
            SetupRowState(
                "Shizuku permission", false, "Refused. Allow DataProxy in the Shizuku app.",
                ShizukuAction.Open,
            ),
            card.permission(),
        )
        assertEquals(SetupButton.Disabled, card.button)
    }

    @Test
    fun `ready to set up`() {
        val card = state(untouched.copy(shizuku = ShizukuStatus.Ready))

        assertEquals(false, card.alert)
        assertEquals("3 of 5 ready", card.subtitle)
        assertEquals(SetupRowState("IP change", false, "Works until the phone restarts"), card.ipChange())
        assertEquals(SetupRowState("Shizuku", true, "Running"), card.shizuku())
        assertEquals(SetupRowState("Shizuku permission", true, "Allowed"), card.permission())
        assertEquals(SetupButton.Enabled, card.button)
    }

    @Test
    fun `running shows progress`() {
        val card = state(untouched.copy(shizuku = ShizukuStatus.Ready, busy = true))

        assertEquals(SetupButton.Busy, card.button)
    }

    @Test
    fun `done`() {
        val card = state(done)

        assertEquals(false, card.alert)
        assertEquals("Ready. Checked again every time the proxy starts.", card.subtitle)
        // The permission row is gone: nothing is left to set up.
        assertEquals(
            listOf("IP change", "Shizuku", "Wi-Fi during IP change", "Gateway"),
            card.rows.map { it.title },
        )
        assertEquals(listOf(true, true, true, true), card.rows.map { it.ok })
        assertEquals(SetupRowState("IP change", true, "Works, also after a restart"), card.ipChange())
        assertEquals(SetupRowState("Wi-Fi during IP change", true, "Stays on"), card.wifi())
        assertNull(card.button)
    }

    @Test
    fun `any of the five missing brings the button back`() {
        for (facts in listOf(
            done.copy(assistant = false),
            done.copy(wifiStaysOn = false),
            done.copy(secureSettings = false),
            done.copy(notifications = false),
            done.copy(battery = false),
        )) {
            val card = state(facts)
            assertEquals(facts.toString(), SetupButton.Enabled, card.button)
            assertEquals(facts.toString(), false, card.subtitle.startsWith("Ready."))
        }
    }

    @Test
    fun `a phone set up before the assistant route gets the button back`() {
        val old = done.copy(assistant = false, wasAssistant = false)

        assertEquals(SetupButton.Enabled, state(old).button)
        val off = state(old.copy(shizuku = ShizukuStatus.NotRunning))
        assertEquals("Not set up yet", off.ipChange().detail)
        assertEquals("Traffic works, but the IP cannot be changed.", off.subtitle)
    }

    @Test
    fun `after a restart nothing is missing`() {
        val card = state(restarted)

        assertEquals(false, card.alert)
        assertEquals("Ready. Checked again every time the proxy starts.", card.subtitle)
        assertEquals(
            SetupRowState("Shizuku", true, "Off, only needed for setup"),
            card.shizuku(),
        )
        assertEquals(listOf(true, true, true, true), card.rows.map { it.ok })
        assertNull(card.button)
    }

    @Test
    fun `Shizuku removed after setup is not called off`() {
        val card = state(done.copy(shizuku = ShizukuStatus.NotInstalled))

        assertEquals(
            SetupRowState("Shizuku", true, "Not installed, only needed for setup"),
            card.shizuku(),
        )
    }

    @Test
    fun `after a restart without a gateway link the count leaves Shizuku ready`() {
        val card = state(restarted.copy(gateway = GatewayStatus.WaitingForWifi))

        assertEquals("3 of 4 ready", card.subtitle)
        assertEquals(false, card.alert)
    }

    @Test
    fun `assistant replaced with Shizuku off is an alert`() {
        val card = state(replaced)

        assertEquals(true, card.alert)
        assertEquals("Traffic works, but the IP cannot be changed.", card.subtitle)
        assertEquals(
            SetupRowState("IP change", false, "Off, DataProxy is no longer the assistant app"),
            card.ipChange(),
        )
        assertEquals(
            SetupRowState("Shizuku", false, "Stopped when the phone restarted", ShizukuAction.Open),
            card.shizuku(),
        )
        assertEquals("Allowed", card.permission().detail)
        assertNull(card.button)
    }

    @Test
    fun `assistant replaced with Shizuku on offers the button`() {
        val card = state(done.copy(assistant = false))

        assertEquals(false, card.alert)
        assertEquals("4 of 5 ready", card.subtitle)
        assertEquals(SetupRowState("IP change", false, "Works until the phone restarts"), card.ipChange())
        assertEquals(SetupButton.Enabled, card.button)
    }

    @Test
    fun `Shizuku stopped without a restart does not blame one`() {
        val card = state(replaced.copy(restartedSinceShizuku = false))

        assertEquals("Not running", card.shizuku().detail)
    }

    @Test
    fun `with the IP change off and no gateway it does not claim traffic works`() {
        val card = state(replaced.copy(gateway = GatewayStatus.WaitingForWifi))

        assertEquals("The IP cannot be changed.", card.subtitle)
    }

    @Test
    fun `an assistant Android has not started yet does not claim to work`() {
        val starting = restarted.copy(assistantStarting = true)

        val card = state(starting)

        assertEquals(true, card.alert)
        assertEquals(
            SetupRowState("IP change", false, "Android has not started the assistant yet"),
            card.ipChange(),
        )
        assertEquals("Traffic works, but the IP cannot be changed.", card.subtitle)
        assertNull(card.button)
        val withShizuku = state(done.copy(assistantStarting = true))
        assertEquals(false, withShizuku.alert)
        assertEquals("3 of 4 ready", withShizuku.subtitle)
    }

    @Test
    fun `a failed assistant step says why in the IP change row`() {
        val card = state(
            done.copy(assistant = false, failures = mapOf(SetupStep.Assistant to "refused")),
        )

        assertEquals(
            SetupRowState("IP change", false, "Could not become the assistant app: refused"),
            card.ipChange(),
        )
        assertEquals(SetupButton.Enabled, card.button)
        assertEquals(false, card.alert)
    }

    @Test
    fun `a failed step says why in its row and the button stays`() {
        val card = state(
            done.copy(
                wifiStaysOn = false,
                battery = false,
                notifications = false,
                failures = mapOf(
                    SetupStep.WifiRadios to "no list",
                    SetupStep.Notifications to "refused",
                    SetupStep.Battery to "timed out",
                ),
            ),
        )

        assertEquals("Could not change it: no list", card.wifi().detail)
        assertEquals("Could not allow them: refused", card.row("Notifications").detail)
        assertEquals("Could not grant it: timed out", card.row("Battery exemption").detail)
        assertEquals(SetupButton.Enabled, card.button)
        assertEquals("4 of 5 ready", card.subtitle)
    }

    @Test
    fun `a failed permission grant shows on the Wi-Fi row`() {
        val card = state(
            done.copy(secureSettings = false, failures = mapOf(SetupStep.SecureSettings to "denied")),
        )

        assertEquals(
            SetupRowState("Wi-Fi during IP change", false, "DataProxy cannot repair this later: denied"),
            card.wifi(),
        )
    }

    @Test
    fun `a failure is forgotten once the phone reports the step done`() {
        val card = state(done.copy(failures = SetupStep.entries.associateWith { "old" }))

        assertEquals(state(done), card)
    }

    @Test
    fun `the gateway row reads like the Listen screen until connected`() {
        fun detail(status: GatewayStatus) = state(done.copy(gateway = status)).gateway()

        for ((status, text) in listOf(
            GatewayStatus.Off to "Off, starts with the proxy",
            GatewayStatus.Connecting to "Connecting",
            GatewayStatus.WaitingForWifi to "Waiting for Wi-Fi",
            GatewayStatus.Refused("unknown token") to "Refused: unknown token",
        )) {
            assertEquals(SetupRowState("Gateway", false, text), detail(status))
            assertEquals(text, gatewayStatusText(status, enabled = true, selfEnrolled = true))
        }
        assertEquals("3 of 4 ready", state(done.copy(gateway = GatewayStatus.Off)).subtitle)
        assertNull(state(done.copy(gateway = GatewayStatus.Off)).button)
    }
}
