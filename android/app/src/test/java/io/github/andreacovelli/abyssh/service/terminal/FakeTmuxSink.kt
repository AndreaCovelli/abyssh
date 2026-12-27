package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent

/** Keeps what was sent and answers each batch of commands when the test says so. */
internal class FakeTmuxSink : TmuxCommandSink {
    val sent = mutableListOf<String>()
    private val waiting = mutableListOf<Pair<List<String>, (List<TmuxControlEvent.Reply>) -> Unit>>()

    override fun send(command: String, onReply: (TmuxControlEvent.Reply) -> Unit) = sendAll(listOf(command)) {
        onReply(it.single())
    }

    override fun sendAll(commands: List<String>, onReplies: (List<TmuxControlEvent.Reply>) -> Unit) {
        sent += commands
        waiting += commands to onReplies
    }

    /** Answers the oldest batch that starts with [command]. */
    fun answer(command: String, replies: List<TmuxControlEvent.Reply>) {
        val index = waiting.indexOfFirst { it.first.first() == command }
        check(index >= 0) { "Nothing waits for $command" }
        waiting.removeAt(index).second(replies)
    }

    /** The panes whose capture was sent since the last [clear]. */
    fun captured(): List<Int> = sent.filter { it.startsWith("display-message -p -t %") }
        .map { it.removePrefix("display-message -p -t %").substringBefore(' ').toInt() }

    fun clear() = sent.clear()
}
