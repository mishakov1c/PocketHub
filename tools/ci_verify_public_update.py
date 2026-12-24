"""Confirm a previous signed APK can check and validate the selected public release on a disposable CI AVD."""
import re
import sys

from ci_verify_beta_upgrade import PACKAGE, adb, check_version, label, open_settings, section, tap, wait_for_ui


def midpoint(node):
    coords = list(map(int, re.findall(r"\d+", node.attrib["bounds"])))
    return (coords[1] + coords[3]) // 2


def channel_switch(nodes):
    title = label(nodes, "Получать бета-версии")
    if title is None:
        return None
    switches = [n for n in nodes if n.get("package") == PACKAGE
                and n.get("checkable") == "true" and n.get("clickable") == "true"
                and n.get("enabled") == "true"]
    if not switches:
        return None
    closest = min(switches, key=lambda n: abs(midpoint(n) - midpoint(title)))
    # The switch occupies the same row as the title. Never tap a different setting.
    if abs(midpoint(closest) - midpoint(title)) > 70:
        return None
    return closest


def visible(find, pages=4):
    for page in range(pages):
        try:
            return wait_for_ui(find)
        except RuntimeError:
            if page == pages - 1:
                raise
            dimensions = re.findall(r"(\d+)x(\d+)", adb("shell", "wm", "size"))
            width, height = map(int, dimensions[-1])
            adb("shell", "input", "swipe", str(width // 2), str(height * 4 // 5),
                str(width // 2), str(height // 3), "350")


def main():
    previous, previous_version, previous_code, candidate_version = sys.argv[1:5]
    channel_name, = sys.argv[5:] or ["beta"]
    assert channel_name in ("stable", "beta")
    desired_checked = "true" if channel_name == "beta" else "false"
    assert adb("shell", "getprop", "ro.kernel.qemu").strip() == "1", "Requires a disposable AVD"
    print(adb("install", previous).strip())
    check_version(previous_version, previous_code)
    open_settings()
    tap(visible(lambda nodes: section(nodes, "О приложении")))
    wait_for_ui(lambda nodes: label(nodes, f"Текущая версия: {previous_version}"))
    channel = wait_for_ui(channel_switch)
    if channel.get("checked") != desired_checked:
        tap(channel)
        wait_for_ui(lambda nodes: channel_switch(nodes)
                    if channel_switch(nodes) is not None and channel_switch(nodes).get("checked") == desired_checked
                    else None)
    # Request an explicit check after the channel switch's own check, if needed.
    tap(wait_for_ui(lambda nodes: label(nodes, "Проверить обновления")
                    if (label(nodes, "Проверить обновления") is not None and
                        label(nodes, "Проверить обновления").get("enabled") == "true")
                    else None))
    if candidate_version == "none":
        assert channel_name == "stable"
        wait_for_ui(lambda nodes: label(nodes, "Установлена актуальная версия для выбранного канала.")
                    if label(nodes, "Сохранённые данные. Актуальность не подтверждена.") is None
                    and label(nodes, "Скачать APK") is None
                    and not any(n.get("text", "").startswith("Доступная версия:") for n in nodes)
                    else None)
        print(f"PASS: {previous_version} stable channel is current; published beta is not offered")
        check_version(previous_version, previous_code)
        return
    wait_for_ui(lambda nodes: label(nodes, f"Доступная версия: {candidate_version}")
                if label(nodes, "Сохранённые данные. Актуальность не подтверждена.") is None else None)
    print(f"PASS: {previous_version} found the current public {channel_name} channel release {candidate_version}")
    tap(visible(lambda nodes: label(nodes, "Скачать APK")))
    # Ready is displayed only after ApkDownloader/ApkIdentity validated the
    # size, digest, package, version and signer. Do not open the system installer.
    def ready_control(nodes):
        control = label(nodes, "Открыть настройки разрешения")
        return control if control is not None else label(nodes, "Установить")

    ready = visible(ready_control, pages=5)
    assert ready is not None
    print("PASS: built-in updater downloaded and validated the APK; installation permission unchanged")
    check_version(previous_version, previous_code)


if __name__ == "__main__":
    main()
