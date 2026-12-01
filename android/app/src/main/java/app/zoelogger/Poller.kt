package app.zoelogger

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

data class Loc(val ts: Long, val lat: Double, val lon: Double, val alt: Double?, val spd: Float?, val brg: Float?, val acc: Float?)

/**
 * Session logic. Idle: only asks the dongle for the 12V voltage (no CAN traffic, so the car is
 * never woken up). When the DC-DC converter charges the 12V battery (car on or charging) a session
 * starts and the ECUs are polled in tiers:
 *  - core fields every cycle (energy, consumers, temperatures, SOC),
 *  - cell voltages/temperatures/SOH every [Config.cellsEveryMs],
 *  - the CanZE dashboard set every [Config.dashEveryMs], and at session start and end with DTCs,
 *  - while charging, every field CanZE knows on every ECU every [Config.fullEveryMs].
 * Background tiers run [Config.bgPerCycle] requests per cycle, so core sampling never stalls.
 */
class Poller(
    private val elm: Elm327,
    private val defs: Defs,
    private val dir: File,
    private val gps: () -> Loc?,
    private val cfg: Config = Config(),
    private val status: (String) -> Unit = {},
    private val clock: () -> Long = System::currentTimeMillis,
    private val sleep: (Long) -> Unit = { Thread.sleep(it) },
) {
    data class Config(
        val awakeVolts: Double = 13.0,
        val idleCheckMs: Long = 30_000,
        val cellsEveryMs: Long = 60_000,
        val dashEveryMs: Long = 10 * 60_000,
        val fullEveryMs: Long = 4 * 3600_000,
        val bgPerCycle: Int = 12,
        val minCycleMs: Long = 2_000,
    )

    @Volatile var running = true

    val core: List<Pair<Int, String>> = CORE.mapNotNull { (m, r) -> defs.ecus.firstOrNull { it.mnemonic == m }?.let { it.fromId to r } }
        .filter { defs.byRequest.containsKey(it) }
    val cells: List<Pair<Int, String>> = defs.ecu("LBC").fromId.let { lbc ->
        defs.byRequest.keys.filter { (id, r) -> id == lbc && (r in "229021".."229083" || r in "229131".."22913C" || r == "229003" || r == "2107") }
    }

    fun run() {
        while (running) {
            // an IOException (connection lost) propagates: the service reconnects
            if (!elm.initialized && !elm.init()) { status("Dongle not answering, retrying"); sleep(5_000); continue }
            val v = elm.voltage()
            if (v == null) { elm.init(); sleep(5_000); continue }
            if (v >= cfg.awakeVolts) session() else { status("Car asleep (12V = $v V), waiting"); sleep(cfg.idleCheckMs) }
        }
    }

    // ---- one session ----------------------------------------------------------------------

    private lateinit var out: SessionWriter
    private val errors = HashMap<String, Int>()
    private var pending = JSONObject()
    private var pendingRaw = JSONObject()

    fun session() {
        val start = clock()
        val name = "zoe_" + SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(start)) + ".ndjson"
        out = SessionWriter(File(dir, name))
        activeFile = out.file
        errors.clear()
        status("Session started: $name")
        out.write(JSONObject().put("t", "header").put("v", 1).put("app", "zoe-logger 0.1").put("car", "ZOE_Ph2")
            .put("ts", start).put("policy", JSONObject(elm.policy.toMap())).put("cfg", JSONObject()
                .put("awakeVolts", cfg.awakeVolts).put("cellsEveryMs", cfg.cellsEveryMs).put("dashEveryMs", cfg.dashEveryMs).put("fullEveryMs", cfg.fullEveryMs)))

        val first = HashMap<String, Any?>()
        val last = HashMap<String, Any?>()
        var plugged = false
        var reason = "car off"
        try {
            snapshot("start")
            var lastCells = 0L; var lastDash = clock(); var lastFull = 0L
            // background tiers in priority order; a tier is re-queued only after it finished
            val queues = linkedMapOf("cells" to ArrayDeque<Pair<Int, String>>(), "dashboard" to ArrayDeque(), "full" to ArrayDeque())
            var failCycles = 0; var lowVolt = 0; var lastGps = 0L

            while (running) {
                val cycleStart = clock()
                var ok = 0
                for (k in core) if (ask(k, raw = false)) ok++
                pending.keys().forEach { key -> if (key !in first) first[key] = pending.opt(key); last[key] = pending.opt(key) }
                if (pending.optDouble(PLUG_KEY, 0.0) == 1.0) plugged = true
                val charging = pending.optDouble(PLUG_KEY, 0.0) == 1.0

                fun enqueue(tag: String, items: List<Pair<Int, String>>) {
                    queues[tag]!!.addAll(items)
                    out.write(JSONObject().put("t", "sweep").put("ts", clock()).put("kind", tag).put("phase", "begin").put("n", items.size))
                }
                val now = clock()
                if (now - lastCells >= cfg.cellsEveryMs && queues["cells"]!!.isEmpty()) { lastCells = now; enqueue("cells", cells) }
                if (now - lastDash >= cfg.dashEveryMs && queues["dashboard"]!!.isEmpty()) { lastDash = now; enqueue("dashboard", defs.dashboardRequests) }
                if (charging && now - lastFull >= cfg.fullEveryMs && queues["full"]!!.isEmpty()) { lastFull = now; enqueue("full", defs.byRequest.keys.toList()) }

                // while charging, core values change slowly: give the sweeps more time
                repeat(if (charging) cfg.bgPerCycle * 3 else cfg.bgPerCycle) {
                    val (tag, q) = queues.entries.firstOrNull { it.value.isNotEmpty() } ?: return@repeat
                    ask(q.removeFirst(), raw = true)
                    if (q.isEmpty()) out.write(JSONObject().put("t", "sweep").put("ts", clock()).put("kind", tag).put("phase", "end"))
                }
                flushSample()

                gps()?.takeIf { it.ts != lastGps }?.let { lastGps = it.ts; writeGps(it) }

                failCycles = if (ok == 0) failCycles + 1 else 0
                if (failCycles >= 3) { reason = "ECUs stopped answering"; break }
                val v = elm.voltage()
                lowVolt = if (v != null && v < cfg.awakeVolts) lowVolt + 1 else 0
                if (lowVolt >= 2) { snapshot("end"); reason = "12V dropped (car off)"; break }
                out.flush()
                status("Logging${if (charging) " (charging)" else ""}: $name, ${core.size} core fields, queue ${queues.values.sumOf { it.size }}")
                val spent = clock() - cycleStart
                if (spent < cfg.minCycleMs) sleep(cfg.minCycleMs - spent)
            }
            if (!running) reason = "logger stopped"
        } catch (e: Exception) {
            reason = "error: ${e.message}"
            throw e
        } finally {
            val sum = JSONObject().put("durationS", (clock() - start) / 1000).put("plugged", plugged)
            fun d(k: String, m: Map<String, Any?>) = (m[k] as? Number)?.toDouble()
            val km = d(ODO_KEY, last)?.let { l -> d(ODO_KEY, first)?.let { l - it } }
            km?.let { sum.put("km", it) }
            d(SOC_KEY, first)?.let { sum.put("socStart", it) }
            d(SOC_KEY, last)?.let { sum.put("socEnd", it) }
            d(ODO_KEY, last)?.let { sum.put("odometer", it) }
            sum.put("kind", when { plugged -> "charge"; (km ?: 0.0) > 0.2 -> "drive"; else -> "idle" })
            out.write(JSONObject().put("t", "end").put("ts", clock()).put("reason", reason).put("summary", sum)
                .put("errors", JSONObject(errors as Map<*, *>)))
            out.close()
            activeFile = null
            status("Session closed: $reason")
        }
    }

    /** Blocking snapshot: CanZE dashboard set plus DTCs of every ECU. */
    private fun snapshot(phase: String) {
        val t0 = clock()
        out.write(JSONObject().put("t", "sweep").put("ts", t0).put("kind", "snapshot").put("phase", "begin").put("at", phase))
        var n = 0
        for (k in defs.dashboardRequests) {
            if (!running) break
            ask(k, raw = true)
            if (++n % 20 == 0) flushSample()
        }
        flushSample()
        for (ecu in defs.ecus) if (running && ecu.dtcResponse.isNotEmpty()) readDtcs(ecu)
        out.write(JSONObject().put("t", "sweep").put("ts", clock()).put("kind", "snapshot").put("phase", "end").put("at", phase).put("ms", clock() - t0))
        out.flush()
    }

    private fun readDtcs(ecu: Ecu) {
        val r = askEcu(ecu, DTC_REQ)
        if (r !is Reply.Ok) return noteError(ecu, DTC_REQ, r)
        val hex = r.hex
        val codes = JSONArray()
        var i = 6
        while (i + 8 <= hex.length) {
            val code = hex.substring(i, i + 4); val ft = hex.substring(i + 4, i + 6); val st = hex.substring(i + 6, i + 8)
            val (text, ftText) = defs.dtc(ecu, code, ft)
            codes.put(JSONObject().put("code", code.uppercase()).put("ft", ft.uppercase()).put("status", st.uppercase()).put("text", text).put("ftText", ftText))
            i += 8
        }
        out.write(JSONObject().put("t", "dtc").put("ts", clock()).put("ecu", ecu.mnemonic).put("raw", hex).put("codes", codes))
    }

    /** Sends a request, opening a volatile session and retrying once if the ECU asks for one (and settings allow). */
    private fun askEcu(ecu: Ecu, req: String): Reply {
        var r = elm.request(ecu, req)
        if (r is Reply.Nrc && r.code in setOf("7f", "22", "7e") && ecu.sessionReq.isNotEmpty()) {
            val s = elm.request(ecu, ecu.sessionReq)
            if (s is Reply.Ok) r = elm.request(ecu, req) else noteError(ecu, ecu.sessionReq, s)
        }
        return r
    }

    /** Queries one request and puts every field decoded from it into the pending sample. */
    private fun ask(k: Pair<Int, String>, raw: Boolean): Boolean {
        val fields = defs.byRequest[k] ?: return false
        val ecu = fields[0].ecu
        val r = askEcu(ecu, k.second)
        if (r !is Reply.Ok) { noteError(ecu, k.second, r); return false }
        if (raw) pendingRaw.put(ecu.fromHex + "." + k.second, r.hex)
        for (f in fields) {
            if (!r.hex.startsWith(f.response.take(r.hex.length))) continue
            val v = f.decode(r.hex) ?: continue
            out.define(f)
            pending.put(f.key, v)
        }
        return true
    }

    private fun flushSample() {
        if (pending.length() == 0 && pendingRaw.length() == 0) return
        val o = JSONObject().put("t", "s").put("ts", clock()).put("v", pending)
        if (pendingRaw.length() > 0) o.put("raw", pendingRaw)
        out.write(o)
        pending = JSONObject(); pendingRaw = JSONObject()
    }

    private fun noteError(ecu: Ecu, req: String, r: Reply) {
        val kind = when (r) {
            is Reply.Nrc -> "nrc_" + r.code
            is Reply.Blocked -> "blocked"
            is Reply.Err -> "err_" + r.msg.take(24).replace(Regex("[^A-Za-z0-9]"), "")
            is Reply.Ok -> return
        }
        val key = "${ecu.mnemonic}|$req|$kind"
        val n = (errors[key] ?: 0) + 1
        errors[key] = n
        if (n == 1) out.write(JSONObject().put("t", "err").put("ts", clock()).put("ecu", ecu.mnemonic).put("req", req).put("kind", kind)
            .put("detail", when (r) { is Reply.Nrc -> NRC_TEXT[r.code] ?: "NRC ${r.code}"; is Reply.Blocked -> r.reason; is Reply.Err -> r.msg; else -> "" }))
    }

    private fun writeGps(l: Loc) {
        val o = JSONObject().put("t", "gps").put("ts", l.ts).put("lat", l.lat).put("lon", l.lon)
        l.alt?.let { o.put("alt", it) }; l.spd?.let { o.put("spd", it.toDouble()) }
        l.brg?.let { o.put("brg", it.toDouble()) }; l.acc?.let { o.put("acc", it.toDouble()) }
        out.write(o)
    }

    companion object {
        /** File of the session being written right now (the app must not delete it). */
        @Volatile var activeFile: File? = null

        const val DTC_REQ = "19023B"   // same status mask CanZE uses
        const val PLUG_KEY = "18daf1da.622b85.31"
        const val ODO_KEY = "18daf1da.622006.24"
        const val SOC_KEY = "18daf1db.629002.24"

        /** Fields for diagnosing range: energy flow, every consumer, temperatures, battery state. */
        val CORE = listOf(
            // EVC: drive, HV battery current, 12V/DC-DC, heater PTC, consumers, counters
            "EVC-HCM-VCM" to "222003", "EVC-HCM-VCM" to "2221CC", "EVC-HCM-VCM" to "222005", "EVC-HCM-VCM" to "2221DF",
            "EVC-HCM-VCM" to "2229FA", "EVC-HCM-VCM" to "222B79", "EVC-HCM-VCM" to "222191", "EVC-HCM-VCM" to "222A09",
            "EVC-HCM-VCM" to "2220DE", "EVC-HCM-VCM" to "222B85", "EVC-HCM-VCM" to "2233DD", "EVC-HCM-VCM" to "2233DE",
            "EVC-HCM-VCM" to "222006", "EVC-HCM-VCM" to "222243", "EVC-HCM-VCM" to "22202E", "EVC-HCM-VCM" to "223064",
            "EVC-HCM-VCM" to "222219", "EVC-HCM-VCM" to "22221F",
            // LBC: SOC, voltage, temperature, available energy, power limit
            // 925D: LBC current, positive = charging (same scaling as OVMS, which inverts it to discharge-positive)
            "LBC" to "229002", "LBC" to "229001", "LBC" to "22925D", "LBC" to "229005", "LBC" to "229012", "LBC" to "2291C8", "LBC" to "229018",
            // HVAC: heat pump vs PTC heater, compressor, modes, temperatures
            "HVAC" to "2243D8", "HVAC" to "224436", "HVAC" to "224435", "HVAC" to "224402", "HVAC" to "224409",
            "HVAC" to "224405", "HVAC" to "224347", "HVAC" to "224009", "HVAC" to "224257", "HVAC" to "224263",
            "HVAC" to "224432", "HVAC" to "22441C",
            // Charger: mains power
            "BCB-OBC" to "22504A",
        )

        val NRC_TEXT = mapOf(
            "10" to "generalReject", "11" to "serviceNotSupported", "12" to "subFunctionNotSupported",
            "13" to "incorrectMessageLength", "22" to "conditionsNotCorrect", "31" to "requestOutOfRange",
            "33" to "securityAccessDenied", "7e" to "subFunctionNotSupportedInActiveSession",
            "7f" to "serviceNotSupportedInActiveSession",
        )
    }
}
