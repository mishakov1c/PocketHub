"""Install the exact .18 source build, seed a card using its UI, and replace in place."""
import os
import re
import sys
from pathlib import Path

import ci_verify_beta_upgrade as device


def run(previous, candidate):
    if os.environ.get("GITHUB_ACTIONS") != "true" or not any(
        device.adb("shell", "getprop", key).strip() == "1"
        for key in ("ro.boot.qemu", "ro.kernel.qemu")
    ):
        raise RuntimeError("Requires a disposable GitHub Actions emulator")
    device.PACKAGE = "dev.mishakov.pockethub.release.dev"
    version, code = "0.50.0-beta.18-dev", "34"
    old_ime = device.adb("shell", "settings", "get", "secure", "show_ime_with_hard_keyboard").strip()
    try:
        device.adb("shell", "wm", "size", "1080x2280")
        device.adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
        print(device.adb("install", previous).strip())
        device.check_version(version, code)
        open_sections = device.open_timer_settings(code)
        device.tap(device.timer_switch("false", open_sections))
        device.timer_switch("true", open_sections)
        original_wait = device.wait_for_ui
        width, height = map(int, re.findall(r"(\d+)x(\d+)", device.adb("shell", "wm", "size"))[-1])

        def wait_with_legacy_editor_scroll(find):
            def evaluate(nodes):
                found = find(nodes)
                if found is None and device.label(nodes, "Новая карта") is not None and device.label(nodes, "CIWallet") is not None and device.label(nodes, "Сохранить") is None:
                    device.adb("shell", "input", "swipe", str(width // 2), str(int(height * .68)),
                               str(width // 2), str(int(height * .36)), "260")
                return found
            return original_wait(evaluate)

        device.wait_for_ui = wait_with_legacy_editor_scroll
        try:
            device.seed_wallet(previous_capture=True)
        finally:
            device.wait_for_ui = original_wait

        device.adb("shell", "am", "force-stop", device.PACKAGE)
        print(device.adb("install", "-r", candidate).strip())
        device.check_version(version, code)
        device.timer_switch("true", device.open_timer_settings(code))
        device.adb("shell", "am", "force-stop", device.PACKAGE)
        device.adb("shell", "am", "start", "-W", "-n", f"{device.PACKAGE}/dev.mishakov.pockethub.MainActivity")
        device.open_wallet()
        device.verify_wallet(capture=True)
        device.verify_wallet_cloud_starts_off(check_capture=True)
        print("Existing EAN-8 card and timer preference survived in-place .18 debug update; Wallet sync remains off")
    finally:
        device.adb("shell", "wm", "size", "reset")
        if old_ime == "null":
            device.adb("shell", "settings", "delete", "secure", "show_ime_with_hard_keyboard")
        else:
            device.adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", old_ime)
        device.adb("shell", "rm", "-f", "/sdcard/pockethub-ci.xml")


if __name__ == "__main__":
    previous, candidate = (str(Path(name).resolve(strict=True)) for name in sys.argv[1:])
    run(previous, candidate)
