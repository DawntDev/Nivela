"""Audits everything that ends up in the Nivela server image without running any of it: it only reads files.

  python3 -I server_audit.py FOLDER                 audits the code
  python3 -I server_audit.py FOLDER --base MASTER   also compares a pull request with master

Pull requests are audited with the copy in master, so a pull request cannot change these rules.
Hidden text, AI instructions and changes to .github/ are covered for the whole repository by mesh_audit.py.
"""

import json
import re
import sys
import tomllib
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))  # -I leaves this folder out
sys.dont_write_bytecode = True  # a cache file next to the rules would look like a change
from mesh_audit import INVISIBLE, OVERRIDES, files, is_font, read, same, show  # noqa: E402

errors: list[str] = []
warnings: list[str] = []

IMAGE_FILES = {"Dockerfile", ".dockerignore", "docker-compose.yml", ".env.example"}
SCOPE = ("back/", "core/glucose/", "core/report/", "web/", "docker/")
WORKFLOW = ".github/workflows/server-image.yml"

# They decide what runs on people's servers
REVIEW = IMAGE_FILES | {
    "docker/publish.sh", "back/scripts/backup.sh", "back/Dockerfile", "back/Cargo.toml", "back/Cargo.lock", "core/glucose/Cargo.toml",
    "core/Cargo.toml", "core/Cargo.lock", "core/report/Cargo.toml", "core/report/src/web.rs", "core/glucose/src/web.rs",
    "back/src/main.rs", "back/src/health.rs", "web/package.json", "web/pnpm-lock.yaml", "web/pnpm-workspace.yaml", "web/vite.config.ts", "web/index.html",
    "web/public/sw.js",
}

# Code that package managers and compilers run or obey on their own
AUTORUN = re.compile(r"(^|/)(build\.rs|\.cargo|\.npmrc|\.yarnrc.*|\.pnpmfile\.[cm]?js|rust-toolchain(\.toml)?|postcss\.config\..*|"
                     r"babel\.config\..*|\.babelrc.*|tailwind\.config\..*|Dockerfile\..*|.+\.dockerignore|docker-compose\.override\.ya?ml)(/|$)")

PUSH = "back/src/push.rs"
JUGGLUCO = "back/src/adapters/juggluco_legacy.rs"
MAIN = "back/src/main.rs"
HEALTH = "back/src/health.rs"
# The health check is the only code that may open a raw connection, and only with these two lines: to the server itself
HEALTH_LINES = {"use std::net::TcpStream;", "let mut stream = TcpStream::connect_timeout(&([127, 0, 0, 1], 8080).into(), TIMEOUT)?;"}
# The report engine of the web app: WebAssembly built from core/report in the same Dockerfile. Only these files open and load it
REPORT, REPORT_DOOR = "web/src/lib/report.ts", "core/report/src/web.rs"
# The same for the alarms, built from core/glucose
ALARMS, ALARMS_DOOR = "web/src/lib/alertEngine.ts", "core/glucose/src/web.rs"
# Its fonts and the logo
REPORT_ART = {"core/report/src/scene.rs", "core/report/src/pages.rs"}
SHELL = {"docker/publish.sh", "back/scripts/backup.sh"}

