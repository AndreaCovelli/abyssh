package io.github.andreacovelli.abyssh.service

internal object NativeLibrary {
    private val loadError: Throwable? =
        runCatching { System.loadLibrary("abyssh_jni") }.exceptionOrNull()

    /** Triggers the one-time native library load; safe to call when the library is absent. */
    fun ensureLoaded() = Unit

    fun isLoaded(): Boolean = loadError == null

    fun status(): String {
        val error = loadError ?: return "loaded"
        val message = error.message?.takeIf { it.isNotBlank() } ?: "unknown"
        return "not loaded (${error::class.simpleName}: $message)"
    }
}
