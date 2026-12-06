package io.github.andreacovelli.abyssh.ui.theme

import android.app.Application
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.ui.components.AbyssBadge
import io.github.andreacovelli.abyssh.ui.components.AbyssButton
import io.github.andreacovelli.abyssh.ui.components.AbyssButtonVariant
import io.github.andreacovelli.abyssh.ui.components.AbyssCard
import io.github.andreacovelli.abyssh.ui.components.AbyssCloseButton
import io.github.andreacovelli.abyssh.ui.components.AbyssIconButton
import io.github.andreacovelli.abyssh.ui.components.AbyssKey
import io.github.andreacovelli.abyssh.ui.components.AbyssSegmentedControl
import io.github.andreacovelli.abyssh.ui.components.AbyssSwitch
import io.github.andreacovelli.abyssh.ui.components.AbyssText
import io.github.andreacovelli.abyssh.ui.components.AbyssTextField
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** Verifies real app Composables render under light and dark [AbyssTheme] palettes. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h891dp-420dpi")
class ThemeScreenshotTest {

    @get:Rule
    val composeRule = createComposeRule()

    @Test
    fun `default dark theme renders app components`() {
        verifyTheme(themeName = null, expectedDark = true)
    }

    @Test
    fun `dark theme renders app components`() {
        verifyTheme(themeName = "Catppuccin Mocha", expectedDark = true)
    }

    @Test
    fun `light theme renders app components`() {
        verifyTheme(themeName = "Catppuccin Latte", expectedDark = false)
    }

    @Test
    fun `solarized light theme renders app components`() {
        verifyTheme(themeName = "iTerm2 Solarized Light", expectedDark = false)
    }

    private fun verifyTheme(themeName: String?, expectedDark: Boolean) {
        val context = ApplicationProvider.getApplicationContext<Application>().applicationContext
        GhosttyThemeRegistry.init(context)
        if (themeName != null) {
            assertNotNull("Expected bundled theme $themeName", GhosttyThemeRegistry.getTheme(context, themeName))
        }
        val title = themeName ?: "Abyssh Default"
        var background: Color? = null

        composeRule.setContent {
            AbyssTheme(themeName = themeName) {
                background = AbyssColors.current.background
                // Paint the theme background like the app's screen scaffolding does,
                // otherwise the default white window shows through.
                Box(modifier = Modifier.fillMaxSize().background(AbyssColors.current.background)) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        AbyssText(
                            text = title,
                            style = AbyssTypography.current.title,
                        )
                        AbyssCard {
                            AbyssText(
                                text = "Keep screen awake while connected",
                                modifier = Modifier.padding(12.dp),
                            )
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AbyssButton(onClick = {}) { AbyssText("Connect") }
                            AbyssButton(onClick = {}, variant = AbyssButtonVariant.Outlined) {
                                AbyssText("Edit")
                            }
                            AbyssButton(onClick = {}, variant = AbyssButtonVariant.Ghost) {
                                AbyssText("Cancel")
                            }
                        }
                        AbyssButton(onClick = {}, enabled = false) { AbyssText("Disabled") }
                        AbyssTextField(
                            value = "example.com",
                            onValueChange = {},
                            label = "Host",
                            singleLine = true,
                            autoFocus = false,
                        )
                        AbyssSegmentedControl(
                            options = listOf("ssh", "tailscale", "local"),
                            labels = mapOf("ssh" to "SSH", "tailscale" to "Tailscale", "local" to "Local"),
                            selected = "ssh",
                            onSelect = {},
                        )
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AbyssKey(onClick = {}) { AbyssText("Esc", style = AbyssTypography.current.label) }
                            AbyssKey(onClick = {
                            }, active = true) { AbyssText("Ctrl", style = AbyssTypography.current.label) }
                            AbyssKey(onClick = {}) { AbyssText("Tab", style = AbyssTypography.current.label) }
                            AbyssBadge(text = "local", color = AbyssColors.current.accentSecondary)
                        }
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            AbyssSwitch(checked = true, onCheckedChange = {})
                            AbyssSwitch(checked = false, onCheckedChange = {})
                        }
                        // Settings places switches inside cards, on the surface color.
                        AbyssCard {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                AbyssSwitch(checked = true, onCheckedChange = {})
                                AbyssSwitch(checked = false, onCheckedChange = {})
                                AbyssSwitch(checked = false, onCheckedChange = {}, enabled = false)
                            }
                        }
                        // Vector icons, tinted with theme colors.
                        Row(
                            horizontalArrangement = Arrangement.spacedBy(16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val colors = AbyssColors.current
                            AbyssIconButton(R.drawable.ic_terminal, "terminal", onClick = {}, tint = colors.success)
                            AbyssIconButton(R.drawable.ic_refresh, "refresh", onClick = {})
                            AbyssIconButton(R.drawable.ic_arrow_back, "back", onClick = {}, tonal = true)
                            AbyssCloseButton(onClick = {}, contentDescription = "close")
                        }
                    }
                }
            }
        }
        composeRule.onNodeWithText(title).assertIsDisplayed()
        composeRule.onNodeWithText("Connect").assertIsDisplayed()
        composeRule.onNodeWithText("Disabled").assertIsDisplayed()
        composeRule.onNodeWithText("example.com").assertIsDisplayed()
        composeRule.onNodeWithText("Tailscale").assertIsDisplayed()

        val luminance = requireNotNull(background).luminance()
        if (expectedDark) {
            assertTrue("Expected dark background for $title, luminance=$luminance", luminance < 0.5f)
        } else {
            assertTrue("Expected light background for $title, luminance=$luminance", luminance > 0.5f)
        }
    }
}
