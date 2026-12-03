"""Start an isolated NeoForge/Velocity fixture and run the socket-level probe."""

import argparse
from contextlib import ExitStack
import hashlib
import json
import os
from pathlib import Path
import secrets
import shutil
import socket
import subprocess
import sys
import time
from urllib.parse import urlencode
from urllib.request import Request, urlopen


USER_AGENT = "AutoModpackVelocity CI (https://github.com/Skidamek/AutoModpackVelocity)"
NEOFORGE_VERSION = "21.1.268"
NEOFORGE_INSTALLER = (
    "https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.268/neoforge-21.1.268-installer.jar",
    "6e9da1f350ab34b303ebdec2d446389bd176632d84b61f7ba52eb5a80086c8ff",
)
VELOCITY = (
    "https://fill-data.papermc.io/v1/objects/0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75/velocity-4.3.1-45.jar",
    "0844bcabdcdb4f5b875906fd4c3365bc1bb76918e42bc595ed88ad195258dd75",
)
LOGIN_PHASE_PROXY = (
    "https://cdn.modrinth.com/data/7wsZKGbN/versions/qkHSx49t/LoginPhaseProxy-0.2.1-beta.jar",
    "72830297c2e748a37f193487781875c396a9a49aa82eab6881f74c077a51d62494ed6540cc7dd165e6a2bd38cc225fdf59eb5b34fb8026d4ff1a9357815476ea",
)
AUTOMODPACK = (
    "https://cdn.modrinth.com/data/k68glP2e/versions/s49Ma0rZ/automodpack-5.0.0-rc.7.jar",
    "29aeedfac5b4dec1f62d4ccba574c34aaccbe0f5b7be81c4a046c8c59b77eff9207c99d4dda372df753bb19fe1bc5479d8cc9186f6737b83c97cae92445f9ff1",
)
PROXY_COMPATIBLE_FORGE = (
    "https://cdn.modrinth.com/data/vDyrHl8l/versions/qiZ49HIW/proxy-compatible-forge-1.3.1.jar",
    "dba5b70fedcb0f5fdc014801ab43e6d048f24b531de8aea5b70ea223760b66ae9fba3033c2ccd9d78793b9ea2f9d3b47ae1f4caa95aa129d989f97e63636b4ab",
)


def open_url(url):
    return urlopen(Request(url, headers={"User-Agent": USER_AGENT}), timeout=60)


def read_json(url):
    with open_url(url) as response:
        return json.load(response)


def install_artifact(target, artifact):
    url, expected_hash = artifact
    target.parent.mkdir(parents=True, exist_ok=True)
    with open_url(url) as response, target.open("wb") as destination:
        shutil.copyfileobj(response, destination)
    algorithm = {64: "sha256", 128: "sha512"}[len(expected_hash)]
    with target.open("rb") as contents:
        actual = hashlib.file_digest(contents, algorithm).hexdigest()
    if actual != expected_hash:
        raise RuntimeError(f"{algorithm} mismatch for {url}")
    print(f"Verified {url}", flush=True)


def latest_velocity():
    base = "https://fill.papermc.io/v3/projects/velocity/versions"
    for entry in read_json(base)["versions"]:
        version = entry["version"]["id"]
        if not version.endswith("-SNAPSHOT") and entry["builds"]:
            build = max(entry["builds"])
            download = read_json(f"{base}/{version}/builds/{build}")["downloads"]["server:default"]
            return download["url"], download["checksums"]["sha256"]
    raise RuntimeError("No stable Velocity build found")


def latest_automodpack():
    filters = urlencode({"loaders": '["neoforge"]', "game_versions": '["1.21.1"]'})
    versions = read_json(f"https://api.modrinth.com/v2/project/k68glP2e/version?{filters}")
    compatible = [version for version in versions if version["version_type"] in {"release", "beta"}]
    latest = max(compatible, key=lambda version: version["date_published"])
    download = next(file for file in latest["files"] if file["primary"])
    return download["url"], download["hashes"]["sha512"]


def configure(backend, proxy, host, backend_port, proxy_port):
    secret = secrets.token_hex(32)
    address = f"[{host}]" if ":" in host else host
    # PCF 1.3.1 compares the peer's textual address. Linux Epoll may include %0.
    approved_proxies = ["0:0:0:0:0:0:0:1", "0:0:0:0:0:0:0:1%0"] if host == "::1" else [host]
    (backend / "eula.txt").write_text("eula=true\n", encoding="utf-8")
    (backend / "server.properties").write_text(
        f"server-ip={host}\nserver-port={backend_port}\nonline-mode=false\n"
        "view-distance=2\nsimulation-distance=2\n", encoding="utf-8"
    )
    (backend / "config").mkdir(exist_ok=True)
    (backend / "config/proxy-compatible-forge.toml").write_text(
        f'version = 2.0\n[forwarding]\nmode = "MODERN"\nsecret = "{secret}"\nenabled = true\n'
        f'approvedProxyHosts = {json.dumps(approved_proxies)}\n', encoding="utf-8"
    )
    (backend / "automodpack").mkdir(exist_ok=True)
    (backend / "automodpack/server.conf").write_text(
        'modpack-host: true\ngenerate-modpack-on-start: true\nrequire-modpack: true\n'
        'bind-address: ""\nbind-port: -1\nadvertised-endpoint-host: ""\nadvertised-endpoint-port: -1\n'
        'connection-mode: MAGIC\nvalidate-secrets: true\ndisable-internal-tls: false\n'
        'accept-proxy-protocol: false\n', encoding="utf-8"
    )
    (proxy / "forwarding.secret").write_text(secret, encoding="utf-8")
    (proxy / "velocity.toml").write_text(
        f'config-version = "2.9"\nbind = "{address}:{proxy_port}"\nonline-mode = false\n'
        'player-info-forwarding-mode = "modern"\nforwarding-secret-file = "forwarding.secret"\n'
        f'announce-forge = true\n[servers]\nneoforge = "{address}:{backend_port}"\ntry = []\n'
        '[forced-hosts]\nlocalhost = ["neoforge"]\n[advanced]\nlogin-ratelimit = 0\n', encoding="utf-8"
    )


