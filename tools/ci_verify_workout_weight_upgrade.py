"""Exercise the public beta.22 journal and the per-set editor on one disposable AVD."""
import re
import sys

from ci_verify_beta_upgrade import PACKAGE, adb, check_version, open_timer_settings, seed_workout, tap, wait_for_ui
from ci_verify_workout_identity_removal_upgrade import append_prior_set, find_visible, history, launch_journal, profile


def editor_fields(nodes, count):
    fields = [n for n in nodes if n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"]
    if len(fields) != count:
        return None
    return sorted(fields, key=lambda n: tuple(map(int, re.findall(r"\d+", n.get("bounds"))))[1::-1])


def replace_apk(path, identity, name, code):
    adb("shell", "am", "force-stop", PACKAGE)
    assert "Success" in adb("install", "-r", path)
    assert identity == profile(), "Journal profile replaced"
    check_version(name, code)
    launch_journal()


def main(previous, candidate, probe):
    if not any(adb("shell", "getprop", k).strip() == "1" for k in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("Only disposable emulators are supported")
    assert "Success" in adb("install", previous)
    check_version("0.50.0-beta.22", "38")
    identity = profile()
    open_timer_settings("38")
    seed_workout()
    append_prior_set("9", {"CITest", "7", "2"})
    tap(find_visible("Сохранить"))
    common = "CITest: 7 / 9 · 2 кг"
    history(common)

    # Only the temporary build shares the predecessor code. Never downgrade an owner device.
    replace_apk(probe, identity, "0.50.0-beta.23", "38")
    tap(history(common))
    fields = wait_for_ui(lambda ns: editor_fields(ns, 5))
    actual = [n.get("text") for n in fields]
    assert actual == ["CITest", "7", "2", "9", "2"], actual
    tap(fields[4])

    def focused(nodes, expected=None):
        fields = editor_fields(nodes, 5)
        if fields and fields[4].get("focused") == "true" and (
                expected is None or fields[4].get("text", "").replace(",", ".") == expected):
            return fields[4]

    wait_for_ui(focused)
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END", "KEYCODE_DEL")
    adb("shell", "input", "text", "3.25")
    wait_for_ui(lambda ns: focused(ns, "3.25"))
    tap(find_visible("Сохранить"))
    mixed = "CITest: 7 × 2 кг / 9 × 3,25 кг"
    history(mixed)

    # The .22 editor splits mixed loads into rows. Check a real old-client save, not just display.
    replace_apk(previous, identity, "0.50.0-beta.22", "38")
    tap(history(mixed))
    tap(find_visible("Сохранить"))
    split = ("CITest: 7 · 2 кг", "CITest: 9 · 3,25 кг")
    for row in split:
        history(row)
    print("PASS: .22 data opened by the equal-code probe; the .22 editor then read and re-saved both weights.")

    replace_apk(candidate, identity, "0.50.0-beta.23", "39")
    for row in split:
        history(row)
    tap(history(split[0]))
    tap(find_visible("Сохранить"))
    launch_journal()
    for row in split:
        history(row)
    print("PASS: .22 → actual .23 (39) in-place upgrade retained exact loads after a cold start.")


if __name__ == "__main__":
    main(*sys.argv[1:])
