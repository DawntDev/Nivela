# /// script
# requires-python = ">=3.10"
# dependencies = ["esptool==5.7.0", "pyserial>=3.5", "questionary==2.1.1"]
# ///
"""Set up an ESP32 as a Mesh node over USB.

  uv run nivela-esp32.py flash FILE   write nivela-mesh-esp32-full.bin to the board
  uv run nivela-esp32.py setup        choose the Wi-Fi network and activate the node
  uv run nivela-esp32.py log          show what the node is doing

Flashing again keeps the configuration. Use --port if several boards are connected.
"""

import argparse
import json
import re
import subprocess
import sys
import tempfile
import time
import zlib
from pathlib import Path

import questionary
import serial
from serial.tools import list_ports

# Lo que se graba, según partitions.csv. El resto de la placa, con su configuración y su cola, no se toca
PIECES = [(0x1000, 0x9000), (0x20000, None)]
OTADATA = (0xF000, 0x2000)
SETUP_LIMIT = 90
SEARCH_AGAIN, OTHER = object(), object()


def find_port() -> str:
    ports = [p.device for p in list_ports.comports() if p.vid]
    if len(ports) != 1:
        sys.exit("No board found: connect it over USB." if not ports else f"Several boards found: choose one with --port ({', '.join(ports)}).")
    return ports[0]


def open_port(port: str) -> serial.Serial:
    try:
        return serial.Serial(port, 115200, timeout=0.5)
    except serial.SerialException as e:
        sys.exit(f"Could not open {port}: {e}\nOn Linux, your user needs permission to use the port.")


def lines(board: serial.Serial, seconds: float = float("inf")):
    end, line = time.monotonic() + seconds, b""
    while time.monotonic() < end:
        # readline puede devolver media línea si se acaba su espera
        line += board.readline()
        if line.endswith(b"\n"):
            if text := re.sub(r"\x1b\[[0-9;]*m", "", line.decode("utf-8", "replace")).strip():
                yield text
            line = b""


def flash(port: str, image: Path) -> None:
    data = image.read_bytes()
    if data[0x1000:0x1001] != b"\xe9" or data[0x8000:0x8002] != b"\xaa\x50" or data[0x20000:0x20001] != b"\xe9":
        sys.exit(f"{image} is not a nivela-mesh-esp32-full.bin file.")
    with tempfile.TemporaryDirectory() as folder:
        args = []
        for start, end in PIECES:
            piece = Path(folder, f"{start:x}.bin")
            piece.write_bytes(data[start:end])
            args += [hex(start), str(piece)]
        blank = Path(folder, "otadata.bin")
        blank.write_bytes(b"\xff" * OTADATA[1])
        args += [hex(OTADATA[0]), str(blank)]
        # El puerto serie a veces pierde bytes. esptool lo nota y se detiene: basta con repetir
        for _ in range(3):
            if subprocess.run([sys.executable, "-m", "esptool", "--chip", "esp32", "--port", port, "--baud", "230400", "write-flash", *args]).returncode == 0:
                print("Done. Next: uv run nivela-esp32.py setup")
                return
    sys.exit("Could not write to the board. Try another cable or USB port.")


def next_networks(board: serial.Serial, seconds: float) -> list | None:
    for text in lines(board, seconds):
        if found := re.search(r"NIVELA-NETWORKS ([0-9a-f]{8}) (\[.*\])", text):
            if zlib.crc32(found[2].encode()) == int(found[1], 16):
                return json.loads(found[2])
    return None


def signal(rssi: int) -> str:
    level = 1 + (rssi > -80) + (rssi > -70) + (rssi > -60)
    return "▂▄▆█"[:level].ljust(4)


def choose_network(board: serial.Serial) -> tuple[str, bool]:
    """Nombre de la red y si pide clave."""
    while True:
        print("Searching for networks...")
        # Lo que llegó mientras se elegía ya es viejo
        board.reset_input_buffer()
        networks = next_networks(board, 20)
        if networks is None:
            sys.exit("The board does not answer. Have you flashed it?")
        width = max((len(name) for name, *_ in networks), default=0)
        options = [
            questionary.Choice(f"{signal(rssi)}  {name.ljust(width)}  {'' if locked else 'open'}".rstrip(), (name, locked))
            for name, rssi, locked in networks
        ]
        options += [questionary.Choice("Search again", SEARCH_AGAIN), questionary.Choice("Type the name (hidden network)", OTHER)]
        answer = questionary.select("Wi-Fi network:", options, instruction="(arrows and Enter)", qmark="").unsafe_ask()
        if answer is OTHER:
            return ask("Network name:"), True
        if answer is not SEARCH_AGAIN:
            return answer


def ask(question: str, required: str = "This is required") -> str:
    return questionary.text(question, qmark="", validate=lambda t: not required or bool(t.strip()) or required).unsafe_ask().strip()


def setup(port: str) -> None:
    with open_port(port) as board:
        time.sleep(2)
        board.write(b"\nNIVELA-SETUP\n")
        ssid, locked = choose_network(board)
        password = questionary.password(f"Password for {ssid}:", qmark="").unsafe_ask() if locked else ""
        server = questionary.text(
            "Server:", qmark="", instruction="(like https://nivela.example.com)",
            validate=lambda t: bool(re.match(r"https?://[^/\s]+", t.strip())) or "It must start with https://",
        ).unsafe_ask().strip()
        # Lo último, porque caduca a los 5 minutos
        code = ask("Mesh code (empty if already activated):", "")
        config = {"ssid": ssid, "password": password, "server": server, "code": code}
        message = json.dumps(config, ensure_ascii=False).encode()
        for _ in range(5):
            board.write(b"\nNIVELA %08x %s\n" % (zlib.crc32(message), message))
            if any("NIVELA-SAVED" in text for text in lines(board, 4)):
                break
        else:
            sys.exit("The board does not answer. Try another cable or USB port.")
        print("Saved. Connecting...")
        for text in lines(board, SETUP_LIMIT):
            if "NIVELA-NO-WIFI" in text:
                print("  Not connected to Wi-Fi yet. Check the password.")
            elif "NIVELA-NOT-ACTIVATED" in text:
                print("  Could not activate:", text.split("NIVELA-NOT-ACTIVATED", 1)[1].strip())
            elif "NIVELA-ACTIVATED" in text:
                print("Activated.")
            elif "NIVELA-HEARTBEAT" in text:
                print("Ready: the node is talking to the server.")
                return
    sys.exit("The node could not reach the server. Run setup again; if it said 'Activated', leave the code empty.")


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("action", choices=["flash", "setup", "log"])
    parser.add_argument("image", nargs="?", type=Path)
    parser.add_argument("--port")
    args = parser.parse_args()
    port = args.port or find_port()
    if args.action == "flash":
        if not args.image or not args.image.is_file():
            sys.exit("Missing file: uv run nivela-esp32.py flash nivela-mesh-esp32-full.bin")
        flash(port, args.image)
    elif args.action == "setup":
        setup(port)
    else:
        with open_port(port) as board:
            for text in lines(board):
                print(text, flush=True)


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        pass
