"""Revisa Nivela Mesh sin ejecutar nada de lo revisado: solo lee archivos.

  python3 -I mesh_audit.py CARPETA                 revisa el código
  python3 -I mesh_audit.py CARPETA --base MASTER   además compara una PR con master

En las PR se ejecuta la copia de master, así que una PR no puede cambiar estas reglas.
"""

import hashlib
import json
import os
import re
import sys
import tomllib
from pathlib import Path

for stream in (sys.stdout, sys.stderr):
    stream.reconfigure(encoding="utf-8")

REPO = "DawntDev/Nivela"
OWN_CRATES = {"nivela-mesh", "nivela-mesh-esp32", "nivela-core", "nivela-glucose", "nivela-report"}
errors: list[str] = []
warnings: list[str] = []

# Texto que se lee distinto de como se ve
OVERRIDES = {*range(0x202A, 0x202F), *range(0x2066, 0x206A), *range(0xE0000, 0xE0080)}
INVISIBLE = {0x200B, 0x200C, 0x200D, 0x200E, 0x200F, 0x2060, 0xFEFF}

# Instrucciones que obedecen los asistentes de IA al abrir el repositorio
AGENT_FILES = re.compile(
    r"(^|/)(\.agents?|\.claude|\.cursor|\.gemini|\.codex|\.windsurf|\.mcp\.json|skills-lock\.json|\.cursorrules|"
    r"(CLAUDE|AGENTS?|GEMINI|SKILL|copilot-instructions)(\.local)?\.md)(/|$)",
    re.I,
)
INJECTION = re.compile(
    r"(ignore|disregard|forget|override)\s+(\w+\s+){0,3}(previous|prior|above|earlier|system)\s+(\w+\s+)?(instructions?|prompts?|rules)"
    r"|(ignora|olvida|descarta)\s+(\w+\s+){0,3}(instrucciones|reglas|indicaciones)"
    r"|<\s*/?\s*(system|system-reminder|assistant)\s*>|\[/?INST\]|<\|im_(start|end)\|>"
    r"|(do not|don't|no)\s+(tell|inform|mention (this|it) to|le digas al?|avises al?)\s+(the\s+)?(user|usuario)",
    re.I,
)

HOSTS = {"nivela.example.com", "localhost", "127.0.0.1", "schemas.android.com", "www.apple.com", "www.w3.org"}
GITHUB_PATHS = re.compile(r"^/(repos/)?(\$\{?\w+\}?|\{repo\}|\$\{\{ ?github\.repository ?\}\}|DawntDev/Nivela)(/|$)", re.I)
URL = re.compile(r"\b(?:https?|wss?|ftp)://([^/\s\"'`<>)]+)([^\s\"'`<>)]*)", re.I)

# Lo que decide qué código acaba en los equipos
WHAT_IS_INSTALLED = {
    "mesh/src/update.rs", "mesh/Cargo.toml", "mesh/Cargo.lock", "mesh/android/app/build.gradle.kts",
    "core/Cargo.toml", "core/Cargo.lock", "core/scripts/build-mesh-android.sh",
    "mesh/esp32/Cargo.toml", "mesh/esp32/Cargo.lock", "mesh/esp32/build.sh", "mesh/esp32/sdkconfig.defaults",
    "mesh/esp32/partitions.csv", "mesh/esp32/nivela-esp32.py", "mesh/esp32/src/update.rs",
}

# ESP-IDF no enlaza sin esto. Es el único código que puede ejecutarse al compilar, y solo si es exactamente este
ESP32_BUILD = ("mesh/esp32/build.rs", "fn main() {\n    embuild::espidf::sysenv::output();\n}\n")

# El servidor que lleva dentro la app del teléfono. Los nodos se compilan sin él
PHONE_SERVER = "core/src/embedded_server.rs"
# La subida a Dexcom Clarity, también solo de la app. Puede nombrar direcciones porque check_node_features
# comprueba que los nodos no la lleven; las demás reglas le valen igual
PHONE_CLARITY = ("core/src/clarity.rs", "core/src/clarity/")

