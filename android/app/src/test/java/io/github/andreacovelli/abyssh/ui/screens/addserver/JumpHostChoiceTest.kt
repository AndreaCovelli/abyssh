package io.github.andreacovelli.abyssh.ui.screens.addserver

import io.github.andreacovelli.abyssh.model.HostProfile
import org.junit.Assert.assertEquals
import org.junit.Test

class JumpHostChoiceTest {
    private val bastion = HostProfile(id = 1, name = "bastion", host = "b", username = "me")
    private val inner = HostProfile(id = 2, name = "inner", host = "10.0.0.1", username = "me", jumpHostId = 1)
    private val other = HostProfile(id = 3, name = "other", host = "o", username = "me")
    private val hosts = listOf(bastion, inner, other)

    @Test
    fun `a host can go through any other that connects directly`() {
        assertEquals(
            JumpHostChoice.Pick(selected = bastion, candidates = listOf(bastion, other)),
            jumpHostChoice(AddServerForm(id = 2, jumpHostId = 1), hosts),
        )
        assertEquals(
            JumpHostChoice.Pick(selected = null, candidates = listOf(bastion)),
            jumpHostChoice(AddServerForm(id = 3), hosts),
        )
        assertEquals(
            JumpHostChoice.Pick(selected = null, candidates = listOf(bastion, other)),
            jumpHostChoice(AddServerForm(), hosts),
        )
    }

    @Test
    fun `a host that others go through has no choice, nor does the only one`() {
        assertEquals(JumpHostChoice.IsJumpHost, jumpHostChoice(AddServerForm(id = 1), hosts))
        assertEquals(JumpHostChoice.None, jumpHostChoice(AddServerForm(), emptyList()))
        assertEquals(JumpHostChoice.None, jumpHostChoice(AddServerForm(id = 3), listOf(other)))
    }
}
