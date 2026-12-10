import copy
import unittest
from generate_release_feed import build_feed, REPO

class FeedTests(unittest.TestCase):
    def setUp(self):
        tag = "v0.12.0-beta.2"
        name = "PocketHub-0.12.0-beta.2.apk"
        self.release = dict(tag_name=tag, draft=False, prerelease=True,
                            body="Changes", assets=[dict(name=name, size=100,
                            digest="sha256:" + "a"*64,
                            browser_download_url=f"https://github.com/{REPO}/releases/download/{tag}/{name}")])

    def test_valid(self):
        feed = build_feed([self.release])
        self.assertEqual(feed["schema"], 1)
        self.assertEqual(feed["repository"], REPO)
        self.assertEqual(feed["releases"], [self.release])

    def test_invalid_release(self):
        for change in (dict(draft=True), dict(prerelease=False), dict(tag_name="invalid")):
            with self.subTest(change=change):
                self.assertEqual(build_feed([dict(self.release, **change)])["releases"], [])

    def test_invalid_asset(self):
        for change in (dict(size=0), dict(size=201*1024*1024), dict(digest=None),
                       dict(browser_download_url="https://example.org/app.apk"), dict(name="other.apk")):
            with self.subTest(change=change):
                release = copy.deepcopy(self.release)
                release["assets"][0].update(change)
                self.assertEqual(build_feed([release])["releases"], [])

    def test_duplicate(self):
        release = copy.deepcopy(self.release)
        release["assets"] *= 2
        self.assertEqual(build_feed([release])["releases"], [])

if __name__ == "__main__":
    unittest.main()
