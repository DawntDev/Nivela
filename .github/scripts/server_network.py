"""Runs the server image, uses it, and checks that it keeps to itself.

  python3 server_network.py IMAGE

Fails if the container connects anywhere, asks for DNS, opens a port other than 8080 or runs another program, and if the
image has files, settings or addresses that should not be there. Without JUGGLUCO_URL or push subscriptions, the server has
no reason to start a connection. Needs Docker; the image it builds with strace and its container
are removed at the end.
"""

import hashlib
import json
import re
import subprocess
import sys
import tarfile
import tempfile
import time
import urllib.error
import urllib.request
import uuid
from pathlib import Path

BASE = "gcr.io/distroless/cc-debian13"
SECONDS = 40
SECRET = "ci-" + uuid.uuid4().hex
PROGRAMS = {"/usr/local/bin/nivela-back"}
# The image has no shell or package manager: strace and cat come with their own libraries, in a folder apart
TOOLS = """FROM debian:trixie-slim AS tools
RUN apt-get update -qq && apt-get install -y -qq --no-install-recommends strace >/dev/null \\
    && mkdir /trace && cp $(ldd /usr/bin/strace /bin/cat | grep -o '/[^ :]*\\.so[^ ]*' | sort -u) /usr/bin/strace /bin/cat /trace/ \\
    && mv /trace/ld-linux-* /trace/ld
FROM {image}
COPY --from=tools /trace /trace
"""
TOOL = ("/trace/ld", "--library-path", "/trace")
OUR_FILES = re.compile(r"(app(/LICENSE\.txt|/web(/.*)?)?|data|usr/local/bin/nivela-back)")
# Docker creates them for the server: they must be plain folders that only the administrator can write to
FOLDERS, FOLDER = {"usr/local", "usr/local/bin"}, (tarfile.DIRTYPE, 0o755, 0, "", hashlib.sha256(b"").hexdigest())
ENV = {"PATH", "SSL_CERT_FILE", "NIVELA_ADDR", "NIVELA_DB_PATH", "NIVELA_WEB_DIST", "NIVELA_ALLOW_OPEN_ADMIN"}
# Links to documentation and XML names that the libraries carry inside
WEB_HOSTS = {"www.w3.org", "react.dev", "api.github.com", "raw.githubusercontent.com", "localhost", "tailwindcss.com"}
bad: list[str] = []


def docker(*args: str, check: bool = True, **kw) -> subprocess.CompletedProcess:
    return subprocess.run(["docker", *args], capture_output=True, text=True, check=check, **kw)


def contents(image: str, tmp: Path) -> dict[str, tuple]:
    container = docker("create", image, "true").stdout.strip()
    path = tmp / f"{uuid.uuid4().hex}.tar"
    try:
        docker("export", "-o", str(path), container)
    finally:
        docker("rm", container)
    found = {}
    with tarfile.open(path) as tar:
        for m in tar:
            data = tar.extractfile(m).read() if m.isreg() else b""
            found[m.name.removeprefix("./").rstrip("/")] = (m.type, m.mode, m.uid, m.linkname, hashlib.sha256(data).hexdigest())
            if m.name.startswith("app/web/") and m.name.endswith((".js", ".html", ".css")):
                for host in re.findall(r"\b(?:https?|wss?)://([\w.-]+)", data.decode("utf-8", "replace")):
                    if host.lower() not in WEB_HOSTS:
                        bad.append(f"the web app has an address that is not allowed: {host} in {m.name}")
    path.unlink()
    return found


def check_image(image: str, tmp: Path) -> None:
    config = json.loads(docker("image", "inspect", image).stdout)[0]["Config"]
    expected = {"ExposedPorts": {"8080/tcp": {}}, "Entrypoint": ["nivela-back"], "Volumes": {"/data": {}}, "Cmd": None, "OnBuild": None}
    for key, value in expected.items():
        if (config.get(key) or None) != value:
            bad.append(f"{key} is {config.get(key)} instead of {value}")
    if extra := {e.split("=")[0] for e in config.get("Env") or []} - ENV:
        bad.append(f"the image sets other variables: {sorted(extra)}")
    if config.get("Healthcheck", {}).get("Test") != ["CMD", "nivela-back", "health"]:
        bad.append(f"the health check is {config.get('Healthcheck')}")
    name = f"nivela-check-{uuid.uuid4().hex[:8]}"
    try:
        if docker("run", "--name", name, "--network", "none", image, check=False, timeout=20).returncode != 1:
            bad.append("it does not refuse to start without a secret")
    except subprocess.TimeoutExpired:
        bad.append("it starts without a secret")
    finally:
        docker("rm", "-f", "-v", name, check=False)

    docker("pull", "-q", BASE)
    base = contents(BASE, tmp)
    for name, entry in contents(image, tmp).items():
        # Docker creates these in every container
        if name in {".dockerenv", "etc/hostname", "etc/hosts", "etc/resolv.conf", "etc/mtab"} or name.split("/")[0] in {"dev", "proc", "sys"}:
            continue
        if entry[1] & 0o6000 and base.get(name) != entry:
            bad.append(f"{name} can gain administrator permissions")
        if name in FOLDERS and entry == FOLDER:
            continue
        if not OUR_FILES.fullmatch(name) and base.get(name) != entry:
            bad.append(f"{name} is not in {BASE} or was changed")


def call(port: str, method: str, path: str, body=None, key: str = SECRET) -> int:
    data = None if body is None else json.dumps(body).encode()
    req = urllib.request.Request(f"http://127.0.0.1:{port}{path}", data, {"content-type": "application/json", "api-secret": key}, method=method)
    try:
        with urllib.request.urlopen(req, timeout=10) as res:
            if "stream" not in path:
                res.read()
            return res.status
    except urllib.error.HTTPError as e:
        return e.code


