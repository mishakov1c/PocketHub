package dev.mishakov.pockethub.update

import org.json.JSONObject

internal object ReleaseFeed {
    const val ADDRESS = "https://raw.githubusercontent.com/mishakov1c/PocketHub/main/releases.json"
    private const val ROOT = "https://github.com/mishakov1c/PocketHub/releases/download/"
    const val MAX_APK_BYTES = 200L * 1024 * 1024
    private val hash = Regex("[a-fA-F0-9]{64}")

    fun parse(json: String): List<UpdateRelease> {
        val feed = JSONObject(json)
        require(feed.getInt("schema") == 1)
        require(feed.getString("repository") == "mishakov1c/PocketHub")
        val releases = feed.getJSONArray("releases")
        return buildList {
            for (i in 0 until releases.length()) {
                val release = releases.optJSONObject(i) ?: continue
                if (release.optBoolean("draft", true)) continue
                val tag = release.optString("tag_name")
                val version = ReleaseVersion.parse(tag) ?: continue
                if (!tag.startsWith("v")) continue
                if (release.optBoolean("prerelease", false) != (version.beta != null)) continue
                val name = "PocketHub-${tag.removePrefix("v")}.apk"
                val assets = release.optJSONArray("assets") ?: continue
                val matches = (0 until assets.length()).mapNotNull { assets.optJSONObject(it) }
                    .filter { it.optString("name") == name }
                val asset = matches.singleOrNull() ?: continue
                val url = asset.optString("browser_download_url")
                if (url != "$ROOT$tag/$name") continue
                val size = asset.optLong("size", -1)
                if (size !in 1L..MAX_APK_BYTES) continue
                val digest = asset.optString("digest")
                if (!digest.startsWith("sha256:")) continue
                val sha = digest.removePrefix("sha256:")
                if (!hash.matches(sha)) continue
                add(UpdateRelease(version, tag, release.optString("body"), url, size, sha.lowercase()))
            }
        }
    }
}