# Las letras del reporte en PDF: binarios, así que solo valen exactamente estos
FONTS = {
    "core/report/fonts/figtree_400.ttf": "cccf2b7cdb4f977f034c2d4e36f64016afa828c98c44e488984e31b37ba26e01",
    "core/report/fonts/figtree_600.ttf": "4a72d4fe0c6f5ce94e539110e6f57fac9baa952af2cf106691f367d8107d5aa3",
    "core/report/fonts/gabarito_600.ttf": "a6de7ba233b130d5ef0446ef205d3d97d7ff1d3059352bde2debd3084562a2b8",
    "core/report/fonts/gabarito_700.ttf": "6c90c745e0bbdea5d6abeacbd9eeb121b8a518f11cc31740833ddce78654ed3a",
}

# Lo que puede ejecutar programas, abrir conexiones o traer código, y los únicos archivos donde se espera
CODE = {".rs", ".kt", ".kts", ".java", ".sh", ".ps1", ".toml", ".yml", ".yaml", ".service", ".py", ".xml", ".properties", ".gradle", ""}
RULES = [
    ("ejecuta programas", r"\bCommand::new|process::Command|\blibc::(exec\w*|fork|system|posix_spawn\w*)", {"mesh/src/update.rs"}),
    ("abre conexiones", r"\breqwest\b", {"mesh/src/relay.rs", "mesh/src/update.rs", "mesh/Cargo.toml"}),
    ("abre conexiones", r"\b(TcpStream|TcpSocket|UdpSocket|UnixStream)\b|\btungstenite|\bhyper::", {PHONE_SERVER}),
    ("abre conexiones", r"\b(EspHttpConnection|EspWebSocketClient|EspMqttClient|EspTls|EspHttpServer|esp_http_client\w*)\b", {"mesh/esp32/src/net.rs"}),
    ("abre un puerto", r"\bTcpListener\b", {"mesh/src/relay.rs", PHONE_SERVER}),
    ("usa sockets directos", r"\blibc::(socket|connect|sendto|sendmsg)\b", {"mesh/src/hci_monitor.rs"}),
    ("usa código de otra carpeta", r"\bpath\s*=\s*\"(?!(\.\./)?\.\./core\"|(glucose|report)\"|(src/)?\w+(/\w+)?\.rs\")", set()),
    ("mete contenido de otro archivo", r"\binclude(_bytes|_str)?!|proc-macro\s*=|^\s*build\s*=\s*\"", {"core/src/clarity/tests.rs", "core/report/src/scene.rs", "core/report/src/pages.rs"}),
    ("ejecuta programas o carga código", r"getRuntime\(|ProcessBuilder|DexClassLoader|PathClassLoader|System\.load|\bWebView\b|\bSocket\(", set()),
    ("abre conexiones", r"HttpURLConnection|okhttp|java\.net\.http", {
        "mesh/android/app/src/main/java/dev/dawnt/nivela/mesh/MeshNodeService.kt",
        "mesh/android/app/src/main/java/dev/dawnt/nivela/mesh/MainActivity.kt",
    }),
    ("ejecuta texto descargado u oculto", r"Invoke-Expression|\biex\b|FromBase64String|-Enc(odedCommand)?\b|DownloadString|\beval\b|/dev/tcp/"
     r"|\|\s*(sudo\s+)?(ba|z|da)?sh\b|\|\s*(sudo\s+)?python3?\b", set()),
    ("decodifica contenido oculto", r"base64\s+(-d|--decode|-D)\b", {".github/workflows/mesh-release.yml"}),
]


def show(text: str) -> str:
    """Texto ajeno apto para el registro: sin saltos de línea ni órdenes «::» de GitHub."""
    return ascii(text.strip()[:110]).replace("::", ": :")


def files(root: Path) -> dict[str, Path]:
    found = {}
    for folder, dirs, names in os.walk(root):
        dirs[:] = [d for d in dirs if d not in {".git", "node_modules", "target"}]
        for name in names + [d for d in dirs if Path(folder, d).is_symlink()]:
            path = Path(folder, name)
            found[path.relative_to(root).as_posix()] = path
    return found


