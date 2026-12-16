"""Disposable Android CI: signed .18 UI WebDAV binding -> signed candidate update.

Run the adjacent HTTPS fixture first, with its CA trusted by this disposable
emulator's normal system trust. This script will not change device TLS trust,
write app files, or install on a physical phone. No real accounts.
"""
import argparse
import os
import re
import time
from pathlib import Path
from xml.etree import ElementTree

from ci_verify_beta_upgrade import PACKAGE, adb, check_version, label, only_switch, open_settings, tap


def ui_nodes():
    adb("shell", "uiautomator", "dump", "/sdcard/pockethub-webdav-ci.xml")
    return list(ElementTree.fromstring(adb(
        "shell", "cat", "/sdcard/pockethub-webdav-ci.xml")).iter("node"))


def find_text(text, expected_checked=None, scroll=False):
    for _ in range(8):
        nodes = ui_nodes()
        if expected_checked is None:
            node = label(nodes, text)
        else:
            # The linked reminder screen has one enabled Switch; Compose may
            # expose the separate autosync label on a sibling instead of the node.
            node = only_switch(nodes, expected_checked)
        if node is not None:
            return node
        if scroll:
            width, height = re.search(r"(\d+)x(\d+)", adb("shell", "wm", "size")).groups()
            x, y = int(width) // 2, int(height)
            adb("shell", "input", "swipe", str(x), str(4 * y // 5), str(x), str(y // 3), "300")
    # Do not dump UI: it can include the capability/credential entry fields.
    raise RuntimeError(f"Signed synthetic WebDAV UI control did not appear: {text}")


def launch_sync():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    open_settings()
    tap(find_text("Синхронизация"))
    find_text("Синхронизация напоминаний")


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("previous")
    parser.add_argument("candidate")
    parser.add_argument("candidate_version")
    parser.add_argument("candidate_code", type=int)
    args = parser.parse_args()
    assert os.environ.get("GITHUB_ACTIONS") == "true"
    assert adb("get-serialno").strip().startswith("emulator-")
    assert adb("shell", "getprop", "ro.kernel.qemu").strip() == "1"
    assert args.candidate_code > 34
    if PACKAGE in adb("shell", "pm", "list", "packages", PACKAGE):
        raise RuntimeError("A clean disposable emulator is required")
    print(adb("install", args.previous).strip())
    previous_version = os.environ.get("PREVIOUS_VERSION", "0.50.0-beta.18")
    previous_code = os.environ.get("PREVIOUS_VERSION_CODE", "34")
    check_version(previous_version, previous_code)
    launch_sync()
    for control, value in (
        ("HTTPS-папка WebDAV", "https://10.0.2.2:8843/fixture/"),
        ("Логин WebDAV", "ci-user"),
        ("Пароль приложения", "ci-disposable"),
    ):
        tap(find_text(control, scroll=True))
        adb("shell", "input", "text", value)
        adb("shell", "input", "keyevent", "KEYCODE_BACK")
    tap(find_text("Проверить и показать объединение", scroll=True))
    tap(find_text("Подключить и объединить"))
    find_text("Синхронизировать сейчас")
    tap(find_text("Автосинхронизация", expected_checked="true", scroll=True))
    find_text("Автосинхронизация", expected_checked="false", scroll=True)
    # Android accepts install -r only if the package signing lineage matches.
    print(adb("install", "-r", args.candidate).strip())
    check_version(args.candidate_version, str(args.candidate_code))
    launch_sync()
    find_text("Автосинхронизация", expected_checked="false", scroll=True)
    if any("ntfy" in node.get("text", "").casefold() for node in ui_nodes()
           if node.get("package") == PACKAGE):
        raise RuntimeError("Retired ntfy control remains visible")
    launch_sync()
    receipts = Path(os.environ["PHW_SYNTHETIC_DAV_RECEIPTS"])
    before = len(receipts.read_text(encoding="ascii").splitlines())
    tap(find_text("Синхронизировать сейчас"))
    for _ in range(30):
        if len(receipts.read_text(encoding="ascii").splitlines()) > before:
            break
        time.sleep(0.5)
    else:
        raise RuntimeError("After update, no fresh authenticated request reached the disposable HTTPS fixture")
    find_text("Успешно")
    print("PASS: signed in-place predecessor upgrade retained linked WebDAV, manual credentials and Auto=off; retired ntfy enrollment is absent.")


if __name__ == "__main__":
    main()
