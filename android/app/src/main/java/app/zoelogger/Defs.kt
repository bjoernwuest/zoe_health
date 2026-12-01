package app.zoelogger

import java.io.InputStream

data class Ecu(
    val name: String, val mnemonic: String, val fromId: Int, val toId: Int,
    val dtcResponse: String,   // e.g. "5902ff"
    val sessionReq: String,    // "1003" or "10C0", from CanZE's start-diag response column
) {
    val extended get() = fromId >= 0x1000
    val fromHex get() = if (extended) "%08x".format(fromId) else "%03x".format(fromId)
    val toHex get() = if (extended) "%08x".format(toId) else "%03x".format(toId)
}

data class Field(
    val ecu: Ecu, val from: Int, val to: Int, val resolution: Double, val offset: Long,
    val decimals: Int, val unit: String, val request: String, val response: String,
    val options: Int, val name: String, val list: String,
) {
    /** Unique, stable key: CanZE-style SID "<fromId>.<responseId>.<startBit>". */
    val key get() = "${ecu.fromHex}.${response.lowercase()}.$from"
    private val type get() = options and 0x700

    /** Decodes this field from a full UDS response hex string; null if unavailable. */
    fun decode(hex: String): Any? {
        val bits = StringBuilder(hex.length * 4)
        for (i in 0 until hex.length / 2) {
            val b = hex.substring(i * 2, i * 2 + 2).toInt(16)
            bits.append(Integer.toBinaryString(b or 0x100).substring(1))
        }
        if (bits.length <= to) return null
        val s = bits.substring(from, to + 1)
        if (type == 0x200 || type == 0x400) {
            val out = StringBuilder()
            var i = 0
            while (i + 8 <= s.length) {
                val b = s.substring(i, i + 8).toInt(2)
                if (type == 0x200) out.append(b.toChar()) else out.append("%02X".format(b))
                i += 8
            }
            return out.toString().trimEnd('\u0000', ' ')
        }
        if (s.length > 4 && !s.contains('0')) return null   // all ones = "not available" (CanZE convention)
        var raw = java.lang.Long.parseLong(s, 2)
        if (type == 0x100 && s[0] == '1') raw -= (1L shl s.length)
        val v = (raw - offset) * resolution
        return Math.round(v * 1e6) / 1e6
    }
}

/** CanZE ZOE_Ph2 definitions. [open] returns an asset by name, or null if absent. */
class Defs(open: (String) -> InputStream?) {
    val ecus: List<Ecu>
    val fields: List<Field>
    /** fields grouped by (ecu fromId, request upper-case) */
    val byRequest: Map<Pair<Int, String>, List<Field>>
    private val dtcText = HashMap<String, Map<String, String>>()
    private val testText = HashMap<String, Map<String, String>>()
    private val opener = open
    private val dash = HashSet<String>()
    /** Requests used by CanZE's own screens (_Fields.csv): the quick snapshot set. */
    val dashboardRequests: List<Pair<Int, String>>

    init {
        val es = ArrayList<Ecu>()
        lines(open("_Ecus.csv")).forEach { t ->
            if (t.size < 10 || t[2].trim() == "V") return@forEach
            val from = t[3].trim().toIntOrNull(16) ?: return@forEach
            val to = t[4].trim().toIntOrNull(16) ?: return@forEach
            if (from in 0x800..0x8ff) return@forEach
            val sess = t[8].trim().lowercase()
            es += Ecu(t[0].trim(), t[5].trim(), from, to, t[7].trim().lowercase(),
                if (sess.startsWith("50")) "10" + sess.substring(2).uppercase() else "")
        }
        ecus = es
        val byFrom = es.associateBy { it.fromId }
        val fs = ArrayList<Field>()
        val files = listOf("_Fields.csv") + es.map { "${it.mnemonic}_Fields.csv" }
        for (f in files) lines(open(f)).forEach { t ->
            if (f == "_Fields.csv" && t.size > 8) dash += t[1].trim().lowercase() + "|" + t[8].trim().uppercase()
            if (t.size < 11) return@forEach
            try {
                val ecu = byFrom[t[1].trim().toInt(16)] ?: return@forEach
                val req = t[8].trim().uppercase()
                val opts = t[10].trim().toInt(16)
                if (opts and 0x10 == 0) return@forEach                // not a ZE50 field
                if (req.isEmpty() || req == "999999") return@forEach  // free frames: blocked by the ZE50 gateway
                fs += Field(ecu, t[2].trim().toInt(), t[3].trim().toInt(), t[4].trim().toDouble(),
                    t[5].trim().toDouble().toLong(), t[6].trim().toIntOrNull() ?: 0, t[7].trim(), req,
                    t[9].trim().lowercase(), opts, t.getOrElse(11) { "" }.trim(), t.getOrElse(12) { "" }.trim())
            } catch (_: NumberFormatException) { }
        }
        // keep only requests the read-only policy could ever allow (with all switches on)
        val all = ReadOnlyGuard.Policy(true, true, true, true, true)
        fields = fs.filter { ReadOnlyGuard.checkUds(it.request, all) == null && !it.request.startsWith("10") && !it.request.startsWith("3E") }
            .distinctBy { it.key + "|" + it.request + "|" + it.to }
        byRequest = fields.groupBy { it.ecu.fromId to it.request }
        dashboardRequests = byRequest.keys.filter { (id, req) -> "%x|%s".format(id, req) in dash }
    }

    fun ecu(mnemonic: String) = ecus.first { it.mnemonic == mnemonic }

    /** Text for a DTC code (4 hex) and failure type (2 hex) of an ECU. */
    fun dtc(ecu: Ecu, code: String, ft: String): Pair<String, String> {
        val d = dtcText.getOrPut(ecu.mnemonic) { map(opener("${ecu.mnemonic}_Dtcs.csv")) }
        val t = testText.getOrPut(ecu.mnemonic) { map(opener("${ecu.mnemonic}_Tests.csv")) }
        return (d[code.uppercase()] ?: "") to (t[ft.uppercase()] ?: "")
    }

    private fun map(s: InputStream?) = lines(s).filter { it.size >= 2 }.associate { it[0].trim().uppercase() to it.drop(1).joinToString(",").trim() }

    private fun lines(s: InputStream?): List<List<String>> =
        s?.bufferedReader(Charsets.UTF_8)?.use { r ->
            r.readLines().map { it.substringBefore('#') }.filter { it.isNotBlank() }.map { it.split(',') }
        } ?: emptyList()
}
