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
import androidx.core.os.BundleCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.service.terminal.NotificationTap
import io.github.andreacovelli.abyssh.service.terminal.TerminalSessionRepository
import io.github.andreacovelli.abyssh.service.terminal.replaceWith
import io.github.andreacovelli.abyssh.service.terminal.sendKittyReport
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
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch

private const val STATE_TAP = "tap"

class MainActivity : FragmentActivity() {
    private val escapeKeyBack by lazy { EscapeKeyBack(onBackPressedDispatcher) }
    private val keyboardPolicy by lazy { OnScreenKeyboardPolicy.getInstance(this) }

    // The user's last tap on a notification, until the screen shows its tab.
    private val tap = MutableStateFlow<NotificationTap?>(null)

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean =
        escapeKeyBack.onKeyDown(keyCode, event) || super.onKeyDown(keyCode, event)

    override fun onKeyUp(keyCode: Int, event: KeyEvent): Boolean =
        escapeKeyBack.onKeyUp(keyCode, event) || super.onKeyUp(keyCode, event)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        tap.value = savedInstanceState
            ?.let { BundleCompat.getParcelable(it, STATE_TAP, Intent::class.java) }
            ?.let(NotificationTap::from)
        // A recreated activity, and one opened from recents, gets the intent of an old tap again.
        val fromHistory = intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY != 0
        if (savedInstanceState == null && !fromHistory) onNotificationTapped(intent)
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
                AppRoot(tap)
            }
        }
    }

    // The keyboard asked for beside a physical one is for the task at hand, not for later.
    override fun onStop() {
        super.onStop()
        keyboardPolicy.endOnDemand()
    }

    // Dark mode, for one, recreates the activity, maybe while the lock screen keeps a tapped tab waiting.
    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putParcelable(STATE_TAP, tap.value?.putInto(Intent()))
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        onNotificationTapped(intent)
    }

    // The user closed the app, maybe while the lock screen kept a tapped tab waiting. A
    // recreated activity keeps the tap instead.
    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) replaceTap(null)
    }

    /** Has the screen open the tab whose program posted a notification, in place of an earlier tap's that still waits. */
    private fun onNotificationTapped(intent: Intent) {
        replaceTap(NotificationTap.from(intent) ?: return)
    }

    private fun replaceTap(next: NotificationTap?) =
        tap.replaceWith(next) { TerminalSessionRepository.getInstance(application).sendKittyReport(it) }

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
internal fun AppRoot(tap: MutableStateFlow<NotificationTap?>) {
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
            FollowOnScreenKeyboardPolicy { ApplicationNavController(tap) }
        }
    }
}
