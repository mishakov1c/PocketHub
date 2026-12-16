"""In-place upgrade with a one-use debug signer, no production signing."""
import os
import sys

import ci_verify_beta_upgrade as device

if os.environ.get("GITHUB_ACTIONS") != "true" or not any(
    device.adb("shell", "getprop", key).strip() == "1"
    for key in ("ro.boot.qemu", "ro.kernel.qemu")
):
    raise RuntimeError("Requires a disposable GitHub emulator")

device.PACKAGE = "dev.mishakov.pockethub.release.dev"
previous, current = sys.argv[1:]
version, code = "0.50.0-beta.19-dev", "35"
print(device.adb("install", previous).strip())
device.check_version(version, code)
sections = device.open_timer_settings(code)
device.tap(device.timer_switch("false", sections))
device.timer_switch("true", sections)
device.adb("shell", "am", "force-stop", device.PACKAGE)
print(device.adb("install", "-r", current).strip())
device.check_version(version, code)
device.timer_switch("true", device.open_timer_settings(code))

def voice_off(nodes):
    for node in nodes:
        if (node.get("package") == device.PACKAGE
                and any(child.get("content-desc") == "Голос Табаты: Дмитрий" for child in node.iter("node"))
                and node.get("checkable") == "true" and node.get("checked") == "false"):
            return node
    return None

device.wait_for_ui(voice_off)
print("Timer setting retained; Russian Tabata voice off after in-place .19 debug upgrade")
