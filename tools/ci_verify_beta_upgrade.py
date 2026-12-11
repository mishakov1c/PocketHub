"""Verify the signed in-place upgrade and a persisted timer setting on a disposable emulator."""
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


def find_timer_switch(nodes, checked):
    # Compose can expose Switch as a generic checkable android.view.View.
    # Scope the selector to the card containing the module and timer labels.
    for card in nodes:
        if card.get("package") != PACKAGE:
            continue
        children = list(card)
        labels = {node.get("text") for node in children}
        if not {"Модули", "Таймеры", "Помодоро и табата"} <= labels:
            continue
        switches = [node for node in children
                    if node.get("package") == PACKAGE
                    and node.get("class") in ("android.widget.Switch", "android.view.View")
                    and node.get("checkable") == "true"
                    and node.get("clickable") == "true"
                    and node.get("enabled") == "true"]
        if len(switches) == 1 and switches[0].get("checked") == checked:
            return switches[0]
    return None


def timer_switch(checked):
    return wait_for_ui(lambda nodes: find_timer_switch(nodes, checked))


def open_settings():
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    tap(wait_for_ui(lambda nodes: next((node for node in nodes if node.get("content-desc") == "Настройки"), None)))


def check_version(name, code):
    package = adb("shell", "dumpsys", "package", PACKAGE)
    names = re.findall(r"(?m)^[ \t]*versionName=(\S+)[ \t]*$", package)
    codes = re.findall(r"(?m)^[ \t]*versionCode=(\d+)(?:[ \t]|$)", package)
    if name not in names or code not in codes:
        raise RuntimeError(f"Expected {PACKAGE} {name} ({code}), got names {names}, codes {codes}")


if __name__ == "__main__":
    previous, candidate, previous_version, previous_code, candidate_version, candidate_code = sys.argv[1:]
    print(adb("install", previous).strip())
    check_version(previous_version, previous_code)
    open_settings()
    tap(timer_switch("false"))
    timer_switch("true")
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", candidate).strip())
    check_version(candidate_version, candidate_code)
    open_settings()
    timer_switch("true")
    print(f"Upgraded {previous_version} to {candidate_version}; the timer module stayed enabled")
