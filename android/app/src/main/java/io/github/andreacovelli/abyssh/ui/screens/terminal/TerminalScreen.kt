package io.github.andreacovelli.abyssh.ui.screens.terminal

import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.service.terminal.SessionStatus
import io.github.andreacovelli.abyssh.service.terminal.TabSession
import io.github.andreacovelli.abyssh.service.terminal.sessionLabel
import io.github.andreacovelli.abyssh.ui.terminal.AbysshKeyBindings
import kotlinx.coroutines.flow.Flow

/**
 * The terminal for one route: a saved host's tabs, or the local shell's. It opens the
 * route's tab, then shows the session's status or the connected session itself.
 */
@Composable
fun TerminalScreen(
    vm: TerminalViewModel,
    hostId: Long?,
    onOpenSettings: () -> Unit,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    openLocalShell: Boolean = false,
    newSession: Boolean = false,
) {
    val context = LocalContext.current
    val repo = remember(context) { SettingsRepository.getInstance(context) }
    val settings = rememberTerminalUiSettings(repo)
    val fontSizeSp by repo.terminalFontSize.collectAsStateWithLifecycle()
    val route = remember(hostId, openLocalShell) { TerminalRoute(hostId, openLocalShell) }
    val overlay = remember { TerminalOverlayState() }
    val launcher = rememberTerminalTabLauncher(vm)
    val endSession = rememberTerminalEndSession(vm)
    KeepFocusOnMouseClickEffect()
    TerminalOnScreenEffect(vm)

    val tabs by vm.tabs.collectAsStateWithLifecycle()
    val activeTabId by vm.activeTabId.collectAsStateWithLifecycle()
    val activeTab by vm.activeTab.collectAsStateWithLifecycle()
    val session = rememberTerminalSessionView(vm.sessionState)
    val sessionState = session.info
    // A closed or failed session has nothing to watch, so the display may sleep.
    KeepScreenOnEffect(settings.keepScreenAwake && sessionState.status.isLive)
    val hostKeyPrompt by vm.hostKeyPrompt.collectAsStateWithLifecycle()
    val multiplexer by vm.multiplexer.state.collectAsStateWithLifecycle()
    val routeTabs = remember(tabs, route) { route.tabsIn(tabs) }
    val stripMode = settings.tabMode == TerminalTabMode.Strip

    // Strip mode shows every host's tabs, so a host route stays while any tab is open.
    val hasTabsToShow = if (stripMode && !route.localShell) tabs.isNotEmpty() else routeTabs.isNotEmpty()
    TerminalRouteEffects(vm, route, launcher, newSession, hasTabsToShow, onBack)
    TerminalSwitcherEffects(vm, overlay, routeTabs, activeTabId, activeTab)
    TerminalNoticeEffects(sessionState.status, sessionState.error, multiplexer.preflightError, vm.notices)

    TerminalPassphraseDialog(launcher, onBack)
    MultiplexerSessionChooserDialog(vm, onBack)
    TerminalEndSessionDialog(endSession, tabs)
    TmuxRenameWindowDialog(vm, overlay)
    TmuxKillWindowDialog(vm, overlay)
    hostKeyPrompt?.let { prompt -> HostKeyDialog(prompt, vm::onHostKeyDecision) }

    val onNewConnection = { launcher.openAnotherSession(activeTab?.spec?.hostId ?: route.hostId) }
    val tabStrip: (@Composable () -> Unit)? =
        if (stripMode) {
            { TerminalStripBar(vm, overlay, launcher, route, endSession::requestClose) }
        } else {
            null
        }
    val screenModifier = modifier.windowInsetsPadding(WindowInsets.safeDrawing)
    val routeTab = activeTab?.takeIf { route.owns(it.spec) }
    val preparing = multiplexer.preflightLoading || multiplexer.sessionChoice != null
    val status = if (preparing) SessionStatus.Connecting else sessionState.status
    val showsTerminal = activeTab != null && status != SessionStatus.Disconnected && status != SessionStatus.Error
    val abysshKeys = rememberAbysshKeys(vm, repo, settings, overlay, endSession, showsTerminal, onOpenSettings)
    Box(Modifier.fillMaxSize()) {
        when {
            status == SessionStatus.Disconnected || status == SessionStatus.Error -> TerminalDisconnectedContent(
                vm = vm,
                error = sessionState.error,
                multiplexer = multiplexer,
                tabStrip = tabStrip,
                showNoSessions = stripMode && tabs.isEmpty(),
                onNewConnection = onNewConnection,
                onBack = onBack,
                modifier = screenModifier,
                onEndSession = endSession::request.takeIf { activeTab != null },
            )

            // One branch for a session that opens and one that is open, so the keyboard
            // and the layout around the terminal stay as they are when its screen arrives.
            else -> TerminalSessionContent(
                vm = vm,
                sessionState = sessionState,
                snapshot = session.snapshot.also { session.keepCurrent() },
                waiting = when {
                    status == SessionStatus.Connecting -> TerminalWaiting(
                        message = stringResource(
                            R.string.terminal_connecting_to,
                            connectingLabel(multiplexer, stripMode, activeTab, routeTab),
                        ),
                        centered = false,
                        onCancel = if (preparing) {
                            { vm.multiplexer.dismissRecovery(onBack) }
                        } else {
                            vm::cancelConnect
                        },
                    )

                    !session.hasSnapshot -> TerminalWaiting(
                        message = preparingMessage(
                            status == SessionStatus.Reconnecting,
                            stripMode,
                            activeTab,
                            routeTab,
                        ),
                        centered = true,
                        onCancel = vm::cancelConnect.takeIf { status == SessionStatus.Reconnecting },
                    )

                    else -> null
                },
                host = TerminalSessionHost(
                    settings = settings,
                    fontSizeSp = fontSizeSp,
                    onFontSizeChange = repo::setTerminalFontSize,
                    overlay = overlay,
                    abysshKeys = abysshKeys,
                    routeTabs = routeTabs,
                    tabStrip = tabStrip,
                    onNewConnection = onNewConnection,
                    onEndSession = endSession::request,
                    onCloseTab = endSession::requestClose,
                ),
                modifier = screenModifier,
            )
        }
        TerminalSessionNameBanner(
            tabId = activeTabId,
            label = activeTab?.sessionLabel(tabs),
            modifier = Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(top = if (stripMode) 56.dp else 16.dp),
        )
    }

    // Closes the tab manager in strip mode and the command palette in list mode.
    BackHandler(enabled = overlay.isSwitcherOpen) { overlay.closeSwitcher() }
    // Outside the status branches, so the manager opens from every state.
    if (stripMode) {
        TerminalStripTabManager(vm, overlay, tabs, activeTabId, abysshKeys, onNewConnection, endSession::requestClose)
    }
}

