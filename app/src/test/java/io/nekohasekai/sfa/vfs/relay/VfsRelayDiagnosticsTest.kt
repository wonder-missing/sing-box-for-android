package io.nekohasekai.sfa.vfs.relay

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

class VfsRelayDiagnosticsTest {
    @get:Rule
    val temp = TemporaryFolder()

    @After
    fun clear() {
        VfsRelayDiagnostics.clearForTests()
    }

    @Test
    fun eventsAreBoundedAndExposeASanitizedSnapshot() {
        val dir = temp.newFolder("diagnostics")
        VfsRelayDiagnostics.initialize(dir)
        VfsRelayDiagnostics.setSnapshotProvider {
            buildJsonObject {
                put("state", "connected")
            }
        }
        VfsRelayDiagnostics.record("connect_start")
        VfsRelayDiagnostics.record(
            "pair_error",
            linkId = "link-1",
            code = "CODE_INVALID",
            detail = "Authorization: Bearer rak_${"a".repeat(43)} token=abc https://relay.example/relay/v1",
        )
        VfsRelayDiagnostics.record(
            "request_error",
            linkId = "link-1",
            code = "not_found",
            path = "/appdata/logs/app.log",
        )

        val file = File(dir, "vfs-events.jsonl")
        val lines = file.readLines()
        assertEquals(3, lines.size)
        assertFalse(lines[1].contains("rak_"))
        assertFalse(lines[1].contains("token=abc"))
        assertFalse(lines[1].contains("https://"))
        assertTrue(lines[1].contains("[redacted]"))
        assertTrue(lines[1].contains("[url]"))
        assertTrue(lines[1].contains("\"link_id\":\"link-1\""))
        assertTrue(lines[2].contains("\"path\":\"/appdata/logs/app.log\""))
        assertEquals("connected", VfsRelayDiagnostics.snapshot()["state"]?.jsonPrimitive?.content)
        val events = VfsRelayDiagnostics.events(10)
        assertEquals(3, events.size)
        assertEquals("pair_error", events.get(1).jsonObject["event"]?.jsonPrimitive?.content)
        assertEquals(3, VfsRelayDiagnostics.eventCount())
    }

    @Test
    fun ringKeepsOnlyTheMostRecentEvents() {
        VfsRelayDiagnostics.initialize(temp.newFolder("ring"))
        repeat(600) { index ->
            VfsRelayDiagnostics.record("event_$index")
        }
        val events = VfsRelayDiagnostics.events(1000)
        assertEquals(500, events.size)
        assertEquals(500, VfsRelayDiagnostics.eventCount())
        assertEquals("event_599", events.last().jsonObject["event"]?.jsonPrimitive?.content)
        assertTrue(VfsRelayDiagnostics.eventLogBytes() > 0)
    }

    @Test
    fun snapshotIsExplicitlyUnavailableWithoutAProvider() {
        VfsRelayDiagnostics.clearForTests()
        val snapshot = VfsRelayDiagnostics.snapshot()
        assertEquals("false", snapshot["available"]?.jsonPrimitive?.content)
    }
}
