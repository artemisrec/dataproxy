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
        shizuku = ShizukuStatus.NotRunning,
        allowedBefore = false,
        wifiStaysOn = false,
        secureSettings = false,
        notifications = false,
        battery = false,
    )

    private fun state(facts: PhoneSetupFacts) = phoneSetupState(facts)!!

    private fun PhoneSetupState.row(title: String) = rows.single { it.title == title }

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
        assertEquals(4, card.rows.size)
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

        assertEquals(false, card.alert)
        assertEquals("2 of 4 ready", card.subtitle)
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

        assertEquals("3 of 4 ready", card.subtitle)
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
        assertEquals(listOf(true, true, true, true), card.rows.map { it.ok })
        assertEquals(SetupRowState("Wi-Fi during IP change", true, "Stays on"), card.wifi())
        assertNull(card.button)
    }

    @Test
    fun `any of the four missing brings the button back`() {
        for (facts in listOf(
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
    fun `after a restart only the IP change is shown as not available`() {
        val card = state(done.copy(shizuku = ShizukuStatus.NotRunning, restartedSinceShizuku = true))

        assertEquals(true, card.alert)
        assertEquals("Traffic works, but the IP cannot be changed.", card.subtitle)
        assertEquals(
            SetupRowState("Shizuku", false, "Stopped when the phone restarted", ShizukuAction.Open),
            card.shizuku(),
        )
        assertEquals(listOf(false, true, true, true), card.rows.map { it.ok })
        assertNull(card.button)
    }

    @Test
    fun `Shizuku stopped without a restart does not blame one`() {
        val card = state(done.copy(shizuku = ShizukuStatus.NotRunning))

        assertEquals("Not running", card.shizuku().detail)
    }

    @Test
    fun `with Shizuku off and no gateway it does not claim traffic works`() {
        val card = state(
            done.copy(shizuku = ShizukuStatus.NotRunning, gateway = GatewayStatus.WaitingForWifi),
        )

        assertEquals("The IP cannot be changed until Shizuku runs.", card.subtitle)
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
        assertEquals("3 of 4 ready", card.subtitle)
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
