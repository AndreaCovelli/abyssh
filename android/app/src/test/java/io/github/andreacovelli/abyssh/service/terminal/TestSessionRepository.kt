package io.github.andreacovelli.abyssh.service.terminal

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.data.db.AppDatabase
import io.github.andreacovelli.abyssh.data.repository.SettingsRepository
import io.github.andreacovelli.abyssh.service.ssh.HostKeyStore
import kotlinx.coroutines.CoroutineScope

/** A session repository of the test's own, over [db]. Cancel [scope] after the test. */
internal fun testSessionRepository(db: AppDatabase, scope: CoroutineScope): TerminalSessionRepository {
    val context = ApplicationProvider.getApplicationContext<Context>()
    return TerminalSessionRepository(
        appContext = context,
        settingsRepository = SettingsRepository(context),
        database = db,
        hostKeyStore = HostKeyStore(context.getSharedPreferences(HostKeyStore.PREFS_NAME, Context.MODE_PRIVATE)),
        scope = scope,
    )
}
