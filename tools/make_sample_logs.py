#!/usr/bin/env python3
"""Writes synthetic sessions in the logger's NDJSON format, for trying out and testing the viewer.
Not real data: a summer drive, a cold drive where the PTC heater does the heating, and an AC charge.
Usage: make_sample_logs.py OUT_DIR"""
import json, math, os, random, sys, zipfile
from datetime import datetime, timezone

K = {  # key -> (ecu, name, unit); keys follow the logger: <fromId>.<responseId>.<startBit>
    "18daf1da.622003.24": ("EVC-HCM-VCM", "Speed", "km/h"),
    "18daf1da.6221cc.24": ("EVC-HCM-VCM", "High voltage battery Current measured consolidated", "A"),
    "18daf1db.62925d.24": ("LBC", "Current value, average at 100ms", "A"),
    "18daf1da.622005.24": ("EVC-HCM-VCM", "Battery voltage 14v", "V"),
    "18daf1da.6221df.24": ("EVC-HCM-VCM", "Low voltage power supply current supply by DCDC", "A"),
    "18daf1da.622b79.24": ("EVC-HCM-VCM", "thermal comfort power consumption", "W"),
    "18daf1da.622191.24": ("EVC-HCM-VCM", "Power consumed by PTC", "W"),
    "18daf1da.6220de.24": ("EVC-HCM-VCM", "Ambient temperature", "°C"),
    "18daf1da.622b85.31": ("EVC-HCM-VCM", "Mains plug presence", ""),
    "18daf1da.6233dd.24": ("EVC-HCM-VCM", "Trip energy consumed", "kwh"),
    "18daf1da.622006.24": ("EVC-HCM-VCM", "Total vehicle distance", "km"),
    "18daf1db.629002.24": ("LBC", "Battery USOC(Wxx_usoc_avg)", "%"),
    "18daf1db.629005.24": ("LBC", "Pack voltage (LBC Can value)", "V"),
    "18daf1db.629012.24": ("LBC", "Average Temperature(Wxx_temp_avg)", "°C"),
    "18daf1db.6291c8.24": ("LBC", "Available Energy(Wxx_avl_e)", "kWh"),
    "18daf1db.629018.24": ("LBC", "Maximum battery input power", "kW"),
    "18daf1db.629003.24": ("LBC", "Battery SOH(Zxx_sohe_avg)", "%"),
    "764.6243d8.24": ("HVAC", "IH_EcompRealSpeed", "rpm"),
    "764.624436.24": ("HVAC", "VH_ECompElecPower", ""),
    "764.624405.24": ("HVAC", "VH_HeatPumpInhibition", ""),
    "18daf1de.62504a.24": ("BCB-OBC", "Mains active power consumed", "W"),
}
CELLS = ["%02x" % d for d in list(range(0x21, 0x40)) + list(range(0x41, 0x60)) + list(range(0x61, 0x80)) + list(range(0x81, 0x84))]
for i, d in enumerate(CELLS):
    K["18daf1db.6290%s.24" % d] = ("LBC", "Cell %02d V" % (i + 1), "V")
for i in range(12):
    K["18daf1db.6291%02x.24" % (0x31 + i)] = ("LBC", "Cell %d Temperature" % (i + 1), "°C")


