import struct
import unittest

from ci_verify_beta_upgrade import system_capture_has_app_content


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
