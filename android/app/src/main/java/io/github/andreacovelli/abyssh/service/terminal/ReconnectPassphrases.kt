package io.github.andreacovelli.abyssh.service.terminal

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow

/** A host edit can leave several open tabs needing the same jump host's key passphrase. */
internal class ReconnectPassphrases(private val openTabs: () -> List<TabSession>) {
    class Prompt(val jumpHostName: String, val onAnswer: (String) -> Unit)

    private val _pending = MutableStateFlow<Prompt?>(null)
    val pending = _pending.asStateFlow()

    /** Wait for the answer before replacing any live connections or probing multiplexer sessions. */
    fun whenReady(tabs: List<TabSession>, reconnect: (List<TabSession>) -> Unit) {
        val jump = tabs.firstNotNullOfOrNull { tab -> tab.spec.jumpHost?.takeIf { it.needsPassphrase } }
        if (jump == null) {
            if (tabs.isNotEmpty()) reconnect(tabs)
            return
        }

        val requested = tabs.associateWith { it.spec }
        _pending.value = Prompt(jump.name) { passphrase ->
            val open = openTabs()
            val remaining = tabs.filter { it in open && it.spec == requested[it] }
            val answered = jump.copy(keyPassphrase = passphrase, keyPassphraseTyped = true)
            remaining.filter { it.spec.jumpHost == jump }.forEach { tab ->
                tab.spec = tab.spec.copy(jumpHost = answered)
            }
            whenReady(remaining, reconnect)
        }
    }

    fun confirm(prompt: Prompt, passphrase: String) {
        if (passphrase.isNotBlank() && _pending.compareAndSet(prompt, null)) prompt.onAnswer(passphrase)
    }

    fun cancel() {
        _pending.value = null
    }
}