# (where it applies, what it does, pattern, the only files where it is expected)
RUST, WEB, ANY = (".rs", ".toml"), (".ts", ".tsx", ".js", ".mjs", ".cjs", ".html", ".css", ".svg", ".json", ".webmanifest"), ()
RULES = [
    (RUST, "runs programs", r"\bCommand\b|\bprocess::(Command|\*)|\b(tokio|std)::process::\{|\bexecv\w*|\bposix_spawn\w*", set()),
    (RUST, "uses unsafe or foreign code", r"\bunsafe\b|\blibc::|\blibloading\b|\bglobal_asm!|\basm!", set()),
    (RUST, "uses unsafe or foreign code", r"\bextern\s+\"", {REPORT_DOOR, ALARMS_DOOR}),
    (RUST, "opens connections", r"\breqwest\b", {PUSH, JUGGLUCO, "back/Cargo.toml"}),
    (RUST, "opens connections", r"\bTcpStream\b", {HEALTH}),
    (RUST, "opens connections or forwards traffic", r"\b(TcpSocket|UdpSocket|UnixStream|UnixListener|UnixDatagram|ToSocketAddrs|lookup_host)\b"
     r"|\bcopy_bidirectional\w*|\bsocket2\b|\b(tokio_)?tungstenite\b|\bhyper(_util)?::|\bureq\b|\bquinn\b|\brussh\b|\bssh2\b|\blibp2p\b", set()),
    (RUST, "hides what it uses of the network", r"\b(tokio|std)::net::\*|\b(tokio|std)::(net|process)\s+as\b|\b(tokio|std)::(net|process)\s*;|\buse\s+(tokio|std)(::\*|\s+as\b)", set()),
    (RUST, "opens a port", r"\bTcpListener\b|\baxum_server\b|\bUPnP\b|\bigd(_next)?\b", {MAIN}),
    (RUST, "embeds another file", r"\binclude(_bytes|_str)?!|\bproc-macro\s*=|^\s*build\s*=|#\[\s*path\b", REPORT_ART),
    (WEB, "runs text as code", r"\beval\b|\bnew\s+Function\b|\bFunction\s*\(|\bsetTimeout\(\s*['\"`]|\bdocument\.write|\bjavascript:|\bsrcdoc\b|\bimportScripts\b", set()),
    (WEB, "runs compiled code", r"\bWebAssembly\b", {REPORT, ALARMS}),
    (WEB, "inserts raw HTML", r"dangerouslySetInnerHTML|\b(inner|outer)HTML\b|insertAdjacentHTML", {"web/src/components/PairDevicePanel.tsx"}),
    (WEB, "opens connections", r"\bfetch\b(?!-)", {"web/src/lib/nivela.ts", "web/src/lib/juggluco.ts", "web/src/lib/push.ts", REPORT}),
    (WEB, "opens connections", r"\bEventSource\b(?!\s+no\b)", {"web/src/lib/nivela.ts"}),
    (WEB, "opens connections", r"\bWebSocket\b|\bWebTransport\b|\bsendBeacon\b|\bRTC\w*Connection\b|\bXMLHttpRequest\b|\bSharedWorker\b|\bnew\s+Worker\b", set()),
    (WEB, "loads something from another page", r"<(iframe|embed|object|base)\b|<script[^>]*\bsrc\s*=\s*[\"'](?!/src/main\.tsx[\"'])|\bimport\(|@import\s+(url|['\"]https?:)", set()),
    (WEB, "points to another site without saying http", r"[\"'`(=]\s*//[\w$\[]", set()),
    (WEB, "sends data or people to another page", r"\bnew\s+Image\b|\bwindow\.open\b|\blocation\s*=(?!=)|\blocation\.(href\s*=(?!=)|assign\b|replace\b)|<form[^>]*\baction\b|http-equiv\s*=\s*[\"']?refresh", set()),
    (WEB, "decodes hidden content", r"\batob\b|\bfromCharCode\b|\bunescape\b", {"web/src/lib/push.ts"}),
    (WEB, "runs programs or reads files while building", r"child_process|['\"`]node:\w+['\"`]|from\s+['\"](fs|net|http|https|os|vm|dns|tls|worker_threads)(/\w+)?['\"]|\brequire\(|\bprocess\.(env|binding|mainModule)", set()),
    (ANY, "runs downloaded or hidden text", r"\beval\s|/dev/udp/|\|\s*(sudo\s+)?(ba|z|da)?sh\b|\|\s*(sudo\s+)?(python3?|perl|node)\b|base64\s+(-d|--decode|-D)\b|\bxxd\s+-r", {"web/src/components/PairDevicePanel.tsx"}),
    (ANY, "opens a tunnel or forwards ports", r"\b(ngrok|cloudflared|frpc?|frps|chisel|socat|ncat|netcat|autossh|localtunnel|bore\.pub|zrok|iptables|nftables|nsenter|proxychains)\b|\bssh\s+-\w*[RLD]\b|\bnc\s+-", set()),
]
SHELL_RULE = re.compile(r"\b(curl|wget|nc|telnet|apt|apt-get|pip3?|npm|npx|pnpm|docker|ssh|scp|crontab|systemctl|chown|sudo)\b|/dev/tcp/")

