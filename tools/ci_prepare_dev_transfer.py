"""Seed a disposable CI emulator installation of the original APK."""

import base64
from contextlib import closing
from pathlib import Path
import sqlite3
import subprocess
import sys
from tempfile import TemporaryDirectory
import time
from xml.etree import ElementTree as ET

from export_dev_data import PACKAGE, DATABASE, adb, snapshot


def write_to_old_app(path, content):
    # Shell quoting is intentional; the file names below are constants.
    command = f"run-as {PACKAGE} sh -c 'cat > {path}'"
    subprocess.run(["adb", "shell", "-T", command], input=content, check=True)


def main():
    old_apk = sys.argv[1]
    adb("install", old_apk)
    adb("shell", "am", "start", "-W", "-n", f"{PACKAGE}/.MainActivity")
    deadline = time.monotonic() + 15
    while True:
        result = subprocess.run(
            ["adb", "shell", "run-as", PACKAGE, "ls", DATABASE],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        if result.returncode == 0:
            break
        if time.monotonic() >= deadline:
            raise RuntimeError("The original APK did not initialize its database")
        time.sleep(0.25)
    adb("shell", "am", "force-stop", PACKAGE)
    files = snapshot()
    positions = base64.b64encode("Мост\n\nПланка".encode()).decode()
    configuration = f"TS;9;23;12;3;2;44;{positions}"
    with TemporaryDirectory() as directory:
        database = Path(directory) / "fixture.db"
        database.write_bytes(files[DATABASE])
        if DATABASE + "-wal" in files:
            database.with_name("fixture.db-wal").write_bytes(files[DATABASE + "-wal"])
        with closing(sqlite3.connect(database)) as connection:
            connection.executemany(
                "INSERT INTO reminders (id,title,dueLocal,repeat,active,repeatDay,repeatMonth,hourInterval,lastHandledLocal)"
                " VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)",
                [
                    ("legacy-daily", "Ежедневное", "2099-01-01T07:30:00", "daily", 1, None, None, None, "2099-01-02T07:30:00"),
                    ("legacy-hourly", "Каждые 4 часа", "2099-01-03T11:00:00", "hourly", 0, None, None, 4, None),
                ],
            )
            connection.execute("INSERT INTO pomodoro_settings VALUES (1, 41, 6, 17, 3)")
            connection.execute("INSERT INTO tabata_presets VALUES (?, ?, ?, 100)",
                               ("legacy-preset", "Тренировка", configuration))
            connection.commit()
            connection.execute("PRAGMA wal_checkpoint(TRUNCATE)")
        # This is the disposable installation: only the fixture preparation writes to it.
        adb("shell", "run-as", PACKAGE, "rm", "-f", DATABASE + "-wal", DATABASE + "-shm")
        write_to_old_app(DATABASE, database.read_bytes())
    adb("shell", "run-as", PACKAGE, "mkdir", "-p", "shared_prefs")
    preferences = {
        "tabata_settings": {"config": configuration, "preset": "legacy-preset"},
        "pockethub-modules": {"enabled-timers": True},
        "pockethub-timer-signals": {
            "tabata-sound": False, "tabata-vibration": True, "pomodoro-sound": True, "pomodoro-vibration": False,
        },
        "pockethub-timer-keep-on": {"tabata": False, "pomodoro": True},
        "pockethub-diagnostic": {"delivery-mechanism": "alarmClock"},
    }
    for name, values in preferences.items():
        node = ET.Element("map")
        for key, value in values.items():
            if isinstance(value, bool):
                ET.SubElement(node, "boolean", name=key, value=str(value).lower())
            else:
                ET.SubElement(node, "string", name=key).text = value
        write_to_old_app(f"shared_prefs/{name}.xml", ET.tostring(node, encoding="utf-8", xml_declaration=True))


if __name__ == "__main__":
    main()
