package io.github.andreacovelli.abyssh.service.multiplexer

import io.github.andreacovelli.abyssh.model.MultiplexerType

object TmuxMultiplexer : Multiplexer {
    // Only an actual tmux launch may retain a reconnect's in-memory images.
    // exec makes this shell's PID the ID reported by tmux list-clients.
    private const val REPORT_PID = "printf '\\033]99997;abyssh=%s\\007' \"\$\$\"; "
    private const val FALLBACK = "printf '\\033]99997;abyssh=0\\007'; "
    private val abysshSessionRegex = Regex("^abyssh-[1-9][0-9]*$")

    override val type: MultiplexerType = MultiplexerType.Tmux

    /** The `list-sessions` format that [parseSessions] reads: attached clients, then the name. */
    const val LIST_SESSIONS_FORMAT = "#{session_attached} #{session_name}"

    /** The line [killSessionCommand] prints about the session it ends. */
    const val IDENTITY_FORMAT = "#{session_id} #{session_created} #{pid} #{start_time} #{socket_path}"

    /** The `list-sessions` format that finds a session's ID by its name: the ID, then the name. */
    const val SESSION_IDS_FORMAT = "#{session_id} #{session_name}"

    override fun availabilityCommand(): String = "command -v tmux >/dev/null 2>&1"

    override fun listSessionsCommand(): String =
        "if ! command -v tmux >/dev/null 2>&1; then printf 'tmux executable not found\\n' >&2; (exit 127); " +
            "else tmux -u list-sessions -F '$LIST_SESSIONS_FORMAT' 2>/dev/null; " +
            "rc=\$?; if [ \"\$rc\" -eq 1 ]; then true; else [ \"\$rc\" -eq 0 ]; fi; fi"

    override fun parseSessions(output: String): List<RemoteMultiplexerSession> = output
        .lineSequence()
        .mapNotNull { line ->
            val trimmed = line.trimEnd('\r')
            if (trimmed.isBlank()) return@mapNotNull null
            val separatorIndex = trimmed.indexOf(' ')
            if (separatorIndex == -1) return@mapNotNull null
            val name = trimmed.substring(separatorIndex + 1)
            if (name.isBlank()) return@mapNotNull null
            RemoteMultiplexerSession(
                name = name,
                clients = trimmed.substring(0, separatorIndex).toIntOrNull()?.coerceAtLeast(0) ?: 0,
            )
        }
        .toList()

    /** The ID of the session named exactly [name], or null when [lines], in [SESSION_IDS_FORMAT], list none. */
    internal fun parseSessionId(lines: List<String>, name: String): Int? =
        lines.firstOrNull { it.substringAfter(' ') == name }?.substringBefore(' ')?.removePrefix("$")?.toIntOrNull()

    override fun launchCommand(sessionName: String, createIfMissing: Boolean, trustedRemoteName: Boolean): String =
        if (createIfMissing) {
            interactiveAttachOrSwitchCommand(sessionName, trustedRemoteName)
        } else {
            interactiveAttachExistingCommand(sessionName, trustedRemoteName)
        }

    internal fun launchPlain(name: String, create: Boolean): String = if (create) {
        interactiveAttachOrSwitchCommand(name, true, REPORT_PID)
    } else {
        interactiveAttachExistingCommand(name, true, REPORT_PID)
    }

    override fun killSessionCommand(sessionName: String): String {
        val name = shellQuote(sessionName)
        return "${findSession(name)}; if [ -n \"\$id\" ]; " +
            "then tmux display-message -p -t \"\$id:\" '$IDENTITY_FORMAT' 2>/dev/null; " +
            "tmux kill-session -t \"\$id\"; " +
            "else ${sessionGone(name)}; (exit 1); fi"
    }

    /**
     * Shell code that sets `id` to the ID of the session named exactly [name], a shell word,
     * or to nothing when there is none. tmux can't be given the name as a target: even after
     * `=` it reads `$0` as an ID, and `a:0` as window 0 of session `a`. Without `-u` it lists
     * other than ASCII characters as `_` when the server sets no UTF-8 locale.
     */
    internal fun findSession(name: String): String =
        "id=\$(tmux -u list-sessions -F '$SESSION_IDS_FORMAT' 2>/dev/null | while IFS= read -r line; " +
            "do if [ \"\${line#* }\" = $name ]; then printf '%s' \"\${line%% *}\"; fi; done)"

    /** Shell code that says session [name], a shell word, is gone. */
    internal fun sessionGone(name: String): String = "printf 'tmux session %s is no longer available\\n' $name"

    override fun defaultSessionName(
        remoteSessions: Collection<RemoteMultiplexerSession>,
        localSessionNames: Collection<String>,
    ): String = MultiplexerSessionAllocator.nextAbysshSessionName(
        remoteSessions = remoteSessions,
        localSessionNames = localSessionNames,
    )

    fun isGeneratedSessionName(name: String): Boolean = abysshSessionRegex.matches(name)

    fun requireGeneratedSessionName(name: String): String {
        require(isGeneratedSessionName(name)) { "Invalid Abyssh tmux session name" }
        return name
    }

    private fun interactiveAttachOrSwitchCommand(
        sessionName: String,
        trustedRemoteName: Boolean,
        before: String = "",
    ): String {
        if (!trustedRemoteName) requireGeneratedSessionName(sessionName)
        val target = shellQuote(sessionName)
        val exactTarget = shellQuote("=$sessionName")
        return "if [ -n \"\$TMUX\" ]; then tmux switch-client -t $exactTarget; " +
            "else ${before}exec tmux new-session -A -s $target; fi"
    }

    private fun interactiveAttachExistingCommand(
        sessionName: String,
        trustedRemoteName: Boolean,
        before: String = "",
    ): String {
        if (!trustedRemoteName) requireGeneratedSessionName(sessionName)
        val name = shellQuote(sessionName)
        val fallback = if (before.isEmpty()) "" else FALLBACK
        return "${findSession(name)}; " +
            "if [ -z \"\$id\" ]; then $fallback${sessionGone(name)}; exec \"\${SHELL:-/bin/sh}\" -l; " +
            "elif [ -n \"\$TMUX\" ]; then tmux switch-client -t \"\$id\"; " +
            "else ${before}exec tmux attach-session -t \"\$id\"; fi"
    }
}
