"""Set up a new gateway phone: the part that needs a computer.

Over USB debugging it installs DataProxy and Shizuku, starts Shizuku's server
and opens DataProxy, then prints what is left to tap on the phone. Running it
again is harmless: whatever is already in place is skipped.

    python3 scripts/new_phone.py path/to/DataProxy.apk
    python3 scripts/new_phone.py --start-shizuku    # only if IP change needs Shizuku

Needs adb (Android platform-tools). Standard library only.
"""

from __future__ import annotations

import argparse
import glob
import hashlib
import http.client
import os
import posixpath
import shutil
import subprocess
import sys
import time
import urllib.request
from pathlib import Path
from typing import Callable, List, NamedTuple, Optional

DATAPROXY_PACKAGES = ("com.dataproxy", "com.dataproxy.debug")
DATAPROXY_ACTIVITY = "com.dataproxy.MainActivity"

SHIZUKU_PACKAGE = "moe.shizuku.privileged.api"
SHIZUKU_ACTIVITY = "moe.shizuku.manager.MainActivity"
SHIZUKU_SERVER = "shizuku_server"
SHIZUKU_URL = (
    "https://github.com/RikkaApps/Shizuku/releases/download/v13.6.0/"
    "shizuku-v13.6.0.r1086.2650830c-release.apk"
)
SHIZUKU_SHA256 = "6e273ab0e991c4e79bc8b1bbb9b9dd739ccac1a8712a541a214078886b7b790f"

CACHE_DIR = Path.home() / ".cache" / "dataproxy"
WINDOWS_ADB_GLOB = "/mnt/c/Users/*/AppData/Local/Android/Sdk/platform-tools/adb.exe"

USB_DEBUGGING = (
    "turn on USB debugging (Settings, Developer options), connect the cable "
    "and tap Allow on the phone"
)
AUTO_BLOCKER = (
    "On a Samsung phone, Auto Blocker blocks USB commands and installs: turn it off "
    "under Settings, Security and privacy, Auto Blocker."
)

Run = Callable[[List[str], float], "subprocess.CompletedProcess[str]"]


class SetupError(Exception):
    """What failed and what to do about it."""


class Device(NamedTuple):
    serial: str
    state: str
    model: str

    def __str__(self) -> str:
        return f"{self.serial} ({self.model})"


class Report:
    """One line per step, so a failure names the step it happened in."""

    step = "adb"

    def begin(self, step: str) -> None:
        self.step = step

    def done(self, text: str) -> None:
        print(f"{self.step}: done, {text}", flush=True)

    def already(self, text: str) -> None:
        print(f"{self.step}: already done, {text}", flush=True)


def run_command(cmd: List[str], timeout: float) -> "subprocess.CompletedProcess[str]":
    return subprocess.run(cmd, capture_output=True, text=True, errors="replace", timeout=timeout)


def one_line(result: "subprocess.CompletedProcess[str]") -> str:
    text = " ".join(f"{result.stdout} {result.stderr}".split())
    return text or f"exit code {result.returncode} and no output"


def checked_run(run: Run, cmd: List[str], timeout: float) -> "subprocess.CompletedProcess[str]":
    try:
        return run(cmd, timeout)
    except subprocess.TimeoutExpired:
        raise SetupError(
            f"{cmd[0]} did not finish within {timeout:.0f}s: check the cable and "
            "the phone's screen, then run this again."
        )
    except OSError as error:
        raise SetupError(f"could not run {cmd[0]}: {error}")


