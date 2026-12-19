package io.github.andreacovelli.abyssh.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performImeAction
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
class AbyssTextFieldTest {

    @get:Rule
    val composeRule = createComposeRule()

    private val field get() = composeRule.onNode(hasSetTextAction())

    private fun hasText(text: String) = SemanticsMatcher("editable text is $text") { node ->
        node.config.getOrElseNullable(SemanticsProperties.EditableText) { null }?.text == text
    }

    private fun obfuscated(expected: Boolean) =
        SemanticsMatcher.expectValue(SemanticsProperties.IsPasswordObfuscated, expected)

    @Test
    fun `a secret field reports typing and takes the caller's changes`() {
        var value by mutableStateOf("")
        var submitted = 0
        composeRule.setContent {
            AbyssTheme(themeName = "Catppuccin Mocha") {
                AbyssTextField(
                    value = value,
                    onValueChange = { value = it },
                    label = "Password",
                    singleLine = true,
                    secret = true,
                    onSubmit = { submitted++ },
                )
            }
        }

        field.performTextInput("hunter2")
        composeRule.waitForIdle()
        assertEquals("hunter2", value)

        // The caller clears the field, as after a failed login.
        value = ""
        composeRule.waitForIdle()
        field.assert(hasText(""))

        field.performImeAction()
        assertEquals(1, submitted)
    }

    @Test
    fun `the eye button shows and hides a secret`() {
        composeRule.setContent {
            AbyssTheme(themeName = "Catppuccin Mocha") {
                AbyssTextField(value = "hunter2", onValueChange = {}, label = "Password", secret = true)
            }
        }

        field.assert(obfuscated(true))
        composeRule.onNodeWithContentDescription("Show password").performClick()
        field.assert(obfuscated(false))
        composeRule.onNodeWithContentDescription("Hide password").performClick()
        field.assert(obfuscated(true))
    }
}
