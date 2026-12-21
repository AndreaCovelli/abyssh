package io.github.andreacovelli.abyssh.ui.screens.addserver

import io.github.andreacovelli.abyssh.model.HostProfile
import io.github.andreacovelli.abyssh.model.canBeJumpHost
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** The editor's choice of the host to connect through, among the saved [hosts]. */
class JumpHostPicker(private val form: MutableStateFlow<AddServerForm>, val hosts: StateFlow<List<HostProfile>>) {
    fun select(id: Long?) {
        form.value = form.value.copy(jumpHostId = id)
    }

    /** The saved host with this [id], or null when [id] is. */
    fun find(id: Long?): HostProfile? = id?.let { hosts.value.firstOrNull { host -> host.id == it } }
}

/** What the editor offers for "Connect through". */
internal sealed interface JumpHostChoice {
    /** There is no other host to connect through, so nothing shows. */
    data object None : JumpHostChoice

    /** Other hosts connect through this one, so it must connect directly. */
    data object IsJumpHost : JumpHostChoice

    data class Pick(val selected: HostProfile?, val candidates: List<HostProfile>) : JumpHostChoice
}

/** The jump hosts that the host in [form] can choose among the saved [hosts]. */
internal fun jumpHostChoice(form: AddServerForm, hosts: List<HostProfile>): JumpHostChoice {
    if (form.id != null && hosts.any { it.jumpHostId == form.id }) return JumpHostChoice.IsJumpHost
    val candidates = hosts.filter { it.id != form.id && it.canBeJumpHost }
    if (candidates.isEmpty()) return JumpHostChoice.None
    return JumpHostChoice.Pick(candidates.firstOrNull { it.id == form.jumpHostId }, candidates)
}
