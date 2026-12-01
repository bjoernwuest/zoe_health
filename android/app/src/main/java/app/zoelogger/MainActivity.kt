package app.zoelogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.app.AlertDialog
import android.bluetooth.BluetoothManager
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.RandomAccessFile
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

class MainActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var statusView: TextView
    private lateinit var sessionsBox: LinearLayout
    private val ui = Handler(Looper.getMainLooper())
    private val checks = LinkedHashMap<File, CheckBox>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        settings = Settings(this)
        val perms = mutableListOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
        if (android.os.Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)
        build()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) = build()

    private fun build() {
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        fun header(t: String) = col.addView(TextView(this).apply { text = t; textSize = 18f; setPadding(0, 32, 0, 8) })

        statusView = TextView(this).apply { text = LoggerService.status }
        col.addView(statusView)
        col.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Start logger"; setOnClickListener { startForegroundService(Intent(context, LoggerService::class.java)) } })
            addView(Button(context).apply { text = "Stop logger"; setOnClickListener { stopService(Intent(context, LoggerService::class.java)) } })
        })

        header("Dongle")
        col.addView(deviceSpinner())

        header("Read-only policy (applies on next connection)")
        col.addView(TextView(this).apply { text = "Writes, clearing fault codes, resets, routines, programming and security access are always blocked." })
        val p = settings.policy
        fun box(label: String, v: Boolean, set: (Boolean) -> ReadOnlyGuard.Policy) = col.addView(CheckBox(this).apply {
            text = label; isChecked = v
            setOnCheckedChangeListener { _, c -> settings.policy = set(c) }
        })
        box("0x22 Read data by identifier", p.s22) { settings.policy.copy(s22 = it) }
        box("0x21 Read data by local identifier", p.s21) { settings.policy.copy(s21 = it) }
        box("0x19 Read fault codes (DTC)", p.s19) { settings.policy.copy(s19 = it) }
        box("0x10 03 Extended session (volatile)", p.s1003) { settings.policy.copy(s1003 = it) }
        box("0x10 C0 Renault session (volatile)", p.s10C0) { settings.policy.copy(s10C0 = it) }

        header("Car awake when dongle 12V ≥ (V)")
        col.addView(EditText(this).apply {
            setText(settings.awakeVolts.toString()); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL
            setOnFocusChangeListener { _, f -> if (!f) text.toString().toDoubleOrNull()?.let { settings.awakeVolts = it.coerceIn(12.0, 15.0) } }
        })

        header("Sessions")
        col.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Share selected"; setOnClickListener { share() } })
            addView(Button(context).apply { text = "None"; setOnClickListener { checks.values.forEach { it.isChecked = false } } })
            addView(Button(context).apply { text = "Refresh"; setOnClickListener { listSessions() } })
        })
        col.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Delete selected"; setOnClickListener { confirmDelete(checks.filter { it.value.isChecked }.keys) } })
            addView(Button(context).apply { text = "Delete all"; setOnClickListener { confirmDelete(checks.keys) } })
        })
        val days = EditText(this).apply { setText("90"); inputType = InputType.TYPE_CLASS_NUMBER; minEms = 3 }
        col.addView(LinearLayout(this).apply {
            addView(Button(context).apply { text = "Delete older than"; setOnClickListener {
                val d = days.text.toString().toIntOrNull()?.takeIf { it >= 0 } ?: return@setOnClickListener
                confirmDelete(SessionFiles.olderThan(checks.keys, d, System.currentTimeMillis(), Poller.activeFile), "older than $d days")
            } })
            addView(days)
            addView(TextView(context).apply { text = "days" })
        })
        sessionsBox = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        col.addView(sessionsBox)
        setContentView(ScrollView(this).apply { addView(col) })
        listSessions()
    }

    @SuppressLint("MissingPermission")
    private fun deviceSpinner(): View {
        if (checkSelfPermission(Manifest.permission.BLUETOOTH_CONNECT) != PackageManager.PERMISSION_GRANTED)
            return TextView(this).apply { text = "Bluetooth permission missing" }
        val devs = getSystemService(BluetoothManager::class.java).adapter?.bondedDevices?.toList().orEmpty()
        if (devs.isEmpty()) return TextView(this).apply { text = "Pair the OBD dongle in Android Bluetooth settings first" }
        return Spinner(this).apply {
            adapter = ArrayAdapter(context, android.R.layout.simple_spinner_dropdown_item, devs.map { "${it.name} (${it.address})" })
            devs.indexOfFirst { it.address == settings.device }.takeIf { it >= 0 }?.let { setSelection(it) }
            onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
                override fun onItemSelected(a: AdapterView<*>?, v: View?, pos: Int, id: Long) { settings.device = devs[pos].address }
                override fun onNothingSelected(a: AdapterView<*>?) {}
            }
        }
    }

    private fun listSessions() {
        sessionsBox.removeAllViews(); checks.clear()
        val fmt = SimpleDateFormat("EEE yyyy-MM-dd HH:mm", Locale.getDefault())
        val files = LoggerService.sessionsDir(this).listFiles { f -> f.name.endsWith(".ndjson") }.orEmpty().sortedByDescending { it.name }
        for (f in files) {
            val s = summary(f)
            val label = buildString {
                append(s.optLong("ts").takeIf { it > 0 }?.let { fmt.format(Date(it)) } ?: f.name)
                append(" · ").append(s.optString("kind", "in progress / incomplete"))
                if (s.has("durationS")) append(" · ${s.getLong("durationS") / 60} min")
                if (s.has("km")) append(" · %.1f km".format(s.getDouble("km")))
                append(" · ${f.length() / 1024} KB")
            }
            val recording = f == Poller.activeFile
            val cb = CheckBox(this).apply { text = if (recording) "● recording now · $label" else label; isEnabled = !recording }
            checks[f] = cb; sessionsBox.addView(cb)
        }
        if (files.isEmpty()) sessionsBox.addView(TextView(this).apply { text = "No sessions yet" })
    }

    /** Start time from the header line, summary from the end line (if the session closed cleanly). */
    private fun summary(f: File): JSONObject = runCatching {
        val o = JSONObject()
        f.bufferedReader().use { r -> r.readLine()?.let { o.put("ts", JSONObject(it).optLong("ts")) } }
        runCatching { RandomAccessFile(f, "r").use { raf ->
            val n = minOf(raf.length(), 8192L)
            raf.seek(raf.length() - n)
            val buf = ByteArray(n.toInt()); raf.readFully(buf)
            val lastLine = String(buf).trimEnd().substringAfterLast('\n')
            val end = JSONObject(lastLine)
            if (end.optString("t") == "end") end.getJSONObject("summary").let { s -> s.keys().forEach { k -> o.put(k, s.get(k)) } }
        } }   // a crashed session has no (or a partial) end line
        o
    }.getOrElse { JSONObject() }

    /** Asks before deleting; the session being recorded is always kept. */
    private fun confirmDelete(selected: Collection<File>, what: String = "") {
        val files = selected.filter { it != Poller.activeFile }
        if (files.isEmpty()) {
            AlertDialog.Builder(this).setMessage("No sessions match.").setPositiveButton("OK", null).show(); return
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

    private val tick = object : Runnable {
        override fun run() { statusView.text = LoggerService.status; ui.postDelayed(this, 2000) }
    }
    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }
}
