# Zoe Health Logger

Read-only data logger for a **Renault Zoe Phase 2 (ZE50)** with a **KONNWEI KW902** (ELM327, Bluetooth 3.0) OBD dongle, plus a desktop viewer with an AI assistant. It is built to find out why the range drops below 200 km in the cold: real battery degradation vs. heating (heat pump / PTC), cold-cell limits, a weak cell, or other consumers.

**Download:** [latest release](https://github.com/bjoernwuest/zoe_health/releases/latest) (`zoe-logger-vX.apk` for the phone, `zoe-viewer-vX.html` for the desktop) · **Viewer online:** https://bjoernwuest.github.io/zoe_health/

```
android/   Android logger app (Kotlin, Android 12+)
viewer/    index.html – desktop viewer, open it in a browser
tools/     build-apk.sh (Docker build), make_sample_logs.py (synthetic demo data)
```

## Read-only guarantee

Every byte to the dongle passes `ReadOnlyGuard` (`android/app/src/main/java/app/zoelogger/ReadOnlyGuard.kt`):

- Allowed: `0x22` read data, `0x21` read local data, `0x19 01/02` read fault codes, and an allowlist of ELM `AT` commands that only configure the dongle.
- Optional, off by default (app settings): the volatile diagnostic sessions `10 03` and `10 C0`, with `3E` tester-present. Some ECUs only answer after one of these. They change no stored data and expire within seconds.
- Always blocked, not even a setting: `14` clear DTCs, `10 02` programming, `11` reset, `2E/2F/3B` writes, `31` routines, `27` security access, `28`, `85`, `34–37`, and every other service.
- Because the dongle runs in `ATCAF0` mode (raw CAN frames, as in CanZE), the guard also checks every raw line: only ISO-TP single frames wrapping an allowed request can be written.
- CanZE's definition files contain "Reset DTC" and "programming session" entries. The loader drops them, and unit tests prove that (`ReadOnlyTest.kt`).

While the car sleeps, the app only asks the dongle for its own 12V reading (`ATRV`, no CAN traffic), so it never wakes the car.

## Logger app

**Build** (Docker, nothing installed on the host): `tools/build-apk.sh` runs the unit tests and writes `android/app/build/outputs/apk/debug/app-debug.apk`. CI (`.github/workflows/build.yml`) does the same on GitHub.

**Install:** download `zoe-logger-vX.apk` from the [latest release](https://github.com/bjoernwuest/zoe_health/releases/latest) on the phone and open it (allow "install unknown apps"). Later releases install over it and keep your sessions, because every release is signed with the same key. A locally built `app-debug.apk` is signed with a different key: switching between the two needs an uninstall, which deletes the sessions on the phone, so share them first.

**Release (maintainer):** push a tag `vX.Y`. CI builds the signed APK (secrets `ZOE_KEYSTORE_B64`, `ZOE_KEYSTORE_PASSWORD`) and publishes the release with the APK and the viewer. Pushes to `master` also deploy `viewer/` to GitHub Pages.

**Use:**
1. Pair the KW902 in Android Bluetooth settings (PIN usually 1234).
2. Open *Zoe Logger* and grant Bluetooth, location and notification permissions. Under ⚙ **Settings**, pick the dongle. Then press the big **Start logging** button (press it again to stop). A notification shows the status.
3. That's it. When the 12V supply rises above the threshold (default 13.0 V, i.e. the DC-DC converter is running because the car is on or charging), a session starts. It ends when the voltage stays below the threshold for 2 polling cycles, when the ECUs stop answering for 3 cycles, when the Bluetooth link breaks, or when you stop the logger. The session lists show why each session ended.
4. **Share:** tap the share icon, tick sessions (date, type, duration, km, size; *Select all* / *Unselect all*) and press **Share selected**. You get one zip for email, Drive, Signal, etc.
5. **Delete:** tap the bin icon, then *Delete selected* (use *Select all* for everything) or *Delete older than N days* (by session start). Each asks for confirmation and shows how many sessions and MB will be deleted. The session being recorded is never deleted.

**What is logged, per session (one `.ndjson` file, one JSON object per line):**

| Tier | When | Content |
|---|---|---|
| core | every cycle (~5–8 s) | speed, HV current (LBC and EVC)/voltage, SOC, available energy, battery temperature, max input power, ambient/cabin temperature, PTC power, thermal comfort power, compressor speed and power, heat pump inhibition, climate mode, DC-DC/12V, trip energy, odometer, plug, mains power |
| cells | every 60 s | 96 cell voltages, 12 module temperatures, SOH, balancing |
| dashboard | session start + end, every 10 min | every request CanZE's own screens use (~320), plus fault codes of all ECUs at start and end |
| full | while charging, every 4 h | every field CanZE knows on every ECU (~10,000 requests, takes ~45–90 min, interleaved) |
| gps | every cycle | position, altitude, speed, heading |
| err | first occurrence | negative responses (e.g. *needs session*) and requests the policy blocked; the end record has the counts |

Records: `header` (policy, settings) · `def` (field name/unit/ECU, written on first use) · `s` (values, `raw` responses for sweeps) · `gps` · `dtc` · `err` · `sweep` (begin/end markers) · `end` (summary). Field keys are CanZE SIDs: `<ECU response id>.<UDS response id>.<start bit>`, e.g. `18daf1db.629002.24` = user SOC.

Files are appended line by line, so a crash loses at most the last record. They live in the app's folder `Android/data/app.zoelogger/files/sessions/`.

## Viewer

Open https://bjoernwuest.github.io/zoe_health/ (or the downloaded `zoe-viewer-vX.html`, or `viewer/index.html`) in a desktop browser and drop the shared zip(s) onto it. The online and downloaded copies keep separate histories, since browser storage is per site; your data never leaves the browser except for Open-Meteo and your AI endpoint. Sessions are kept in the browser (IndexedDB), so each new export adds to the history.

- **Overview:** one row per session (kWh/100 km, heating share, PTC on-time, SOC, SOH, BMS and measured capacity, cell spread, weather, head-wind, DTCs). Click a row to open it.
- **History:** consumption vs. temperature, heating energy vs. temperature, usable capacity over time (BMS vs. measured vs. 52 kWh × SOH), cell spread over time.
- **Session:** any logged field over time, one chart per field.
- **Cells:** the 96 cell voltages per sweep (weakest cell highlighted), spread vs. SOC, module temperatures.
- **Faults & refusals:** decoded DTCs, and what the ECUs refused, which tells you whether enabling a session switch would add data.
- **Weather:** after loading, historical weather for each session's position is fetched from Open-Meteo (no key; sends the position and date to Open-Meteo; can be switched off).
- **AI assistant:** enter an OpenAI-compatible base URL (e.g. your LiteLLM `https://…/v1`), API key, then *Load models* and pick one. The model gets the car facts and the session summary table, and it can call tools to fetch details (time series, cells, DTCs, refusals, weather, GPS). All data incl. GPS/VIN may be sent to the endpoint. The key is stored in the browser's localStorage. If *Load models* fails although URL and key are correct, the proxy blocks browser requests (CORS): allow the viewer's origin on the proxy.

Try it without the car: `python3 tools/make_sample_logs.py sample_logs` and drop `sample_logs/zoe_logs_sample.zip` into the viewer (synthetic data).

## What is verified, and what is still open

Researched on 2026-12-01 (sources below):

- **Awake threshold, 13.0 V:** the DC-DC converter runs only while the car is awake (driving, charging, climate), and then holds the 12V side at about 13.5–14.6 V. A resting 12V lead-acid battery sits below about 12.8 V. 13.0 V separates the two. Forum reports say the converter stops when the car sleeps. I found no source either way on whether the car wakes by itself to top up the 12V battery; if it does, that only causes short "idle" sessions. (OVMS's "automatic recharge" is an OVMS feature that actively wakes the car; this app never does that.)
- **HV current sign:** the core set now includes the battery controller's current `22 92 5D`. CanZE decodes it as `raw × 0.03125 − 1020` A. OVMS uses the same formula and then inverts it to its discharge-positive convention, so in this app's logs **positive = charging**. The viewer uses this field for energy; for older logs with only the EVC current `21CC` it falls back to the dominant direction.
- **Compressor power `224436`:** OVMS decodes it as `raw × 0.25` in **W**, the same scaling as CanZE's. The viewer and AI prompt label it W.
- **HV PTC power `224435`:** same encoding, probably W, but no source confirms it. The EVC field `222191` "Power consumed by PTC" is explicitly in W and is the one the viewer integrates.
- **Still open:** the polling speed over the KW902, visible from the log timestamps after the first drive.

Sources: [OVMS Zoe Ph2 module source](https://github.com/openvehicles/Open-Vehicle-Monitoring-System-3/tree/master/vehicle/OVMS.V3/components/vehicle_renaultzoe_ph2) (`rz2_pids_LBC.cpp`, `rz2_pids_HVAC.cpp`), [OVMS Zoe Ph2 docs](https://docs.openvehicles.com/en/latest/components/vehicle_renaultzoe_ph2/docs/index.html), GoingElectric forum on the DC-DC converter ([1](https://www.goingelectric.de/forum/viewtopic.php?p=1514458), [2](https://www.goingelectric.de/forum/viewtopic.php?p=2293880), [3](https://www.goingelectric.de/forum/viewtopic.php?p=1093038)).

## License

GPL-3.0 (see `LICENSE`). The ECU, field and fault-code definitions in `android/app/src/main/assets/ZOE_Ph2/` and the ELM327 ISO-TP handling come from [CanZE](https://github.com/fesch/CanZE) (GPL-3.0, commit e9554a6).
