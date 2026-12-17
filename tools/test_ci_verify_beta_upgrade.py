"""Synthetic XML checks for the two settings layouts in signed upgrade CI."""
import unittest
from xml.etree import ElementTree

from ci_verify_beta_upgrade import PACKAGE, find_timer_switch, section, workout_fields


def control(text="", **attributes):
    return ElementTree.Element("node", {"package": PACKAGE, "text": text, **attributes})


def switch(checked="true"):
    return control(checkable="true", clickable="true", enabled="true", checked=checked,
                   **{"class": "android.view.View"})


class UpgradeNavigationTest(unittest.TestCase):
    def test_workout_fields_keep_weight_after_reps_when_focused_hint_wraps(self):
        def field(text, bounds, focused="false"):
            return control(text, bounds=bounds, focused=focused,
                           enabled="true", **{"class": "android.widget.EditText"})

        # Captured on Android 35, 320dp, on the published per-set-weight beta.
        exercise = field("CITest", "[28,160][292,225]")
        reps = field("7", "[62,322][173,387]")
        weight = field("", "[181,313][292,396]", focused="true")
        self.assertEqual(workout_fields([weight, exercise, reps]), [exercise, reps, weight])
        self.assertEqual(workout_fields([exercise, reps, weight])[2].get("focused"), "true")

        # Focus/layout changes when the placeholder is replaced; the value must
        # still belong to weight. Legacy editors instead display it on its own row.
        weight.set("text", "2")
        for bounds in ("[181,322][292,387]", "[28,404][292,469]"):
            weight.set("bounds", bounds)
            self.assertEqual(workout_fields([weight, reps, exercise])[2].get("text"), "2")
        self.assertIsNone(workout_fields([exercise, reps]))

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
