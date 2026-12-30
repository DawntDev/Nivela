#!/usr/bin/env python3
"""Graba los recorridos de la app Android en un emulador.

Cada recorrido se hace dos veces: la primera ubica los botones por su texto y la
segunda graba con esas posiciones, sin pausas. Lee README.md antes de usarlo.

    python3 record_app.py --serial emulator-5570 --out /tmp/videos [recorrido…]
"""
import argparse, json, re, subprocess, sys, time
import xml.etree.ElementTree as ET
from pathlib import Path

from walkthroughs import PACKAGE, WALKTHROUGHS

ACTIVITY = f"{PACKAGE}/dev.dawnt.nivela.NivelaDashboardActivity"


class Phone:
    def __init__(self, adb, serial):
        # Solo emuladores: un teléfono real tiene lecturas de una persona.
        if not serial.startswith("emulator-"):
            sys.exit("Este guion borra los datos de la app: solo se usa con un emulador.")
        self.base = [adb, "-s", serial]

    def adb(self, *args):
        return subprocess.run([*self.base, *args], capture_output=True, text=True, timeout=60).stdout

    def sh(self, command):
        return self.adb("shell", command)

    def nodes(self):
        self.sh("uiautomator dump /sdcard/ui.xml")
        xml = self.adb("exec-out", "cat", "/sdcard/ui.xml")
        return list(ET.fromstring(xml[xml.index("<"):]).iter("node"))

    def find(self, text, last=False, timeout=15):
        end = time.time() + timeout
        while True:
            try:
                nodes = self.nodes()
            except (ET.ParseError, ValueError):
                nodes = []
            for match in (lambda v: v == text, lambda v: text in v):
                hits = [n for n in nodes if match(n.get("text", "")) or match(n.get("content-desc", ""))]
                if hits:
                    x1, y1, x2, y2 = map(int, re.findall(r"\d+", hits[-1 if last else 0].get("bounds")))
                    return (x1 + x2) // 2, (y1 + y2) // 2
            if time.time() > end:
                seen = [n.get("text") or n.get("content-desc") for n in nodes]
                raise LookupError(f"No encuentro «{text}». En pantalla: {[s for s in seen if s]}")


def prepare(phone, setup):
    phone.sh(f"am force-stop {PACKAGE}; pm clear {PACKAGE}")
    for permission in ("BLUETOOTH_SCAN", "BLUETOOTH_CONNECT", "BLUETOOTH_ADVERTISE", "POST_NOTIFICATIONS", "ACCESS_COARSE_LOCATION", "ACCESS_FINE_LOCATION", "CAMERA"):
        phone.sh(f"pm grant {PACKAGE} android.permission.{permission} 2>/dev/null")
    phone.sh(f"cmd locale set-app-locales {PACKAGE} --locales es-MX")
    phone.sh(f"cmd notification allow_dnd {PACKAGE}; appops set {PACKAGE} SYSTEM_ALERT_WINDOW allow; "
             f"appops set {PACKAGE} USE_FULL_SCREEN_INTENT allow; dumpsys deviceidle whitelist +{PACKAGE}")
    demo = "am broadcast -a com.android.systemui.demo -e command"
    phone.sh(f"settings put global sysui_demo_allowed 1; {demo} exit; {demo} enter; {demo} clock -e hhmm 0941; {demo} notifications -e visible false; "
             f"{demo} battery -e level 100 -e plugged false; {demo} network -e wifi show -e level 4 -e fully true -e mobile hide")
    phone.sh(f"am start -W -n {ACTIVITY}")
    time.sleep(3)
    for step in setup:
        run(phone, step, None)


def run(phone, step, taps):
    """Hace un paso. Si `taps` trae posiciones las usa; si no, busca el texto."""
    kind, value, hold = step["do"], step.get("value"), step.get("hold", 1.5)
    if kind == "tap":
        # "at" es para pantallas que se cierran solas antes de poder buscar en ellas
        x, y = taps.pop(0) if taps else step.get("at") or phone.find(value, step.get("last", False))
        phone.sh(f"input tap {x} {y}")
        time.sleep(hold)
        return x, y
    if kind == "type":
        text = value() if callable(value) else value
        for part in re.findall(r".{1,3}", text):  # por partes, para que se vea escribir
            phone.sh(f"input text '{part}'")
    elif kind == "swipe":
        phone.sh("input swipe " + value)
    elif kind == "scroll":
        # Se detiene antes de soltar: sin inercia recorre siempre lo mismo, y los toques ensayados caen en su lugar
        start, end = value
        moves = "; ".join(f"input motionevent MOVE 540 {start + (end - start) * i // 14}" for i in range(1, 15))
        phone.sh(f"input motionevent DOWN 540 {start}; {moves}; sleep 0.2; input motionevent MOVE 540 {end}; input motionevent UP 540 {end}")
    elif kind == "key":
        phone.sh(f"input keyevent {value}")
    time.sleep(hold)
    return None


def record(phone, name, tour, out):
    prepare(phone, tour.get("setup", []))
    taps = [pos for step in tour["steps"] if (pos := run(phone, step, None))]
    prepare(phone, tour.get("setup", []))
    phone.sh("settings put system show_touches 1; rm -f /sdcard/take.mp4")
    camera = subprocess.Popen([*phone.base, "shell", "screenrecord --bit-rate 12000000 --time-limit 120 /sdcard/take.mp4"])
    time.sleep(1.2)
    start, chapters = time.time(), []
    time.sleep(tour.get("intro", 1.5))
    for step in tour["steps"]:
        if "chapter" in step:
            chapters.append({"time": round(max(0, time.time() - start), 1), "label": step["chapter"]})
        run(phone, step, taps)
    phone.sh("pkill -INT screenrecord")
    camera.wait(timeout=20)
    phone.sh("settings put system show_touches 0")
    phone.adb("pull", "/sdcard/take.mp4", str(out / f"{name}.raw.mp4"))
    (out / f"{name}.json").write_text(json.dumps(chapters, ensure_ascii=False, indent=2))
    print(name, chapters)


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("tours", nargs="*", default=list(WALKTHROUGHS))
    parser.add_argument("--serial", required=True)
    parser.add_argument("--adb", default="adb")
    parser.add_argument("--out", type=Path, required=True)
    args = parser.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    phone = Phone(args.adb, args.serial)
    for name in args.tours:
        record(phone, name, WALKTHROUGHS[name], args.out)


if __name__ == "__main__":
    main()