def read(path: Path) -> str | None:
    if path.is_symlink() or path.stat().st_size > 5_000_000:
        return None
    data = path.read_bytes()
    try:
        return None if b"\0" in data else data.decode("utf-8")
    except UnicodeDecodeError:
        return None


def same(new: Path, old: Path) -> bool:
    """Un enlace se compara por su destino, sin seguirlo."""
    if new.is_symlink() or old.is_symlink():
        return new.is_symlink() and old.is_symlink() and os.readlink(new) == os.readlink(old)
    return new.read_bytes() == old.read_bytes()


def is_font(name: str, path: Path) -> bool:
    return name in FONTS and hashlib.sha256(path.read_bytes()).hexdigest() == FONTS[name]


def check_hidden(name: str, text: str) -> None:
    strict = name.startswith(("mesh/", "core/", ".github/")) or name.endswith((".md", ".mdx")) or AGENT_FILES.search(name)
    banned = OVERRIDES | INVISIBLE if strict else OVERRIDES
    for number, line in enumerate(text.removeprefix("\ufeff").splitlines(), 1):
        if hidden := {f"U+{ord(c):04X}" for c in line if ord(c) in banned}:
            errors.append(f"{show(name)}:{number} tiene caracteres invisibles ({', '.join(sorted(hidden))})")


def check_code(name: str, path: Path, text: str | None) -> None:
    if path.is_symlink():
        errors.append(f"{show(name)} es un enlace a otro archivo")
        return
    if text is None:
        if path.suffix not in {".png", ".webp", ".jpg"} and not is_font(name, path):
            errors.append(f"{show(name)} es un binario: aquí solo debe haber código fuente")
        return
    # Git en Windows descarga los archivos con CRLF
    if (path.name == "build.rs" and (name, text.replace("\r\n", "\n")) != ESP32_BUILD) or "/.cargo/" in name:
        errors.append(f"{show(name)} ejecuta código al compilar")
    if path.suffix not in CODE or name.startswith(".github/scripts/"):
        return
    for number, line in enumerate(text.splitlines(), 1):
        where = f"{show(name)}:{number}"
        for what, pattern, allowed in RULES:
            if name not in allowed and re.search(pattern, line):
                errors.append(f"{where} {what}: {show(line)}")
        for host, rest in URL.findall(line):
            host = host.lower().split(":")[0]
            github = host in {"github.com", "api.github.com"} and GITHUB_PATHS.match(rest)
            if host not in HOSTS and not github and not (name == PHONE_SERVER and host == "{}") and not name.startswith(PHONE_CLARITY):
                errors.append(f"{where} apunta a una dirección que no está permitida: {show(line)}")
        repo = re.search(r"\b(?:DEFAULT_)?REPO\b[^=\n]*=\s*\"([\w.-]+/[\w.-]+)\"", line, re.I)
        if repo and repo[1] != REPO:
            errors.append(f"{where} cambia el repositorio de donde se descargan las versiones: {show(line)}")


def check_node_features(root: Path) -> None:
    """Los nodos solo llevan la parte «mesh» de core/: ni el servidor del teléfono, ni Clarity, ni el reporte, ni las lecturas guardadas."""
    def toml(name: str) -> dict:
        path = root / name
        return tomllib.loads(path.read_text(encoding="utf-8")) if path.is_file() and not path.is_symlink() else {}

    for name in ("mesh/Cargo.toml", "mesh/esp32/Cargo.toml"):
        core = toml(name).get("dependencies", {}).get("nivela-core", {})
        if core.get("default-features") is not False or core.get("features") != ["mesh"]:
            errors.append(f"{name} mete en los nodos partes de core/ que son solo de la app")
    if any(not f.startswith("dep:") for f in toml("core/Cargo.toml").get("features", {}).get("mesh", ["falta"])):
        errors.append("core/Cargo.toml: «mesh» activa otras partes de core/")
    lib = root / "core/src/lib.rs"
    text = lib.read_text(encoding="utf-8") if lib.is_file() and not lib.is_symlink() else ""
    for feature, module in (("clarity", "clarity"), ("embedded-server", "embedded_server"), ("report", "report"), ("store", "store"), ("store", "trial")):
        if len(re.findall(rf"\bmod\s+{module}\b", text)) != 1 or f'#[cfg(feature = "{feature}")]\npub mod {module};' not in text:
            errors.append(f"core/src/lib.rs: {module} ya no es solo de la app")


