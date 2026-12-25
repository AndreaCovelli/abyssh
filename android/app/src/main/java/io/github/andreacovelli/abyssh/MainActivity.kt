package io.github.andreacovelli.abyssh

import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.service.terminal.KittyReportReceiver
import io.github.andreacovelli.abyssh.service.terminal.KittyReportTracker
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import io.github.andreacovelli.abyssh.ui.ApplicationNavController
import io.github.andreacovelli.abyssh.ui.EscapeKeyBack
import io.github.andreacovelli.abyssh.ui.LocalEscapeKeyBack
import io.github.andreacovelli.abyssh.ui.components.FollowOnScreenKeyboardPolicy
import io.github.andreacovelli.abyssh.ui.components.OnScreenKeyboardPolicy
import io.github.andreacovelli.abyssh.ui.screens.terminal.clearRemoteFileCache
import io.github.andreacovelli.abyssh.ui.theme.AbyssColors
import io.github.andreacovelli.abyssh.ui.theme.AbyssTheme
import io.github.andreacovelli.abyssh.ui.theme.GhosttyThemeRegistry
import io.github.andreacovelli.abyssh.ui.theme.resolveActiveThemeName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

class MainActivity : FragmentActivity() {
    private val escapeKeyBack by lazy { EscapeKeyBack(onBackPressedDispatcher) }
    private val keyboardPolicy by lazy { OnScreenKeyboardPolicy.getInstance(this) }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        escapeKeyBack.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        escapeKeyBack.onKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleTappedKittyNotification(intent)
        val settings = SettingsRepository.getInstance(this)
        keyboardPolicy.onConfigurationChanged(resources.configuration)
        lifecycleScope.launch { keyboardPolicy.suppressed.collect(::updateSoftInputState) }
        lifecycleScope.launch(Dispatchers.IO) { clearRemoteFileCache(cacheDir) }
        lifecycleScope.launch {
            // With app lock on, the recents thumbnail would show what the lock screen hides.
            combine(settings.hideScreenContents, settings.appLockEnabled) { hide, locked -> hide || locked }
                .collect { secure ->
                    if (secure) {
                        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    } else {
                        window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
                    }
                }
        }
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(0x00000000),
            navigationBarStyle = SystemBarStyle.dark(0x00000000),
        )
        GhosttyThemeRegistry.init(this)
        setContent {
            CompositionLocalProvider(LocalEscapeKeyBack provides escapeKeyBack) {
                AppRoot()
            }
        }
    }

    // The keyboard asked for beside a physical one is for the task at hand, not for later.
    override fun onStop() {
        super.onStop()
        keyboardPolicy.endOnDemand()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleTappedKittyNotification(intent)
    }

    /** A tapped kitty notification surfaces the tab that posted it (focus is
     *  the kitty default action); a reportable one also tells the program of
     *  that tab that the notification was activated. */
    private fun handleTappedKittyNotification(intent: Intent?) {
        val tabId = intent?.getStringExtra(KittyReportReceiver.EXTRA_TAB_ID) ?: return
        TerminalSessionRepository.getInstance(application).selectTab(tabId)
        val kittyId = intent.getStringExtra(KittyReportReceiver.EXTRA_KITTY_ID) ?: return
        val generation = intent.getIntExtra(KittyReportReceiver.EXTRA_GENERATION, Int.MIN_VALUE)
        if (!KittyReportTracker.isCurrent(tabId, kittyId, generation)) return
        TerminalSessionRepository.getInstance(application).sendKittyReport(
            tabId,
            kittyId.ifEmpty { "0" },
            true,
        )
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        keyboardPolicy.onConfigurationChanged(newConfig)
    }

    /**
     * Keeps the on-screen keyboard hidden when the window gains focus while
     * [OnScreenKeyboardPolicy] keeps it away. Otherwise Android shows it on its own when
     * the app returns to the front on a large screen, and again on every return after
     * that, leaving the keyboard's empty strip with its hide and switch buttons under the
     * terminal.
     */
    private fun updateSoftInputState(keyboardSuppressed: Boolean) {
        val state = if (keyboardSuppressed) {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN
        } else {
            WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
        val adjust = window.attributes.softInputMode and WindowManager.LayoutParams.SOFT_INPUT_MASK_ADJUST
        window.setSoftInputMode(state or adjust)
    }
}

@Composable
fun AppRoot() {
    val context = LocalContext.current
    val settings = SettingsRepository.getInstance(context)
    val fontName by settings.fontName.collectAsStateWithLifecycle()
    val themeName by settings.theme.darkThemeName.collectAsStateWithLifecycle()
    val themeMode by settings.theme.mode.collectAsStateWithLifecycle()
    val lightThemeName by settings.theme.lightThemeName.collectAsStateWithLifecycle()
    val pureBlack by settings.theme.pureBlack.collectAsStateWithLifecycle()
    val resolvedThemeName = resolveActiveThemeName(
        themeMode = themeMode,
        darkThemeName = themeName,
        lightThemeName = lightThemeName,
    )

    AbyssTheme(themeName = resolvedThemeName, fontName = fontName, pureBlack = pureBlack) {
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(AbyssColors.current.background),
        ) {
            FollowOnScreenKeyboardPolicy { ApplicationNavController() }
        }
    }
}
