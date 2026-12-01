package app.zoelogger

import java.io.File

/** Assets straight from the source tree (unit tests run with the module dir as cwd). */
val testDefs: Defs by lazy { Defs { n -> File("src/main/assets/ZOE_Ph2/$n").takeIf { it.exists() }?.inputStream() } }

/**
 * Simulated KW902 + ZE50: answers AT commands and ISO-TP requests the way the ELM prints them
 * with ATCAF0/ATS0/ATH0, including multi-frame replies. Records every line written to it.
 */
class FakeCar(private val defs: Defs, var now: Long = 1_764_600_000_000L) : Link {
    val written = ArrayList<String>()
    var volts: (Long) -> Double = { 14.1 }
    var plugged = false
    var nrcFor: (Int, String) -> String? = { _, _ -> null }
    private var header = ""
    private var cp = ""
    private var reply = ""
    private val start = now

    override fun write(s: String) {
        val line = s.trim()
        written += line
        now += 40
        val l = line.lowercase()
        reply = when {
            l == "atws" -> "\rELM327 v1.5\r"
            l == "atrv" -> "%.1fV".format(java.util.Locale.US, volts(now))
            l.startsWith("atcp") -> { cp = l.substring(4); "OK" }
            l.startsWith("atsh") -> { header = l.substring(4); "OK" }
            l.startsWith("at") -> "OK"
            else -> answer(line.substring(2))
        }
    }

    override fun readUntilPrompt(timeoutMs: Long) = reply + "\r"
    override fun drain() {}

    private fun answer(payload: String): String {
        val toId = (if (header.length == 6) cp + header else header).toInt(16)
        val ecu = defs.ecus.firstOrNull { it.toId == toId } ?: return "NO DATA"
        nrcFor(ecu.fromId, payload)?.let { return frames("7f" + payload.take(2) + it) }
        val svc = payload.take(2).uppercase()
        if (svc == "19") return frames("5902ff" + "1b020126")   // one DTC: 1B02, failure type 01, status 26
        if (svc == "10") return frames("50" + payload.substring(2))
        val fields = defs.byRequest[ecu.fromId to payload.uppercase()] ?: return frames("7f" + svc + "31")
        val resp = fields[0].response
        val bytes = (fields.maxOf { it.to } + 8) / 8
        val data = StringBuilder(resp)
        while (data.length < bytes * 2) data.append("%02x".format((data.length * 7) and 0x7f))
        var hex = data.toString()
        fun put(v: Int, nbytes: Int) { hex = resp + "%0${nbytes * 2}x".format(v) + hex.substring(resp.length + nbytes * 2) }
        if (ecu.mnemonic == "LBC" || ecu.mnemonic == "EVC-HCM-VCM") when (payload.uppercase()) {
            "229002" -> put(8000 - ((now - start) / 1000).toInt(), 2)      // SOC 80% falling
            "222006" -> put(126585 + ((now - start) / 60_000).toInt(), 3)  // odometer +1 km/min
            "222B85" -> put(if (plugged) 1 else 0, 1)
        }
        return frames(hex)
    }

    private fun frames(hex: String): String {
        val n = hex.length / 2
        if (n <= 7) return "0%X%s".format(n, hex).uppercase()
        val out = StringBuilder("1%03X%s".format(n, hex.substring(0, 12)).uppercase())
        var i = 12; var seq = 1
        while (i < hex.length) {
            out.append("\r2%X%s".format(seq, hex.substring(i, minOf(i + 14, hex.length)).padEnd(14, 'A')).uppercase())
            i += 14; seq = (seq + 1) and 0xF
        }
        return out.toString()
    }
}