URL = re.compile(r"\b(?:https?|wss?|ftp)://([^/\s\"'`<>)\\]+)([^\s\"'`<>)\\]*)", re.I)
IPV4 = re.compile(r"(?<![\w.])(\d{1,3}(?:\.\d{1,3}){3})(?![\w.])")
HOSTS = {"localhost", "127.0.0.1", "nivela.example.com", "www.w3.org"}
GITHUB = {"github.com": "/DawntDev/Nivela", "api.github.com": "/repos/DawntDev/Nivela", "raw.githubusercontent.com": "/DawntDev/Nivela/master"}
FILE_HOSTS = {
    PUSH: {"fcm.googleapis.com"}, "back/src/api/mod.rs": {"fcm.googleapis.com"},
    "web/vite.config.ts": {""},  # «http:// o https://:» inside a message
}

# docker-compose.yml is copied as is to people's servers: any line outside this list fails
COMPOSE = {
    "services:", "nivela:", "image: dawntdev/nivela:latest", "container_name: nivela", "restart: unless-stopped", "network_mode: bridge",
    "env_file:", "- .env", "ports:", '- "${NIVELA_PORT:-8088}:8080"', "volumes:", "- ./data:/data",
}
BASES = {"node:22-bookworm-slim", "rust:1-slim-bookworm", "gcr.io/distroless/cc-debian13"}
# The image has no shell: the server starts directly and checks its own health
HEALTHCHECK = r'(--[\w-]+=\d+s\s+)*CMD \["nivela-back", "health"\]'
BUILD_SCRIPTS = {"esbuild", "@tailwindcss/oxide"}
NPM_SCRIPTS = {"dev": "vite --host", "build": "tsc -b && vite build", "preview": "vite preview --host"}


def check_hidden(name: str, text: str) -> None:
    for number, line in enumerate(text.removeprefix("\ufeff").splitlines(), 1):
        if hidden := {f"U+{ord(c):04X}" for c in line if ord(c) in OVERRIDES | INVISIBLE}:
            errors.append(f"{show(name)}:{number} has invisible characters ({', '.join(sorted(hidden))})")


def check_code(name: str, path: Path, text: str | None) -> None:
    if path.is_symlink():
        errors.append(f"{show(name)} is a link to another file")
        return
    if text is None:
        if not (name.startswith("web/public/") and path.suffix in {".png", ".ico", ".webp", ".jpg"}) and not is_font(name, path):
            errors.append(f"{show(name)} is a binary or too large: only source code belongs here")
        return
    check_hidden(name, text)
    if AUTORUN.search(name):
        errors.append(f"{show(name)} runs code or changes settings while building")
    if path.suffix == ".md" or name in {"web/pnpm-lock.yaml", "back/Cargo.lock"}:
        return
    for number, line in enumerate(text.splitlines(), 1):
        where = f"{show(name)}:{number}"
        if name == HEALTH and "TcpStream" in line and line.strip() not in HEALTH_LINES:
            errors.append(f"{where} connects to something other than the server: {show(line)}")
        for suffixes, what, pattern, allowed in RULES:
            if name not in allowed and (not suffixes or path.suffix in suffixes) and re.search(pattern, line):
                errors.append(f"{where} {what}: {show(line)}")
        if path.suffix == ".sh" and name not in SHELL and not line.lstrip().startswith("#") and SHELL_RULE.search(line):
            errors.append(f"{where} uses the network or other programs: {show(line)}")
        for host, rest in URL.findall(line):
            host = host.lower().rsplit("@", 1)[-1].split(":")[0]
            prefix = GITHUB.get(host)
            github = prefix and re.match(re.escape(prefix) + r"(/|\?|#|$)", rest, re.I)
            # «http://${…}» takes the address from the settings; the files allowed to connect are limited above
            if host not in HOSTS | FILE_HOSTS.get(name, set()) and not github and not re.fullmatch(r"\$?\{[^}]*\}?", host):
                errors.append(f"{where} points to an address that is not allowed: {show(line)}")
        for ip in IPV4.findall(line):
            if ip not in {"0.0.0.0", "127.0.0.1"}:
                errors.append(f"{where} has a fixed IP address: {show(line)}")


