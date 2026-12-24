package dev.mishakov.pockethub.sync
import dev.mishakov.pockethub.sync.transport.ReminderSnapshot
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

// Run against exact OLD d66a65d source in disposable CI checkout only.
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class LegacyInboxGoldenTest {
    private fun read(name: String): String =
        requireNotNull(javaClass.classLoader?.getResourceAsStream("rem002-golden/$name"))
            .bufferedReader(Charsets.UTF_8).use { it.readText() }

    @Test fun exactOldParserRejectsAllV3Snapshots() {
        val manifest = JSONObject(read("manifest.json"))
        val space = manifest.getString("space")
        val snapshots = manifest.getJSONObject("snapshots")
        var accepted = 0
        var rejected = 0
        for (fixture in snapshots.keys()) {
            val filename = snapshots.getString(fixture)
            val raw = read(filename)
            val isV2 = JSONObject(raw).getInt("v") == 2
            val actual = runCatching { ReminderSnapshot.decode(space, filename, raw) }
            if (isV2) {
                assertTrue(fixture + ": expected v2 success: " + actual.exceptionOrNull(), actual.isSuccess)
                accepted++
            } else {
                assertTrue(fixture + ": old parser accepted unknown format", actual.isFailure)
                rejected++
            }
        }
        assertEquals(3, accepted)
        assertEquals(6, rejected)
    }
}
