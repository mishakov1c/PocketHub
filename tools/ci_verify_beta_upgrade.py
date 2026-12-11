"""Verify the signed in-place upgrade and a persisted beta.1 setting on a disposable emulator."""
import re
import subprocess
import sys
import time
from xml.etree import ElementTree

PACKAGE = "dev.mishakov.pockethub.release"


def adb(*args):
    return subprocess.check_output(["adb", *args], text=True)


def wait_for_ui(find):
    last = ""
    for _ in range(10):
        adb("shell", "rm", "-f", "/sdcard/pockethub-ci.xml")
        adb("shell", "uiautomator", "dump", "/sdcard/pockethub-ci.xml")
        try:
            last = adb("shell", "cat", "/sdcard/pockethub-ci.xml")
            node = find(list(ElementTree.fromstring(last).iter("node")))
            if node is not None:
                return node
        except (subprocess.CalledProcessError, ElementTree.ParseError):
            pass
        time.sleep(0.5)
    raise RuntimeError(f"Expected PocketHub control not found. Last UI dump:\n{last}")


def tap(node):
    left, top, right, bottom = map(int, re.findall(r"\d+", node.attrib["bounds"]))
    adb("shell", "input", "tap", str((left + right) // 2), str((top + bottom) // 2))


def timer_switch(checked):
    def find(nodes):
        switches = [node for node in nodes if node.get("package") == PACKAGE
                    and node.get("class") == "android.widget.Switch"]
        if switches and any(node.get("text") == "Модули" for node in nodes):
            # The timer module switch is first on Settings, above the update options.
            first = min(switches, key=lambda node: int(re.findall(r"\d+", node.attrib["bounds"])[1]))
            if first.get("checked") == checked:
                return first
        return None

    return wait_for_ui(find)


def open_settings():
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    tap(wait_for_ui(lambda nodes: next((node for node in nodes if node.get("content-desc") == "Настройки"), None)))


def check_version(name, code):
    package = adb("shell", "dumpsys", "package", PACKAGE)
    assert f"versionName={name}" in package and f"versionCode={code} " in package


if __name__ == "__main__":
    previous, candidate = sys.argv[1:]
    print(adb("install", previous).strip())
    check_version("0.12.0-beta.1", 11)
    open_settings()
    tap(timer_switch("false"))
    timer_switch("true")
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", candidate).strip())
    check_version("0.12.0-beta.2", 12)
    open_settings()
    timer_switch("true")
    print("Installed beta.2 in place and verified the timer module stayed enabled")
