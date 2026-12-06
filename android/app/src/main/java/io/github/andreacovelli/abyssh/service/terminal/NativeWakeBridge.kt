package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.NativeLibrary

/** The eventfd that wakes a session thread blocked in a native wait for output. */
class NativeWakeBridge {
    init {
        NativeLibrary.ensureLoaded()
    }

    fun isLoaded(): Boolean = NativeLibrary.isLoaded()

    /** A new eventfd, or -1 when none could be made. */
    external fun nativeCreate(): Int

    external fun nativeSignal(fd: Int)

    external fun nativeClose(fd: Int)
}
