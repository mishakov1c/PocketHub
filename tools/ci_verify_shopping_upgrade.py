"""CI-only synthetic in-place debug upgrade from the published PocketHub source."""
import os
import sys
from pathlib import Path

import ci_verify_beta_upgrade as device


def run(previous, current):
    if os.environ.get("GITHUB_ACTIONS") != "true" or not any(
        device.adb("shell", "getprop", key).strip() == "1"
        for key in ("ro.boot.qemu", "ro.kernel.qemu")
    ):
        raise RuntimeError("Requires GitHub Actions disposable emulator")
    device.PACKAGE = "dev.mishakov.pockethub.release.dev"
    version = "0.50.0-beta.18-dev"
    code = "34"
    original_ime = device.adb("shell", "settings", "get", "secure", "show_ime_with_hard_keyboard").strip()
    try:
        print(device.adb("install", previous).strip())
        device.check_version(version, code)
        timer_preexisting = device.open_timer_settings(code)
        device.tap(device.timer_switch("false", timer_preexisting))
        device.timer_switch("true", timer_preexisting)
        device.seed_workout()
        device.seed_wallet(previous_capture=True)
        device.seed_existing_reminder()

        device.adb("shell", "am", "force-stop", device.PACKAGE)
        print(device.adb("install", "-r", current).strip())
        device.check_version(version, code)
        # Before introducing the optional module, first verify all existing data.
        device.timer_switch("true", device.open_timer_settings(code))
        for open_ui, verify in ((device.open_journal, device.verify_workout),
                                (device.open_wallet, lambda: device.verify_wallet(capture=True)),
                                (lambda: None, device.verify_existing_reminder)):
            device.adb("shell", "am", "force-stop", device.PACKAGE)
            device.adb("shell", "am", "start", "-W", "-n",
                       f"{device.PACKAGE}/dev.mishakov.pockethub.MainActivity")
            open_ui()
            verify()
        device.adb("shell", "am", "force-stop", device.PACKAGE)
        device.open_settings()
        device.tap(device.wait_for_ui(lambda nodes: device.section(nodes, "Списки покупок")
                                     or device.section(nodes, "Shopping lists")))
        device.wait_for_ui(lambda nodes: device.only_switch(nodes, "false"))
        print("Shopping is off after in-place debug replacement; timer, workout, wallet and reminder retained")
    finally:
        if original_ime == "null":
            device.adb("shell", "settings", "delete", "secure", "show_ime_with_hard_keyboard")
        else:
            device.adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", original_ime)
        device.adb("shell", "rm", "-f", "/sdcard/pockethub-ci.xml")


if __name__ == "__main__":
    previous, current = (str(Path(name).resolve(strict=True)) for name in sys.argv[1:])
    run(previous, current)
