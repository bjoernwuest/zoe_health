package app.zoelogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class ReadOnlyTest {
    private val allOn = ReadOnlyGuard.Policy(true, true, true, true, true)
    private val def = ReadOnlyGuard.Policy()

    @Test fun destructiveServicesAreBlockedEvenWithEverySwitchOn() {
        for (p in listOf("14FFFFFF", "1002", "1001", "1060", "1101", "2EF1901234", "2F123403", "3101FF00", "2701",
                "2801", "8502", "3400", "3B0101", "1903", "1904", "1906", "190A", "")) {
            assertNotNull("must block $p", ReadOnlyGuard.checkUds(p, allOn))
        }
    }

    @Test fun readsPassAndSwitchesWork() {
        assertNull(ReadOnlyGuard.checkUds("229002", def))
        assertNull(ReadOnlyGuard.checkUds("2107", def))
        assertNull(ReadOnlyGuard.checkUds("19023B", def))
        assertNotNull(ReadOnlyGuard.checkUds("1003", def))          // sessions off by default
        assertNotNull(ReadOnlyGuard.checkUds("3E00", def))
        assertNull(ReadOnlyGuard.checkUds("1003", allOn))
        assertNull(ReadOnlyGuard.checkUds("10C0", allOn))
        assertNotNull(ReadOnlyGuard.checkUds("229002", def.copy(s22 = false)))
    }

    @Test fun rawLinesOnlySingleFramesOfAllowedPayloads() {
        assertNull(ReadOnlyGuard.checkLine("03229002", def))
        assertNotNull(ReadOnlyGuard.checkLine("0414FFFFFF", allOn))   // ClearDTC wrapped in a frame
        assertNotNull(ReadOnlyGuard.checkLine("100814FFFFFF", allOn)) // first frame
        assertNotNull(ReadOnlyGuard.checkLine("2114FFFF", allOn))     // consecutive frame
        assertNotNull(ReadOnlyGuard.checkLine("05229002", def))       // length mismatch
        assertNotNull(ReadOnlyGuard.checkLine("atma", def))           // not allowlisted
        assertNotNull(ReadOnlyGuard.checkLine("atfcsd300010", def))
        assertNull(ReadOnlyGuard.checkLine("atsh7e4", def))
        assertNull(ReadOnlyGuard.checkLine("atfcsh18dadbf1", def))
    }

    @Test fun canzeFilesContainDangerousRequestsAndTheLoaderDropsThem() {
        val all = File("src/main/assets/ZOE_Ph2").listFiles { f -> f.name.endsWith("_Fields.csv") }!!
            .flatMap { it.readLines() }.filter { !it.startsWith("#") }.mapNotNull { it.split(',').getOrNull(8)?.trim()?.uppercase() }
        assertTrue("CanZE files are expected to contain ClearDTC", all.any { it.startsWith("14") })
        assertTrue(testDefs.fields.isNotEmpty())
        for (f in testDefs.fields) assertNull(f.request, ReadOnlyGuard.checkUds(f.request, def.copy(s1003 = false)))
        val queued = testDefs.byRequest.keys.map { it.second }
        assertTrue(queued.none { it.startsWith("14") || it.startsWith("10") || it.startsWith("3E") || it.startsWith("2E") || it.startsWith("31") })
    }

    @Test fun elmRefusesBlockedPayloadWithoutWriting() {
        val car = FakeCar(testDefs)
        val elm = Elm327(car, def)
        elm.init()
        val before = car.written.size
        val r = elm.request(testDefs.ecu("LBC"), "14FFFFFF")
        assertTrue(r is Reply.Blocked)
        assertEquals(before, car.written.size)
    }
}

class SessionFilesTest {
    @org.junit.Test fun olderThanUsesSessionStartAndKeepsActiveFile() {
        val dir = kotlin.io.path.createTempDirectory().toFile()
        val old = java.io.File(dir, "zoe_20250101_080000.ndjson").apply { writeText("x") }
        val recent = java.io.File(dir, "zoe_20261130_080000.ndjson").apply { writeText("x") }
        val activeOld = java.io.File(dir, "zoe_20240101_080000.ndjson").apply { writeText("x") }
        val now = SessionFiles.startOf(java.io.File("zoe_20261201_120000.ndjson"))
        val sel = SessionFiles.olderThan(listOf(old, recent, activeOld), 90, now, activeOld)
        org.junit.Assert.assertEquals(listOf(old), sel)
        org.junit.Assert.assertEquals(1, SessionFiles.delete(listOf(old, activeOld), activeOld))
        org.junit.Assert.assertTrue(!old.exists() && activeOld.exists() && recent.exists())
    }

    @org.junit.Test fun lastLineReadsEndRecordLongerThanOneChunk() {
        val f = kotlin.io.path.createTempFile().toFile()
        val end = "{\"t\":\"end\",\"errors\":\"" + "x".repeat(50_000) + "\"}"
        f.writeText("{\"t\":\"header\"}\n" + end + "\n")
        org.junit.Assert.assertEquals(end, SessionFiles.lastLine(f))
        f.writeText(end)   // no newline at all
        org.junit.Assert.assertEquals(end, SessionFiles.lastLine(f))
    }
}
