"""Fail closed if shipping APK is missing either upstream Apache license or attribution."""
from hashlib import sha256
from pathlib import Path
import sys
from zipfile import ZipFile

ASSETS = "assets/third-party/"
EXPECTED = {
    "APACHE-2.0.txt": "65e7ce63d83ef0a5aa7b8a568f0524b7d0943179257f4ba086c4a126d57f08fa",
    "TINK-APACHE-2.0.txt": "cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30",
}
NOTICE = "NOTICE-UNIFIEDPUSH.txt"


def verify(path):
    with ZipFile(path) as apk:
        entries = apk.namelist()
        for name, expected in EXPECTED.items():
            target = ASSETS + name
            if entries.count(target) != 1 or sha256(apk.read(target)).hexdigest() != expected:
                raise SystemExit(f"Missing or changed official license: {target}")
        target = ASSETS + NOTICE
        notice = Path("app/src/main/assets/third-party", NOTICE).read_bytes()
        if entries.count(target) != 1 or apk.read(target) != notice:
            raise SystemExit(f"Missing or changed product attribution: {target}")
    print(f"Verified both pinned upstream licenses and attribution in {Path(path).name}")


if __name__ == "__main__":
    verify(sys.argv[1])
