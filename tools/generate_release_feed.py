"""Generate the public update feed in CI, not on Android devices."""
import json
import re
import subprocess
import sys
from pathlib import Path

REPO = "mishakov1c/PocketHub"
VERSION = re.compile(r"v[0-9]{1,5}\.[0-9]{1,5}\.[0-9]{1,5}(?:-beta\.[1-9][0-9]{0,8})?")
DIGEST = re.compile(r"sha256:[a-fA-F0-9]{64}")
MAX_SIZE = 200 * 1024 * 1024

def build_feed(releases):
    result = []
    for release in releases:
        tag = release.get("tag_name", "")
        if release.get("draft", True) or not VERSION.fullmatch(tag):
            continue
        if release.get("prerelease") != ("-beta." in tag):
            continue
        name = f"PocketHub-{tag[1:]}.apk"
        assets = [a for a in release.get("assets", []) if a.get("name") == name]
        if len(assets) != 1:
            continue
        asset = assets[0]
        url = f"https://github.com/{REPO}/releases/download/{tag}/{name}"
        if (asset.get("browser_download_url") != url
                or not DIGEST.fullmatch(asset.get("digest") or "")
                or not 0 < asset.get("size", 0) <= MAX_SIZE):
            continue
        result.append(dict(tag_name=tag, draft=False,
                           prerelease=release["prerelease"],
                           body=release.get("body") or "",
                           assets=[{k: asset[k] for k in
                                    ("name", "browser_download_url", "size", "digest")}]))
    return dict(schema=1, repository=REPO, releases=result)

def main():
    output = subprocess.check_output(["gh", "api", "--paginate", "--slurp",
                                      f"repos/{REPO}/releases?per_page=100"])
    releases = [r for page in json.loads(output) for r in page]
    feed = build_feed(releases)
    if len(sys.argv) != 3:
        raise SystemExit("usage: generate_release_feed.py OUTPUT REQUIRED_TAG")
    if not any(r["tag_name"] == sys.argv[2] for r in feed["releases"]):
        raise SystemExit("Required published release has no valid APK metadata")
    data = json.dumps(feed, ensure_ascii=False, indent=2) + "\n"
    if len(data.encode("utf-8")) > 2 * 1024 * 1024:
        raise SystemExit("Feed exceeds client size limit")
    Path(sys.argv[1]).write_text(data, encoding="utf-8")

if __name__ == "__main__":
    main()
