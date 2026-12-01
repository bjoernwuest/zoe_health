package app.zoelogger

/** Byte pipe to the dongle (Bluetooth socket on the phone, a fake in tests). */
interface Link {
    fun write(s: String)
    /** Reads until the ELM prompt '>' or the timeout; returns what arrived (without '>'). */
    fun readUntilPrompt(timeoutMs: Long): String
    /** Discards anything pending. */
    fun drain()
}

sealed class Reply {
    data class Ok(val hex: String) : Reply()                 // full UDS response, e.g. "629002..."
    data class Nrc(val service: String, val code: String) : Reply()
    data class Err(val msg: String) : Reply()                 // NO DATA, CAN ERROR, timeout, ...
    data class Blocked(val reason: String) : Reply()          // refused by ReadOnlyGuard, never sent
}

/**
 * ELM327 driver for the KONNWEI KW902, following CanZE's proven setup (ATCAF0 + manual ISO-TP,
 * dongle-side flow control). Ported from CanZE ELM327.java (GPL-3.0).
 */
class Elm327(private val link: Link, @Volatile var policy: ReadOnlyGuard.Policy) {

    private var lastFromId = -1
    var initialized = false
        private set

    /** The only method that writes to the dongle. */
    private fun send(line: String, timeoutMs: Long = 1000): String {
        ReadOnlyGuard.checkLine(line, policy)?.let { throw SecurityException(it) }
        link.drain()
        link.write(line + "\r")
        return link.readUntilPrompt(timeoutMs)
    }

    private fun at(cmd: String, timeoutMs: Long = 1000): String = send(cmd, timeoutMs)

    fun init(): Boolean {
        initialized = false
        lastFromId = -1
        val ver = at("atws", 2000)
        if (!ver.uppercase().contains("ELM")) return false
        for (c in listOf("ate0", "ats0", "ath0", "atl0", "atal", "atcaf0", "atfcsh77b", "atfcsd300000", "atfcsm1", "atsp6")) {
            if (!at(c).uppercase().contains("OK")) return false
        }
        initialized = true
        return true
    }

    /** 12V supply voltage measured by the dongle itself. Causes no CAN traffic. */
    fun voltage(): Double? =
        Regex("([0-9]+\\.[0-9]+)\\s*V", RegexOption.IGNORE_CASE).find(at("atrv"))?.groupValues?.get(1)?.toDoubleOrNull()

    fun request(ecu: Ecu, payload: String): Reply {
        ReadOnlyGuard.checkUds(payload, policy)?.let { return Reply.Blocked(it) }
        if (!initialized) return Reply.Err("not initialized")
        try {
            if (lastFromId != ecu.fromId) {
                if (ecu.extended) {
                    if (lastFromId !in 0x1000..Int.MAX_VALUE) {
                        if (!at("atsp7").contains("OK")) return Reply.Err("atsp7")
                    }
                    if (!at("atcp" + ecu.toHex.substring(0, 2)).contains("OK")) return Reply.Err("atcp")
                    if (!at("atsh" + ecu.toHex.substring(2)).contains("OK")) return Reply.Err("atsh")
                } else {
                    if (lastFromId == -1 || lastFromId >= 0x1000) {
                        if (!at("atsp6").contains("OK")) return Reply.Err("atsp6")
                    }
                    if (!at("atsh" + ecu.toHex).contains("OK")) return Reply.Err("atsh")
                }
                if (!at("atcra" + ecu.fromHex).contains("OK")) return Reply.Err("atcra")
                if (!at("atfcsh" + ecu.toHex).contains("OK")) return Reply.Err("atfcsh")
                lastFromId = ecu.fromId
            }
            val raw = send("0" + (payload.length / 2) + payload.uppercase(), 3000)
            return parse(raw, payload)
        } catch (e: SecurityException) {
            return Reply.Blocked(e.message ?: "blocked")
        } catch (e: java.io.IOException) {
            initialized = false
            throw e
        } catch (e: Exception) {
            lastFromId = -1
            return Reply.Err("io: ${e.message}")
        }
    }

    companion object {
        /** Reassembles the ISO-TP frames printed by the ELM (ATCAF0, ATS0, ATH0). */
        fun parse(raw: String, payload: String): Reply {
            val lines = raw.split('\r', '\n').map { it.trim().replace(" ", "") }
                .filter { it.isNotEmpty() && !it.startsWith("SEARCHING") && it != ">" }
            if (lines.isEmpty()) return Reply.Err("empty")
            val known = listOf("NODATA", "CANERROR", "?", "STOPPED", "BUFFERFULL", "UNABLETOCONNECT", "BUSINIT", "ERROR")
            lines.firstOrNull { l -> known.any { l.uppercase().startsWith(it) } }?.let { return Reply.Err(it) }

            var i = 0
            while (i < lines.size) {
                val l = lines[i].lowercase()
                val data: String
                when (l[0]) {
                    '0' -> {
                        val len = l.substring(1, 2).toIntOrNull(16) ?: return Reply.Err("bad SF: $l")
                        data = l.substring(2).take(len * 2)
                        i++
                    }
                    '1' -> {
                        val len = l.substring(1, 4).toIntOrNull(16) ?: return Reply.Err("bad FF: $l")
                        val sb = StringBuilder(l.substring(4))
                        var seq = 1
                        i++
                        while (sb.length < len * 2 && i < lines.size) {
                            val cf = lines[i].lowercase()
                            if (cf.length < 2 || cf[0] != '2' || cf[1].digitToInt(16) != seq) return Reply.Err("ISO-TP out of sequence: $cf")
                            sb.append(cf.substring(2))
                            seq = (seq + 1) and 0xF
                            i++
                        }
                        if (sb.length < len * 2) return Reply.Err("ISO-TP incomplete ${sb.length / 2}/$len")
                        data = sb.substring(0, len * 2)
                    }
                    else -> return Reply.Err("unexpected frame: $l")
                }
                if (data.startsWith("7f") && data.length >= 6) {
                    val nrc = data.substring(4, 6)
                    if (nrc == "78") continue   // response pending: the real answer follows
                    return Reply.Nrc(data.substring(2, 4), nrc)
                }
                val expect = "%02x".format(payload.substring(0, 2).toInt(16) + 0x40)
                if (!data.startsWith(expect)) return Reply.Err("unexpected response $data")
                return Reply.Ok(data)
            }
            return Reply.Err("response pending, no final answer")
        }
    }
}