def session(start, kind, amb, km_total, soc0, minutes, odo, heat_pump_ok=True, lat=48.137, lon=11.575, weak_cell=None):
    random.seed(int(start.timestamp()))
    t0 = int(start.timestamp() * 1000)
    recs = [{"t": "header", "v": 1, "app": "zoe-logger 0.1 (synthetic sample)", "car": "ZOE_Ph2", "ts": t0,
             "policy": {"22": True, "21": True, "19": True, "1003": False, "10C0": False}}]
    recs += [{"t": "def", "k": k, "ecu": e, "name": n, "unit": u, "req": "22" + k.split(".")[1][2:]} for k, (e, n, u) in K.items()]
    recs.append({"t": "dtc", "ts": t0 + 5000, "ecu": "LBC", "raw": "5902ff", "codes": []})
    recs.append({"t": "dtc", "ts": t0 + 6000, "ecu": "HVAC", "raw": "5902ff" + ("", "a1150126")[not heat_pump_ok],
                 "codes": [] if heat_pump_ok else [{"code": "A115", "ft": "01", "status": "26", "text": "Heat pump circuit (sample)", "ftText": "General Electrical Failure"}]})
    if kind == "drive":
        recs.append({"t": "err", "ts": t0 + 7000, "ecu": "S-GW3", "req": "22F18A", "kind": "nrc_7f", "detail": "serviceNotSupportedInActiveSession"})
    soc, trip_e, dist, brg = soc0, 0.0, 0.0, 70.0
    cap = 52.0 * 0.94
    steps = minutes * 60 // 5
    for i in range(steps):
        ts = t0 + i * 5000
        v = {}
        bt = (amb + 8 + i / steps * 6) if kind == "drive" else (amb + 12 + i / steps * 10)
        if kind == "drive":
            spd = max(0.0, 70 + 35 * math.sin(i / 37) + random.gauss(0, 6)) if 3 < i < steps - 3 else 0.0
            heat = 0.0
            if amb < 12:
                heat = (4200 if not heat_pump_ok else 1500) * min(1, (12 - amb) / 10) * (1.4 if i < steps / 5 else 1)
            p_trac = (0.25 + spd / 100) ** 2 * 9000 * (1 + max(0, 10 - amb) * 0.012) if spd > 1 else 300
            p = p_trac + heat + 350
            dt = 5 / 3600
            trip_e += p / 1000 * dt
            dist += spd * dt
            soc -= p / 1000 * dt / cap * 100
            pv = 350 + soc * 0.45 - p / 4000
            v.update({"18daf1da.622003.24": round(spd, 2), "18daf1da.6221cc.24": round(-p / pv, 2), "18daf1db.62925d.24": round(-p / pv, 2), "18daf1da.622b79.24": round(heat),
                      "18daf1da.622191.24": round(heat if not heat_pump_ok else 0), "764.6243d8.24": 0 if not heat_pump_ok or amb >= 12 else 3500,
                      "764.624436.24": 0 if not heat_pump_ok or amb >= 12 else round(heat / 1000 / 0.25 * 0.25, 2),
                      "764.624405.24": 0 if heat_pump_ok else 1, "18daf1da.622b85.31": 0, "18daf1da.6233dd.24": round(trip_e, 3)})
        else:
            pin = 10800 if soc < 92 else 10800 * max(0.05, (100 - soc) / 8)
            soc += pin / 1000 * 0.93 * 5 / 3600 / cap * 100
            soc = min(soc, 100)
            pv = 350 + soc * 0.45 + 4
            v.update({"18daf1da.622003.24": 0, "18daf1da.6221cc.24": round(pin * 0.93 / pv, 2), "18daf1db.62925d.24": round(pin * 0.93 / pv, 2), "18daf1da.622b85.31": 1,
                      "18daf1de.62504a.24": round(pin), "18daf1da.622b79.24": 0, "18daf1da.622191.24": 0})
        v.update({"18daf1da.622005.24": 14.1, "18daf1da.6221df.24": round(22 + random.gauss(0, 2), 1), "18daf1da.6220de.24": round(amb + random.gauss(0, .3), 1),
                  "18daf1da.622006.24": int(odo + dist), "18daf1db.629002.24": round(soc, 2), "18daf1db.629005.24": round(pv, 1),
                  "18daf1db.629012.24": round(bt, 1), "18daf1db.6291c8.24": round(cap * soc / 100 * (0.96 if amb < 8 else 1.0), 3),
                  "18daf1db.629018.24": round(min(40, 8 + bt * 1.3), 2)})
        rec = {"t": "s", "ts": ts, "v": v}
        if i % 12 == 0:  # cell sweep every minute
            v["18daf1db.629003.24"] = 94.0
            base = 3.35 + soc / 100 * 0.8
            for c, d in enumerate(CELLS):
                dv = random.gauss(0, 0.004) - (0.045 * (1 - soc / 100) if weak_cell == c else 0)
                v["18daf1db.6290%s.24" % d] = round(base + dv, 4)
            for m in range(12):
                v["18daf1db.6291%02x.24" % (0x31 + m)] = round(bt + random.gauss(0, 0.7), 1)
        recs.append(rec)
        if kind == "drive" and i % 1 == 0:
            brg = (brg + random.gauss(0, 3)) % 360
            lat += math.cos(math.radians(brg)) * spd / 3.6 * 5 / 111000
            lon += math.sin(math.radians(brg)) * spd / 3.6 * 5 / 74000
            recs.append({"t": "gps", "ts": ts, "lat": round(lat, 6), "lon": round(lon, 6), "alt": 520, "spd": round(spd / 3.6, 2), "brg": round(brg, 1), "acc": 4})
        elif kind != "drive" and i == 0:
            recs.append({"t": "gps", "ts": ts, "lat": lat, "lon": lon, "alt": 520, "acc": 6})
    recs.append({"t": "end", "ts": t0 + steps * 5000, "reason": "12V dropped (car off)", "errors": {"S-GW3|22F18A|nrc_7f": 4} if kind == "drive" else {},
                 "summary": {"durationS": steps * 5, "km": round(dist, 1), "socStart": soc0, "socEnd": round(soc, 2), "odometer": int(odo + dist), "kind": kind, "plugged": kind == "charge"}})
    return "zoe_%s.ndjson" % start.strftime("%Y%m%d_%H%M%S"), recs, odo + dist


def main(out):
    os.makedirs(out, exist_ok=True)
    odo = 124900
    plan = [  # (date, kind, ambient °C, minutes, start SOC, heat pump ok)
        ("2026-07-14 08:10", "drive", 22, 70, 90, True), ("2026-07-14 18:30", "charge", 20, 240, 45, True),
        ("2026-09-02 07:50", "drive", 15, 75, 95, True),
        ("2026-11-12 07:40", "drive", 6, 60, 92, False), ("2026-11-12 17:20", "charge", 5, 300, 38, False),
        ("2026-11-26 08:00", "drive", 3, 55, 88, False),
    ]
    files = []
    for d, kind, amb, mins, soc0, hp in plan:
        start = datetime.strptime(d, "%Y-%m-%d %H:%M").replace(tzinfo=timezone.utc)
        name, recs, odo = session(start, kind, amb, 0, soc0, mins, odo, heat_pump_ok=hp, weak_cell=41)
        p = os.path.join(out, name)
        with open(p, "w") as f:
            f.write("\n".join(json.dumps(r, separators=(",", ":")) for r in recs) + "\n")
        files.append(p)
    with zipfile.ZipFile(os.path.join(out, "zoe_logs_sample.zip"), "w", zipfile.ZIP_DEFLATED) as z:
        for p in files:
            z.write(p, os.path.basename(p))
    print("\n".join(files))


if __name__ == "__main__":
    main(sys.argv[1] if len(sys.argv) > 1 else "sample_logs")
