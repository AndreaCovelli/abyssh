package io.github.andreacovelli.abyssh.data.db

import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import javax.crypto.spec.SecretKeySpec

/** An empty database with a fixed data key. Close it after the test. */
internal fun inMemoryDatabase(): AppDatabase =
    Room.inMemoryDatabaseBuilder(ApplicationProvider.getApplicationContext(), AppDatabase::class.java)
        .allowMainThreadQueries()
        .build()
        .apply { secretBox = SecretBox(SecretKeySpec(ByteArray(32) { 7 }, "AES")) }
