package app.zoelogger

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DecodeTest {
    @Test fun parsesSingleMultiFrameAndNrc() {
        assertEquals(Reply.Ok("6290021388"), Elm327.parse("056290021388\r", "229002"))
        val mf = "100A629021AABB\r21CCDDEEFF0011\r"
        assertEquals(Reply.Ok("629021aabbccddeeff00"), Elm327.parse(mf, "229021"))
        assertEquals(Reply.Nrc("22", "31"), Elm327.parse("037F2231\r", "229999"))
        assertEquals(Reply.Ok("6290021388"), Elm327.parse("037F2278\r056290021388\r", "229002"))
        assertTrue(Elm327.parse("NO DATA\r", "229002") is Reply.Err)
        assertTrue(Elm327.parse("100A629021AABB\r23CCDDEEFF0011\r", "229021") is Reply.Err)
    }

    @Test fun decodesCanzeFields() {
        val soc = testDefs.byRequest[testDefs.ecu("LBC").fromId to "229002"]!!.first()
        assertEquals(50.0, soc.decode("6290021388") as Double, 1e-9)
        val amb = testDefs.byRequest[testDefs.ecu("EVC-HCM-VCM").fromId to "2220DE"]!!.first()  // .1 °C, offset 2730
        assertEquals(5.0, amb.decode("6220DE0ADC") as Double, 1e-9)
        val cur = testDefs.byRequest[testDefs.ecu("EVC-HCM-VCM").fromId to "2221CC"]!!.first()  // .25 A, offset 2000
        assertEquals(-50.0, cur.decode("6221CC0708") as Double, 1e-9)
        assertEquals(null, soc.decode("629002FFFF"))   // all ones = not available
    }

    @Test fun coreRequestsExistInCanzeDefinitions() {
        val p = Poller(Elm327(FakeCar(testDefs), ReadOnlyGuard.Policy()), testDefs, kotlin.io.path.createTempDirectory().toFile(), { null })
        assertEquals(Poller.CORE.size, p.core.size)   // incl. LBC 925D current
        assertEquals(96 + 12 + 2 + 3, p.cells.size)   // + 3 "DIDs supported" bitmaps (229040/60/80)
        assertTrue(testDefs.dashboardRequests.size > 100)
        for (k in listOf(Poller.PLUG_KEY, Poller.ODO_KEY, Poller.SOC_KEY))
            assertTrue(k, testDefs.fields.any { it.key == k })
    }
}