@Composable
private fun TerminalStripBar(
    vm: TerminalViewModel,
    overlay: TerminalOverlayState,
    launcher: TerminalTabLauncher,
    route: TerminalRoute,
    onCloseTab: (String) -> Unit,
) {
    val tabs by vm.tabs.collectAsStateWithLifecycle()
    val activeTabId by vm.activeTabId.collectAsStateWithLifecycle()
    TerminalTabStrip(
        tabs = tabs,
        activeTabId = activeTabId,
        onTabSelected = vm::selectTab,
        onAddTab = { overlay.showNewTabPicker = true },
        onOpenManager = { overlay.showTabManager = true },
        onCloseTab = onCloseTab,
        newTabPicker = { TerminalNewTabPicker(vm, overlay, launcher, route) },
    )
}

@Composable
private fun TerminalStripTabManager(
    vm: TerminalViewModel,
    overlay: TerminalOverlayState,
    tabs: List<TabSession>,
    activeTabId: String?,
    abysshKeys: AbysshKeyBindings,
    onAddTab: () -> Unit,
    onCloseTab: (String) -> Unit,
) {
    TerminalTabManager(
        visible = overlay.showTabManager,
        tabs = tabs,
        activeTabId = activeTabId,
        focusedTabIndex = overlay.focusedTabIndex,
        onFocusedTabIndexChange = { overlay.focusedTabIndex = it },
        onSelectTab = { id ->
            vm.selectTab(id)
            overlay.showTabManager = false
        },
        onCloseTab = onCloseTab,
        onDuplicateTab = { id -> vm.duplicateTab(id) },
        onAddTab = onAddTab,
        onDismiss = { overlay.showTabManager = false },
        shortcuts = abysshKeys,
        multiplexerPanel = { TerminalMultiplexerPanel(vm, onDismiss = { overlay.showTabManager = false }) },
    )
}

