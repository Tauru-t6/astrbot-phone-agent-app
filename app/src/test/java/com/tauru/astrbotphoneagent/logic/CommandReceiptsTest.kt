package com.tauru.astrbotphoneagent.logic

import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

class CommandReceiptsTest {
    private var disk = ByteArray(0)
    private val store = CommandReceipts { disk = it }
    private val command = CommandEnvelope(commandId = "c-1", action = "input_text",
        args = mapOf("text" to "private-value"), createdAtEpochSec = 1000.0, deadline = 60)

    private fun result(action: String, id: String = command.commandId) = ResultEnvelope(
        commandId = id, action = action, success = true, output = "private-value", finishedAtEpochSec = 1001.0)

    @Test fun upgradesLegacyReceiptsAndRecognizesTheSameWriteAfterRestart() {
        val legacy = mapOf(command.commandId to mapOf("identity" to protocolJson.encodeToString(command),
            "result" to protocolJson.encodeToString(result(command.action))))
        store.restore(protocolJson.encodeToString(legacy).byteInputStream(), 1002.0)
        assertFalse(disk.decodeToString().contains("private-value"))
        val reloaded = CommandReceipts { fail("normalized data should not require a second migration") }
        reloaded.restore(disk.inputStream(), 1003.0)
        assertTrue(reloaded.lookup(command.commandId, store.identity(command), 1003.0)!!.success)
        val other = store.identity(command.copy(args = mapOf("text" to "different")))
        assertEquals("id_conflict", reloaded.lookup(command.commandId, other, 1003.0)!!.errorCode)
    }

    @Test fun smallSensitiveResponsesNeverSurviveAsCachedOutput() {
        for (action in listOf("screenshot", "screen_text", "location", "ui_snapshot", "ui_visual_snapshot")) {
            val id = store.identity(command.copy(action = action))
            assertTrue(store.record(id, result(action)))
            assertFalse(disk.decodeToString().contains("private-value"))
            val replay = store.lookup(command.commandId, id, 1002.0)!!
            assertFalse(replay.success)
            assertNull(replay.output)
            assertEquals(if (action.startsWith("ui_")) "ui_snapshot_expired" else "result_not_cached", replay.errorCode)
            assertTrue(store.record(id, result(action).copy(success = false, error = "private-error")))
            assertFalse(disk.decodeToString().contains("private-"))
        }
    }

    @Test fun failedCommitPreservesTheInterruptedMarker() {
        var failWrite = false
        val receipts = CommandReceipts { if (failWrite) throw IOException() else disk = it }
        val identity = store.identity(command)
        val interrupted = result(command.action).copy(success = false, output = null, errorCode = "interrupted")
        assertTrue(receipts.record(identity, interrupted))
        failWrite = true
        assertThrows(IOException::class.java) { receipts.record(identity, result(command.action)) }
        assertEquals("interrupted", receipts.lookup(command.commandId, identity, 1002.0)!!.errorCode)
        assertNull(receipts.lookup(command.commandId, identity, 100000.0))
    }

    @Test fun fullJournalRejectsNewWorkWithoutDroppingLiveIds() {
        val identity = store.identity(command)
        val large = result("status").copy(output = "中".repeat(2700))
        var count = 0
        while (count < 300 && store.record(identity, large.copy(commandId = "c-$count"))) count++
        assertTrue(count in 1..299)
        assertTrue(disk.size <= CommandReceipts.MAX_BYTES)
        assertTrue(store.lookup("c-0", identity, 1002.0)!!.success)
        assertNull(store.lookup("c-$count", identity, 1002.0))
        assertTrue(store.record(identity, large.copy(commandId = "new", finishedAtEpochSec = 1700.0)))
        assertTrue(store.lookup("new", identity, 1701.0)!!.success)
    }

    @Test fun coinstalledFlavorsUseSeparateDefaultPorts() {
        assertEquals(8260, CommandServer.commandPort(false))
        assertEquals(8261, CommandServer.commandPort(true))
    }

    @Test fun directProbeExpiresOnTimeOrRouteChange() {
        val state = PluginBridge.BridgeState(serverPort = 8260, directUrls = listOf("http://phone:8260"),
            registered = true, pluginConnected = true, directVerified = true, checkedAtEpochMs = 1000L)
        assertEquals(true, state.currentProbe(300999L))
        assertNull(state.currentProbe(301000L))
        assertNull(state.currentProbe(999L))
        assertNull(state.currentProbe(1001L, port = 8261))
        assertNull(state.currentProbe(1001L, urls = emptyList()))
        assertNull(state.copy(pluginConnected = false).currentProbe(1001L))
        assertNull(state.copy(registered = false).currentProbe(1001L))
    }
}
