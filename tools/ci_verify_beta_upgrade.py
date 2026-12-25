"""Verify signed in-place upgrade, timer preference, local reminder, journal and wallet card on a disposable emulator."""
import os
import re
import struct
import subprocess
import sys
import tempfile
import time
import zlib
from pathlib import Path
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
        return next((n for n in nodes if n.get("package") == PACKAGE and
                     any(child.get("content-desc") == "Включить таймеры" for child in n.iter("node")) and n.get("checkable") == "true"
                     and n.get("clickable") == "true" and n.get("checked") == checked), None) or only_switch(nodes, checked)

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

    # Numeric inputs share a vertically centered row in the per-set editor.
    # The focused weight's two-line hint makes that field taller on narrow
    # screens, so sorting by its top edge would swap it with repetitions.
    def field_order(field):
        left, top, _, bottom = map(int, re.findall(r"\d+", field.attrib["bounds"]))
        return top + bottom, left

    return sorted(fields, key=field_order)


def verify_diary_controls():
    """Check both new routes on the upgraded, opt-out synthetic diary (not a real account)."""
    def item(text):
        return wait_for_ui(lambda nodes: label(nodes, text))

    item("1 тренировка")
    tap(item("Облако дневника"))
    item("Синхронизация выключена")
    item("Обновить")
    tap(item("Настройки облака"))
    item("Синхронизация дневника")
    back()
    item("Записать тренировку")
    tap(item("Меню дневника"))
    tap(item("Связи упражнений"))
    item("Упражнения из дневника")
    back()
    item("1 тренировка")
    print("PASS: journal count, cloud details, settings and exercise links after in-place upgrade")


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

        def focused_value(nodes, expected=None):
            fields = workout_fields(nodes)
            if fields is None:
                return None
            field = fields[position]
            if field.get("focused") != "true" or (expected is not None and field.get("text") != expected):
                return None
            return field

        # On older release builds a tap can return before Compose moves input
        # focus. Verify both focus and persisted editor text before saving.
        wait_for_ui(focused_value)
        adb("shell", "input", "text", text)
        wait_for_ui(lambda nodes: focused_value(nodes, text))
    tap(wait_for_ui(lambda nodes: label(nodes, "Сохранить")))
    wait_for_ui(lambda nodes: label(nodes, "Записать тренировку"))
    verify_workout()


def fixture_image():
    # Synthetic EAN-8 96385074, matching the Compose wallet test. Plain grayscale, no photo or metadata.
    left = ("0001101", "0011001", "0010011", "0111101", "0100011",
            "0110001", "0101111", "0111011", "0110111", "0001011")
    a = "".join(left[int(c)] for c in "9638")
    b = "".join(left[int(c)] for c in "5074").translate(str.maketrans("01", "10"))
    bits = "0" * 12 + "101" + a + "01010" + b + "101" + "0" * 12
    scanline = b"\0" + b"".join((b"\0" if bit == "1" else b"\xff") * 6 for bit in bits)

    def chunk(tag, data):
        return struct.pack(">I", len(data)) + tag + data + struct.pack(">I", zlib.crc32(tag + data))

    header = struct.pack(">IIBBBBB", len(scanline) - 1, 240, 8, 0, 0, 0, 0)
    return (b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", header) +
            chunk(b"IDAT", zlib.compress(scanline * 240)) + chunk(b"IEND", b""))