def check_trace(trace: str) -> tuple[int, int]:
    """Number of times the port was opened and programs started, to know that the check really watched something."""
    ports, programs = 0, 0
    for line in trace.splitlines():
        if "resumed>" in line:
            continue
        if re.search(r"\bexecve(at)?\(", line):
            program = re.search(r'execve\("([^"]+)"', line)
            found = re.search(r"= 0$", line) or "unfinished" in line
            if program and program[1] in PROGRAMS:
                programs += 1
            elif found:
                bad.append(f"runs another program: {line}")
        elif "io_uring_setup(" in line or "AF_PACKET" in line or re.search(r"socket\(AF_INET6?, SOCK_(RAW|DGRAM)", line):
            bad.append(f"uses the network in a way it does not need: {line}")
        elif re.search(r"\b(connect|sendto|sendmsg|sendmmsg)\(", line) and re.search(r"sa_family=AF_INET6?", line):
            bad.append(f"connects to another computer: {line}")
        elif re.search(r"\bbind\(", line) and re.search(r"sa_family=AF_INET6?", line):
            if "htons(8080)" in line:
                ports += 1
            else:
                bad.append(f"opens another port: {line}")
    return ports, programs


def main() -> int:
    image = sys.argv[1]
    name = f"nivela-check-{uuid.uuid4().hex[:8]}"
    with tempfile.TemporaryDirectory() as folder:
        tmp = Path(folder)
        check_image(image, tmp)
        (tmp / "Dockerfile").write_text(TOOLS.replace("{image}", image))
        docker("build", "-q", "-t", name, str(tmp))
    output, trace, codes = "", "", {}
    try:
        calls = "trace=execve,execveat,socket,bind,connect,sendto,sendmsg,sendmmsg,io_uring_setup"
        docker("run", "-d", "--name", name, "-p", "127.0.0.1::8080", "-e", f"NIVELA_API_SECRET={SECRET}", "--entrypoint", TOOL[0], name,
               *TOOL[1:], "/trace/strace", "-f", "-qq", "-s", "200", "-e", calls, "-o", "/trace/log", "nivela-back")
        start, now = time.time(), int(time.time() * 1000)
        port = docker("port", name, "8080/tcp").stdout.strip().rsplit(":", 1)[-1]
        for _ in range(30):
            try:
                if call(port, "GET", "/health") == 200:
                    break
            except OSError:
                time.sleep(0.5)
        # Normal use, and a few requests that try to make it go out
        entry = {"sgv": 123, "date": now, "type": "sgv", "device": "http://198.51.100.7/x", "direction": "Flat"}
        for method, path, body, key in [
            ("GET", "/", None, SECRET), ("POST", "/api/v1/entries", [entry], SECRET), ("POST", "/api/nivela/entries", [entry], SECRET),
            ("GET", "/api/nivela/overview?hours=24", None, SECRET), ("GET", "/api/nivela/report", None, SECRET),
            ("GET", "/api/nivela/admin/backup", None, SECRET), ("GET", "/api/nivela/admin/backup", None, "wrong"),
            ("GET", "/api/nivela/devices", None, "wrong"), ("GET", "/api/nivela/devices", None, ""), ("GET", "/api/nivela/stream", None, SECRET),
            ("POST", "/api/nivela/mesh/heartbeat", {"nodeId": "ci", "url": "http://198.51.100.7/x"}, SECRET),
            ("GET", "/..%2f..%2f..%2fetc/passwd", None, SECRET),
        ]:
            codes[f"{method} {path} ({'secret' if key == SECRET else key or 'no key'})"] = call(port, method, path, body, key)
        time.sleep(max(0, SECONDS - (time.time() - start)))
        if docker("inspect", "-f", "{{.State.Running}}", name).stdout.strip() != "true":
            bad.append("the server stopped on its own")
        else:
            listening = {int(line.split()[1].rsplit(":", 1)[1], 16) for line in
                         docker("exec", name, *TOOL, "/trace/cat", "/proc/net/tcp", "/proc/net/tcp6").stdout.splitlines() if line.split()[3:4] == ["0A"]}
            if listening != {8080}:
                bad.append(f"listens on ports {sorted(listening)} instead of 8080")
            trace = docker("exec", name, *TOOL, "/trace/cat", "/trace/log").stdout
            if (health := docker("inspect", "-f", "{{.State.Health.Status}}", name).stdout.strip()) != "healthy":
                bad.append(f"the health check says {health}")
        log = docker("logs", name, check=False)
        output = log.stdout + log.stderr
    finally:
        docker("rm", "-f", "-v", name, check=False)
        docker("rmi", "-f", name, check=False)

    ports, programs = check_trace(trace)
    if ports != 1 or programs != 1:
        bad.append(f"the check is not valid: port opened {ports} times, {programs} programs seen")
    for path, code in codes.items():
        wrong_key = not path.endswith("(secret)")
        if wrong_key and code != 401 or not wrong_key and "GET" in path and code != 200 and "passwd" not in path:
            bad.append(f"answers {code} to {path}")

    for item in dict.fromkeys(bad):
        print(f"::error::The image: {item[:300]}".replace("\n", " "))
    if bad:
        print(json.dumps(codes, indent=1))
        print(output[-3000:].replace("::", ": :"))
        return 1
    print(f"OK: {SECONDS} s with {len(codes)} requests, no outgoing connections, only port 8080, no other programs or files.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
