package io.github.andreacovelli.abyssh.ui.screens.keys

import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import io.github.andreacovelli.abyssh.ui.theme.AbyssTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ImportKeyDialogTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val keyField get() = composeRule.onNode(hasSetTextAction() and hasContentDescription("Private key"))

    private val key = "-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaA==\n-----END OPENSSH PRIVATE KEY-----\n"

    private var imported: String? = null

    private fun showDialog() {
        composeRule.setContent {
            AbyssTheme(themeName = "Catppuccin Mocha") {
                ImportKeyDialog(onConfirm = { _, privateKey -> imported = privateKey }, onDismiss = {})
            }
        }
    }

    @Test
    fun `a pasted key is summarized instead of shown and still imported`() {
        showDialog()

        keyField.performTextInput(key)

        composeRule.onNodeWithText("Key loaded (3 lines)").assertExists()
        composeRule.onNode(
            SemanticsMatcher("shows the key") { node ->
                node.config.toString().contains("b3BlbnNzaA==")
            },
        ).assertDoesNotExist()
        composeRule.onNodeWithText("Import").performClick()
        assertEquals(key, imported)
    }

    @Test
    fun `clearing a loaded key brings back an empty field`() {
        showDialog()
        keyField.performTextInput(key)

        composeRule.onNodeWithText("Clear").performClick()

        keyField.assertExists()
        composeRule.onNodeWithText("Import").performClick()
        assertEquals("", imported)
    }

    @Test
    fun `typing keeps the field`() {
        showDialog()

        keyField.performTextInput("a")
        keyField.performTextInput("b")

        keyField.assertExists()
        composeRule.onNodeWithText("Import").performClick()
        assertEquals("ab", imported)
    }
}