def install_only_test_image():
    # Never select from a real gallery. Refuse even a CI emulator if it already contains media.
    if os.environ.get("GITHUB_ACTIONS") != "true" or not any(
            adb("shell", "getprop", key).strip() == "1" for key in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("The wallet fixture requires a disposable CI emulator")

    def index():
        return adb("shell", "content", "query", "--uri", "content://media/external/images/media",
                   "--projection", "_id:_display_name")

    if "No result found" not in index():
        raise RuntimeError("Expected an empty image library on the CI emulator")
    filename = "pockethub-upgrade-ean8.png"
    target = "/sdcard/Pictures/" + filename
    with tempfile.TemporaryDirectory() as tmp:
        path = Path(tmp) / filename
        path.write_bytes(fixture_image())
        adb("push", str(path), target)
    adb("shell", "am", "broadcast", "-a", "android.intent.action.MEDIA_SCANNER_SCAN_FILE",
        "-d", "file://" + target)
    for _ in range(20):
        rows = [line for line in index().splitlines() if line.startswith("Row:")]
        if len(rows) == 1 and "_display_name=" + filename in rows[0]:
            return
        time.sleep(0.5)
    raise RuntimeError("The synthetic barcode was not the sole indexed image")


def picker_thumbnail(nodes):
    # The Android 35 system picker exposes icon_thumbnail; do not tap fixed coordinates or any other app.
    images = [node for node in nodes
              if re.fullmatch(r"com(?:\.google)?\.android\.providers\.media(?:\.module)?", node.get("package", ""))
              and node.get("resource-id", "").endswith(":id/icon_thumbnail")]
    return images[0] if len(images) == 1 else None


def open_wallet():
    tap(wait_for_ui(lambda nodes: label(nodes, "Кошелёк") if label(nodes, "PocketHub") is not None else None))


class IncompleteCapture(RuntimeError):
    """A short ADB read is not evidence of either screen visibility or protection."""


def system_capture_has_app_content(frame, *, require_colorspace=False):
    # Android's raw screencap stream: width, height, format, and (newer SDKs)
    # color space, followed by tightly packed rows. Never write the frame to disk.
    if len(frame) < 12:
        raise IncompleteCapture("Incomplete emulator screencap header")
    width, height, pixel_format = struct.unpack_from("<III", frame)
    channels = {1: 4, 2: 4, 3: 3, 5: 4}.get(pixel_format)
    if not channels or not (24 <= width <= 4096 and 24 <= height <= 4096):
        raise RuntimeError("Unexpected raw emulator screencap format or viewport")
    start = len(frame) - width * height * channels
    # Current API 35 screencap writes four 32-bit words. Do not mistake a frame
    # truncated by exactly one pixel for the old three-word header.
    if start < (16 if require_colorspace else 12):
        raise IncompleteCapture(f"Short screencap: {len(frame)} bytes for {width}x{height}x{channels}")
    if start not in (12, 16):
        raise RuntimeError("Unexpected raw emulator screencap length")
    # Exclude status/navigation bars. An ordinary light or dark app surface
    # is not fully black; Android omits the protected surface in these fixtures.
    hits = 0
    for dy in range(3, 9):
        for dx in range(2, 10):
            at = start + ((height * dy // 12) * width + width * dx // 12) * channels
            hits += max(frame[at:at + 3]) >= 16
    return hits >= 8


def verify_system_capture(screen, visible):
    if os.environ.get("GITHUB_ACTIONS") != "true" or not any(
            adb("shell", "getprop", key).strip() == "1" for key in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("The screenshot probe requires a disposable CI emulator")
    consecutive = 0
    for _ in range(8):
        # shell -T avoids PTY translation and preserves the command exit status.
        frame = subprocess.check_output(["adb", "shell", "-T", "screencap"], timeout=15)
        try:
            captured = system_capture_has_app_content(frame, require_colorspace=True)
        except IncompleteCapture as failure:
            # Use the same eight-attempt budget. A short frame breaks the streak;
            # malformed headers, oversized frames and transport errors still fail.
            consecutive = 0
            print(f"Discarding incomplete emulator read: {failure}")
            time.sleep(0.3)
            continue
        if captured == visible:
            consecutive += 1
        else:
            consecutive = 0
        if consecutive >= 2:
            print(f"Android system capture: {screen}: {'visible' if visible else 'protected'}")
            return
        time.sleep(0.3)
    raise RuntimeError(f"Unexpected Android system capture policy for {screen}")


def verify_wallet(capture=None, after_update=True):
    card = wait_for_ui(lambda nodes: label(nodes, "CIWallet") if label(nodes, "EAN-8") is not None else None)
    if capture is True:
        verify_system_capture("Wallet list after update", True)
    tap(card)
    wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                and node.get("content-desc") == "Код карты, EAN-8"), None)
                if label(nodes, "CIWallet") is not None else None)
    print("Non-empty wallet verified via list and barcode viewer: CIWallet, EAN-8")
    if capture is not None:
        verify_system_capture("Wallet card after update" if after_update else "Wallet card before update", capture)


def seed_wallet(previous_capture=None):
    install_only_test_image()
    adb("shell", "am", "force-stop", PACKAGE)
    open_settings()
    tap(wait_for_ui(lambda nodes: section(nodes, "Кошелёк")))
    wait_for_ui(lambda nodes: label(nodes, "Показывать на главной"))
    tap(wait_for_ui(lambda nodes: only_switch(nodes, "false")))
    wait_for_ui(lambda nodes: only_switch(nodes, "true"))
    back()
    wait_for_ui(lambda nodes: section(nodes, "Кошелёк"))
    back()
    open_wallet()
    wait_for_ui(lambda nodes: label(nodes, "Первая карта"))
    tap(wait_for_ui(lambda nodes: label(nodes, "Добавить карту")))
    tap(wait_for_ui(lambda nodes: label(nodes, "Выбрать изображение")))
    tap(wait_for_ui(picker_thumbnail))
    tap(wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                     and node.get("class") == "android.widget.EditText" and node.get("enabled") == "true"), None)
                     if label(nodes, "EAN-8") is not None else None))
    adb("shell", "input", "text", "CIWallet")
    tap(wait_for_ui(lambda nodes: label(nodes, "Сохранить") if label(nodes, "CIWallet") is not None else None))
    verify_wallet(capture=previous_capture, after_update=False)


