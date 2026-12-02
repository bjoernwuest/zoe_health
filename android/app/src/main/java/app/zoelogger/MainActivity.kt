package app.zoelogger

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.Button
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/** Main screen: one big start/stop toggle, status, and buttons to the Share, Delete and Settings screens. */
class MainActivity : Activity() {

    private lateinit var toggle: Button
    private lateinit var statusView: TextView
    private val ui = Handler(Looper.getMainLooper())

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val perms = mutableListOf(Manifest.permission.BLUETOOTH_CONNECT, Manifest.permission.ACCESS_FINE_LOCATION)
        if (android.os.Build.VERSION.SDK_INT >= 33) perms += Manifest.permission.POST_NOTIFICATIONS
        val missing = perms.filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
        if (missing.isNotEmpty()) requestPermissions(missing.toTypedArray(), 1)

        val dp = resources.displayMetrics.density
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding((24 * dp).toInt(), 0, (24 * dp).toInt(), 0) }
        toggle = Button(this).apply {
            textSize = 26f
            setOnClickListener {
                val i = Intent(context, LoggerService::class.java)
                if (LoggerService.running) stopService(i) else startForegroundService(i)
                ui.postDelayed({ refresh() }, 300)
            }
        }
        col.addView(toggle, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (160 * dp).toInt()))
        statusView = TextView(this).apply { gravity = Gravity.CENTER; setPadding(0, (16 * dp).toInt(), 0, (32 * dp).toInt()) }
        col.addView(statusView)

        val row = LinearLayout(this).apply { gravity = Gravity.CENTER }
        fun icon(res: Int, label: String, open: () -> Intent) = row.addView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL; gravity = Gravity.CENTER; setPadding((16 * dp).toInt(), 0, (16 * dp).toInt(), 0)
            addView(ImageButton(context).apply {
                setImageResource(res); contentDescription = label; scaleType = ImageView.ScaleType.FIT_CENTER
                setOnClickListener { startActivity(open()) }
            }, LinearLayout.LayoutParams((64 * dp).toInt(), (64 * dp).toInt()))
            addView(TextView(context).apply { text = label; gravity = Gravity.CENTER })
        })
        icon(android.R.drawable.ic_menu_share, "Share") { Intent(this, SessionsActivity::class.java).putExtra(SessionsActivity.MODE, SessionsActivity.SHARE) }
        icon(android.R.drawable.ic_menu_delete, "Delete") { Intent(this, SessionsActivity::class.java).putExtra(SessionsActivity.MODE, SessionsActivity.DELETE) }
        icon(android.R.drawable.ic_menu_preferences, "Settings") { Intent(this, SettingsActivity::class.java) }
        col.addView(row)
        setContentView(col)
    }

    private fun refresh() {
        toggle.text = if (LoggerService.running) "■  Stop logging" else "▶  Start logging"
        statusView.text = LoggerService.status
    }

    private val tick = object : Runnable { override fun run() { refresh(); ui.postDelayed(this, 2000) } }
    override fun onResume() { super.onResume(); ui.post(tick) }
    override fun onPause() { ui.removeCallbacks(tick); super.onPause() }
}