def check_dockerfile(text: str) -> None:
    def bad(what: str, line: str) -> None:
        errors.append(f"Dockerfile {what}: {show(line)}")

    # The first line can replace the program that interprets the rest
    for line in text.splitlines():
        if re.match(r"#\s*(syntax|escape|check)\s*=", line, re.I) and line != "# syntax=docker/dockerfile:1":
            bad("changes how it is interpreted", line)
    lines = [s for s in re.sub(r"\\\n", " ", re.sub(r"(?m)^\s*#.*\n", "", text)).splitlines() if s.strip()]
    stages = {m[1].lower() for s in lines if (m := re.search(r"\bAS\s+(\w+)\s*$", s, re.I))}
    seen: dict[str, list[str]] = {}
    for line in lines:
        word, _, rest = line.strip().partition(" ")
        word, rest = word.upper(), rest.strip()
        seen.setdefault(word, []).append(rest)
        if word == "FROM":
            image = re.sub(r"^--platform=\$BUILDPLATFORM\s+", "", rest).split()[0]
            if image not in BASES:
                bad("starts from an image that is not allowed", line)
        elif word in {"COPY", "RUN"}:
            source = re.search(r"--from=(\S+)", rest)
            if source and source[1].lower() not in stages:
                bad("copies from another image", line)
            if re.search(r"--(mount|network|security)\b", rest):
                bad("asks for special permissions", line)
            if word == "RUN" and re.search(r"\b(curl|wget|git|nc|ssh|pip3?|npx|add-apt-repository|chmod\s+\S*s)\b|https?://|/dev/tcp/|cargo\s+install", rest):
                bad("downloads something while building", line)
            for package in re.findall(r"\bnpm\s+(.*?)(?:&&|;|$)", rest):
                if word == "RUN" and not re.fullmatch(r"install --global pnpm@\d+\.\d+\.\d+\s*", package):
                    bad("installs another program", line)
            if "pnpm install" in rest and "--frozen-lockfile" not in rest or re.search(r"cargo (build|test)", rest) and "--locked" not in rest:
                bad("does not use the lock files", line)
        elif word not in {"ARG", "ENV", "LABEL", "WORKDIR", "VOLUME", "EXPOSE", "HEALTHCHECK", "ENTRYPOINT"}:
            bad("uses an instruction that is not allowed", line)
    for word, expected in (("EXPOSE", ["8080"]), ("ENTRYPOINT", ['["nivela-back"]']), ("VOLUME", ['["/data"]'])):
        if seen.get(word) != expected:
            bad(f"no longer has exactly one {word} {expected[0]}", str(seen.get(word)))
    health = seen.get("HEALTHCHECK", [""])
    if len(health) != 1 or not re.fullmatch(HEALTHCHECK, health[0]):
        bad("the health check is not the server's own", str(health))
    # Without this, a server with no secret treats everyone as an administrator
    last = max((i for i, s in enumerate(lines) if s.strip().upper().startswith("FROM")), default=0)
    final = [w for s in lines[last:] if s.strip().upper().startswith("ENV") for w in s.split() if "NIVELA_ALLOW_OPEN_ADMIN" in w]
    if final != ["NIVELA_ALLOW_OPEN_ADMIN=false"]:
        bad("lets the server start without a secret", str(final))