class Adb:
    def __init__(self, path: str, run: Run) -> None:
        self.path = path
        self.serial: Optional[str] = None
        self._run = run

    def __call__(self, *args: str, timeout: float = 60) -> "subprocess.CompletedProcess[str]":
        target = ["-s", self.serial] if self.serial else []
        return checked_run(self._run, [self.path, *target, *args], timeout)

    def refused(self, what: str, result: "subprocess.CompletedProcess[str]") -> SetupError:
        return SetupError(f"{what}: {one_line(result)}. {AUTO_BLOCKER}")

    def local_path(self, path: str) -> str:
        """A file on this computer, spelled the way this adb can open it."""
        if os.name == "nt" or not os.path.realpath(self.path).lower().endswith(".exe"):
            return path
        result = checked_run(self._run, ["wslpath", "-w", os.path.abspath(path)], 10)
        if result.returncode != 0:
            raise SetupError(f"wslpath could not convert {path}: {one_line(result)}")
        return result.stdout.strip()

    def package_path(self, package: str) -> Optional[str]:
        """The installed package's base.apk on the phone, or None when not installed."""
        result = self("shell", "pm", "path", package)
        paths = [
            line[len("package:"):]
            for line in result.stdout.split()
            if line.startswith("package:")
        ]
        if result.returncode == 0 and paths:
            return next((p for p in paths if p.endswith("/base.apk")), paths[0])
        # `pm path` says nothing at all about a package that is not there.
        if result.returncode in (0, 1) and not (result.stdout + result.stderr).strip():
            return None
        raise self.refused(f"could not ask the phone for {package}", result)

    def install(self, apk: str, name: str) -> None:
        result = self("install", "-r", self.local_path(apk), timeout=300)
        output = result.stdout + result.stderr
        if result.returncode == 0 and "Success" in output:
            return
        if "INSTALL_FAILED_UPDATE_INCOMPATIBLE" in output:
            raise SetupError(
                f"this {name} is signed with a different key than the one on the phone, "
                "nothing was changed. Use an APK signed with the same key. Uninstalling "
                "the old app would delete its gateway token, and the phone would enroll "
                f"again as a new one. adb said: {one_line(result)}"
            )
        raise self.refused(f"the phone did not install {name}", result)

    def open(self, package: str, activity: str) -> None:
        result = self("shell", "am", "start", "-W", "-n", f"{package}/{activity}")
        # `am start` can exit 0 and only print the error.
        if result.returncode != 0 or "Error" in result.stdout + result.stderr:
            raise self.refused(f"could not open {package}", result)

    def server_running(self) -> bool:
        result = self("shell", "pidof", SHIZUKU_SERVER)
        if result.returncode == 0 and result.stdout.strip():
            return True
        if result.returncode == 1 and not (result.stdout + result.stderr).strip():
            return False
        raise self.refused(f"could not look for {SHIZUKU_SERVER}", result)


def find_adb(option: Optional[str]) -> str:
    if option:
        found = shutil.which(option)
        if not found:
            raise SetupError(f"--adb {option} is not a program that can be run.")
        return found
    found = shutil.which("adb")
    if found:
        return found
    windows = sorted(glob.glob(WINDOWS_ADB_GLOB))
    if windows:
        return windows[0]
    raise SetupError("adb not found: install Android platform-tools or pass --adb PATH.")


def parse_devices(output: str) -> List[Device]:
    devices = []
    listed = False
    for line in output.splitlines():
        if line.startswith("List of devices"):
            listed = True
            continue
        parts = line.split()
        if not listed or len(parts) < 2:
            continue
        model = next((p[len("model:"):] for p in parts[2:] if p.startswith("model:")), "unknown model")
        devices.append(Device(parts[0], parts[1], model))
    return devices


def not_ready(device: Device) -> str:
    if device.state == "unauthorized":
        return (
            f"{device.serial} is unauthorized: unlock that phone and tap Allow on the "
            "USB debugging prompt, then run this again."
        )
    return (
        f"{device.serial} is in state '{device.state}': reconnect the cable, check that "
        "USB debugging is on and run this again."
    )


def pick_device(devices: List[Device], serial: Optional[str]) -> Device:
    if serial:
        for device in devices:
            if device.serial == serial:
                if device.state != "device":
                    raise SetupError(not_ready(device))
                return device
        raise SetupError(f"no phone with serial {serial}: {USB_DEBUGGING}. {AUTO_BLOCKER}")
    ready = [d for d in devices if d.state == "device"]
    # An unauthorized phone is likely the new one: do not quietly set up another.
    for device in devices:
        if device.state == "unauthorized":
            others = ", ".join(map(str, ready))
            hint = f" To set up one of these instead, pass --serial: {others}." if ready else ""
            raise SetupError(not_ready(device) + hint)
    if len(ready) > 1:
        raise SetupError(f"several phones, pass --serial: {', '.join(map(str, ready))}")
    if ready:
        return ready[0]
    if devices:
        raise SetupError(not_ready(devices[0]))
    raise SetupError(f"no phone found: {USB_DEBUGGING}. {AUTO_BLOCKER}")


