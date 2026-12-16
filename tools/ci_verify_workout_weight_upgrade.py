"""Exercise the public beta.20 journal and the per-set editor on one disposable AVD."""
import re
import sys

from ci_verify_beta_upgrade import PACKAGE, adb, check_version, back, label, open_journal, open_timer_settings, seed_workout, tap, wait_for_ui


def editor_fields(nodes, count):
    fields = [n for n in nodes if n.get("package") == PACKAGE and n.get("class") == "android.widget.EditText"]
    if len(fields) != count:
        return None
    return sorted(fields, key=lambda n: tuple(map(int, re.findall(r"\d+", n.get("bounds"))))[1::-1])


def history(text):
    return wait_for_ui(lambda ns: next((n for n in ns if n.get("package") == PACKAGE
        and any(text in n.get(k, "") for k in ("text", "content-desc"))), None))


def launch_journal():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    open_journal()


def profile_identity():
    pkg = adb("shell", "dumpsys", "package", PACKAGE)
    return next(l.strip() for l in pkg.splitlines() if "firstInstallTime=" in l)


def main(previous, candidate):
    if not any(adb("shell", "getprop", k).strip() == "1" for k in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("Only disposable emulators are supported")
    print(adb("install", previous).strip())
    check_version("0.50.0-beta.20", "36")
    identity = profile_identity()
    open_timer_settings("36")
    seed_workout()  # uses previous official UI to save and open CITest, 7 reps × 2 kg.
    tap(wait_for_ui(lambda ns: label(ns, "Подход")))
    fields = wait_for_ui(lambda ns: editor_fields(ns, 4))
    blanks = [n for n in fields if not n.get("text") or n.get("text") not in {"CITest", "7", "2"}]
    assert len(blanks) == 1, [n.attrib for n in fields]
    tap(blanks[0])
    adb("shell", "input", "text", "9")
    tap(wait_for_ui(lambda ns: label(ns, "Сохранить")))
    history("CITest: 7 / 9 · 2 кг")
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", candidate).strip())
    assert identity == profile_identity(), "App profile replaced"
    check_version("0.50.0-beta.20", "36")
    launch_journal()
    tap(history("CITest: 7 / 9 · 2 кг"))
    fields = wait_for_ui(lambda ns: editor_fields(ns, 5))
    actual = [n.get("text") for n in fields]
    assert actual == ["CITest", "7", "2", "9", "2"], actual
    tap(fields[4])
    adb("shell", "input", "keyevent", "KEYCODE_MOVE_END", "KEYCODE_DEL")
    adb("shell", "input", "text", "3.25")
    tap(wait_for_ui(lambda ns: label(ns, "Сохранить")))
    expected = "CITest: 7 × 2 кг / 9 × 3,25 кг"
    history(expected)
    # Compatibility rehearsal only: reinstall the original executable over the
    # same synthetic profile, not a workflow for owner devices.
    adb("shell", "am", "force-stop", PACKAGE)
    print(adb("install", "-r", previous).strip())
    assert identity == profile_identity()
    check_version("0.50.0-beta.20", "36")
    launch_journal()
    history(expected)
    print("PASS: public beta.20 created two equal loads, candidate edited one without changing the other, and beta.20 still read both exact loads.")


if __name__ == "__main__":
    main(*sys.argv[1:])
