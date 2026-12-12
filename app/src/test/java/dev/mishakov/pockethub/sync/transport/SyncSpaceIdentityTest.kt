package dev.mishakov.pockethub.sync.transport

import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SyncSpaceIdentityTest {
    private class FakeStore : ImmutableObjectStore {
        val files = mutableMapOf<String, String>()
        var competingMarker: SyncSpaceIdentity? = null
        override suspend fun listNames() = files.keys.toList()
        override suspend fun read(name: String) = files.getValue(name)
        override suspend fun createIfAbsent(name: String, content: String) {
            files.putIfAbsent(name, competingMarker?.encode() ?: content)
        }
    }

    @Test fun noMarkerBeforeConfirmationAndWrongSpaceRejected() = runBlocking {
        val first = FakeStore()
        val identities = SyncSpaceIdentityStore(first)
        val emptyPreview = identities.inspect()
        assertNull(emptyPreview)
        assertTrue(first.files.isEmpty())
        val connected = identities.confirm(emptyPreview)
        assertEquals(connected, identities.inspect())
        assertEquals(connected, identities.confirm(connected))
        identities.requireBound(connected)
        val other = FakeStore()
        val otherIdentities = SyncSpaceIdentityStore(other)
        val different = otherIdentities.confirm(null)
        assertNotEquals(connected, different)
        try {
            otherIdentities.requireBound(connected)
            fail("Expected wrong cloud rejection")
        } catch (_: IllegalArgumentException) {}
        first.files.clear()
        try {
            identities.requireBound(connected)
            fail("Expected missing marker rejection")
        } catch (_: IllegalArgumentException) {}
        assertTrue(first.files.isEmpty())
    }

    @Test fun competingCreationRequiresNewPreviewWithoutOverwrite() = runBlocking {
        val folder = FakeStore()
        val identity = SyncSpaceIdentity("e10d8734-6c90-4a0f-90bd-15676b97e2c4")
        val store = SyncSpaceIdentityStore(folder)
        assertNull(store.inspect())
        folder.competingMarker = identity
        try {
            store.confirm(null)
            fail("Expected concurrent marker rejection")
        } catch (_: IllegalArgumentException) {}
        assertEquals(identity, store.inspect())
        assertEquals(identity, store.confirm(identity))
    }

    @Test fun invalidMarkerNeverLooksLikeAnUnconnectedSpace() = runBlocking {
        val folder = FakeStore()
        folder.files[SyncSpaceIdentity.OBJECT_NAME] = """{"schemaVersion":99,"spaceId":"e10d8734-6c90-4a0f-90bd-15676b97e2c4"}"""
        try {
            SyncSpaceIdentityStore(folder).inspect()
            fail("Expected unsupported marker rejection")
        } catch (_: IllegalArgumentException) {}
        assertTrue(folder.files.isNotEmpty())
    }
}
