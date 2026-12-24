package io.github.andreacovelli.abyssh.service.terminal

import android.graphics.Bitmap
import android.graphics.Color
import android.util.Base64
import androidx.test.ext.junit.runners.AndroidJUnit4
import io.github.andreacovelli.abyssh.data.secure.SecretBox
import io.github.andreacovelli.abyssh.service.terminal.PlainTmuxImages.State
import java.io.ByteArrayOutputStream
import javax.crypto.spec.SecretKeySpec
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith

/**
 * Goes back and forth between two images that don't fit in the terminal's 64 MiB together,
 * through the native library, sending what snacks.nvim sends for an image already
 * transmitted: a new placement and nothing else. Also replaces the terminal, as a
 * reconnect to tmux does, and draws an image the program never sends again.
 */
@RunWith(AndroidJUnit4::class)
class KittyImageRestoreTest {
    @get:Rule val folder = TemporaryFolder()
    private val bridge = GhosttyBridge()
    private var handle = 0L

    @Before
    fun createTerminal() {
        // A test that starts the app sets the side limit to the emulator's display, which
        // would shrink these images until both fit. The limit is process-wide, so lift it.
        bridge.nativeSetDisplaySide(UNKNOWN_DISPLAY_SIDE)
        handle = bridge.nativeCreate(COLUMNS, ROWS, SCROLLBACK_BYTES)
        bridge.nativeResize(handle, COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT)
    }

    @After
    fun destroyTerminal() {
        bridge.nativeDestroy(handle)
    }

    @Test
    fun anEvictedImageComesBackWhenPlacedAgain() {
        transmit(FIRST, Color.RED)
        place(FIRST)
        val first = shownImage()
        assertEquals(Bitmap.Config.HARDWARE, first.bitmap.config)
        assertEquals(Color.RED, first.firstPixel())

        unplace(FIRST)
        transmit(SECOND, Color.BLUE)
        place(SECOND)
        val second = shownImage()
        assertEquals(Color.BLUE, second.firstPixel())

        // A new generation means the image was gone and was stored again, so this is
        // the restored image rather than one that was never evicted.
        unplace(SECOND)
        place(FIRST)
        val restoredFirst = shownImage()
        assertEquals(Color.RED, restoredFirst.firstPixel())
        assertNotEquals(first.generation, restoredFirst.generation)

        unplace(FIRST)
        place(SECOND)
        val restoredSecond = shownImage()
        assertEquals(Color.BLUE, restoredSecond.firstPixel())
        assertNotEquals(second.generation, restoredSecond.generation)
    }

    @Test
    fun aTerminalReplacedForTheSameSessionKeepsItsImages() {
        // A program in tmux draws its image with placeholder cells, as snacks.nvim does.
        transmit(FIRST, Color.RED)
        sendCommand("a=p,U=1,i=$FIRST,p=1,c=10,r=5,q=2")

        val next = bridge.nativeCreate(COLUMNS, ROWS, SCROLLBACK_BYTES)
        try {
            bridge.nativeResize(next, COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT)
            bridge.nativeCarryImages(handle, next)
            // tmux attaches again and redraws the cells; nothing sends the image.
            bridge.nativeWriteRemote(next, PLACEHOLDER_CELL.toByteArray())
            val carried = ImageSnapshotReader(bridge).read(next, emptyMap()).single()
            assertEquals(Color.RED, carried.firstPixel())
        } finally {
            bridge.nativeDestroy(next)
        }
    }

