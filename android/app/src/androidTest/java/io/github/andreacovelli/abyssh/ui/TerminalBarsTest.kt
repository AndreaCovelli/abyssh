package io.github.andreacovelli.abyssh.ui

import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.withKeysDown
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalLinkBar
import io.github.andreacovelli.abyssh.ui.screens.terminal.TerminalSearchBar
import io.github.andreacovelli.abyssh.ui.terminal.SearchMatch
import io.github.andreacovelli.abyssh.ui.terminal.TerminalSearchState
import io.github.andreacovelli.abyssh.ui.theme.AbyssTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class TerminalBarsTest {
    @get:Rule val compose = createComposeRule()

    // The tag may sit on the editable node or on a frame around it.
    private fun searchField() = compose.onNode(
        hasSetTextAction() and
            (hasTestTag("terminal_search_field") or hasAnyAncestor(hasTestTag("terminal_search_field"))),
    )

    @Test
    fun searchBarTypesAndWalksMatches() {
        val matches = listOf(SearchMatch(9, 0, 9, 2), SearchMatch(5, 0, 5, 2), SearchMatch(1, 0, 1, 2))
        var state by mutableStateOf(TerminalSearchState())
        var closed = false
        compose.setContent {
            AbyssTheme {
                TerminalSearchBar(
                    state = state,
                    onQueryChange = {
                        state =
                            TerminalSearchState(it).withMatches(if (it == "abc") matches else emptyList())
                    },
                    onOlder = { state = state.older() },
                    onNewer = { state = state.newer() },
                    onClose = { closed = true },
                )
            }
        }
        searchField().performTextInput("abc")
        compose.onNodeWithTag("terminal_search_counter").assertTextEquals("3 of 3")
        searchField().performImeAction()
        compose.onNodeWithTag("terminal_search_counter").assertTextEquals("2 of 3")
        compose.onNodeWithContentDescription("Next match").performClick()
        compose.onNodeWithContentDescription("Next match").performClick()
        compose.onNodeWithTag("terminal_search_counter").assertTextEquals("1 of 3")
        compose.onNodeWithContentDescription("Close search").performClick()
        compose.runOnIdle { assertEquals(true, closed) }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun searchBarRefocusesOnRequestAndClosesOnTheShortcut() {
        var focusRequests by mutableStateOf(0)
        var closed = false
        compose.setContent {
            AbyssTheme {
                Column {
                    TerminalSearchBar(
                        state = TerminalSearchState("abc"),
                        onQueryChange = {},
                        onOlder = {},
                        onNewer = {},
                        onClose = { closed = true },
                        focusRequests = focusRequests,
                    )
                    // Stands in for the terminal, which takes focus away from the field.
                    Box(Modifier.size(10.dp).testTag("elsewhere").focusable())
                }
            }
        }
        searchField().assertIsFocused()
        compose.onNodeWithTag("elsewhere").requestFocus()
        searchField().assertIsNotFocused()

        focusRequests++
        searchField().assertIsFocused()
        searchField().assertTextContains("abc")

        searchField().performKeyInput {
            withKeysDown(listOf(Key.CtrlLeft, Key.ShiftLeft)) { pressKey(Key.F) }
        }
        compose.runOnIdle { assertEquals(true, closed) }
    }

    @Test
    fun searchBarSaysWhenNothingMatches() {
        compose.setContent {
            AbyssTheme {
                TerminalSearchBar(TerminalSearchState("zzz").withMatches(emptyList()), {}, {}, {}, {})
            }
        }
        compose.onNodeWithTag("terminal_search_counter").assertTextEquals("No matches")
    }

    @Test
    fun linkBarShowsTheUrlAndActs() {
        val clicks = mutableListOf<String>()
        compose.setContent {
            AbyssTheme {
                TerminalLinkBar(
                    url = "https://example.com/a",
                    onOpen = { clicks += "open" },
                    onCopy = { clicks += "copy" },
                    onDismiss = { clicks += "dismiss" },
                )
            }
        }
        compose.onNodeWithText("https://example.com/a").assertExists()
        compose.onNodeWithTag("link_open").performClick()
        compose.onNodeWithTag("link_copy").performClick()
        compose.onNodeWithTag("link_dismiss").performClick()
        compose.runOnIdle { assertEquals(listOf("open", "copy", "dismiss"), clicks) }
    }
}
