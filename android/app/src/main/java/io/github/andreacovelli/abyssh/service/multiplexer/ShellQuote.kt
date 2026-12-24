package io.github.andreacovelli.abyssh.service.multiplexer

/**
 * [value] in single quotes, with the quotes closed around each `'` and `\` in it, which are
 * escaped instead, so a POSIX shell reads it as one word. tmux's command parser and fish
 * read it the same way; fish would treat a `\` inside the quotes as an escape.
 */
internal fun shellQuote(value: String): String = "'" + value.replace(QUOTE_OR_BACKSLASH, "'\\\\$0'") + "'"

/**
 * The command that runs [script] in `sh`, with [args] as `$1` and up. The server hands
 * commands to the login shell, which may not be a POSIX one, such as fish; it only has to
 * parse quoted words here.
 */
internal fun posixShell(script: String, vararg args: String): String =
    (listOf("exec sh -c", shellQuote(script), "sh") + args.map(::shellQuote)).joinToString(" ")

private val QUOTE_OR_BACKSLASH = Regex("['\\\\]")