def check_settings(root: Path) -> None:
    def text(name: str) -> str:
        path = root / name
        content = read(path) if path.is_symlink() or path.is_file() else None
        if content is None:
            errors.append(f"{name} is missing or cannot be read")
        return content or ""

    check_dockerfile(text("Dockerfile"))

    for line in text("docker-compose.yml").splitlines():
        if line.strip() and line.strip() not in COMPOSE and not line.lstrip().startswith("#"):
            errors.append(f"docker-compose.yml has a line that is not allowed: {show(line)}")

    ignored = [s.strip() for s in text(".dockerignore").splitlines() if s.strip() and not s.startswith("#")]
    allowed = {"!back/Cargo.toml", "!back/Cargo.lock", "!back/src", "!core/glucose/Cargo.toml", "!core/glucose/src",
               "!core/Cargo.toml", "!core/Cargo.lock", "!core/report/Cargo.toml", "!core/report/src", "!core/report/fonts", "!web", "!LICENSE.txt"}
    if ignored[:1] != ["*"] or {s for s in ignored if s.startswith("!")} - allowed or not {"web/.env", "web/.env.*", "web/node_modules", "web/dist"} <= set(ignored):
        errors.append(".dockerignore lets other files into the image")

    if len(re.findall(r"\bTcpListener::bind\b", text(MAIN))) != 1 or len(re.findall(r"\bTcpListener\b", text(MAIN))) != 2:
        errors.append(f"{MAIN} opens more than one port")

    try:
        package = json.loads(text("web/package.json") or "{}")
        manifests = {name: tomllib.loads(text(name)) for name in ("back/Cargo.toml", "core/glucose/Cargo.toml", "core/report/Cargo.toml")}
    except ValueError as e:
        errors.append(f"web/package.json or a Cargo.toml cannot be read: {show(str(e))}")
        return
    if package.get("scripts") != NPM_SCRIPTS:
        errors.append("web/package.json changes the commands that run while installing or building")
    if extra := package.keys() - {"name", "private", "version", "type", "scripts", "dependencies", "devDependencies"}:
        errors.append(f"web/package.json has sections that are not allowed: {show(', '.join(sorted(extra)))}")
    for group in ("dependencies", "devDependencies"):
        for name, version in package.get(group, {}).items():
            if not re.fullmatch(r"[\^~]?\d+(\.\d+){0,2}(-[\w.]+)?", str(version)):
                errors.append(f"web/package.json: {show(name)} does not come from the npm registry: {show(str(version))}")
    # Only for the browser build, and only to read what the page sends
    if manifests["core/report/Cargo.toml"].get("target") != {'cfg(target_arch = "wasm32")': {"dependencies": {"serde_json": "1"}}}:
        errors.append("core/report/Cargo.toml has other dependencies for some computers")
    for manifest, cargo in manifests.items():
        if extra := cargo.keys() - {"package", "dependencies", "dev-dependencies"} - ({"target"} if manifest == "core/report/Cargo.toml" else set()):
            errors.append(f"{manifest} has sections that are not allowed: {show(', '.join(sorted(extra)))}")
        for group in ("dependencies", "dev-dependencies"):
            for name, spec in cargo.get(group, {}).items():
                # The only crate of this repository, audited like the rest of the server
                if (manifest, group, name) == ("back/Cargo.toml", "dependencies", "nivela-glucose") and spec == {"path": "../core/glucose"}:
                    continue
                if isinstance(spec, dict) and spec.keys() - {"version", "features", "default-features", "optional"}:
                    errors.append(f"{manifest}: {show(name)} does not come from crates.io or uses another name")

    scripts, rest = set(), []
    for line in text("web/pnpm-workspace.yaml").splitlines():
        entry = re.fullmatch(r"  ['\"]?([@\w/.-]+)['\"]?: true", line)
        scripts.add(entry[1]) if entry else rest.append(line)
    if scripts - BUILD_SCRIPTS or [s for s in rest if s.strip()] != ["allowBuilds:"]:
        errors.append("web/pnpm-workspace.yaml lets other packages run code while installing")


