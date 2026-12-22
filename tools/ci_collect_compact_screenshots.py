"""Copy each required compact screenshot, without adb pull's recursive directory scan."""
import subprocess
import time
from pathlib import Path

PACKAGE = "dev.mishakov.pockethub.release.dev"
SOURCE = f"/sdcard/Android/data/{PACKAGE}/files/compact-screenshots"
DESTINATION = Path("build/ui-screenshots/320x640-dp")
REQUIRED = (
    "06-tabata-exercise-editor",
    "06a-tabata-exercise-editor-keyboard",
    "07-tabata-named-exercises",
    "08-tabata-next-exercise",
    "17-phone-tabata-landscape",
    "18-phone-pomodoro-landscape",
)


def collect(name):
    # No PTY: preserve every byte, including the PNG signature's CR/LF.
    for attempt in range(3):
        prefix = ["run-as", PACKAGE] if attempt == 1 else []
        try:
            png = subprocess.check_output(
                ["adb", "shell", "-T", *prefix, "cat", f"{SOURCE}/{name}.png"], timeout=20
            )
            if png.startswith(b"\x89PNG\r\n\x1a\n") and png.endswith(b"\0\0\0\0IEND\xaeB\x60\x82"):
                (DESTINATION / f"{name}.png").write_bytes(png)
                print(f"{name}.png: {len(png)} bytes")
                return
            print(f"{name}.png: incomplete PNG ({len(png)} bytes)")
        except (subprocess.CalledProcessError, subprocess.TimeoutExpired) as error:
            print(f"{name}.png: {error}")
        if attempt < 2:
            time.sleep(1)
    raise RuntimeError(f"Missing or incomplete compact screenshot: {name}.png")


if __name__ == "__main__":
    DESTINATION.mkdir(parents=True, exist_ok=True)
    for screenshot in REQUIRED:
        collect(screenshot)
