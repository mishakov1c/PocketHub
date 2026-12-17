package dev.mishakov.pockethub.shopping

import java.util.UUID
import org.junit.Assert.*
import org.junit.Test

class SharedListBindingV1Test {
    private val manifest = "app-shelf-shared-lists-v1\nroom=11111111-1111-4111-8111-111111111111\nepoch=1\nowner=22222222-2222-4222-8222-222222222222\n"
    private val encoded = manifest.toByteArray()
    private val parsed = requireNotNull(SharedListManifestV1.decode(encoded))
    private val collaborator = UUID.fromString("33333333-3333-4333-8333-333333333333")
    private val binding = SharedListBindingV1(parsed, "provider:test", "folder-65", "account-b", "generation-1", collaborator)
    private val editor = SharedListProviderObservationV1(
        "provider:test", "folder-65", "account-b", "generation-1", collaborator, parsed.owner,
        SharedListRole.EDITOR, mayRead = true, mayCreate = true, atomicCreateVerified = true,
    )

    @Test fun commonManifestMatchesGoldenBytesAndRejectsNoncanonicalInputs() {
        assertArrayEquals(encoded, parsed.encode())
        assertEquals(Int.MAX_VALUE, SharedListManifestV1.decode(manifest.replace("epoch=1", "epoch=2147483647").toByteArray())?.epoch)
        listOf(manifest.trimEnd(), manifest + "\n", manifest.replace("\n", "\r\n"),
            "\ufeff$manifest", manifest.replace("v1", "v2"), manifest.replace("epoch=1", "epoch=01"),
            manifest.replace("epoch=1", "epoch=0"), manifest.replace("epoch=1", "epoch=2147483648"),
            manifest.replace("epoch=1", "epoch=+1"), manifest.replace("epoch=1", "epoch= 1"),
            manifest.replace("room=11111111-1111-4111-8111-111111111111", "room=00000000-0000-0000-0000-000000000000"),
            manifest.replace("owner=22222222-2222-4222-8222-222222222222", "owner=00000000-0000-0000-0000-000000000000")
        ).forEach { assertNull(SharedListManifestV1.decode(it.toByteArray())) }
    }

    @Test fun appendRequiresFreshMatchingAccountAclAndAtomicCreateEvidence() {
        assertFalse(binding.permits(encoded, SharedListAction.READ))
        assertFalse(binding.permits(encoded, SharedListAction.APPEND))
        assertTrue(binding.permits(encoded, SharedListAction.READ, editor))
        assertTrue(binding.permits(encoded, SharedListAction.APPEND, editor))
        listOf(editor.copy(authority = "other"), editor.copy(folderIdentity = "other"),
            editor.copy(authenticatedAccountIdentity = "account-a"), editor.copy(credentialGeneration = "generation-2"),
            editor.copy(actor = parsed.owner), editor.copy(verifiedManifestOwner = collaborator),
            editor.copy(role = SharedListRole.OWNER), editor.copy(role = SharedListRole.VIEWER),
            editor.copy(mayRead = false), editor.copy(mayCreate = false), editor.copy(atomicCreateVerified = false)
        ).forEach { assertFalse(binding.permits(encoded, SharedListAction.APPEND, it)) }
        assertTrue(binding.permits(encoded, SharedListAction.READ,
            editor.copy(role = SharedListRole.VIEWER, mayCreate = false, atomicCreateVerified = false)))
        assertFalse(binding.permits(manifest.replace("epoch=1", "epoch=2").toByteArray(), SharedListAction.READ, editor))
        assertFalse(binding.permits(manifest.replace("room=11111111", "room=aaaaaaaa").toByteArray(), SharedListAction.READ, editor))
        assertFalse(binding.permits(manifest.replace("owner=22222222", "owner=aaaaaaaa").toByteArray(), SharedListAction.READ, editor))
    }
}
