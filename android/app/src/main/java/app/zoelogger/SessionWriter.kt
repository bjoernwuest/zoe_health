package app.zoelogger

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileWriter

/**
 * One session = one NDJSON file (one JSON object per line). Appending line by line means a crash
 * or a dead phone battery loses at most the last record, never the session.
 */
class SessionWriter(val file: File) {
    private val w = FileWriter(file, true).buffered()
    private val defined = HashSet<String>()

    fun write(o: JSONObject) {
        w.write(o.toString()); w.write("\n")
    }

    fun flush() = w.flush()
    fun close() { w.flush(); w.close() }

    /** Writes a field definition the first time the field appears, so each file is self-describing. */
    fun define(f: Field) {
        if (defined.add(f.key)) write(JSONObject().put("t", "def").put("k", f.key).put("ecu", f.ecu.mnemonic)
            .put("name", f.name).put("unit", f.unit).put("req", f.request).apply { if (f.list.isNotEmpty()) put("list", JSONArray(f.list.split(';'))) })
    }
}
