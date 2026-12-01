package app.zoelogger

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class SessionSimTest {

    private fun run(car: FakeCar, cfg: Poller.Config, outDir: File, gps: () -> Loc? = { null }): List<JSONObject> {
        outDir.deleteRecursively(); outDir.mkdirs()
        val elm = Elm327(car, ReadOnlyGuard.Policy())
        assertTrue(elm.init())
        val p = Poller(elm, testDefs, outDir, gps, cfg, clock = { car.now }, sleep = { car.now += it })
        p.session()
        // every byte that reached the "car" must have passed the read-only gate
        for (l in car.written) assertNull(l, ReadOnlyGuard.checkLine(l, ReadOnlyGuard.Policy()))
        val f = outDir.listFiles()!!.single()
        return f.readLines().map { JSONObject(it) }
    }

    @Test fun driveSessionProducesCompleteLog() {
        val car = FakeCar(testDefs)
        val t0 = car.now
        car.volts = { if (it - t0 < 20 * 60_000) 14.1 else 12.5 }   // 20 min drive, then car off
        val recs = run(car, Poller.Config(), File("build/sim/drive"),
            gps = { Loc(car.now / 2000 * 2000, 48.1 + (car.now - t0) / 1e8, 11.5, 520.0, 13f, 90f, 4f) })
        val types = recs.groupingBy { it.getString("t") }.eachCount()
        assertEquals("header", recs.first().getString("t"))
        assertEquals("end", recs.last().getString("t"))
        assertTrue(types["s"]!! > 50)
        assertTrue(types["def"]!! > 100)
        assertTrue(types["gps"]!! > 50)
        assertTrue(types["dtc"]!! > 10)
        val sum = recs.last().getJSONObject("summary")
        assertEquals("drive", sum.getString("kind"))
        assertTrue(sum.getDouble("km") > 15)
        assertEquals("12V dropped (car off)", recs.last().getString("reason"))
        assertTrue(recs.any { it.optString("t") == "sweep" && it.optString("kind") == "cells" && it.optString("phase") == "end" })
        val dtc = recs.first { it.optString("t") == "dtc" && it.getString("ecu") == "LBC" }
        assertEquals("1B02", dtc.getJSONArray("codes").getJSONObject(0).getString("code"))
        assertEquals("Battery pack voltage", dtc.getJSONArray("codes").getJSONObject(0).getString("text"))
    }

    @Test fun chargingSessionRunsFullSweepAndLogsRefusals() {
        val car = FakeCar(testDefs)
        car.plugged = true
        val t0 = car.now
        car.volts = { if (it - t0 < 6 * 3600_000L) 14.1 else 12.5 }
        // the gateway refuses everything without a session: must be logged, never "fixed" by opening one
        val gw = testDefs.ecu("S-GW3").fromId
        car.nrcFor = { id, _ -> if (id == gw) "7f" else null }
        val recs = run(car, Poller.Config(fullEveryMs = 3 * 3600_000L), File("build/sim/charge"))
        assertEquals("charge", recs.last().getJSONObject("summary").getString("kind"))
        assertTrue(recs.any { it.optString("t") == "sweep" && it.optString("kind") == "full" && it.optString("phase") == "end" })
        val errs = recs.filter { it.optString("t") == "err" && it.getString("ecu") == "S-GW3" }
        assertTrue(errs.any { it.getString("kind") == "nrc_7f" })
        assertTrue(errs.any { it.getString("kind") == "blocked" && it.getString("req") == "1003" })
        assertTrue(car.written.none { it.uppercase() == "021003" })   // session request never sent
    }
}
