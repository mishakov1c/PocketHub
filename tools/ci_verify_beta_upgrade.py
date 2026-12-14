"""Verify signed in-place upgrade, timer preference and a non-empty local journal on a disposable emulator."""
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


def label(nodes, text):
    # A clickable Compose row can expose a child Text or merged title/subtitle.
    for node in nodes:
        if node.get("package") != PACKAGE:
            continue
        for attribute in ("text", "content-desc"):
            if text in (part.strip() for part in re.split(r"[,;\n]", node.get(attribute, ""))):
                return node
    return None


def section(nodes, title):
    # Do not mistake the identically named Home tile for the settings menu.
    if label(nodes, "Синхронизация") is not None and label(nodes, "Настройки") is not None:
        return label(nodes, title)
    return None


def only_switch(nodes, checked):
    # Compose can expose Switch as a generic checkable android.view.View.
    switches = [node for node in nodes
                if node.get("package") == PACKAGE
                and node.get("class") in ("android.widget.Switch", "android.view.View")
                and node.get("checkable") == "true"
                and node.get("clickable") == "true"
                and node.get("enabled") == "true"]
    if len(switches) == 1 and switches[0].get("checked") == checked:
        return switches[0]
    return None


def find_timer_switch(nodes, checked, sections):
    if sections:
        if label(nodes, "Таймеры") is None or label(nodes, "Включить таймеры") is None:
            return None
        return only_switch(nodes, checked)

    # Before versionCode 24 the switch lived directly in the Modules card.
    for card in nodes:
        if card.get("package") != PACKAGE:
            continue
        children = list(card)
        labels = {node.get("text") for node in children}
        if not {"Модули", "Таймеры", "Помодоро и табата"} <= labels:
            continue
        switch = only_switch(children, checked)
        if switch is not None:
            return switch
    return None


def timer_switch(checked, sections):
    return wait_for_ui(lambda nodes: find_timer_switch(nodes, checked, sections))


def open_timer_settings(code):
    open_settings()
    sections = int(code) >= 24
    if sections:
        tap(wait_for_ui(lambda nodes: section(nodes, "Таймеры")))
    return sections


def verify_update_entry(version):
    adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap(wait_for_ui(lambda nodes: section(nodes, "О приложении")))
    wait_for_ui(lambda nodes: label(nodes, f"Текущая версия: {version}"))
    wait_for_ui(lambda nodes: label(nodes, "Проверить обновления"))
    print(f"Settings > About shows {version} and the update check control")


def open_settings():
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    tap(wait_for_ui(lambda nodes: next((node for node in nodes if node.get("content-desc") == "Настройки"), None)))


def back():
    adb("shell", "input", "keyevent", "KEYCODE_BACK")


def open_journal():
    # The settings row has the same title. Only click the Home tile.
    tap(wait_for_ui(lambda nodes: label(nodes, "Дневник тренировок")
                    if label(nodes, "PocketHub") is not None else None))
    return wait_for_ui(lambda nodes: label(nodes, "Записать тренировку"))


def workout_fields(nodes):
    fields = [node for node in nodes if node.get("package") == PACKAGE
              and node.get("class") == "android.widget.EditText" and node.get("enabled") == "true"]
    if len(fields) != 3:
        return None
    return sorted(fields, key=lambda x: int(re.findall(r"\d+", x.attrib["bounds"])[1]))


def verify_workout():
    # Check the on-disk record through the actual history and editor, not just the module toggle.
    expected = "CITest: 7 · 2 кг"
    item = wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                         and any(expected.casefold() in node.get(attr, "").casefold()
                                 for attr in ("text", "content-desc"))), None))
    tap(item)
    fields = wait_for_ui(workout_fields)
    for field, value in zip(fields, ("CITest", "7", "2")):
        if field.get("text", "").strip().casefold() != value.casefold():
            raise RuntimeError(f"Unexpected synthetic journal field: {field.attrib}")
    print("Non-empty workout verified via history and editor: CITest, 7 reps, 2 kg")


def seed_workout():
    # A disposable AVD only. Create the fixture with the previous official APK's own UI.
    if not any(adb("shell", "getprop", key).strip() == "1" for key in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("The journal upgrade fixture requires the CI emulator")
    back()
    tap(wait_for_ui(lambda nodes: section(nodes, "Дневник тренировок")))
    wait_for_ui(lambda nodes: label(nodes, "Показывать на главной"))
    tap(wait_for_ui(lambda nodes: only_switch(nodes, "false")))
    wait_for_ui(lambda nodes: only_switch(nodes, "true"))
    back()
    wait_for_ui(lambda nodes: section(nodes, "Дневник тренировок"))
    back()
    tap(open_journal())
    adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    for position, text in enumerate(("CITest", "7", "2")):
        tap(wait_for_ui(workout_fields)[position])
        adb("shell", "input", "text", text)
    tap(wait_for_ui(lambda nodes: label(nodes, "Сохранить")))
    verify_workout()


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
    previous_sections = open_timer_settings(previous_code)
    tap(timer_switch("false", previous_sections))
    timer_switch("true", previous_sections)
    if int(previous_code) >= 27:
        seed_workout()
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", candidate).strip())
    check_version(candidate_version, candidate_code)
    candidate_sections = open_timer_settings(candidate_code)
    timer_switch("true", candidate_sections)
    if candidate_sections:
        verify_update_entry(candidate_version)
    if int(previous_code) >= 27:
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
        open_journal()
        verify_workout()
        print(f"Non-empty journal retained through signed {previous_version} -> {candidate_version}")
    print(f"Upgraded {previous_version} to {candidate_version}; the timer module stayed enabled")