def open_reminder_list():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    tap(wait_for_ui(lambda nodes: label(nodes, "Напоминания") if label(nodes, "PocketHub") is not None else None))
    return wait_for_ui(lambda nodes: label(nodes, "Добавить напоминание"))


def seed_existing_reminder():
    if adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise RuntimeError("The reminder fixture requires the CI emulator")
    tap(open_reminder_list())
    adb("shell", "settings", "put", "secure", "show_ime_with_hard_keyboard", "0")
    editor = wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                        and node.get("class") == "android.widget.EditText" and node.get("enabled") == "true"), None)
                        if label(nodes, "Новое напоминание") is not None else None)
    tap(editor)
    adb("shell", "input", "text", "CIReminderBeforeUpdate")
    size = re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))
    if not size:
        raise RuntimeError("Could not detect the disposable emulator viewport")
    width, height = map(int, size[-1])

    def save_after_scroll(nodes):
        if label(nodes, "Новое напоминание") is None:
            return None
        save = label(nodes, "Сохранить")
        if save is None:
            adb("shell", "input", "swipe", str(width // 2), str(int(height * .78)),
                str(width // 2), str(int(height * .32)), "280")
        return save

    tap(wait_for_ui(save_after_scroll))
    wait_for_ui(lambda nodes: label(nodes, "CIReminderBeforeUpdate")
                if label(nodes, "Добавить напоминание") is not None else None)
    print("Existing local reminder created without cloud using the previous signed APK")


def verify_existing_reminder():
    open_reminder_list()
    wait_for_ui(lambda nodes: label(nodes, "CIReminderBeforeUpdate")
                if label(nodes, "Добавить напоминание") is not None else None)
    print("Existing local reminder still visible after the signed update")


def verify_wallet_cloud_starts_off(check_capture=False):
    def localized(nodes, *texts):
        for text in texts:
            match = label(nodes, text)
            if match is not None:
                return match
        return None

    back()
    if check_capture:
        tap(wait_for_ui(lambda nodes: label(nodes, "Добавить карту")))
        wait_for_ui(lambda nodes: label(nodes, "Новая карта") if label(nodes, "Выбрать изображение") is not None else None)
        verify_system_capture("Wallet import after update", False)
        back()
    tap(wait_for_ui(lambda nodes: localized(nodes, "Синхронизация", "Cloud sync")
                   if label(nodes, "Кошелёк") is not None and label(nodes, "CIWallet") is not None else None))
    wait_for_ui(lambda nodes: localized(nodes, "Синхронизация выключена", "Sync is off")
                if localized(nodes, "Облако карт", "Wallet sync") is not None else None)
    print("Wallet cloud is off after in-place update; no provider selected or contacted")
    if check_capture:
        verify_system_capture("Wallet cloud status after update", True)


def check_version(name, code):
    package = adb("shell", "dumpsys", "package", PACKAGE)
    names = re.findall(r"(?m)^[ \t]*versionName=(\S+)[ \t]*$", package)
    codes = re.findall(r"(?m)^[ \t]*versionCode=(\d+)(?:[ \t]|$)", package)
    if name not in names or code not in codes:
        raise RuntimeError(f"Expected {PACKAGE} {name} ({code}), got names {names}, codes {codes}")


def tabata_voice_switch(checked):
    return wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                and any(child.get("content-desc") == "Голос Табаты: Дмитрий" for child in node.iter("node"))
                and node.get("checkable") == "true" and node.get("checked") == checked), None))


