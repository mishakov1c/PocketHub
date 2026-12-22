"""Publish only releases.json to main and verify the exact public URL used by Android."""
import base64
import json
import subprocess
import sys
import time
import urllib.error
import urllib.request
from pathlib import Path

from generate_release_feed import REPO

FILE = "releases.json"
BRANCH = "main"
URL = f"https://raw.githubusercontent.com/{REPO}/{BRANCH}/{FILE}"


def publish(feed, base):
    data = feed.read_bytes()
    endpoint = f"repos/{REPO}"
    tree_sha = subprocess.check_output(
        ["gh", "api", f"{endpoint}/git/commits/{base}", "--jq", ".tree.sha"], text=True
    ).strip()
    tree = json.loads(subprocess.check_output(["gh", "api", f"{endpoint}/git/trees/{tree_sha}"]))
    old = next((item for item in tree["tree"] if item["path"] == FILE), None)
    body = {
        "message": "Update the static PocketHub release catalog",
        "branch": BRANCH,
        "content": base64.b64encode(data).decode("ascii"),
    }
    if old is not None:
        assert old["type"] == "blob"
        blob = json.loads(subprocess.check_output(["gh", "api", f"{endpoint}/git/blobs/{old['sha']}"]))
        if base64.b64decode(blob["content"]) == data:
            print("Catalog is already current")
            return data
        body["sha"] = old["sha"]
    commit = subprocess.check_output(
        ["gh", "api", "--method", "PUT", f"{endpoint}/contents/{FILE}", "--input", "-", "--jq", ".commit.sha"],
        input=json.dumps(body).encode("utf-8"),
    )
    print(f"Catalog commit on main: {commit.decode().strip()}")
    return data


def verify_public_catalog(expected):
    attempts = 32  # The raw URL can still serve a previously cached response.
    for attempt in range(attempts):
        try:
            with urllib.request.urlopen(URL, timeout=15) as response:
                if response.read(len(expected) + 1) == expected:
                    print(f"Verified {URL}")
                    return
        except urllib.error.URLError as error:
            print(f"Catalog response pending: {error}")
        if attempt < attempts - 1:
            time.sleep(10)
    raise SystemExit("Public catalog has not served the expected release metadata")


if __name__ == "__main__":
    verify_public_catalog(publish(Path(sys.argv[1]), sys.argv[2]))
