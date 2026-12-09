"""Read a debuggable PocketHub 0.11.0-dev installation without modifying it."""

import argparse
from contextlib import closing
import json
import os
from pathlib import Path
import sqlite3
import subprocess
from tempfile import TemporaryDirectory
import xml.etree.ElementTree as ET


PACKAGE = "dev.mishakov.pockethub"
DATABASE = "databases/pockethub-reminders.db"
PREFERENCES = {
    "tabata_settings": {"config", "preset"},
    "pockethub-modules": {"enabled-timers"},
    "pockethub-timer-signals": {
        "tabata-sound", "tabata-vibration", "pomodoro-sound", "pomodoro-vibration",
    },
    "pockethub-timer-keep-on": {"tabata", "pomodoro"},
    "pockethub-diagnostic": {"delivery-mechanism"},
}


def adb(*args):
    return subprocess.check_output(["adb", *args])


def snapshot():
    database_files = adb("shell", "run-as", PACKAGE, "ls", "databases").decode().splitlines()
    app_dirs = adb("shell", "run-as", PACKAGE, "ls").decode().splitlines()
    prefs_files = []
    if "shared_prefs" in app_dirs:
        prefs_files = adb("shell", "run-as", PACKAGE, "ls", "shared_prefs").decode().splitlines()
    paths = [DATABASE]
    if "pockethub-reminders.db-wal" in database_files:
        paths.append(DATABASE + "-wal")
    paths.extend(f"shared_prefs/{name}.xml" for name in PREFERENCES if f"{name}.xml" in prefs_files)
    return {path: adb("exec-out", "run-as", PACKAGE, "cat", path) for path in paths}


def stable_snapshot():
    previous = snapshot()
    for _ in range(3):
        current = snapshot()
        if current == previous:
            return current
        previous = current
    raise ValueError("Данные меняются. Закройте редактор, остановите таймеры и повторите экспорт.")


def read_backup(files):
    with TemporaryDirectory() as directory:
        database = Path(directory) / "backup.db"
        database.write_bytes(files[DATABASE])
        if DATABASE + "-wal" in files:
            database.with_name("backup.db-wal").write_bytes(files[DATABASE + "-wal"])
        with closing(sqlite3.connect(database)) as connection:
            connection.row_factory = sqlite3.Row
            if connection.execute("PRAGMA integrity_check").fetchone()[0] != "ok":
                raise ValueError("Не удалось прочитать целостную копию базы.")
            if connection.execute("PRAGMA user_version").fetchone()[0] != 3:
                raise ValueError("Версия базы не соответствует 0.11.0-dev.")
            if connection.execute("SELECT 1 FROM timer_sessions LIMIT 1").fetchone():
                raise ValueError("Остановите активные таймеры перед экспортом.")
            reminders = [dict(row) for row in connection.execute("SELECT * FROM reminders ORDER BY id")]
            for reminder in reminders:
                reminder["active"] = bool(reminder["active"])
            presets = [dict(row) for row in connection.execute("SELECT * FROM tabata_presets ORDER BY id")]
            pomodoro = connection.execute("SELECT * FROM pomodoro_settings WHERE id = 1").fetchone()
    preferences = {}
    for name, keys in PREFERENCES.items():
        content = files.get(f"shared_prefs/{name}.xml")
        if content is None:
            continue
        values = {}
        for entry in ET.fromstring(content):
            key = entry.get("name")
            if key in keys:
                if entry.tag == "boolean":
                    values[key] = entry.get("value") == "true"
                elif entry.tag == "string":
                    values[key] = entry.text or ""
                else:
                    raise ValueError("Неподдерживаемый тип настройки.")
        preferences[name] = values
    return {
        "format": "pockethub-backup",
        "version": 1,
        "reminders": reminders,
        "tabata_presets": presets,
        "pomodoro_settings": dict(pomodoro) if pomodoro is not None else None,
        "preferences": preferences,
    }


def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("output", type=Path, help="Новый локальный файл резервной копии .json")
    args = parser.parse_args()
    try:
        package_info = adb("shell", "dumpsys", "package", PACKAGE).decode()
        if "versionName=0.11.0-dev" not in package_info:
            raise ValueError("Установите или выберите устройство с PocketHub 0.11.0-dev.")
        data = read_backup(stable_snapshot())
        encoded = json.dumps(data, ensure_ascii=False).encode("utf-8")
        if len(encoded) > 8 * 1024 * 1024:
            raise ValueError("Размер резервной копии превышает 8 МБ.")
        with os.fdopen(os.open(args.output, os.O_WRONLY | os.O_CREAT | os.O_EXCL, 0o600), "wb") as file:
            file.write(encoded)
    except (OSError, ValueError, subprocess.CalledProcessError, sqlite3.Error, ET.ParseError) as error:
        # Driver and database errors can include local paths; don't print their details.
        explanation = str(error) if type(error) is ValueError else "Проверьте доступ ADB и имя нового выходного файла."
        parser.exit(1, f"Экспорт не завершён. {explanation}\n")
    print(f"Копия сохранена: напоминаний {len(data['reminders'])}, пресетов {len(data['tabata_presets'])}.")


if __name__ == "__main__":
    main()
