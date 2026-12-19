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

    override fun availabilityCommand(): String = "command -v tmux >/dev/null 2>&1"

    // The exit code goes in `rc`, not `status`: zsh, a common login shell, makes `status` a
    // read-only alias of `$?`, and assigning it aborts the command before the exit marker.
    override fun listSessionsCommand(): String =
        "if ! command -v tmux >/dev/null 2>&1; then printf 'tmux executable not found\\n' >&2; (exit 127); " +
            "else tmux list-sessions -F '$LIST_SESSIONS_FORMAT' 2>/dev/null; " +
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

    override fun killSessionCommand(sessionName: String): String = "tmux kill-session -t ${shellQuote("=$sessionName")}"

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
        val target = shellQuote(sessionName)
        val exactTarget = shellQuote("=$sessionName")
        val fallback = if (before.isEmpty()) "" else FALLBACK
        return "if [ -n \"\$TMUX\" ]; then tmux switch-client -t $exactTarget; " +
            "elif tmux has-session -t $exactTarget 2>/dev/null; " +
            "then ${before}exec tmux attach-session -t $exactTarget; " +
            "else ${fallback}printf 'tmux session %s is no longer available\\n' $target; " +
            "exec \"\${SHELL:-/bin/sh}\" -l; fi"
    }
}