/**
 * Opens the route's tab, or a new one when the route asks for [newSession], and leaves
 * the screen once it has no tabs left to show.
 */
@Composable
private fun TerminalRouteEffects(
    vm: TerminalViewModel,
    route: TerminalRoute,
    launcher: TerminalTabLauncher,
    newSession: Boolean,
    hasTabsToShow: Boolean,
    onBack: () -> Unit,
) {
    val resources = LocalResources.current
    val currentOnBack by rememberUpdatedState(onBack)
    // Saved, so recreating the activity doesn't open the new session again.
    var newSessionPending by rememberSaveable(route) { mutableStateOf(newSession) }
    // Saved, so a route restored after process death knows it has opened before. The
    // navigation graph verified the user before the first open, but not on the restore.
    var openedBefore by rememberSaveable(route) { mutableStateOf(false) }
    LaunchedEffect(route) {
        launcher.reset()
        val routeHostId = route.hostId
        val opensNew = newSessionPending
        val restored = openedBefore
        newSessionPending = false
        openedBefore = true
        when {
            route.localShell -> if (vm.selectLocalShellTab() == null) {
                launcher.open(
                    TerminalRoute.localShellSpec.copy(
                        displayName = resources.getString(R.string.server_list_local_shell),
                    ),
                    requiresVerification = restored && vm.localShellRequiresVerification,
                    onCancel = currentOnBack,
                )
            }

            routeHostId != null -> {
                // The host's current tab shows until the new one opens.
                val hasTab = vm.selectTabForHost(routeHostId) != null
                if (hasTab && !opensNew) return@LaunchedEffect
                val prepared = vm.prepareTabOpenForHost(routeHostId) ?: return@LaunchedEffect
                launcher.open(
                    prepared.spec,
                    requiresVerification = restored && prepared.requiresVerification,
                    leaveOnCancel = !hasTab,
                    newSession = hasTab,
                    onCancel = { if (!hasTab) currentOnBack() },
                )
            }
        }
    }
    var hasSeenTabs by remember(route) { mutableStateOf(false) }
    LaunchedEffect(route, hasTabsToShow) {
        if (route.hostId == null && !route.localShell) return@LaunchedEffect
        if (hasTabsToShow) {
            hasSeenTabs = true
        } else if (hasSeenTabs) {
            currentOnBack()
        }
    }
}

@Composable
private fun TerminalSwitcherEffects(
    vm: TerminalViewModel,
    overlay: TerminalOverlayState,
    routeTabs: List<TabSession>,
    activeTabId: String?,
    activeTab: TabSession?,
) {
    LaunchedEffect(overlay.showTabSheet, routeTabs, activeTabId) {
        if (overlay.showTabSheet) overlay.syncFocus(routeTabs.indexOfFirst { it.id == activeTabId }, routeTabs.size)
    }
    LaunchedEffect(overlay.isSwitcherOpen, activeTab?.id) {
        if (overlay.isSwitcherOpen && activeTab?.spec?.usesRuntimeMultiplexer == true) {
            vm.multiplexer.listSessionsForActiveHost()
        }
    }
}

/** Toasts a connection that just failed, a multiplexer check that failed, and the repository's [notices]. */
@Composable
private fun TerminalNoticeEffects(
    status: SessionStatus,
    error: UiText?,
    preflightError: UiText?,
    notices: Flow<UiText>,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var lastStatus by remember { mutableStateOf<SessionStatus?>(null) }
    LaunchedEffect(status, error) {
        val previous = lastStatus
        lastStatus = status
        if (status == SessionStatus.Error && previous != SessionStatus.Error) {
            val message = error?.resolve(resources) ?: resources.getString(R.string.terminal_connection_failed)
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
        }
    }
    LaunchedEffect(preflightError) {
        if (preflightError != null) Toast.makeText(context, preflightError.resolve(resources), Toast.LENGTH_LONG).show()
    }
    LaunchedEffect(notices) {
        notices.collect { notice -> Toast.makeText(context, notice.resolve(resources), Toast.LENGTH_LONG).show() }
    }
}