def sha256_file(path: str) -> str:
    digest = hashlib.sha256()
    with open(path, "rb") as file:
        for chunk in iter(lambda: file.read(1 << 20), b""):
            digest.update(chunk)
    return digest.hexdigest()


def shizuku_apk(option: Optional[str]) -> str:
    """Path of a Shizuku APK whose checksum has just been verified."""
    if option:
        if not os.path.isfile(option):
            raise SetupError(f"--shizuku-apk {option}: no such file.")
        check_shizuku(option, option)
        return option
    cached = CACHE_DIR / "shizuku-13.6.0.apk"
    if cached.is_file() and sha256_file(str(cached)) == SHIZUKU_SHA256:
        return str(cached)
    partial = cached.with_name(cached.name + ".part")
    try:
        CACHE_DIR.mkdir(parents=True, exist_ok=True)
        with urllib.request.urlopen(SHIZUKU_URL, timeout=60) as response:
            with open(partial, "wb") as file:
                shutil.copyfileobj(response, file)
    except (OSError, http.client.HTTPException) as error:
        raise SetupError(
            f"could not download Shizuku ({error}): fetch {SHIZUKU_URL} yourself and "
            "pass --shizuku-apk PATH."
        )
    try:
        check_shizuku(str(partial), SHIZUKU_URL)
    except SetupError:
        partial.unlink()
        raise
    os.replace(partial, cached)
    return str(cached)


def check_shizuku(path: str, source: str) -> None:
    actual = sha256_file(path)
    if actual != SHIZUKU_SHA256:
        raise SetupError(
            f"refusing to install {source}: its sha256 is {actual}, the official "
            f"Shizuku 13.6.0 has {SHIZUKU_SHA256}."
        )


def package_with_apk(adb: Adb, digest: str) -> Optional[str]:
    """The DataProxy package whose base.apk on the phone is byte for byte this file."""
    for package in DATAPROXY_PACKAGES:
        path = adb.package_path(package)
        if not path:
            continue
        result = adb("shell", "sha256sum", path)
        if result.returncode != 0:
            raise adb.refused(f"could not read the installed {package}", result)
        if result.stdout.split()[:1] == [digest]:
            return package
    return None


def install_dataproxy(adb: Adb, apk: str, report: Report) -> str:
    digest = sha256_file(apk)
    package = package_with_apk(adb, digest)
    if package:
        report.already(f"{package} on the phone is this exact APK")
        return package
    adb.install(apk, "DataProxy")
    package = package_with_apk(adb, digest)
    if not package:
        raise SetupError(
            f"installed {apk}, but neither {' nor '.join(DATAPROXY_PACKAGES)} is that "
            "file: is it a DataProxy APK?"
        )
    report.done(f"installed {package}")
    return package


def updated_at(adb: Adb, package: str) -> str:
    result = adb("shell", "dumpsys", "package", package)
    if result.returncode != 0:
        raise adb.refused(f"could not read when {package} was updated", result)
    for line in result.stdout.splitlines():
        name, _, value = line.strip().partition("=")
        if name == "lastUpdateTime":
            return value
    return ""


def installed_dataproxy(adb: Adb) -> str:
    """The DataProxy to open when no APK was given: the last one updated."""
    packages = [p for p in DATAPROXY_PACKAGES if adb.package_path(p)]
    if not packages:
        raise SetupError("DataProxy is not installed: run this again with the DataProxy APK.")
    if len(packages) == 1:
        return packages[0]
    return max(packages, key=lambda p: updated_at(adb, p))


