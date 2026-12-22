package dev.mishakov.pockethub.update

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class ReleaseFeedTest {
    private val digest = "a".repeat(64)
    private fun asset() = JSONObject()
        .put("name", "PocketHub-0.12.0-beta.2.apk")
        .put("browser_download_url", "https://github.com/mishakov1c/PocketHub/releases/download/v0.12.0-beta.2/PocketHub-0.12.0-beta.2.apk")
        .put("size", 1000)
        .put("digest", "sha256:$digest")
    private fun release(a: JSONObject = asset()) = JSONObject()
        .put("tag_name", "v0.12.0-beta.2").put("draft", false)
        .put("prerelease", true).put("body", "Changes")
        .put("assets", JSONArray().put(a))
    private fun feed(r: JSONObject = release()) = JSONObject()
        .put("schema", 1).put("repository", "mishakov1c/PocketHub")
        .put("releases", JSONArray().put(r))
    @Test fun validRelease() {
        val result = ReleaseFeed.parse(feed().toString()).single()
        assertEquals("v0.12.0-beta.2", result.tag)
        assertEquals(digest, result.sha256)
        assertEquals(1000L, result.size)
    }
    @Test fun rejectsUnsafeAssets() {
        listOf(asset().put("digest", "sha256:bad"),
            asset().put("size", 0),
            asset().put("size", ReleaseFeed.MAX_APK_BYTES + 1),
            asset().put("browser_download_url", "https://example.org/file.apk"),
            asset().put("name", "other.apk")).forEach {
            assertTrue(ReleaseFeed.parse(feed(release(it)).toString()).isEmpty())
        }
    }
    @Test fun rejectsDraftAndWrongChannel() {
        assertTrue(ReleaseFeed.parse(feed(release().put("draft", true)).toString()).isEmpty())
        assertTrue(ReleaseFeed.parse(feed(release().put("prerelease", false)).toString()).isEmpty())
    }
    @Test fun rejectsDuplicateAssets() {
        val r = release().put("assets", JSONArray().put(asset()).put(asset()))
        assertTrue(ReleaseFeed.parse(feed(r).toString()).isEmpty())
    }
    @Test fun rejectsWrongFeed() {
        assertTrue(runCatching { ReleaseFeed.parse(feed().put("schema", 2).toString()) }.isFailure)
        assertTrue(runCatching { ReleaseFeed.parse(feed().put("repository", "other/repo").toString()) }.isFailure)
    }
}
