package app.zoelogger

import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.os.Bundle
import android.text.InputType
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Session list in one of two modes: share selected sessions, or delete them. */
class SessionsActivity : Activity() {

    companion object {
        const val MODE = "mode"
        const val SHARE = "share"
        const val DELETE = "delete"
    }

    private lateinit var box: LinearLayout
    private val checks = LinkedHashMap<File, CheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val share = intent.getStringExtra(MODE) != DELETE
        title = if (share) "Share sessions" else "Delete sessions"
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        col.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Select all"; setOnClickListener { checks.values.forEach { if (it.isEnabled) it.isChecked = true } } })
            addView(Button(context).apply { text = "Unselect all"; setOnClickListener { checks.values.forEach { it.isChecked = false } } })
        })
        if (share) {
            col.addView(Button(this).apply { text = "Share selected"; setOnClickListener { share() } })
        } else {
            col.addView(Button(this).apply { text = "Delete selected"; setOnClickListener { confirmDelete(checks.filter { it.value.isChecked }.keys) } })
            val days = EditText(this).apply { setText("90"); inputType = InputType.TYPE_CLASS_NUMBER; minEms = 3 }
            col.addView(LinearLayout(this).apply {
                addView(Button(context).apply { text = "Delete older than"; setOnClickListener {
                    val d = days.text.toString().toIntOrNull()?.takeIf { it >= 0 } ?: return@setOnClickListener
                    confirmDelete(SessionFiles.olderThan(checks.keys, d, System.currentTimeMillis(), Poller.activeFile), "older than $d days")
                } })
                addView(days)
                addView(TextView(context).apply { text = "days" })
            })
        }
        box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(box)
        setContentView(ScrollView(this).apply { addView(col) })
    }

    override fun onResume() { super.onResume(); listSessions() }

    private fun listSessions() {
        box.removeAllViews(); checks.clear()
        val fmt = SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.getDefault())
        val files = LoggerService.sessionsDir(this).listFiles { f -> f.name.endsWith(".ndjson") }.orEmpty().sortedByDescending { it.name }
        for (f in files) {
            val s = summary(f)
            val recording = f == Poller.activeFile
            val label = buildString {
                if (recording) append("● recording now · ")
                append(fmt.format(Date(SessionFiles.startOf(f))))
                append(" · ").append(s.optString("kind", if (recording) "…" else "incomplete (no end record)"))
                if (s.has("durationS")) append(" · ${s.getLong("durationS") / 60} min")
                if (s.has("km")) append(" · %.1f km".format(s.getDouble("km")))
                append(" · ${f.length() / 1024} KB")
                if (s.has("reason")) append("\nended: ").append(s.getString("reason"))
            }
            val cb = CheckBox(this).apply { text = label; isEnabled = !recording }
            checks[f] = cb; box.addView(cb)
        }
        if (files.isEmpty()) box.addView(TextView(this).apply { text = "No sessions yet" })
    }

    /** Summary and end reason from the end record (if the session closed cleanly). */
    private fun summary(f: File): JSONObject = runCatching {
        val end = JSONObject(SessionFiles.lastLine(f))
        val o = JSONObject()
        if (end.optString("t") == "end") {
            end.getJSONObject("summary").let { s -> s.keys().forEach { k -> o.put(k, s.get(k)) } }
            o.put("reason", end.optString("reason"))
        }
        o
    }.getOrElse { JSONObject() }   // a crashed session has no (or a partial) end line

    /** Asks before deleting; the session being recorded is always kept. */
    private fun confirmDelete(selected: Collection<File>, what: String = "") {
        val files = selected.filter { it != Poller.activeFile }
        if (files.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No sessions selected.").setPositiveButton("OK", null).show(); return
        }
        val mb = files.sumOf { it.length() } / 1048576.0
        AlertDialog.Builder(this)
            .setTitle("Delete ${files.size} session(s)${if (what.isNotEmpty()) " $what" else ""}?")
            .setMessage("%.1f MB will be deleted from this phone permanently. Copies you already shared are not affected. This cannot be undone.".format(mb))
            .setPositiveButton("Delete") { _, _ -> SessionFiles.delete(files, Poller.activeFile); listSessions() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun share() {
        val sel = checks.filter { it.value.isChecked }.keys
        if (sel.isEmpty()) return
        val dir = File(cacheDir, "share").apply { deleteRecursively(); mkdirs() }
        val zip = File(dir, "zoe_logs_" + SimpleDateFormat("yyyyMMdd_HHmm", Locale.US).format(Date()) + ".zip")
        ZipOutputStream(zip.outputStream()).use { z -> sel.forEach { f -> z.putNextEntry(ZipEntry(f.name)); f.inputStream().use { it.copyTo(z) }; z.closeEntry() } }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", zip)
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "application/zip"; putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, "Zoe logs (${sel.size} sessions)")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Share logs"))
    }
}