def start_server(adb: Adb, report: Report, sleep: Callable[[float], None]) -> None:
    report.begin("shizuku server")
    if adb.server_running():
        report.already("it is running")
        return
    # Shizuku's app has to have been opened once before its server is started.
    adb.open(SHIZUKU_PACKAGE, SHIZUKU_ACTIVITY)
    apk = adb.package_path(SHIZUKU_PACKAGE)
    if not apk:
        raise SetupError("Shizuku is not installed any more: run this again with the DataProxy APK.")
    found = adb("shell", "ls", f"{posixpath.dirname(apk)}/lib/*/libshizuku.so")
    if found.returncode != 0 or not found.stdout.split():
        raise adb.refused("no libshizuku.so in the installed Shizuku, is it 13.6.0?", found)
    started = adb("shell", found.stdout.split()[0])
    if started.returncode != 0:
        raise adb.refused("Shizuku's starter failed", started)
    for _ in range(10):
        sleep(1)
        if adb.server_running():
            break
    # Look once more: a server that cannot run exits right after it appears.
    sleep(2)
    if not adb.server_running():
        raise SetupError(
            f"{SHIZUKU_SERVER} is not running: open Shizuku on the phone and run this "
            f"again. The starter said: {one_line(started)}"
        )
    report.done("started")


def open_dataproxy(adb: Adb, package: str, report: Report) -> None:
    report.begin("open")
    adb.open(package, DATAPROXY_ACTIVITY)
    report.done(f"opened DataProxy ({package})")


def set_up(args: argparse.Namespace, report: Report, run: Run, sleep: Callable[[float], None]) -> None:
    if args.apk and not os.path.isfile(args.apk):
        report.begin("dataproxy")
        raise SetupError(f"{args.apk}: no such file.")

    report.begin("adb")
    adb = Adb(find_adb(args.adb), run)
    report.done(adb.path)

    report.begin("phone")
    listing = adb("devices", "-l")
    if listing.returncode != 0:
        raise SetupError(f"`adb devices` failed: {one_line(listing)}")
    device = pick_device(parse_devices(listing.stdout), args.serial)
    adb.serial = device.serial
    report.done(str(device))

    if args.start_shizuku:
        report.begin("shizuku")
        if not adb.package_path(SHIZUKU_PACKAGE):
            raise SetupError("not installed: run this again with the DataProxy APK.")
        start_server(adb, report, sleep)
        report.begin("open")
        open_dataproxy(adb, installed_dataproxy(adb), report)
        return

    report.begin("dataproxy")
    package = install_dataproxy(adb, args.apk, report)

    report.begin("shizuku")
    if adb.package_path(SHIZUKU_PACKAGE):
        report.already("installed, left as it is")
    else:
        adb.install(shizuku_apk(args.shizuku_apk), "Shizuku")
        report.done("installed 13.6.0")

    start_server(adb, report, sleep)
    open_dataproxy(adb, package, report)
    print(
        "\nLeft to do on the phone:\n"
        "  1. Turn on the proxy with the power button.\n"
        '  2. Tap "Allow all the time" when Shizuku asks.\n'
        '  3. Open Anti-Kill and tap "Set up this phone".\n'
        "That makes DataProxy the phone's assistant app instead of Google, and IP change\n"
        "then works by itself, also after a restart. Only if the card says it does not:\n"
        "after a restart, connect the cable and run this script with --start-shizuku."
    )


def main(
    argv: Optional[List[str]] = None,
    run: Run = run_command,
    sleep: Callable[[float], None] = time.sleep,
) -> int:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk", nargs="?", help="the DataProxy APK to install")
    parser.add_argument("--serial", help="which phone, when adb sees several")
    parser.add_argument("--adb", help="path of adb")
    parser.add_argument("--shizuku-apk", help="Shizuku 13.6.0 APK already on disk, for use offline")
    parser.add_argument(
        "--start-shizuku",
        action="store_true",
        help="only start Shizuku's server and open DataProxy after a restart; needed only "
        "when DataProxy could not become the phone's assistant app",
    )
    args = parser.parse_args(argv)
    if args.start_shizuku and args.apk:
        parser.error("--start-shizuku installs nothing, leave the APK out")
    if not args.start_shizuku and not args.apk:
        parser.error("give the DataProxy APK, or --start-shizuku")
    report = Report()
    try:
        set_up(args, report, run, sleep)
    except SetupError as error:
        print(f"{report.step}: failed, {error}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main())