def crates(root: Path) -> set[str]:
    found = set()
    for lock, own in (("back/Cargo.lock", {"nivela-back", "nivela-glucose"}), ("core/Cargo.lock", {"nivela-core", "nivela-glucose", "nivela-report"})):
        path = root / lock
        if path.is_symlink() or not path.is_file():
            errors.append(f"{lock} is missing: every build would use different dependencies")
            continue
        for p in tomllib.loads(path.read_text(encoding="utf-8")).get("package", []):
            source = p.get("source")
            if source != "registry+https://github.com/rust-lang/crates.io-index" and not (p["name"] in own and source is None):
                errors.append(f"The crate {show(p['name'])} does not come from crates.io: {show(str(source))}")
            found.add(f"{p['name']} {p['version']} (crates.io)")
    return found


def packages(root: Path) -> set[str]:
    path, found, current = root / "web/pnpm-lock.yaml", set(), ""
    if path.is_symlink() or not path.is_file():
        errors.append("web/pnpm-lock.yaml is missing: every build would use different dependencies")
        return found
    section = ""
    for line in path.read_text(encoding="utf-8").splitlines():
        if re.match(r"\S", line):
            section = line
            if line.split(":")[0] not in {"lockfileVersion", "settings", "importers", "packages", "snapshots"}:
                errors.append(f"web/pnpm-lock.yaml has a section that is not allowed: {show(line)}")
        elif section == "packages:" and (key := re.fullmatch(r"  ['\"]?(@?[^@'\"]+)@([^'\"]+?)['\"]?:", line)):
            current = f"{key[1]} {key[2]}"
            found.add(f"{current} (npm)")
            if not re.fullmatch(r"\d+\.\d+\.\d+[\w.+-]*", key[2]):
                errors.append(f"The package {show(current)} does not come from the npm registry")
        elif section == "packages:" and "resolution:" in line and not re.fullmatch(r"    resolution: \{integrity: sha512-[A-Za-z0-9+/=]+\}", line):
            errors.append(f"The package {show(current)} does not come from the npm registry: {show(line)}")
    return found


def check_workflow(text: str) -> None:
    """The Docker Hub token is only for the job that publishes a version, and that job waits for the checks."""
    jobs = re.split(r"(?m)^  (?=[\w-]+:\s*$)", text.split("\njobs:\n", 1)[-1])
    for job in jobs:
        if "secrets." in job and not (job.startswith("publish:") and "if: startsWith(github.ref, 'refs/tags/server-v')" in job
                                      and "needs: [audit, image]" in job):
            errors.append(f"{WORKFLOW} uses a secret outside the job that publishes versions")
    if "pull_request_target" in text or re.search(r":\s*write\b|write-all", text):
        errors.append(f"{WORKFLOW} asks for more permissions than it needs")


def check_pull_request(root: Path, base: Path, now: dict[str, Path]) -> None:
    before = files(base)
    for name in sorted(now.keys() | before.keys()):
        new, old = now.get(name), before.get(name)
        if new and old and same(new, old):
            continue
        if name in REVIEW:
            warnings.append(f"{show(name)} decides what runs on people's servers: review it line by line")
    current = crates(root) | packages(root)
    found = len(errors)
    known = crates(base) | packages(base)
    del errors[found:]  # problems that master already had are not from this pull request
    for item in sorted(current - known):
        warnings.append(f"New or updated dependency: {show(item)}")


def main() -> int:
    root = Path(sys.argv[1]).resolve()
    now = files(root)
    scope = {n: p for n, p in now.items() if n.startswith(SCOPE) or n in IMAGE_FILES or AUTORUN.search(n) and "/" not in n}
    for name, path in scope.items():
        check_code(name, path, read(path))
    check_settings(root)
    if workflow := now.get(WORKFLOW):
        check_workflow(read(workflow) or "")
    if "--base" in sys.argv:
        check_pull_request(root, Path(sys.argv[sys.argv.index("--base") + 1]).resolve(), now)
    else:
        crates(root), packages(root)

    for kind, items in (("warning", warnings), ("error", errors)):
        for item in dict.fromkeys(items):
            print(f"::{kind}::{item}")
    print(f"{len(scope)} files audited, {len(set(errors))} problems, {len(set(warnings))} warnings")
    return 1 if errors else 0


if __name__ == "__main__":
    sys.exit(main())
