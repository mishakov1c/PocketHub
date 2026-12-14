"""Synthetic XML checks for the two settings layouts in signed upgrade CI."""
import unittest
from xml.etree import ElementTree

from ci_verify_beta_upgrade import PACKAGE, find_timer_switch, section


def control(text="", **attributes):
    return ElementTree.Element("node", {"package": PACKAGE, "text": text, **attributes})


def switch(checked="true"):
    return control(checkable="true", clickable="true", enabled="true", checked=checked,
                   **{"class": "android.view.View"})


class UpgradeNavigationTest(unittest.TestCase):
    def test_legacy_modules_card_still_requires_the_expected_state(self):
        card = control()
        timer = switch("false")
        card.extend([control("Модули"), control("Таймеры"), control("Помодоро и табата"), timer])
        self.assertIs(find_timer_switch([card], "false", False), timer)
        self.assertIsNone(find_timer_switch([card], "true", False))

    def test_index_accepts_merged_labels_but_not_home_tiles(self):
        timer = control("Таймеры\nВключение и звук")
        about = control(**{"content-desc": "О приложении, Обновления и перенос данных"})
        menu = [control("Настройки"), control("Синхронизация"), timer, about]
        self.assertIs(section(menu, "Таймеры"), timer)
        self.assertIs(section(menu, "О приложении"), about)
        self.assertIsNone(section([control("Настройки"), control("Таймеры")], "Таймеры"))

    def test_sections_require_the_timer_screen_and_one_enabled_switch(self):
        timer = switch()
        screen = [control("Таймеры"), control("Включить таймеры"), timer]
        self.assertIs(find_timer_switch(screen, "true", True), timer)
        self.assertIsNone(find_timer_switch(screen, "false", True))
        self.assertIsNone(find_timer_switch(screen[1:], "true", True))
        self.assertIsNone(find_timer_switch(screen + [switch()], "true", True))
        timer.set("enabled", "false")
        self.assertIsNone(find_timer_switch(screen, "true", True))
