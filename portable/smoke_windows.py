"""Run Start.bat from the final ZIP on an unused Windows loopback port 2333."""
import json
import os
from pathlib import Path
import shutil
import socket
import subprocess
import sys
import tempfile
import time
from urllib.error import HTTPError, URLError
from urllib.request import build_opener, ProxyHandler, Request
from zipfile import ZipFile

BASE = "http://127.0.0.1:2333"
HTTP = build_opener(ProxyHandler({}))

def read(path):
    request = Request(BASE + path, headers={"X-GGW-Management": "1"})
    with HTTP.open(request, timeout=3) as response:
        return response.read()

def ensure(condition, description):
    if not condition:
        raise RuntimeError(description)

def exercise(archive_path):
    ensure(os.name == "nt", "The portable launcher must be tested on Windows")
    with socket.socket() as sock:
        ensure(sock.connect_ex(("127.0.0.1", 2333)) != 0, "Port 2333 is already occupied")
    with tempfile.TemporaryDirectory(prefix="GGGateway clean ") as tmp:
        work = Path(tmp)
        destination = work / "全新 🐦 副本"
        with ZipFile(archive_path) as package:
            for item in package.namelist():
                parts = item.split("/")
                ensure(parts[0] == "GGGateway-2333" and ".." not in parts, "Unexpected archive root")
                ensure(parts[1].casefold() not in {"data", ".git", ".env"}, "Archive contains local state")
            package.extractall(destination)
        app = destination / "GGGateway-2333"
        ensure(not (app / "data").exists(), "Bundle contains existing data")
        ensure((app / "VERSION").read_text(encoding="ascii").strip().startswith("v"), "Missing release tag")
        ensure((app / "portable-files.sha256").is_file(), "Missing update file list")
        extension = app / "gggateway-monitor"
        manifest = json.loads((extension / "manifest.json").read_text(encoding="utf-8"))
        script = (extension / "index.js").read_text(encoding="utf-8")
        ensure(manifest["js"] == "index.js" and BASE in script, "Monitor entry or address is incorrect")
        # 用户解压即可用：签名组件必须在包里，且能正常回答 --check。
        signer = app / "bin" / "waa-signer.exe"
        ensure(signer.is_file(), "Bundle is missing bin/waa-signer.exe")
        probe = subprocess.run(
            [str(signer), "-check"], capture_output=True, text=True, timeout=120,
        )
        ensure(probe.returncode == 0, "Bundled signing component failed its own --check")
        ensure('"ok":true' in probe.stdout.replace(" ", ""), "Bundled signing component is not usable")
        exercise_launchers(work, app)
    print("Portable fresh install, directory migration and both launch modes passed")


def exercise_launchers(work, app):
    for open_browser in (False, True):
        if open_browser:
            # Upgrade into a second copy while the old signer still exists.
            moved = work / "新版 目录" / app.name
            shutil.copytree(app, moved)
            app = moved
        with socket.socket() as sock:
            ensure(sock.connect_ex(("127.0.0.1", 2333)) != 0, "Port 2333 is already occupied")
        launcher_log = work / ("double-click.log" if open_browser else "no-browser.log")
        env = {**os.environ, "TEMP": str(work), "TMP": str(work), "GGW_SMOKE_START": str(app / "Start.bat")}
        command = 'cmd.exe /d /c call "%GGW_SMOKE_START%"'
        if open_browser:
            # Exercise the exact double-click arguments without opening a user's browser in CI.
            env["JAVA_TOOL_OPTIONS"] = "-Djava.awt.headless=true"
        else:
            command += " --no-browser"
        with launcher_log.open("wb") as output:
            process = subprocess.Popen(
                command, stdin=subprocess.DEVNULL,
                cwd=work, env=env, stdout=output, stderr=subprocess.STDOUT,
            )
        try:
            deadline = time.monotonic() + 60
            while time.monotonic() < deadline:
                if process.poll() is not None:
                    raise RuntimeError(f"Portable launcher exited with code {process.returncode} before serving")
                try:
                    if json.loads(read("/health")).get("ok"):
                        break
                except (OSError, URLError):
                    pass
                time.sleep(0.3)
            else:
                raise RuntimeError("Portable gateway did not become healthy")
            prefs = json.loads((app / "data" / "preferences.json").read_text(encoding="utf-8"))["preferences"]
            signer = Path(prefs["config"]["signerExecutable"])
            ensure(signer.samefile(app / "bin" / "waa-signer.exe"), "Signer still points to a different installation")
            if open_browser:
                original["config"]["signerExecutable"] = str(signer)
                ensure(original == prefs, "Migration changed settings beyond the bundled signer path")
                continue
            original = prefs
            page = read("/").decode("utf-8")
            ensure("GGGateway" in page and "本地管理" in page, "Wrong management page")
            ensure('id="modelsRefresh"' in page and 'id="recordFilterMenu"' in page, "Outdated model controls")
            update = json.loads(read("/__ggw/update"))
            ensure('id="updateButton"' in page and 'id="updateDialog"' in page, "Missing update controls")
            if update["supported"]:
                ensure(update["current"] == (app / "VERSION").read_text().strip(), "Incorrect installed version")
            status = json.loads(read("/__ggw/status"))
            ensure(status["phase"] == "RUNNING" and status["baseUrl"] == BASE + "/v1", "Incorrect service address or phase")
            ensure(status["accounts"] == [] and status["active"] == 0, "Expected an empty fresh install")
            ensure(status["monitorPort"] is None and 'id="monitorPanel"' in page, "Unexpected monitor setup")
            results = json.loads(read("/__ggw/results?page=1"))
            ensure(results["total"] == 0 and results["pageSize"] == 10, "Unexpected initial history")
            ensure(results["maxStorageBytes"] == 200_000_000, "Unexpected record limit")
            ensure((app / "data").is_dir() and not (work / "data").exists(), "Data is not local to the extracted copy")
            try:
                read("/v1/models")
            except HTTPError as error:
                ensure(error.code == 401, "Unexpected response for an unauthenticated API request")
            else:
                raise RuntimeError("Unauthenticated model listing unexpectedly succeeded")
        except Exception:
            sys.stderr.buffer.write(launcher_log.read_bytes()[-4096:])
            raise
        finally:
            if process.poll() is None:
                subprocess.run(["taskkill", "/PID", str(process.pid), "/T", "/F"], capture_output=True, check=True)
            process.wait(timeout=20)


if __name__ == "__main__":
    exercise(Path(sys.argv[1]))
