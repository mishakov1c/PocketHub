package dev.mishakov.pockethub.shopping

import java.io.File
import org.junit.Assert.*
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35])
class SharedListNoticesTest {
    @get:Rule val temp = TemporaryFolder()
    private val binding = NoticeBinding("s", 3, "self")
    private lateinit var file: File
    private lateinit var core: SharedListNotices
    private val defaults = ListNoticePolicy()

    @Before fun prepare() {
        file = File(temp.root, "no-backup-profile/shared-notices.json")
        core = SharedListNotices(file)
        assertTrue(core.bind(binding))
    }

    private fun event(seq: Long, who: String = "friend", at: Long = 0, list: String = "list",
                      key: String = seq.toString(), effective: Boolean = true,
                      kind: NoticeAction = NoticeAction.ADD, settings: ListNoticePolicy = defaults) =
        core.apply(binding, CommittedListNotice(key, seq, who, list, kind, effective, at, "item $seq"), settings)

    @Test fun silentBaselineOwnAccountAndNoops() {
        assertFalse(event(1))
        assertTrue(core.finishBaseline(binding))
        assertFalse(event(2, who = "self", key = "same-person-different-device"))
        assertFalse(event(3, effective = false))
        assertFalse(event(4, key = "1"))
        assertEquals(emptySet<String>(), core.unread(binding))
        assertTrue(core.claimDue(binding, 100_000, setOf("list"), defaults).isEmpty())
    }

    @Test fun capturedViewAcknowledgesOnlyKnownCommittedState() {
        core.finishBaseline(binding)
        assertTrue(event(1))
        val old = requireNotNull(core.capture(binding, "list", 1))
        core.acknowledge(old, presented = false)
        assertEquals(setOf("list"), core.unread(binding))
        assertTrue(event(2))
        assertTrue(event(3, list = "other"))
        core = SharedListNotices(file)
        core.acknowledge(old, presented = true)
        assertEquals(setOf("list", "other"), core.unread(binding))
        core.acknowledge(requireNotNull(core.capture(binding, "list", 3)), presented = true)
        assertEquals(setOf("other"), core.unread(binding))
    }

    @Test fun fixedReceiptWindowReappliesRedactionAndNeverRepostsAfterRestart() {
        core.finishBaseline(binding)
        val both = defaults.copy(actions = setOf(NoticeAction.ADD, NoticeAction.EDIT))
        assertTrue(event(1, at = 10_000))
        assertTrue(event(2, at = 49_000, kind = NoticeAction.EDIT, settings = both))
        assertTrue(event(3, list = "other", at = 49_000))
        core = SharedListNotices(file)
        assertFalse(event(4, key = "1", at = 51_000))
        val visible = setOf("list", "other")
        assertTrue(core.claimDue(binding, 54_999, visible, defaults).isEmpty())
        val redacted = core.claimDue(binding, 55_000, visible, defaults.copy(includeNames = false)).single()
        assertEquals("list", redacted.listId)
        assertEquals(1L, redacted.batchId)
        assertEquals(mapOf(NoticeAction.ADD to 1), redacted.counts)
        assertTrue(redacted.nameCandidates.isEmpty())
        core = SharedListNotices(file)
        assertTrue(core.claimDue(binding, 55_000, visible, defaults).isEmpty())
        assertTrue(event(5, at = 56_000))
        val later = core.claimDue(binding, 101_000, visible, defaults)
        assertEquals(listOf("other", "list"), later.map { it.listId })
        assertEquals(listOf("item 3", "item 5"), later.flatMap { it.nameCandidates })
        assertEquals(setOf("list", "other"), core.unread(binding))
    }

    @Test fun suppressionDropsAlertsButPreservesUnread() {
        val policy = listOf(defaults.copy(muted = true), defaults.copy(quiet = true),
            defaults.copy(systemAllowed = false), defaults.copy(enabled = false),
            defaults.copy(disabledLists = setOf("list")))
        core.finishBaseline(binding)
        policy.forEachIndexed { i, suppressed ->
            val at = 90_000L * i
            assertTrue(event(i.toLong() + 1, at = at))
            assertTrue(core.claimDue(binding, at + 45_000, setOf("list"), suppressed).isEmpty())
            assertTrue(core.claimDue(binding, at + 45_001, setOf("list"), defaults).isEmpty())
            assertEquals(setOf("list"), core.unread(binding))
        }
    }

    @Test fun revokeAndRebindDoNotReplayOrTargetAnotherAccount() {
        core.finishBaseline(binding)
        assertTrue(event(1))
        val old = requireNotNull(core.capture(binding, "list", 1))
        core.revoke(binding.copy(generation = 2))
        assertEquals(setOf("list"), core.unread(binding))
        core.revoke(binding)
        assertFalse(core.bind(binding))
        val next = binding.copy(workspace = "s2", generation = 4, ownPrincipal = "someone else")
        assertTrue(core.bind(next))
        core.acknowledge(old, presented = true)
        assertFalse(event(2))
        assertTrue(core.claimDue(next, 100_000, setOf("list"), defaults).isEmpty())
        assertEquals(emptySet<String>(), core.unread(next))
    }

    @Test fun corruptStateIsNotSilentlyResetOrOverwritten() {
        file.writeText("{invalid")
        val failure = runCatching { core.bind(binding.copy(generation = 4)) }.exceptionOrNull()
        assertNotNull(failure)
        assertEquals("{invalid", file.readText())
    }
}