def stop(process):
    if process.poll() is None:
        process.terminate()
        try:
            process.wait(timeout=20)
        except subprocess.TimeoutExpired:
            process.kill()
            process.wait(timeout=10)


def start(stack, command, directory, log_name, ready, timeout):
    log = directory / log_name
    output = stack.enter_context(log.open("wb"))
    process = subprocess.Popen(command, cwd=directory, stdin=subprocess.DEVNULL,
                               stdout=output, stderr=subprocess.STDOUT)
    stack.callback(stop, process)
    deadline = time.monotonic() + timeout
    while process.poll() is None and time.monotonic() < deadline:
        if ready in log.read_bytes():
            return
        time.sleep(1)
    raise RuntimeError(f"{directory.name} did not reach readiness; see {log}")


def require_free_ports(host, *ports):
    # Both ports bind only to loopback. Avoid probing existing servers.
    family = socket.AF_INET6 if ":" in host else socket.AF_INET
    for port in ports:
        with socket.socket(family) as listener:
            listener.bind((host, port))


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--plugin", required=True, type=Path)
    parser.add_argument("--workspace", required=True, type=Path)
    parser.add_argument("--accept-eula", required=True, action="store_true")
    parser.add_argument("--proxy-port", type=int, default=25565)
    parser.add_argument("--backend-port", type=int, default=27005)
    parser.add_argument("--ipv6", action="store_true")
    mode = parser.add_mutually_exclusive_group()
    mode.add_argument("--latest-velocity", action="store_true")
    mode.add_argument("--latest-automodpack", action="store_true")
    args = parser.parse_args()
    if not all(1 <= port <= 65535 for port in (args.proxy_port, args.backend_port)):
        parser.error("ports must be between 1 and 65535")
    if args.proxy_port == args.backend_port:
        parser.error("proxy and backend must use distinct loopback ports")
    root = args.workspace.resolve()
    if root.exists():
        parser.error("--workspace must be a new directory")
    plugin = args.plugin.resolve(strict=True)
    if not plugin.is_file():
        parser.error("--plugin must point to the built jar")
    host = "::1" if args.ipv6 else "127.0.0.1"
    require_free_ports(host, args.proxy_port, args.backend_port)

    backend = root / "neoforge"
    proxy = root / "velocity"
    install_artifact(backend / "installer.jar", NEOFORGE_INSTALLER)
    install_artifact(backend / "mods/automodpack.jar", latest_automodpack() if args.latest_automodpack else AUTOMODPACK)
    install_artifact(backend / "mods/proxy-compatible-forge.jar", PROXY_COMPATIBLE_FORGE)
    install_artifact(proxy / "velocity.jar", latest_velocity() if args.latest_velocity else VELOCITY)
    install_artifact(proxy / "plugins/loginphaseproxy.jar", LOGIN_PHASE_PROXY)
    shutil.copyfile(plugin, proxy / "plugins/automodpack-velocity.jar")
    configure(backend, proxy, host, args.backend_port, args.proxy_port)

    with (backend / "install.log").open("wb") as output:
        subprocess.run(["java", "-jar", "installer.jar", "--installServer"], cwd=backend, check=True,
                       stdout=output, stderr=subprocess.STDOUT, timeout=480)
    os_name = "win" if os.name == "nt" else "unix"
    neoforge_args = f"@libraries/net/neoforged/neoforge/{NEOFORGE_VERSION}/{os_name}_args.txt"
    with ExitStack() as stack:
        start(stack, ["java", "-Xms512m", "-Xmx2G", neoforge_args, "nogui"], backend,
              "server.log", b"Done (", 180)
        start(stack, ["java", "-Xmx512m", "-jar", "velocity.jar"], proxy,
              "server.log", b"Listening on", 45)
        subprocess.run([sys.executable, str(Path(__file__).with_name("rc7_probe.py")),
                        "--host", host, "--port", str(args.proxy_port), "--virtual-host", "localhost",
                        "--expect", "fixed", "--backend-port", str(args.backend_port), "--certificate",
                        str(backend / "automodpack/credentials/certificate.crt"),
                        f"--automodpack-version={'' if args.latest_automodpack else '5.0.0-rc.7'}",
                        "--object", "c5f4ffc9356a55296669e78ce72cad172642e370"],
                       check=True, timeout=120)


if __name__ == "__main__":
    main()
