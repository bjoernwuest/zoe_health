package app.zoelogger

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothSocket
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.IBinder
import android.os.Looper
import java.io.File
import java.util.UUID

/** Classic Bluetooth SPP link to the ELM327. */
class BtLink(private val socket: BluetoothSocket) : Link {
    private val inp = socket.inputStream
    private val outp = socket.outputStream

    override fun write(s: String) { outp.write(s.toByteArray(Charsets.US_ASCII)); outp.flush() }

    override fun readUntilPrompt(timeoutMs: Long): String {
        val sb = StringBuilder()
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            if (inp.available() > 0) {
                val c = inp.read()
                if (c < 0) throw java.io.IOException("stream closed")
                if (c.toChar() == '>') return sb.toString()
                sb.append(c.toChar())
            } else Thread.sleep(5)
        }
        return sb.toString()
    }

    override fun drain() { while (inp.available() > 0) inp.read() }
    fun close() = runCatching { socket.close() }
}

/**
 * Foreground service: keeps the Bluetooth connection, polls, writes sessions. Runs until stopped
 * from the app. Reconnects with backoff when the dongle is out of range.
 */
class LoggerService : Service(), LocationListener {

    companion object {
        const val CHANNEL = "logger"
        private val SPP: UUID = UUID.fromString("00001101-0000-1000-8000-00805F9B34FB")
        @Volatile var status: String = "stopped"
        @Volatile var running = false
        fun sessionsDir(ctx: Context) = File(ctx.getExternalFilesDir(null), "sessions").apply { mkdirs() }
    }

    @Volatile private var lastLoc: Loc? = null
    private var worker: Thread? = null
    @Volatile private var poller: Poller? = null
    @Volatile private var link: BtLink? = null
    @Volatile private var stop = false

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("MissingPermission")  // permissions are requested by MainActivity before starting
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (worker != null) return START_STICKY
        running = true
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Logger", NotificationManager.IMPORTANCE_LOW))
        startForeground(1, notification("Starting"),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE or ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
        getSystemService(LocationManager::class.java)
            .requestLocationUpdates(LocationManager.GPS_PROVIDER, 2000L, 0f, this, Looper.getMainLooper())
        stop = false
        worker = Thread { loop() }.apply { name = "zoe-poller"; start() }
        return START_STICKY
    }

    @SuppressLint("MissingPermission")
    private fun loop() {
        val prefs = Settings(this)
        val defs = Defs { name -> runCatching { assets.open("ZOE_Ph2/$name") }.getOrNull() }
        var backoff = 5_000L
        while (!stop) {
            val addr = prefs.device
            val dev = addr?.let { getSystemService(BluetoothManager::class.java).adapter.getRemoteDevice(it) }
            if (dev == null) { setStatus("No dongle selected"); Thread.sleep(5_000); continue }
            try {
                setStatus("Connecting to ${dev.name ?: addr}")
                val sock = dev.createRfcommSocketToServiceRecord(SPP)
                sock.connect()
                val l = BtLink(sock); link = l
                backoff = 5_000L
                val elm = Elm327(l, prefs.policy)
                val p = Poller(elm, defs, sessionsDir(this), { lastLoc },
                    Poller.Config(awakeVolts = prefs.awakeVolts), status = ::setStatus)
                poller = p
                if (stop) p.running = false
                p.run()
            } catch (e: Exception) {
                setStatus("Dongle not reachable (${e.message}), retry in ${backoff / 1000}s")
            } finally {
                link?.close(); link = null; poller = null
            }
            if (!stop) { Thread.sleep(backoff); backoff = (backoff * 2).coerceAtMost(120_000L) }
        }
        setStatus("stopped")
    }

    private fun setStatus(s: String) {
        status = s
        getSystemService(NotificationManager::class.java).notify(1, notification(s))
    }

    private fun notification(text: String): Notification {
        val pi = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL).setContentTitle("Zoe logger").setContentText(text)
            .setSmallIcon(android.R.drawable.stat_sys_data_bluetooth).setContentIntent(pi).setOngoing(true).build()
    }

    override fun onLocationChanged(l: Location) {
        lastLoc = Loc(l.time, l.latitude, l.longitude, if (l.hasAltitude()) l.altitude else null,
            if (l.hasSpeed()) l.speed else null, if (l.hasBearing()) l.bearing else null, if (l.hasAccuracy()) l.accuracy else null)
    }

    override fun onDestroy() {
        stop = true
        running = false
        poller?.running = false        // the current session writes its end record on the way out
        worker?.interrupt()            // wakes it from idle sleeps
        worker?.join(8_000)
        link?.close()                  // unblocks a hanging connect/read
        getSystemService(LocationManager::class.java).removeUpdates(this)
        super.onDestroy()
    }
}
