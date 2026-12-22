import struct
import unittest
from unittest.mock import patch

from ci_verify_beta_upgrade import system_capture_has_app_content, verify_system_capture


def frame(body, extra_header=True):
    width, height = 72, 144
    pixel = bytes((*body, 255))
    # A bright status area is present even when Android masks the app.
    bars = bytes((246, 246, 246, 255)) * width * 12
    header = struct.pack("<III", width, height, 1)
    return header + (bytes(4) if extra_header else b"") + bars + pixel * width * (height - 24) + bars


class WalletSystemCaptureTest(unittest.TestCase):
    def test_protected_app_is_black_despite_visible_system_bars(self):
        self.assertFalse(system_capture_has_app_content(frame((0, 0, 0))))

    def test_light_and_dark_application_surfaces_are_captured(self):
        self.assertTrue(system_capture_has_app_content(frame((245, 245, 245))))
        self.assertTrue(system_capture_has_app_content(frame((23, 24, 31), extra_header=False)))

    def test_invalid_header_and_truncated_pixels_are_not_ignored(self):
        for invalid in (b"", frame((0, 0, 0))[:-11], struct.pack("<III", 300, 640, 999) + bytes(12)):
            with self.assertRaises(RuntimeError):
                system_capture_has_app_content(invalid)

    def probe(self, frames, visible):
        with patch.dict("os.environ", {"GITHUB_ACTIONS": "true"}), \
                patch("ci_verify_beta_upgrade.adb", return_value="1"), \
                patch("ci_verify_beta_upgrade.time.sleep"), \
                patch("ci_verify_beta_upgrade.subprocess.check_output", side_effect=frames) as read:
            verify_system_capture("synthetic fixture", visible)
            return read.call_count

    def test_short_read_resets_the_two_complete_frame_requirement(self):
        for visible, rgb in ((True, (246, 246, 246)), (False, (0, 0, 0))):
            full = frame(rgb)
            self.assertEqual(4, self.probe([full, full[:-4], full, full], visible))

    def test_short_or_unexpected_frames_never_count_as_protection(self):
        black = frame((0, 0, 0))
        with self.assertRaisesRegex(RuntimeError, "Unexpected Android system capture policy"):
            self.probe([black[:-11]] * 8, False)
        with self.assertRaisesRegex(RuntimeError, "Unexpected raw emulator screencap length"):
            self.probe([black + b"extra", black, black], False)
        with self.assertRaisesRegex(RuntimeError, "Unexpected raw emulator screencap format"):
            self.probe([struct.pack("<III", 300, 640, 999), black, black], False)
