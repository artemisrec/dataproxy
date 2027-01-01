"""Tests for new_phone.py, against a fake adb: no phone needed.

    python3 -m unittest discover -s scripts
"""

import contextlib
import hashlib
import io
import subprocess
import tempfile
import unittest
from pathlib import Path
from unittest import mock

import new_phone

SHIZUKU = new_phone.SHIZUKU_PACKAGE
DEBUG = "com.dataproxy.debug"
RELEASE = "com.dataproxy"


def sha(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


class FakeAdb:
    """Stands in for the command runner: one phone's state, and every call made."""

    def __init__(self) -> None:
        self.calls = []
        self.devices = ["AAA device usb:1-1 model:SM_A165F transport_id:1"]
        self.packages = {}  # package -> sha256 of its base.apk
        self.updated = {}  # package -> lastUpdateTime
        self.apk_package = DEBUG  # what installing a DataProxy APK gives
        self.server_up = False
        self.starter_works = True
        self.install_failure = None

    def __call__(self, cmd, timeout):
        self.calls.append(cmd)
        if cmd[0] == "wslpath":
            return self.reply(0, "W:" + cmd[2] + "\n")
        args = cmd[1:]
        if args[0] == "-s":
            args = args[2:]
        if args == ["devices", "-l"]:
            return self.reply(0, "\n".join(["List of devices attached", *self.devices, ""]))
        if args[0] == "install":
            return self.install(args[2])
        command = args[1:]
        if command[:2] == ["pm", "path"]:
            if command[2] not in self.packages:
                return self.reply(1)
            return self.reply(0, f"package:/data/app/~~x==/{command[2]}-y==/base.apk\n")
        if command[0] == "sha256sum":
            return self.reply(0, f"{self.packages[self.package_of(command[1])]}  {command[1]}\n")
        if command[0] == "pidof":
            return self.reply(0, "123\n") if self.server_up else self.reply(1)
        if command[:2] == ["am", "start"]:
            return self.reply(0, "Status: ok\n")
        if command[0] == "ls":
            return self.reply(0, command[1].replace("*", "arm64") + "\n")
        if command[0] == "dumpsys":
            return self.reply(0, f"    lastUpdateTime={self.updated[command[2]]}\n")
        if command[0].endswith("/libshizuku.so"):
            self.server_up = self.starter_works
            return self.reply(0, "info: shizuku_starter exit with 0\n")
        raise AssertionError(f"unexpected command: {cmd}")

    @staticmethod
    def reply(code, stdout="", stderr=""):
        return subprocess.CompletedProcess([], code, stdout, stderr)

    @staticmethod
    def package_of(path):
        return path.split("/")[-2][: -len("-y==")]

    def install(self, path):
        if self.install_failure:
            return self.reply(1, "Performing Streamed Install\n", self.install_failure)
        data = Path(path[2:] if path.startswith("W:") else path).read_bytes()
        package = SHIZUKU if data == b"shizuku" else self.apk_package
        self.packages[package] = sha(data)
        return self.reply(0, "Performing Streamed Install\nSuccess\n")

    def ran(self, *words):
        """The calls that contain these arguments, in this order."""
        size = len(words)
        return [
            c for c in self.calls
            if any(tuple(c[i:i + size]) == words for i in range(len(c)))
        ]

    def installs(self):
        return [c[-1] for c in self.ran("install")]

    def starts(self):
        return [c for c in self.calls if c[-1].endswith("/libshizuku.so") and "ls" not in c]

    def opened(self):
        return [c[-1] for c in self.ran("am", "start")]


class Base(unittest.TestCase):
    def setUp(self):
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.dir = Path(temp.name)
        self.apk = self.write("DataProxy.apk", b"dataproxy")
        self.shizuku = self.write("shizuku.apk", b"shizuku")
        self.cache = self.dir / "cache"
        self.patch("CACHE_DIR", self.cache)
        self.patch("SHIZUKU_SHA256", sha(b"shizuku"))
        self.download = self.patch_object(
            new_phone.urllib.request, "urlopen", side_effect=lambda *a, **k: io.BytesIO(b"shizuku")
        )
        self.patch_object(new_phone.shutil, "which", side_effect=lambda name: name)
        self.adb = FakeAdb()

    def patch(self, name, value):
        self.patch_object(new_phone, name, value)

    def patch_object(self, target, name, *args, **kwargs):
        patcher = mock.patch.object(target, name, *args, **kwargs)
        self.addCleanup(patcher.stop)
        return patcher.start()

    def write(self, name, data):
        path = self.dir / name
        path.write_bytes(data)
        return str(path)

    def script(self, *argv, adb="/sdk/adb"):
        out, err = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(err):
            code = new_phone.main(["--adb", adb, *argv], run=self.adb, sleep=lambda s: None)
        return code, out.getvalue(), err.getvalue()


class DeviceSelection(Base):
    def test_no_phone(self):
        self.adb.devices = []
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("phone: failed, no phone found: turn on USB debugging", err)
        self.assertIn("Auto Blocker", err)
        self.assertEqual(self.adb.installs(), [])

    def test_the_one_ready_phone_is_used(self):
        self.adb.devices.append("emulator-5554 offline transport_id:2")
        code, out, _ = self.script(self.apk)
        self.assertEqual(code, 0)
        self.assertIn("phone: done, AAA (SM_A165F)", out)
        self.assertEqual(self.adb.ran("install")[0][1:3], ["-s", "AAA"])

    def test_several_phones_are_listed_and_nothing_happens(self):
        self.adb.devices.append("BBB device model:Pixel_4")
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("pass --serial: AAA (SM_A165F), BBB (Pixel_4)", err)
        self.assertEqual(len(self.adb.calls), 1)

    def test_serial_picks_one_of_several(self):
        self.adb.devices.append("BBB device model:Pixel_4")
        code, out, _ = self.script(self.apk, "--serial", "BBB")
        self.assertEqual(code, 0)
        self.assertIn("phone: done, BBB (Pixel_4)", out)
        self.assertTrue(all(c[1:3] == ["-s", "BBB"] for c in self.adb.calls[1:]))

    def test_unknown_serial(self):
        code, _, err = self.script(self.apk, "--serial", "ZZZ")
        self.assertEqual(code, 1)
        self.assertIn("no phone with serial ZZZ", err)

    def test_unauthorized(self):
        self.adb.devices = ["NEW unauthorized usb:1-2 transport_id:3"]
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("NEW is unauthorized", err)
        self.assertIn("tap Allow", err)

    def test_unauthorized_beside_a_ready_phone_does_not_set_up_the_ready_one(self):
        self.adb.devices.append("NEW unauthorized transport_id:3")
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("NEW is unauthorized", err)
        self.assertIn("pass --serial: AAA (SM_A165F)", err)
        self.assertEqual(self.adb.installs(), [])


class FullRun(Base):
    def test_fresh_phone(self):
        code, out, err = self.script(self.apk)
        self.assertEqual((code, err), (0, ""))
        self.assertEqual(self.adb.installs(), [self.apk, str(self.cache / "shizuku-13.6.0.apk")])
        self.assertEqual(len(self.adb.starts()), 1)
        self.assertEqual(
            self.adb.starts()[0][-1],
            f"/data/app/~~x==/{SHIZUKU}-y==/lib/arm64/libshizuku.so",
        )
        self.assertEqual(
            self.adb.opened(),
            [f"{SHIZUKU}/moe.shizuku.manager.MainActivity", f"{DEBUG}/com.dataproxy.MainActivity"],
        )
        for line in (
            f"dataproxy: done, installed {DEBUG}",
            "shizuku: done, installed 13.6.0",
            "shizuku server: done, started",
            f"open: done, opened DataProxy ({DEBUG})",
            "power button",
            '"Allow all the time"',
            '"Set up this phone"',
            "assistant app instead of Google",
            "also after a restart",
            "--start-shizuku",
        ):
            self.assertIn(line, out)

    def test_release_apk_opens_the_release_package(self):
        self.adb.apk_package = RELEASE
        self.adb.packages[DEBUG] = sha(b"an older debug build")
        code, out, _ = self.script(self.apk)
        self.assertEqual(code, 0)
        self.assertIn(f"dataproxy: done, installed {RELEASE}", out)
        self.assertEqual(self.adb.opened()[-1], f"{RELEASE}/com.dataproxy.MainActivity")

    def test_second_run_changes_nothing(self):
        self.script(self.apk)
        self.adb.calls.clear()
        code, out, _ = self.script(self.apk)
        self.assertEqual(code, 0)
        self.assertEqual(self.adb.installs(), [])
        self.assertEqual(self.adb.starts(), [])
        self.assertEqual(self.adb.opened(), [f"{DEBUG}/com.dataproxy.MainActivity"])
        self.assertIn(f"dataproxy: already done, {DEBUG}", out)
        self.assertIn("shizuku: already done", out)
        self.assertIn("shizuku server: already done", out)

    def test_a_different_installed_build_is_replaced(self):
        self.adb.packages[DEBUG] = sha(b"older")
        self.script(self.apk)
        self.assertEqual(self.adb.installs()[0], self.apk)

    def test_running_server_is_not_restarted(self):
        self.adb.server_up = True
        code, out, _ = self.script(self.apk)
        self.assertEqual(code, 0)
        self.assertIn("shizuku server: already done", out)
        self.assertEqual(self.adb.starts(), [])
        self.assertEqual(self.adb.opened(), [f"{DEBUG}/com.dataproxy.MainActivity"])

    def test_server_that_never_appears_fails(self):
        self.adb.starter_works = False
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("shizuku server: failed, shizuku_server is not running", err)
        self.assertIn("shizuku_starter exit with 0", err)

    def test_signature_conflict(self):
        self.adb.packages[DEBUG] = sha(b"signed elsewhere")
        self.adb.install_failure = (
            "adb: failed to install DataProxy.apk: Failure [INSTALL_FAILED_UPDATE_INCOMPATIBLE: "
            "Existing package com.dataproxy.debug signatures do not match]"
        )
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("signed with a different key", err)
        self.assertIn("enroll again as a new one", err)
        self.assertEqual(self.adb.ran("uninstall"), [])
        self.assertEqual(len(self.adb.installs()), 1)
        self.assertEqual(self.adb.opened(), [])

    def test_refused_install_names_auto_blocker(self):
        self.adb.install_failure = "Failure [INSTALL_FAILED_USER_RESTRICTED]"
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("INSTALL_FAILED_USER_RESTRICTED", err)
        self.assertIn("Settings, Security and privacy, Auto Blocker", err)

    def test_refused_shell_command_names_auto_blocker(self):
        def refuse(cmd, timeout):
            if "pm" in cmd:
                return FakeAdb.reply(255, stderr="error: closed")
            return FakeAdb.__call__(self.adb, cmd, timeout)

        out = io.StringIO()
        with contextlib.redirect_stdout(io.StringIO()), contextlib.redirect_stderr(out):
            code = new_phone.main(["--adb", "/sdk/adb", self.apk], run=refuse)
        self.assertEqual(code, 1)
        self.assertIn("error: closed", out.getvalue())
        self.assertIn("Auto Blocker", out.getvalue())


class ShizukuApk(Base):
    def test_wrong_checksum_from_option_is_not_installed(self):
        bad = self.write("bad.apk", b"tampered")
        code, _, err = self.script(self.apk, "--shizuku-apk", bad)
        self.assertEqual(code, 1)
        self.assertIn("shizuku: failed, refusing to install", err)
        self.assertEqual(self.adb.installs(), [self.apk])
        self.download.assert_not_called()

    def test_wrong_checksum_from_download_is_not_installed_or_kept(self):
        self.download.side_effect = lambda *a, **k: io.BytesIO(b"tampered")
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("refusing to install", err)
        self.assertEqual(self.adb.installs(), [self.apk])
        self.assertEqual(list(self.cache.iterdir()), [])

    def test_good_option_is_used_without_downloading(self):
        code, _, _ = self.script(self.apk, "--shizuku-apk", self.shizuku)
        self.assertEqual(code, 0)
        self.assertEqual(self.adb.installs(), [self.apk, self.shizuku])
        self.download.assert_not_called()

    def test_cache_is_reused(self):
        self.assertEqual(new_phone.shizuku_apk(None), new_phone.shizuku_apk(None))
        self.assertEqual(self.download.call_count, 1)

    def test_damaged_cache_is_downloaded_again(self):
        cached = Path(new_phone.shizuku_apk(None))
        cached.write_bytes(b"damaged")
        new_phone.shizuku_apk(None)
        self.assertEqual(cached.read_bytes(), b"shizuku")
        self.assertEqual(self.download.call_count, 2)

    def test_download_failure_says_how_to_go_on(self):
        self.download.side_effect = OSError("no route to host")
        code, _, err = self.script(self.apk)
        self.assertEqual(code, 1)
        self.assertIn("no route to host", err)
        self.assertIn("--shizuku-apk", err)

    def test_installed_shizuku_is_left_alone(self):
        self.adb.packages[SHIZUKU] = sha(b"some other version")
        code, _, _ = self.script(self.apk)
        self.assertEqual(code, 0)
        self.assertEqual(self.adb.installs(), [self.apk])
        self.download.assert_not_called()


class Paths(Base):
    def test_windows_adb_gets_windows_paths(self):
        code, _, _ = self.script(self.apk, adb="/mnt/c/sdk/adb.exe")
        self.assertEqual(code, 0)
        cached = str(self.cache / "shizuku-13.6.0.apk")
        self.assertEqual(self.adb.installs(), ["W:" + self.apk, "W:" + cached])
        self.assertIn(["wslpath", "-w", self.apk], self.adb.calls)

    def test_linux_adb_gets_the_path_as_given(self):
        self.script(self.apk)
        self.assertEqual(self.adb.installs()[0], self.apk)
        self.assertEqual(self.adb.ran("wslpath"), [])

    def test_find_adb_order(self):
        windows = "/mnt/c/Users/me/AppData/Local/Android/Sdk/platform-tools/adb.exe"
        with mock.patch.object(new_phone.glob, "glob", return_value=[windows]):
            self.assertEqual(new_phone.find_adb("/given/adb"), "/given/adb")
            with mock.patch.object(new_phone.shutil, "which", return_value="/usr/bin/adb"):
                self.assertEqual(new_phone.find_adb(None), "/usr/bin/adb")
            with mock.patch.object(new_phone.shutil, "which", return_value=None):
                self.assertEqual(new_phone.find_adb(None), windows)


class StartShizuku(Base):
    def setUp(self):
        super().setUp()
        self.adb.packages = {SHIZUKU: "s", DEBUG: "d"}

    def test_starts_the_server_and_opens_dataproxy(self):
        code, out, _ = self.script("--start-shizuku")
        self.assertEqual(code, 0)
        self.assertEqual(self.adb.installs(), [])
        self.assertEqual(len(self.adb.starts()), 1)
        self.assertEqual(self.adb.opened()[-1], f"{DEBUG}/com.dataproxy.MainActivity")
        self.assertIn("shizuku server: done, started", out)
        self.assertNotIn("Left to do", out)

    def test_help_says_it_is_only_the_fallback(self):
        out = io.StringIO()
        with contextlib.redirect_stdout(out), self.assertRaises(SystemExit):
            new_phone.main(["--help"])
        self.assertIn(
            "needed only when DataProxy could not become the phone's assistant app",
            " ".join(out.getvalue().split()),
        )

    def test_server_already_running(self):
        self.adb.server_up = True
        code, _, _ = self.script("--start-shizuku")
        self.assertEqual(code, 0)
        self.assertEqual(self.adb.starts(), [])
        self.assertEqual(self.adb.opened(), [f"{DEBUG}/com.dataproxy.MainActivity"])

    def test_opens_the_last_updated_of_two_installs(self):
        self.adb.packages[RELEASE] = "r"
        self.adb.updated = {RELEASE: "2026-12-30 18:00:00", DEBUG: "2026-11-01 09:00:00"}
        self.script("--start-shizuku")
        self.assertEqual(self.adb.opened()[-1], f"{RELEASE}/com.dataproxy.MainActivity")

    def test_without_shizuku(self):
        del self.adb.packages[SHIZUKU]
        code, _, err = self.script("--start-shizuku")
        self.assertEqual(code, 1)
        self.assertIn("shizuku: failed, not installed", err)
        self.assertEqual(self.adb.installs(), [])


if __name__ == "__main__":
    unittest.main()
