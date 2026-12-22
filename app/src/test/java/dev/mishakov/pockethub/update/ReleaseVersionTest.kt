package dev.mishakov.pockethub.update

import org.junit.Assert.*
import org.junit.Test

class ReleaseVersionTest {
    @Test fun reminderListBetaUpdatesThePreviousBetaOnlyOnTheBetaChannel() {
        val previous = release("v1.0.1-beta.1")
        val next = release("v1.0.1-beta.2")
        val catalog = listOf(previous, release("v1.0.0"), next)
        assertEquals(next, selectUpdate(previous.version, catalog, true))
        assertNull(selectUpdate(previous.version, catalog, false))
        assertNull(selectUpdate(next.version, catalog, true))
    }

    private fun v(s: String) = requireNotNull(ReleaseVersion.parse(s))
    private fun release(s: String) = UpdateRelease(v(s), s, "", "", 1, "")
    @Test fun reminderChoiceBetaIsOfferedOverStableOnlyWhenEnabled() {
        val stable = release("v1.0.0")
        val candidate = release("v1.0.1-beta.1")
        val catalog = listOf(stable, candidate, release("v1.0.0-beta.5"))
        assertEquals(candidate, selectUpdate(stable.version, catalog, true))
        assertNull(selectUpdate(stable.version, catalog, false))
        assertEquals(stable, selectUpdate(v("1.0.0-beta.5"), catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(candidate.version, catalog, false))
    }

    @Test fun stableOneUpdatesEveryOneBetaWithEitherChannelSetting() {
        val stable = release("v1.0.0")
        val betas = (1..5).map { release("v1.0.0-beta.$it") }
        val catalog = betas.reversed() + stable
        for (includeBeta in listOf(false, true)) {
            for (installed in betas) {
                assertEquals(stable, selectUpdate(installed.version, catalog, includeBeta))
            }
            assertEquals(stable, selectUpdate(v("0.50.0-beta.28"), catalog, includeBeta))
            assertNull(selectUpdate(stable.version, catalog, includeBeta))
        }
    }

    @Test fun homeReminderBetaUpdatesEarlierBetasOnlyWhenEnabled() {
        val earlier = (1..4).map { release("v1.0.0-beta.$it") }
        val candidate = release("v1.0.0-beta.5")
        val catalog = earlier.reversed() + candidate
        for (installed in earlier) {
            assertEquals(candidate, selectUpdate(installed.version, catalog, true))
            assertNull(selectUpdate(installed.version, catalog, false))
        }
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("1.0.0"), catalog, true))
    }

    @Test fun pairCheckBetaUpdatesEarlierBetasOnlyWhenEnabled() {
        val earlier = (1..3).map { release("v1.0.0-beta.$it") }
        val candidate = release("v1.0.0-beta.4")
        val catalog = earlier.reversed() + candidate
        for (installed in earlier) {
            assertEquals(candidate, selectUpdate(installed.version, catalog, true))
            assertNull(selectUpdate(installed.version, catalog, false))
        }
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("1.0.0"), catalog, true))
    }

    @Test fun thirdMajorBetaUpdatesBothEarlierBetasOnlyWithBetaUpdatesEnabled() {
        val first = release("v1.0.0-beta.1")
        val previous = release("v1.0.0-beta.2")
        val candidate = release("v1.0.0-beta.3")
        val catalog = listOf(previous, first, candidate)
        for (installed in listOf(first, previous)) {
            assertEquals(candidate, selectUpdate(installed.version, catalog, true))
            assertNull(selectUpdate(installed.version, catalog, false))
        }
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("1.0.0"), catalog, true))
    }

    @Test fun secondMajorBetaIsOnlyOfferedInBetaChannel() {
        val previous = release("v1.0.0-beta.1")
        val candidate = release("v1.0.0-beta.2")
        val catalog = listOf(previous, candidate)
        assertEquals(candidate, selectUpdate(previous.version, catalog, true))
        assertNull(selectUpdate(previous.version, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("1.0.0"), catalog, true))
    }
    @Test fun firstMajorBetaUpgradesPreviousSeriesOnlyInBetaChannel() {
        val previous = release("v0.50.0-beta.28")
        val candidate = release("v1.0.0-beta.1")
        val catalog = listOf(candidate, previous)
        assertEquals(candidate, selectUpdate(previous.version, catalog, true))
        assertNull(selectUpdate(previous.version, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("1.0.0"), catalog, true))
    }
    @Test fun numericOrdering() {
        assertTrue(v("0.12.0-beta.10") > v("0.12.0-beta.2"))
        assertTrue(v("0.12.0") > v("0.12.0-beta.10"))
        assertTrue(v("0.13.0-beta.1") > v("0.12.9"))
        assertEquals(v("0.12.0"), v("v0.12.0"))
    }
    @Test fun tenthBetaIsOfferedOverNinthOnlyWithBetaUpdatesEnabled() {
        val installed = v("0.50.0-beta.9")
        val candidate = release("v0.50.0-beta.10")
        val catalog = listOf(release("v0.50.0-beta.9"), candidate)
        assertEquals(candidate, selectUpdate(installed, catalog, true))
        assertNull(selectUpdate(installed, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
    }
    @Test fun walletCandidateFollowsTenthBetaRegardlessOfFeedOrder() {
        val installed = v("0.50.0-beta.10")
        val candidate = release("v0.50.0-beta.11")
        val catalog = listOf(release("v0.50.0-beta.9"), candidate, release("v0.50.0-beta.10"))
        assertEquals(candidate, selectUpdate(installed, catalog, true))
        assertNull(selectUpdate(installed, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
    }
    @Test fun optionalWorkoutSyncIsOfferedOnlyToBetaUsersAndNeverDowngrades() {
        val installed = v("0.50.0-beta.11")
        val candidate = release("v0.50.0-beta.12")
        val catalog = listOf(release("v0.50.0-beta.9"), candidate, release("v0.50.0-beta.11"))
        assertEquals(candidate, selectUpdate(installed, catalog, true))
        assertNull(selectUpdate(installed, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("0.50.0-beta.13"), catalog, true))
    }
    @Test fun walletAndRepeatUpdateIsOfferedOnlyWithBetasEnabled() {
        val installed = v("0.50.0-beta.12")
        val candidate = release("v0.50.0-beta.13")
        val catalog = listOf(release("v0.50.0-beta.11"), candidate, release("v0.50.0-beta.12"))
        assertEquals(candidate, selectUpdate(installed, catalog, true))
        assertNull(selectUpdate(installed, catalog, false))
        assertNull(selectUpdate(candidate.version, catalog, true))
        assertNull(selectUpdate(v("0.50.0-beta.14"), catalog, true))
    }
    @Test fun invalidVersions() {
        listOf("", "0.12", "0.12.0-dev", "0.12.0-beta.0", "0.12.0-beta.01",
            "0.12.0-beta.9999999999", "00.12.0").forEach {
            assertNull(it, ReleaseVersion.parse(it))
        }
    }
    @Test fun channelAndDowngrade() {
        val releases = listOf(release("0.11.0"), release("0.12.0"), release("0.13.0-beta.2"))
        assertEquals(v("0.12.0"), selectUpdate(v("0.12.0-beta.1"), releases, false)?.version)
        assertEquals(v("0.13.0-beta.2"), selectUpdate(v("0.12.0-beta.1"), releases, true)?.version)
        assertNull(selectUpdate(v("0.13.0-beta.2"), releases, true))
        assertNull(selectUpdate(v("0.12.0"), releases, false))
    }
}
