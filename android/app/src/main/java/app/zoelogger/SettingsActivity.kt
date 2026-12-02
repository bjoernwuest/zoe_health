package app.zoelogger

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.bluetooth.BluetoothManager
import android.content.pm.PackageManager
import android.os.Bundle
import android.text.InputType
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Spinner
import android.widget.TextView

class SettingsActivity : Activity() {

    private lateinit var settings: Settings
    private lateinit var volts: EditText

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        title = "Settings"
        settings = Settings(this)
        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(32, 32, 32, 32) }
        fun header(t: String) = col.addView(TextView(this).apply { text = t; textSize = 18f; setPadding(0, 32, 0, 8) })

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
        volts = EditText(this).apply { setText(settings.awakeVolts.toString()); inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_FLAG_DECIMAL }
        col.addView(volts)
        setContentView(ScrollView(this).apply { addView(col) })
    }

    // saved when leaving the screen, so a value typed without changing focus is not lost
    override fun onPause() {
        volts.text.toString().toDoubleOrNull()?.let { settings.awakeVolts = it.coerceIn(12.0, 15.0) }
        super.onPause()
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
}
