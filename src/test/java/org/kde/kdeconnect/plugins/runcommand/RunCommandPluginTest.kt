package org.kde.kdeconnect.plugins.runcommand

import android.content.Context
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkObject
import io.mockk.mockkStatic
import io.mockk.unmockkObject
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.kde.kdeconnect.BackgroundService
import org.kde.kdeconnect.Device
import org.kde.kdeconnect.MockContext
import org.kde.kdeconnect.NetworkPacket

class RunCommandPluginTest {
    private lateinit var runCommandPlugin: RunCommandPlugin
    private lateinit var context: Context
    private lateinit var device: Device
    private val backgroundService = mockk<BackgroundService>(relaxed = true)
    private var packet: NetworkPacket? = null

    @Before
    fun setup() {
        context = MockContext.create()
        mockkStatic(::forceRefreshWidgets)
        every { forceRefreshWidgets(any()) } returns Unit
        mockkObject(BackgroundService.Companion)
        every { BackgroundService.instance } returns backgroundService
        device = mockk {
            every { sendPacket(any()) } answers {
                val sentPacket = arg<NetworkPacket>(0)
                packet = sentPacket
            }
        }
        runCommandPlugin = RunCommandPlugin().also {
            it.setContext(context, device)
        }
    }

    @After
    fun cleanup() {
        packet = null // Ensuring we clean up any captured packets
        unmockkObject(BackgroundService.Companion)
        unmockkStatic(::forceRefreshWidgets)
    }

    // LOCAL -> REMOTE

    @Test
    fun testRunCommand() {
        val commandKey = "testCommandKey"
        runCommandPlugin.runCommand(commandKey)

        val sentPacket = checkNotNull(packet)
        assertEquals("kdeconnect.runcommand.request", sentPacket.type)
        assertEquals(commandKey, sentPacket.getString("key"))
    }

    @Test
    fun testRequestCommandList() {
        runCommandPlugin.onCreate() // Simulate plugin creation that requests command list

        val sentPacket = checkNotNull(packet)
        assertEquals("kdeconnect.runcommand.request", sentPacket.type)
        assertTrue(sentPacket.has("requestCommandList"))
        assertTrue(sentPacket.getBoolean("requestCommandList"))
    }

    // REMOTE -> LOCAL

    @Test
    fun testReceiveCommandList() {
        val commandListPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
                putJsonObject("command2") {
                    put("name", "Command 2")
                    put("command", "echo 2")
                    put("key", "command2")
                }
            })
        }

        assertTrue(runCommandPlugin.onPacketReceived(commandListPacket))

        val commandList = runCommandPlugin.commandList
        assertEquals(2, commandList.size)

        val command1 = commandList[0]
        assertEquals("command1", command1.key)
        assertEquals("Command 1", command1.name)

        val command2 = commandList[1]
        assertEquals("command2", command2.key)
        assertEquals("Command 2", command2.name)

        verify(exactly = 1) { backgroundService.updateForegroundNotification() }
        verify(exactly = 1) { forceRefreshWidgets(context) }
    }

    @Test
    fun testReceiveCommandsUpdate() {
        // First, simulate receiving a basic command list
        val initialCommandPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
            })
        }
        assertTrue(runCommandPlugin.onPacketReceived(initialCommandPacket))

        // Then, send a new packet with an updated command1 and a new command2
        val updatedCommandPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Updated Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
                putJsonObject("command2") {
                    put("name", "Command 2")
                    put("command", "echo 2")
                    put("key", "command2")
                }
            })
        }
        assertTrue(runCommandPlugin.onPacketReceived(updatedCommandPacket))

        // Afterward we check the list has been updated appropriately
        val commandList = runCommandPlugin.commandList
        assertEquals(2, commandList.size)

        val updatedCommand1 = commandList.single { it.key == "command1" }
        assertEquals("Updated Command 1", updatedCommand1.name)

        val command2 = commandList.single { it.key == "command2" }
        assertEquals("Command 2", command2.name)

        verify(exactly = 2) { backgroundService.updateForegroundNotification() }
        verify(exactly = 2) { forceRefreshWidgets(context) }
    }

    @Test
    fun testReceiveMalformedCommandList() {
        val initialCommandPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
            })
        }
        assertTrue(runCommandPlugin.onPacketReceived(initialCommandPacket))

        val malformedPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", "this is not json")
        }
        assertTrue(runCommandPlugin.onPacketReceived(malformedPacket))

        assertTrue(runCommandPlugin.commandList.isEmpty())
        verify(exactly = 2) { forceRefreshWidgets(context) }
    }

    @Test
    fun testCallbacksOnCommandListUpdate() {
        val listener = mockk<RunCommandPlugin.CommandsChangedCallback>(relaxed = true)
        runCommandPlugin.addCommandsUpdatedCallback(listener)

        val commandListPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("commandList", buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
            })
        }

        runCommandPlugin.onPacketReceived(commandListPacket)
        verify { listener.update() }
    }

    @Test
    fun testCanAddCommandFlag() {
        fun addBasicCommandList(np: NetworkPacket) {
            np["commandList"] = buildJsonObject {
                putJsonObject("command1") {
                    put("name", "Command 1")
                    put("command", "echo 1")
                    put("key", "command1")
                }
                putJsonObject("command2") {
                    put("name", "Command 2")
                    put("command", "echo 2")
                    put("key", "command2")
                }
            }
        }

        val canAddCommandPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("canAddCommand", true)
            addBasicCommandList(this)
        }

        var valueSeenByCallback: Boolean? = null
        runCommandPlugin.addCommandsUpdatedCallback { valueSeenByCallback = runCommandPlugin.canAddCommand() }

        assertTrue(runCommandPlugin.onPacketReceived(canAddCommandPacket))
        assertEquals(true, valueSeenByCallback)
        assertTrue(runCommandPlugin.canAddCommand())

        val cannotAddCommandPacket = NetworkPacket("kdeconnect.runcommand").apply {
            set("canAddCommand", false)
            addBasicCommandList(this)
        }

        assertTrue(runCommandPlugin.onPacketReceived(cannotAddCommandPacket))
        assertFalse(runCommandPlugin.canAddCommand())
    }

    @Test
    fun destroyingThePluginUpdatesTheNotification() {
        runCommandPlugin.onDestroy()

        verify(exactly = 1) { backgroundService.updateForegroundNotification() }
    }
}
