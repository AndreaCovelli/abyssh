package io.github.andreacovelli.abyssh.ui.screens.settings

import android.content.Context
import android.net.Uri
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.R
import io.github.andreacovelli.abyssh.data.backup.AbysshBackupRepository
import io.github.andreacovelli.abyssh.data.db.inMemoryDatabase
import io.github.andreacovelli.abyssh.data.repository.SshKeyRepository
import io.github.andreacovelli.abyssh.model.UiText
import io.github.andreacovelli.abyssh.ui.MainDispatcherRule
import java.io.IOException
import java.io.InputStream
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SettingsBackupViewModelTest {
    @get:Rule val mainDispatcher = MainDispatcherRule()

    private val db = inMemoryDatabase()
    private val resolver = ApplicationProvider.getApplicationContext<Context>().contentResolver
    private val uri = Uri.parse("content://test/backup")
    private val vm by lazy { SettingsBackupViewModel(AbysshBackupRepository(db), SshKeyRepository(db), resolver) }

    @After
    fun tearDown() {
        vm.viewModelScope.cancel()
        db.close()
    }

    @Test
    fun `an export needs a long passphrase typed the same twice`() {
        vm.updateExportPassphrase("short")
        vm.updateExportPassphraseConfirm("short")
        assertFalse(vm.exportPassphraseValid())

        vm.updateExportPassphrase("long enough passphrase")
        assertFalse(vm.exportPassphraseValid())
        vm.performExport(uri)
        assertFalse(vm.isBusy.value)

        vm.updateExportPassphraseConfirm("long enough passphrase")
        assertTrue(vm.exportPassphraseValid())
    }

    @Test
    fun `an export names the keys that can't be opened and clears the passphrase`() = runTest {
        db.openHelper.writableDatabase.execSQL(
            "INSERT INTO ssh_keys (name, algorithm, privateKeyPem, publicKeyOpenSsh, createdAtEpochMs) " +
                "VALUES ('prod', 'Ed25519', 'unreadable-ciphertext', '', 1)",
        )
        vm.updateExportPassphrase("long enough passphrase")
        vm.updateExportPassphraseConfirm("long enough passphrase")

        vm.performExport(uri)
        assertTrue(vm.isBusy.value)
        vm.isBusy.first { !it }

        assertEquals(UiText.Resource(R.string.backup_export_unreadable, "prod"), vm.error.value)
        assertEquals("", vm.exportPassphrase.value)
        assertEquals("", vm.exportPassphraseConfirm.value)
    }

    @Test
    fun `a file that can't be read is reported and clears the passphrase`() = runTest {
        shadowOf(resolver).registerInputStream(
            uri,
            object : InputStream() {
                override fun read(): Int = throw IOException("gone")
            },
        )
        vm.updateImportPassphrase("passphrase")

        vm.performImport(uri)
        vm.isBusy.first { !it }

        assertEquals(UiText.Resource(R.string.backup_read_failed), vm.error.value)
        assertEquals("", vm.importPassphrase.value)
        assertNull(vm.importPlan.value)
    }
}
