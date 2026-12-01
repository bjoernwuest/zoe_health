package app.zoelogger

/**
 * The single gate every byte to the dongle passes through. The app is READ ONLY:
 * anything not explicitly listed here is refused, whatever the settings say.
 *
 * Hard-blocked forever (not even a setting): 0x14 ClearDTC, 0x10 02 programming session,
 * 0x11 ECU reset, 0x2E/0x2F/0x3B writes, 0x31 routines, 0x27 security access, 0x28 comm control,
 * 0x85 DTC setting, 0x34-0x37 downloads, and every other service.
 */
object ReadOnlyGuard {

    /** User-switchable subset. Defaults: plain reads on, volatile diagnostic sessions off. */
    data class Policy(
        val s22: Boolean = true,      // ReadDataByIdentifier
        val s21: Boolean = true,      // ReadDataByLocalIdentifier (KWP2000)
        val s19: Boolean = true,      // ReadDTCInformation, sub-functions 01/02 only
        val s1003: Boolean = false,   // volatile extended diagnostic session
        val s10C0: Boolean = false,   // volatile Renault-specific session used by CanZE
    ) {
        fun toMap() = mapOf("22" to s22, "21" to s21, "19" to s19, "1003" to s1003, "10C0" to s10C0)
    }

    private val HEX = Regex("^([0-9A-F]{2})+$")

    /** @return null if the UDS payload (service byte + data, no ISO-TP PCI) may be sent, else the reason. */
    fun checkUds(payload: String, p: Policy): String? {
        val h = payload.uppercase()
        if (!HEX.matches(h)) return "not hex"
        val n = h.length / 2
        if (n > 7) return "longer than one ISO-TP single frame"
        return when (h.substring(0, 2)) {
            "22" -> when {
                n < 3 || (n - 1) % 2 != 0 -> "malformed 0x22"
                !p.s22 -> "0x22 disabled in settings"
                else -> null
            }
            "21" -> when {
                n != 2 -> "malformed 0x21"
                !p.s21 -> "0x21 disabled in settings"
                else -> null
            }
            "19" -> when {
                n != 3 || h.substring(2, 4) !in setOf("01", "02") -> "0x19 sub-function not allowed"
                !p.s19 -> "0x19 disabled in settings"
                else -> null
            }
            "10" -> when (h) {
                "1003" -> if (p.s1003) null else "session 10 03 disabled in settings"
                "10C0" -> if (p.s10C0) null else "session 10 C0 disabled in settings"
                else -> "session type hard-blocked"
            }
            "3E" -> when {
                h != "3E00" && h != "3E01" -> "malformed 0x3E"
                !(p.s1003 || p.s10C0) -> "tester present only allowed with sessions enabled"
                else -> null
            }
            else -> "service 0x${h.substring(0, 2)} hard-blocked (read-only app)"
        }
    }

    // AT commands only configure the dongle itself, except ATFCSD which sets the ISO-TP flow
    // control frame the dongle answers with, so that one is pinned to "clear to send".
    private val AT_ALLOWED = listOf(
        "z", "ws", "d", "e0", "s0", "h0", "l0", "al", "caf0", "at1", "sp6", "sp7", "rv", "i", "ar",
        "cp[0-9a-f]{2}", "sh[0-9a-f]{3}", "sh[0-9a-f]{6}",
        "cra[0-9a-f]{3}", "cra[0-9a-f]{8}",
        "fcsh[0-9a-f]{3}", "fcsh[0-9a-f]{8}", "fcsd300000", "fcsm1", "st[0-9a-f]{2}",
    ).map { Regex("^at$it$") }

    fun checkAt(cmd: String): String? =
        if (AT_ALLOWED.any { it.matches(cmd.lowercase()) }) null else "AT command not allowlisted: $cmd"

    /**
     * Checks a raw line exactly as it is written to the dongle. With ATCAF0 a non-AT line is put
     * on the CAN bus verbatim, so it must be one ISO-TP single frame wrapping an allowed payload.
     */
    fun checkLine(line: String, p: Policy): String? {
        val l = line.trim()
        if (l.lowercase().startsWith("at")) return checkAt(l)
        val u = l.uppercase()
        if (u.length < 4 || u[0] != '0') return "only ISO-TP single frames may be sent"
        val len = u[1].digitToIntOrNull(16) ?: return "bad PCI"
        val payload = u.substring(2)
        if (payload.length != len * 2) return "PCI length mismatch"
        return checkUds(payload, p)
    }
}