def offline_snapshot(mode, previous_code):
    component = "dev.mishakov.pockethub.offlinetest/.OfflineUpgrade"
    out = adb("shell", "am", "instrument", "-w", "-e", "mode", mode, "-e", "previousCode", str(previous_code), component)
    hashes = re.findall(r"(?m)^INSTRUMENTATION_RESULT: ph_offline_snapshot=([0-9a-f]{64})\s*$", out)
    if len(hashes) != 1 or not re.search(r"(?m)^INSTRUMENTATION_CODE: -1\s*$", out):
        raise RuntimeError(f"Offline {mode} probe failed:\n{out}")
    return hashes[0]


if __name__ == "__main__":
    previous, candidate, previous_version, previous_code, candidate_version, candidate_code = sys.argv[1:7]
    offline_probe, = sys.argv[7:] or [None]
    if offline_probe and adb("shell", "getprop", "ro.kernel.qemu").strip() != "1":
        raise RuntimeError("Offline preservation requires a disposable AVD")
    check_wallet_capture = int(candidate_code) >= 33
    print(adb("install", previous).strip())
    check_version(previous_version, previous_code)
    previous_sections = open_timer_settings(previous_code)
    tap(timer_switch("false", previous_sections))
    timer_switch("true", previous_sections)
    if int(previous_code) >= 36:
        tap(tabata_voice_switch("false"))
        tabata_voice_switch("true")
    if int(previous_code) >= 27:
        seed_workout()
    if int(previous_code) >= 28:
        seed_wallet(previous_capture=(int(previous_code) >= 33) if check_wallet_capture else None)
    if int(previous_code) >= 31:
        seed_existing_reminder()
    if offline_probe:
        print(adb("install", "-t", offline_probe).strip())
        before_snapshot = offline_snapshot("seed", previous_code)
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", candidate).strip())
    check_version(candidate_version, candidate_code)
    candidate_sections = open_timer_settings(candidate_code)
    timer_switch("true", candidate_sections)
    if int(previous_code) >= 36:
        tabata_voice_switch("true")
        print("Existing Tabata voice selection retained through upgrade")
    elif int(candidate_code) == 36:
        wait_for_ui(lambda nodes: next((node for node in nodes if node.get("package") == PACKAGE
                    and any(child.get("content-desc") == "Голос Табаты: Дмитрий" for child in node.iter("node"))
                    and node.get("checkable") == "true" and node.get("checked") == "false"), None))
        print("Russian Tabata voice remains off after in-place upgrade")
    if candidate_sections:
        verify_update_entry(candidate_version)
    if int(previous_code) >= 27:
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
        open_journal()
        if int(candidate_code) >= 40 or os.environ.get("GITHUB_REF_NAME") == "feature/diary-compact-header":
            verify_diary_controls()
        verify_workout()
        print(f"Non-empty journal retained through signed {previous_version} -> {candidate_version}")
    if int(previous_code) >= 28:
        adb("shell", "am", "force-stop", PACKAGE)
        adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
        open_wallet()
        wait_for_ui(lambda nodes: label(nodes, "Добавить в избранное: CIWallet"))
        verify_wallet(capture=True if check_wallet_capture else None)
        print(f"Non-empty wallet retained through signed {previous_version} -> {candidate_version}")
        if int(candidate_code) >= 32:
            verify_wallet_cloud_starts_off(check_capture=check_wallet_capture)
    if int(previous_code) >= 31:
        verify_existing_reminder()
    if offline_probe:
        if offline_snapshot("verify", previous_code) != before_snapshot:
            raise RuntimeError("Offline history, queue, clock, or cloud binding changed on update")
        print("PASS: exact pending completion, current moved occurrence, outbox, logical clock and cloud binding retained; no unconfirmed migration; Keystore credential still readable")
        if int(previous_code) >= 64:
            print("PASS: exact undated Inbox record, rank, epoch, journal, held outbox and migration hold retained")
        elif int(previous_code) >= 61:
            print("PASS: Room 11 to 12 migrated legacy scheduled rows without inventing Inbox or changing identities")
    print(f"Upgraded {previous_version} to {candidate_version}; the timer module stayed enabled")
