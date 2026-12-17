package dev.mishakov.pockethub

import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createEmptyComposeRule
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import dev.mishakov.pockethub.ui.shopping.*
import dev.mishakov.pockethub.ui.theme.PocketHubTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SharedListsPaneTest {
    @get:Rule val compose = createEmptyComposeRule()

    private fun withContent(content: @Composable () -> Unit, verify: () -> Unit) {
        ActivityScenario.launch(MainActivity::class.java).use { scenario ->
            scenario.onActivity { it.setContent(content = content) }
            verify()
        }
    }

    @Test fun unknownProviderDoesNotExposeUnverifiedRowsOrWriteActions() {
        withContent(content = {
            PocketHubTheme(true) {
                SharedListsPane(SharedListsUi(rows = listOf(SharedListsRowUi("stale", "Stale")),
                    create = { error("Unverified create called") }))
            }
        }) {
            compose.onNodeWithTag("shopping-shared-disconnected").assertIsDisplayed()
            compose.onNodeWithTag("shopping-shared-list-stale").assertDoesNotExist()
        }
    }

    @Test fun openingGroupDoesNotAcknowledgeAListButOpeningRowPassesExactCursor() {
        val opened = mutableListOf<Pair<String, String?>>()
        withContent(content = {
            PocketHubTheme(true) {
                var show by remember { mutableStateOf(false) }
                Column {
                    SharedListsSelector(show, true) { show = it }
                    if (show) SharedListsPane(SharedListsUi(
                        connection = SharedListsConnection.VERIFIED,
                        rows = listOf(SharedListsRowUi("one", "Trip", "seen-up-to-this-revision")),
                        openList = { id, cursor -> opened += id to cursor },
                    ))
                }
            }
        }) {
            compose.onNodeWithTag("shopping-shared-segment").performClick()
            compose.runOnIdle { assertEquals(0, opened.size) }
            compose.onNodeWithTag("shopping-shared-list-one").performClick()
            compose.runOnIdle { assertEquals(listOf("one" to "seen-up-to-this-revision"), opened) }
        }
    }
}
