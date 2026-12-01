package app.zoelogger

import android.content.Context

class Settings(ctx: Context) {
    private val p = ctx.getSharedPreferences("settings", Context.MODE_PRIVATE)

    var device: String?
        get() = p.getString("device", null)
        set(v) = p.edit().putString("device", v).apply()

    var awakeVolts: Double
        get() = p.getFloat("awakeVolts", 13.0f).toDouble()
        set(v) = p.edit().putFloat("awakeVolts", v.toFloat()).apply()

    var policy: ReadOnlyGuard.Policy
        get() = ReadOnlyGuard.Policy(
            p.getBoolean("s22", true), p.getBoolean("s21", true), p.getBoolean("s19", true),
            p.getBoolean("s1003", false), p.getBoolean("s10C0", false))
        set(v) = p.edit().putBoolean("s22", v.s22).putBoolean("s21", v.s21).putBoolean("s19", v.s19)
            .putBoolean("s1003", v.s1003).putBoolean("s10C0", v.s10C0).apply()
}