def check_workflow(name: str, text: str) -> None:
    for number, line in enumerate(text.splitlines(), 1):
        uses = re.match(r"\s*(?:-\s*)?uses:\s*['\"]?([^\s'\"#]+)", line)
        if uses and not uses[1].startswith("./") and not re.search(r"@[0-9a-f]{40}$", uses[1]):
            errors.append(f"{show(name)}:{number} usa una acción sin versión fija: {show(line)}")


def crates(root: Path) -> set[tuple[str, str]]:
    found = set()
    for name in ("mesh/Cargo.lock", "mesh/esp32/Cargo.lock", "core/Cargo.lock"):
        lock = root / name
        if lock.is_symlink() or not lock.is_file():
            errors.append(f"Falta {name}: sin él cada compilación usa dependencias distintas")
            continue
        for p in tomllib.loads(lock.read_text(encoding="utf-8")).get("package", []):
            source = p.get("source")
            # Las nuestras vienen de este repositorio. De qué carpeta, lo limita la regla «usa código de otra carpeta»
            own = p["name"] in OWN_CRATES and source is None
            if not own and source != "registry+https://github.com/rust-lang/crates.io-index":
                errors.append(f"La dependencia {show(p['name'])} no viene de crates.io: {show(str(source))}")
            found.add((p["name"], p["version"]))
    return found


def check_pull_request(root: Path, base: Path, now: dict[str, Path]) -> None:
    pull = json.loads(Path(os.environ["GITHUB_EVENT_PATH"]).read_text(encoding="utf-8"))["pull_request"]
    from_owner = pull["user"]["login"].lower() == REPO.split("/")[0].lower()
    for part in ("title", "body"):
        if INJECTION.search(pull.get(part) or ""):
            errors.append(f"El texto de la PR ({part}) parece dar órdenes a un asistente de IA")

    before = files(base)
    for name in sorted(now.keys() | before.keys()):
        new, old = now.get(name), before.get(name)
        if new and old and same(new, old):
            continue
        if AGENT_FILES.search(name) or name.startswith(".github/"):
            (warnings if from_owner else errors).append(f"{show(name)} cambia instrucciones de IA o los controles de GitHub")
        elif name.startswith("mesh/scripts/") or name in WHAT_IS_INSTALLED:
            warnings.append(f"{show(name)} decide qué se instala en los equipos: revísalo línea por línea")
        text = read(new) if new else None
        known = set((read(old) or "").splitlines()) if old else set()
        for number, line in enumerate((text or "").splitlines(), 1):
            if line not in known and INJECTION.search(line):
                errors.append(f"{show(name)}:{number} parece dar órdenes a un asistente de IA: {show(line)}")
    for crate, version in sorted(crates(root) - crates(base)):
        warnings.append(f"Dependencia nueva o actualizada: {show(crate)} {show(version)}")


def main() -> int:
    root = Path(sys.argv[1]).resolve()
    now = files(root)
    for name, path in now.items():
        text = read(path)
        if text is not None:
            check_hidden(name, text)
        # core/ va dentro de los nodos
        if name.startswith(("mesh/", "core/", ".github/workflows/mesh")):
            check_code(name, path, text)
        # core-ci.yml no publica nada ni tiene permiso de escritura en las PR
        if name.startswith(".github/workflows/") and text and name != ".github/workflows/core-ci.yml":
            check_workflow(name, text)
    check_node_features(root)
    if "--base" in sys.argv:
        check_pull_request(root, Path(sys.argv[sys.argv.index("--base") + 1]).resolve(), now)
    else:
        crates(root)

    for kind, items in (("warning", warnings), ("error", errors)):
        for item in dict.fromkeys(items):
            print(f"::{kind}::{item}")
    print(f"{len(now)} archivos revisados, {len(set(errors))} problemas, {len(set(warnings))} avisos")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