    @Test
    fun onlyPlaceholderCellsAreNeededAfterReopeningTheEncryptedCache() {
        val prefix = "1-session-plain-"
        fun attach(): KittyImagePersistence {
            val store = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) }
            return KittyImagePersistence(store, bridge).also { it.attach(handle, prefix, carried = false) }
        }
        val first = attach()
        bridge.nativeWriteRemote(handle, "\u001b[?1049h".toByteArray())
        transmit(FIRST, Color.RED)
        first.saveChanges(handle)
        sendCommand("a=p,U=1,i=$FIRST,p=1,c=10,r=5,q=2")
        first.saveChanges(handle)

        // Destroy the entire terminal and reopen the directory with no shared memory.
        destroyTerminal()
        createTerminal()
        val second = attach()
        val repaint = "\u001b[?1049h\u001b[2J$PLACEHOLDER_CELL".toByteArray()
        bridge.nativeWriteRemote(handle, repaint)
        second.saveChanges(handle)
        assertEquals(Color.RED, shownImage().firstPixel())

        sendCommand("a=d,d=I,i=$FIRST,q=2")
        second.saveChanges(handle)
        destroyTerminal()
        createTerminal()
        attach()
        bridge.nativeWriteRemote(handle, repaint)
        assertEquals(0, ImageSnapshotReader(bridge).read(handle, emptyMap()).size)
    }

    @Test
    fun unverifiedDeleteAndResetInvalidateEvenWhenThereIsNothingInMemory() {
        val store = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) }
        val persistence = KittyImagePersistence(store, bridge)
        val window = "1-session-plain-w1-"
        persistence.attach(handle, null, carried = false, unverified = ImageScope("1-", "-plain-"))
        for (command in listOf("\u001b_Ga=d,d=I,i=1,q=2\u001b\\", "\u001bc")) {
            store.update(window, emptySet(), setOf(1L)) { byteArrayOf(1) }
            store.flush()
            assertEquals(1, folder.root.listFiles()?.size)
            for (byte in command.toByteArray()) {
                val deleted = bridge.nativeWriteRemote(handle, byteArrayOf(byte))
                persistence.saveChanges(handle, deleted)
            }
            store.flush()
            assertEquals(0, folder.root.listFiles()?.size)
        }
    }

    @Test
    fun aCheckKeepsVerifiedImagesOnScreenAndGivesNewOnesToTheWindowItFinds() = runBlocking {
        val store = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) }
        val state = MutableStateFlow(SessionState())
        val terminal = TerminalEmulator(
            bridge,
            this,
            Dispatchers.Unconfined,
            state,
            {},
            {},
            {},
            {},
            { SCROLLBACK_BYTES },
            snapshotIntervalMs = { 0 },
            kittyImages = store,
        )
        terminal.geometry = TerminalGeometry(COLUMNS, ROWS, CELL_WIDTH, CELL_HEIGHT)
        val waiting = State.Checking(ImageScope("1-", "-plain-"))
        val notes = State.Verified("1-notes-plain-w1-", mixed = false)
        val other = State.Verified("1-other-plain-w1-", mixed = false)
        fun snapshot() = requireNotNull(state.value.snapshot)
        fun send(data: String) {
            terminal.writeRemote(data.toByteArray())
            terminal.requestSnapshot(force = true)
        }
        fun transmit(pixel: String) = send(
            "\u001b_Ga=t,f=32,s=1,v=1,i=1,q=2;$pixel\u001b\\" +
                "\u001b_Ga=p,U=1,i=1,p=1,c=1,r=1,q=2\u001b\\\u001b[H$PLACEHOLDER_CELL",
        )
        try {
            terminal.open()
            terminal.addViewer()
            terminal.identifyTmux(waiting)
            transmit("/wAA/w==")
            assertEquals(0, snapshot().images.size)
            terminal.identifyTmux(notes)
            val red = snapshot().images.single()
            assertEquals(Color.RED, red.firstPixel())

            // Scrolling redraws the cells, and each redraw starts a check.
            terminal.identifyTmux(waiting)
            send("\u001b[H$PLACEHOLDER_CELL")
            assertEquals(red.generation, snapshot().images.single().generation)
            terminal.identifyTmux(notes)
            assertEquals(red.generation, snapshot().images.single().generation)

            // After a miss, images hide at once, new ones stay in memory and text still advances.
            terminal.identifyTmux(waiting)
            terminal.identifyTmux(State.Uncertain)
            assertEquals(0, snapshot().images.size)
            transmit("AAD//w==")
            send("\u001b[2;1HX")
            assertEquals('X'.code, snapshot().rowData[1].codepoints[0])
            assertEquals(0, snapshot().images.size)
            terminal.identifyTmux(notes)
            assertEquals(Color.BLUE, snapshot().images.single().firstPixel())

            // The first image sent after a switch belongs to the new window, on disk too.
            terminal.identifyTmux(waiting)
            transmit("AP8A/w==")
            assertEquals(Color.GREEN, snapshot().images.single().firstPixel())
            terminal.identifyTmux(other)
            assertEquals(Color.GREEN, snapshot().images.single().firstPixel())
            terminal.identifyTmux(waiting)
            terminal.identifyTmux(notes)
            assertEquals(Color.BLUE, snapshot().images.single().firstPixel())
            terminal.identifyTmux(waiting)
            terminal.identifyTmux(other)
            assertEquals(Color.GREEN, snapshot().images.single().firstPixel())

            // When one check saw several windows, a new image reaches none of them.
            terminal.identifyTmux(waiting)
            transmit("/wAA/w==")
            terminal.identifyTmux(notes.copy(mixed = true))
            assertEquals(Color.BLUE, snapshot().images.single().firstPixel())
            terminal.identifyTmux(State.Shell(null))
            send("\u001b[H$PLACEHOLDER_CELL")
            assertEquals(0, snapshot().images.size)
        } finally {
            terminal.destroy()
            store.flush()
        }
    }

    @Test
    fun aPendingDeleteIsAppliedToTheOwnerOrInvalidatedIfVerificationFailsOrTheTabCloses() {
        val store = KittyImageStore(folder.root) { SecretBox(SecretKeySpec(ByteArray(32), "AES")) }
        val persistence = KittyImagePersistence(store, bridge)
        val window = "1-session-plain-w1-"
        val sibling = "1-session-plain-w2-"
        val pending = State.Checking(ImageScope("1-", "-plain-"))
        for (result in listOf(State.Verified(window, mixed = false), State.Uncertain, null)) {
            persistence.attach(handle, window, carried = false)
            store.update(sibling, emptySet(), setOf(1L)) { byteArrayOf(1) }
            sendCommand("a=t,f=32,s=1,v=1,i=1,q=2;/wAA/w==")
            persistence.saveChanges(handle)
            persistence.identify(handle, pending)
            val deleted = sendCommand("a=d,d=I,i=1,q=2")
            persistence.saveChanges(handle, deleted)
            store.flush()
            assertEquals(2, folder.root.listFiles()?.size)
            if (result != null) persistence.identify(handle, result)
            persistence.detach()
            store.flush()
            assertEquals(if (result is State.Verified) 1 else 0, folder.root.listFiles()?.size)
        }
    }

    private fun shownImage(): ImagePlacement = ImageSnapshotReader(bridge).read(handle, emptyMap()).single()

    /** A hardware bitmap can't be read, so this reads a software copy. */
    private fun ImagePlacement.firstPixel(): Int = bitmap.copy(Bitmap.Config.ARGB_8888, false).getPixel(0, 0)

    /** Sends a PNG of one color in chunks, as Kitty clients do. */
    private fun transmit(id: Int, color: Int) {
        val chunks = Base64.encodeToString(uniformPng(color), Base64.NO_WRAP).chunked(CHUNK_CHARS)
        chunks.forEachIndexed { index, chunk ->
            val more = if (index < chunks.lastIndex) 1 else 0
            val control = if (index == 0) "a=t,f=100,t=d,i=$id,q=2,m=$more" else "m=$more"
            sendCommand("$control;$chunk")
        }
    }

    private fun place(id: Int) = sendCommand("a=p,i=$id,p=1,c=10,r=5,C=1,q=2")

    /** Removes the image's placements and keeps the image, as d=i means. */
    private fun unplace(id: Int) = sendCommand("a=d,d=i,i=$id,q=2")

    private fun sendCommand(command: String) =
        bridge.nativeWriteRemote(handle, "\u001b_G$command\u001b\\".toByteArray())

    private fun uniformPng(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(IMAGE_SIDE, IMAGE_SIDE, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(color)
        val png = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.PNG, 100, png)
        bitmap.recycle()
        return png.toByteArray()
    }

    private companion object {
        const val COLUMNS = 80
        const val ROWS = 24
        const val SCROLLBACK_BYTES = 1024 * 1024
        const val CELL_WIDTH = 10
        const val CELL_HEIGHT = 20
        const val CHUNK_CHARS = 4096

        // An unknown display size leaves only Ghostty's 10000-pixel limit.
        const val UNKNOWN_DISPLAY_SIDE = 0

        // About 34 MiB each when decoded, so a second image evicts the first.
        const val IMAGE_SIDE = 3000
        const val FIRST = 1
        const val SECOND = 2

        // The top-left cell of image FIRST's placement: its ID as color 1, then the
        // placeholder (U+10EEEE) with the diacritics for row 0 and column 0.
        const val PLACEHOLDER_CELL = "\u001b[38;5;${FIRST}m\uDBFB\uDEEE\u0305\u0305"
    }
}
