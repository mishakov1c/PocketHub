"""Release gate: retired UnifiedPush runtime/dependency must not ship."""
import re
import subprocess
import sys
import zipfile
from pathlib import Path
import os

apk = sys.argv[1]
aapt = Path(os.environ["ANDROID_HOME"]) / "build-tools" / "36.0.0" / "aapt2"
manifest = subprocess.check_output([str(aapt), "dump", "xmltree", apk, "--file", "AndroidManifest.xml"], text=True)
assert not re.search(r"unifiedpush|SyntheticPushDistributor", manifest, re.I), "Push component present"
with zipfile.ZipFile(apk) as content:
    for name in content.namelist():
        if re.fullmatch(r"classes\d*\.dex", name):
            assert b"Lorg/unifiedpush/" not in content.read(name), "UnifiedPush classes present"
print("Retired UnifiedPush runtime absent from merged manifest and DEX.")
