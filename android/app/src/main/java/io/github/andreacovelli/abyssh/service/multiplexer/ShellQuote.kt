package io.github.andreacovelli.abyssh.service.multiplexer

/**
 * [value] in single quotes, with the quotes closed around each `'` and `\` in it, which are
 * escaped instead, so a POSIX shell reads it as one word. tmux's command parser and fish
 * read it the same way; fish would treat a `\` inside the quotes as an escape.
 */
internal fun shellQuote(value: String): String = "'" + value.replace(QUOTE_OR_BACKSLASH, "'\\\\$0'") + "'"

private val QUOTE_OR_BACKSLASH = Regex("['\\\\]")
