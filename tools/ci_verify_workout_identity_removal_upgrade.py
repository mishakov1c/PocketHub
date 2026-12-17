"""PocketHub diary combined upgrade; disposable emulator and test signer only."""
import re
import sys

from ci_verify_beta_upgrade import (
    PACKAGE, adb, check_version, label, open_journal, open_timer_settings, seed_workout, tabata_voice_switch, tap, wait_for_ui,
)


def history(text):
    return wait_for_ui(lambda nodes: next((n for n in nodes if n.get("package") == PACKAGE
        and any(text in n.get(k, "") for k in ("text", "content-desc"))), None))


def find_visible(text, partial=False):
    def choose(nodes):
        if partial:
            result = next((n for n in nodes if n.get("package") == PACKAGE
                and any(text in n.get(k, "") for k in ("text", "content-desc"))), None)
        else:
            result = label(nodes, text)
        if result is not None:
            return result
        if not nodes:
            return None
        shapes = [tuple(map(int, re.findall(r"\d+", n.get("bounds", "")))) for n in nodes if n.get("package") == PACKAGE]
        boxes = [b for b in shapes if len(b) == 4]
        if boxes:
            x0, y0, x1, y1 = max(boxes, key=lambda b: (b[2] - b[0]) * (b[3] - b[1]))
            if x1 - x0 > 0 and y1 - y0 > 0:
                x = str((x0 + x1) // 2)
                bottom = str(y0 + (y1 - y0) * 4 // 5)
                top = str(y0 + (y1 - y0) // 2)
                adb("shell", "input", "swipe", x, bottom, x, top, "250")
        return None
    return wait_for_ui(choose)


def append_prior_set(value, known):
    tap(find_visible("Подход"))
    def blank(nodes):
        fields = [n for n in nodes if n.get("package") == PACKAGE
            and n.get("class") == "android.widget.EditText" and n.get("enabled") == "true"]
        if len(fields) != len(known) + 1:
            return None
        blanks = [n for n in fields if n.get("text") not in known]
        return blanks[0] if len(blanks) == 1 else None
    tap(wait_for_ui(blank))
    adb("shell", "input", "text", value)
    wait_for_ui(lambda nodes: next((n for n in nodes if n.get("package") == PACKAGE
        and n.get("class") == "android.widget.EditText" and n.get("text") == value), None))


def launch_journal():
    adb("shell", "am", "force-stop", PACKAGE)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/dev.mishakov.pockethub.MainActivity")
    open_journal()


def profile():
    pkg = adb("shell", "dumpsys", "package", PACKAGE)
    return next(line.strip() for line in pkg.splitlines() if "firstInstallTime=" in line)


def install_retaining(path, identity, version, code):
    adb("shell", "am", "force-stop", PACKAGE)
    assert "Success" in adb("install", "-r", path)
    assert profile() == identity, "Was an existing diary profile replaced?"
    check_version(version, code)
    open_timer_settings(code)
    tabata_voice_switch("true")
    launch_journal()


def main(previous, candidate, candidate_version="0.50.0-beta.21", candidate_code="37"):
    if not any(adb("shell", "getprop", key).strip() == "1" for key in ("ro.boot.qemu", "ro.kernel.qemu")):
        raise RuntimeError("Only disposable emulators are supported")
    assert "Success" in adb("install", previous)
    check_version("0.50.0-beta.21", "37")
    identity = profile()
    open_timer_settings("37")
    tap(tabata_voice_switch("false"))
    tabata_voice_switch("true")
    seed_workout()
    append_prior_set("9", {"CITest", "7", "2"})
    append_prior_set("11", {"CITest", "7", "9", "2"})
    tap(find_visible("Сохранить"))
    history("CITest: 7 / 9 / 11 · 2 кг")
    install_retaining(candidate, identity, candidate_version, candidate_code)
    tap(history("CITest: 7 / 9 / 11 · 2 кг"))
    tap(find_visible("Убрать"))
    tap(find_visible("Убрать подход № 2", partial=True))
    tap(find_visible("Сохранить"))
    history("CITest: 7 / 11 · 2 кг")
    if int(candidate_code) >= 40:
        tap(find_visible("Меню дневника"))
    tap(find_visible("Связи упражнений"))
    tap(find_visible("CITest ·", partial=True))
    tap(find_visible("Отжимания ·", partial=True))
    tap(find_visible("Подтвердить"))
    find_visible("Связь сохранена.")

    if candidate_code == "37":
        # Compatibility rehearsal only with equal version codes. Never downgrade a newer Android build.
        install_retaining(previous, identity, "0.50.0-beta.21", "37")
        history("CITest: 7 / 11 · 2 кг")
        install_retaining(candidate, identity, candidate_version, candidate_code)
    else:
        launch_journal()
    history("CITest: 7 / 11 · 2 кг")
    if int(candidate_code) >= 40:
        tap(find_visible("Меню дневника"))
    tap(find_visible("Связи упражнений"))
    find_visible("→ Отжимания", partial=True)
    print(f"PASS: actual signed public beta.21 → {candidate_version} retained profile and voice setting; set removal and exact alias persisted after a cold restart.")


if __name__ == "__main__":
    main(*sys.argv[1:])
