package io.github.andreacovelli.abyssh.ui.terminal

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * Focused tests for pure accessory-bar logic:
 * one-shot and locked modifiers, catalog entries, and dispatch behavior.
 *
 * These test only Kotlin/non-Android APIs so they run as plain JUnit.
 */
class AccessoryLogicTest {

    // ── ModifierState ──────────────────────────────────────────────────────

    @Test
    fun `toggle each modifier independently`() {
        val s0 = ModifierState()
        assertFalse(s0.hasActiveModifiers())

        val s1 = s0.toggle(TerminalModifier.Ctrl)
        assertTrue(s1.ctrl)
        assertFalse(s1.alt)
        assertFalse(s1.shift)
        assertFalse(s1.cmd)
        assertTrue(s1.hasActiveModifiers())

        val s2 = s1.toggle(TerminalModifier.Alt).toggle(TerminalModifier.Shift)
        assertTrue(s2.alt)
        assertTrue(s2.shift)
        assertTrue(s2.ctrl)
        assertFalse(s2.cmd)
        assertTrue(s2.locked.isEmpty())
    }

    @Test
    fun `a second tap locks a modifier and a third releases it`() {
        val held = ModifierState().toggle(TerminalModifier.Ctrl)
        assertFalse(held.isLocked(TerminalModifier.Ctrl))

        val locked = held.toggle(TerminalModifier.Ctrl)
        assertTrue(locked.ctrl)
        assertTrue(locked.isLocked(TerminalModifier.Ctrl))

        val released = locked.toggle(TerminalModifier.Ctrl)
        assertFalse(released.ctrl)
        assertFalse(released.isLocked(TerminalModifier.Ctrl))
        assertFalse(released.hasActiveModifiers())
    }

    @Test
    fun `a key spends the modifiers held for one key and keeps the locked ones`() {
        val state = ModifierState().toggle(
            TerminalModifier.Ctrl,
        ).toggle(TerminalModifier.Ctrl).toggle(TerminalModifier.Alt)

        val after = state.afterKey()

        assertTrue(after.ctrl)
        assertTrue(after.isLocked(TerminalModifier.Ctrl))
        assertFalse(after.alt)
        assertEquals(after, after.afterKey())
    }

    @Test
    fun `isEnabled returns correct values`() {
        val s = ModifierState(ctrl = true, alt = false, shift = true, cmd = false)
        assertTrue(s.isEnabled(TerminalModifier.Ctrl))
        assertFalse(s.isEnabled(TerminalModifier.Alt))
        assertTrue(s.isEnabled(TerminalModifier.Shift))
        assertFalse(s.isEnabled(TerminalModifier.Cmd))
    }

    @Test
    fun `terminalMods encodes bits correctly`() {
        assertEquals(0, ModifierState().terminalMods())
        assertEquals(1, ModifierState(shift = true).terminalMods()) // bit 0
        assertEquals(2, ModifierState(ctrl = true).terminalMods()) // bit 1
        assertEquals(4, ModifierState(alt = true).terminalMods()) // bit 2
        assertEquals(8, ModifierState(cmd = true).terminalMods()) // bit 3
        assertEquals(15, ModifierState(ctrl = true, alt = true, shift = true, cmd = true).terminalMods())
    }

    @Test
    fun `applyToText returns original for empty or no modifiers`() {
        assertEquals("", ModifierState().applyToText(""))
        assertEquals("hello", ModifierState().applyToText("hello"))
    }

    @Test
    fun `applyToText ctrl-modifies first char lower case`() {
        // ctrl+a -> SOH (0x01)
        val result = ModifierState(ctrl = true).applyToText("ab")
        assertEquals(0x01.toChar().toString() + "b", result)
    }

    @Test
    fun `applyToText ctrl-modifies first char upper case`() {
        // ctrl+A -> SOH (0x01)
        val result = ModifierState(ctrl = true).applyToText("Ab")
        assertEquals(0x01.toChar().toString() + "b", result)
    }

    @Test
    fun `applyToText ctrl C is ETX`() {
        assertEquals(0x03.toChar().toString(), ModifierState(ctrl = true).applyToText("c"))
    }

    @Test
    fun `applyToText ctrl space is NUL and ctrl question mark is DEL`() {
        assertEquals("\u0000", ModifierState(ctrl = true).applyToText(" "))
        assertEquals("\u007f", ModifierState(ctrl = true).applyToText("?"))
    }

    @Test
    fun `applyToText alt wraps in escape prefix`() {
        val result = ModifierState(alt = true).applyToText("xy")
        assertEquals("\u001bxy", result)
    }

    @Test
    fun `applyToText ctrl+alt combines both`() {
        val result = ModifierState(ctrl = true, alt = true).applyToText("a")
        assertEquals("\u001b${0x01.toChar()}", result)
    }

    // ── TerminalAccessoryDispatcher ───────────────────────────────────────

    @Test
    fun `dispatch ToggleModifier toggles and preserves other modifiers`() {
        val s0 = ModifierState(ctrl = true)
        val r = TerminalAccessoryDispatcher.dispatch(
            AccessoryAction.ToggleModifier(TerminalModifier.Alt),
            s0,
        )
        assertTrue(r.modifierState.ctrl) // preserved
        assertTrue(r.modifierState.alt) // toggled on
        assertNull(r.specialKey)
        assertNull(r.text)
        assertFalse(r.shouldPaste)
        assertFalse(r.suppressImeInput)
    }

    @Test
    fun `dispatch SendSpecialKey spends one-shot modifiers and sets suppressImeInput`() {
        val s = ModifierState(shift = true)
        val r = TerminalAccessoryDispatcher.dispatch(
            AccessoryAction.SendSpecialKey(TerminalSpecialKey.Tab),
            s,
        )
        assertFalse(r.modifierState.shift) // held for one key, now spent
        assertEquals(TerminalSpecialKey.Tab, r.specialKey)
        assertTrue(r.suppressImeInput)
        assertNull(r.text)
        assertFalse(r.shouldPaste)
    }

    @Test
    fun `dispatch SendText applies modifier to text`() {
        val s = ModifierState(ctrl = true)
        val r = TerminalAccessoryDispatcher.dispatch(
            AccessoryAction.SendText("a"),
            s,
        )
        assertFalse(r.modifierState.ctrl) // held for one key, now spent
        assertEquals(0x01.toChar().toString(), r.text)
        assertNull(r.specialKey)
        assertFalse(r.shouldPaste)
    }

    @Test
    fun `dispatch Paste returns shouldPaste and keeps locked modifiers`() {
        val s = ModifierState(alt = true, locked = setOf(TerminalModifier.Alt))
        val r = TerminalAccessoryDispatcher.dispatch(
            AccessoryAction.Paste,
            s,
        )
        assertTrue(r.modifierState.alt) // locked — kept
        assertTrue(r.shouldPaste)
        assertNull(r.specialKey)
        assertNull(r.text)
        assertFalse(r.suppressImeInput)
    }

    // ── Catalog entries ───────────────────────────────────────────────────

    @Test
    fun `catalog contains backspace`() {
        val ids = TerminalAccessoryLayoutStore.catalog().map { it.id }
        assertTrue("catalog must contain backspace", "backspace" in ids)
    }

    @Test
    fun `catalog contains minus`() {
        val ids = TerminalAccessoryLayoutStore.catalog().map { it.id }
        assertTrue("catalog must contain minus", "minus" in ids)
    }

    @Test
    fun `catalog contains slash`() {
        val ids = TerminalAccessoryLayoutStore.catalog().map { it.id }
        assertTrue("catalog must contain slash", "slash" in ids)
    }

    @Test
    fun `backspace key has repeatable flag`() {
        val item = TerminalAccessoryLayoutStore.catalog().first { it.id == "backspace" }
        val key = (item.action as? AccessoryAction.SendSpecialKey)?.key
        assertNotNull(key)
        assertTrue("Backspace must be repeatable", key!!.isRepeatable)
    }

    @Test
    fun `arrow keys have repeatable flag`() {
        for (id in listOf("up", "down", "left", "right")) {
            val item = TerminalAccessoryLayoutStore.catalog().first { it.id == id }
            val key = (item.action as? AccessoryAction.SendSpecialKey)?.key
            assertNotNull("$id must be a special key", key)
            assertTrue("$id must be repeatable", key!!.isRepeatable)
        }
    }

    @Test
    fun `function keys are not repeatable`() {
        for (id in (1..12).map { "f$it" }) {
            val item = TerminalAccessoryLayoutStore.catalog().first { it.id == id }
            val key = (item.action as? AccessoryAction.SendSpecialKey)?.key
            assertNotNull("$id must be a special key", key)
            assertFalse("$id must not be repeatable", key!!.isRepeatable)
        }
    }

    @Test
    fun `tab and enter are not repeatable`() {
        for (id in listOf("tab", "enter")) {
            val item = TerminalAccessoryLayoutStore.catalog().first { it.id == id }
            val key = (item.action as? AccessoryAction.SendSpecialKey)?.key
            assertNotNull("$id must be a special key", key)
            assertFalse("$id must not be repeatable", key!!.isRepeatable)
        }
    }

    // ── Layout store ──────────────────────────────────────────────────────

    @Test
    fun `defaultEntries includes expected keys`() {
        val layout = TerminalAccessoryLayoutStore.defaultEntries()
        val ids = layout.map { it.id }
        assertTrue("escape" in ids)
        assertTrue("up" in ids)
        assertTrue("down" in ids)
        assertTrue("ctrl" in ids)
        assertTrue("home" in ids)
        assertTrue("end" in ids)
        assertTrue("page_up" in ids)
        assertTrue("page_down" in ids)
        assertTrue("delete" in ids)
    }

    @Test
    fun `defaultEntries puts modifiers in Ctrl Alt Shift order and arrows in vim order`() {
        val ids = TerminalAccessoryLayoutStore.defaultEntries().map { it.id }
        assertEquals(
            listOf("escape", "tab", "ctrl", "alt", "shift", "left", "down", "up", "right"),
            ids.take(9),
        )
    }

    @Test
    fun `defaultEntries leaves out keys the soft keyboard or the shortcuts key already cover`() {
        val ids = TerminalAccessoryLayoutStore.defaultEntries().map { it.id }
        assertFalse("cmd" in ids)
        assertFalse("space" in ids)
        assertFalse("enter" in ids)
    }

    @Test
    fun `defaultEntries does not include the digits group by default`() {
        val layout = TerminalAccessoryLayoutStore.defaultEntries()
        val ids = layout.map { it.id }
        assertFalse("digits" in ids)
    }

    @Test
    fun `normalizeIds removes unknown ids and deduplicates`() {
        val result = TerminalAccessoryLayoutStore.normalizeIds(
            listOf("escape", "unknown", "tab", "escape", "nope"),
        )
        assertEquals(listOf("escape", "tab"), result)
    }

    @Test
    fun `normalizeIds keeps composite group ids`() {
        val result = TerminalAccessoryLayoutStore.normalizeIds(
            listOf("digits", "escape", "digits", "bogus"),
        )
        assertEquals(listOf("digits", "escape"), result)
    }

    @Test
    fun `resolveSelectedLayout returns entries for valid ids`() {
        val entries = TerminalAccessoryLayoutStore.resolveSelectedLayout(
            listOf("escape", "ctrl", "up"),
        )
        assertEquals(3, entries.size)
        assertEquals("escape", entries[0].id)
        assertEquals("ctrl", entries[1].id)
        assertEquals("up", entries[2].id)
        assertTrue(entries.all { it is ResolvedAccessoryEntry.Single })
    }

    @Test
    fun `resolveSelectedLayout returns a Group entry for a composite id`() {
        val entries = TerminalAccessoryLayoutStore.resolveSelectedLayout(listOf("digits"))
        assertEquals(1, entries.size)
        val group = entries.first()
        assertTrue("digits must resolve to a Group", group is ResolvedAccessoryEntry.Group)
        assertEquals("0-9", group.label)
    }

    @Test
    fun `resolveSelectedLayout with empty list returns empty`() {
        val entries = TerminalAccessoryLayoutStore.resolveSelectedLayout(emptyList())
        assertTrue(entries.isEmpty())
    }

    // ── Composite groups ──────────────────────────────────────────────────

    @Test
    fun `compositeGroups exposes digits`() {
        val ids = TerminalAccessoryLayoutStore.compositeGroups().map { it.id }
        assertTrue("digits" in ids)
    }

    @Test
    fun `digits group has ten children 0 through 9`() {
        val digits = TerminalAccessoryLayoutStore.compositeGroups().first { it.id == "digits" }
        assertEquals(10, digits.children.size)
        val labels = digits.children.joinToString("") { it.label }
        assertEquals("0123456789", labels)
        digits.children.forEach { child ->
            val text = (child.action as? AccessoryAction.SendText)?.text
            assertEquals(child.label, text)
        }
    }

    @Test
    fun `allCatalogEntries includes singles and groups`() {
        val entries = TerminalAccessoryLayoutStore.allCatalogEntries()
        val hasSingle = entries.any { it is ResolvedAccessoryEntry.Single }
        val hasGroup = entries.any { it is ResolvedAccessoryEntry.Group }
        assertTrue("catalog must include single keys", hasSingle)
        assertTrue("catalog must include composite groups", hasGroup)
    }

    @Test
    fun `dispatch JumpToPrompt returns the jump and keeps modifiers`() {
        val r = TerminalAccessoryDispatcher.dispatch(AccessoryAction.JumpToPrompt(-1), ModifierState(ctrl = true))
        assertEquals(-1, r.promptJump)
        assertTrue(r.modifierState.ctrl)
        assertNull(r.specialKey)
        assertNull(r.text)
    }

    @Test
    fun `prompt jumps are in the catalog but not the default layout`() {
        val ids = TerminalAccessoryLayoutStore.catalog().map { it.id }
        assertTrue("prompt_previous" in ids && "prompt_next" in ids)
        val defaults = TerminalAccessoryLayoutStore.defaultLayoutIds()
        assertFalse("prompt_previous" in defaults || "prompt_next" in defaults)
    }

    // ── Paste action convenience ──────────────────────────────────────────

    @Test
    fun `catalog paste item is Paste action`() {
        val item = TerminalAccessoryLayoutStore.catalog().first { it.id == "paste" }
        assertTrue(item.action is AccessoryAction.Paste)
    }

    @Test
    fun `keys that don't fit the first row move to the second`() {
        // 40 + 6 + 40 + 6 + 40 = 132.
        assertEquals(3, firstRowKeyCount(listOf(40, 40, 40, 40), maxWidth = 132, spacing = 6))
        assertEquals(4, firstRowKeyCount(listOf(40, 40, 40, 40), maxWidth = 500, spacing = 6))
        // A key that shows nothing takes no room.
        assertEquals(3, firstRowKeyCount(listOf(40, null, 40, 60), maxWidth = 100, spacing = 6))
        // One key wider than the row still goes on it.
        assertEquals(1, firstRowKeyCount(listOf(200, 40), maxWidth = 100, spacing = 6))
    }

    // ── Squeezing keys that don't fit ─────────────────────────────────────

    private val normalKeys = KeyMetrics(padding = 10f, minSize = 40f, spacing = 6f, setApartGap = 8f)
    private val tightKeys = KeyMetrics(padding = 4f, minSize = 28f, spacing = 3f, setApartGap = 4f)

    private fun plan(
        contents: List<Int?>,
        available: Int,
        singleLine: Boolean = false,
        setApart: List<Boolean>? = null,
    ) = planStrip(contents, setApart ?: contents.map { false }, available, singleLine, normalKeys, tightKeys)

    @Test
    fun `keys that fit are not squeezed`() {
        // 40 + 6 + 50 + 6 + 40 = 142.
        val plan = plan(listOf(10, 30, 10), available = 142)

        assertEquals(listOf<Int?>(40, 50, 40), plan.sizes)
        assertEquals(6, plan.spacing)
        assertEquals(3, plan.firstLineCount)
    }

    @Test
    fun `keys that don't fit squeeze only as far as it takes`() {
        // Fully squeezed they take 28 + 3 + 38 + 3 + 28 = 100.
        val plan = plan(listOf(10, 30, 10), available = 120)

        assertEquals(3, plan.firstLineCount)
        assertTrue(plan.length() <= 120)
        assertTrue("length ${plan.length()}", plan.length() >= 117)
        assertTrue(plan.sizes.filterNotNull().all { it in 28..50 })
        assertEquals(100, plan(listOf(10, 30, 10), available = 100).length())
    }

    @Test
    fun `keys that don't fit even squeezed keep their size and wrap`() {
        val plan = plan(listOf(10, 30, 10), available = 99)

        assertEquals(listOf<Int?>(40, 50, 40), plan.sizes)
        assertEquals(6, plan.spacing)
        // 40 + 6 + 50 = 96.
        assertEquals(2, plan.firstLineCount)
    }

    @Test
    fun `a single line keeps keys that don't fit at their size`() {
        val plan = plan(listOf(10, 30, 10), available = 99, singleLine = true)

        assertEquals(listOf<Int?>(40, 50, 40), plan.sizes)
        assertEquals(3, plan.firstLineCount)
    }

    @Test
    fun `a key that shows nothing takes no room and one set apart takes more`() {
        // 40 + 6 + (8 + 40) = 94.
        val plan = plan(listOf(10, null, 10), available = 94, setApart = listOf(false, false, true))

        assertEquals(listOf(40, null, 40), plan.sizes)
        assertEquals(listOf(0, 0, 8), plan.leads)
        assertEquals(94, plan.length())
        // One pixel less and the gap squeezes too.
        val squeezed = plan(listOf(10, null, 10), available = 93, setApart = listOf(false, false, true))
        assertEquals(3, squeezed.firstLineCount)
        assertTrue(squeezed.length() <= 93)
    }

    @Test
    fun `squeezeToFit finds the least squeeze that fits`() {
        val length = { squeeze: Float -> 100 - (50 * squeeze).toInt() }

        assertEquals(0f, squeezeToFit(100, length))
        assertEquals(0.5f, squeezeToFit(75, length) ?: -1f, 0.01f)
        assertEquals(1f, squeezeToFit(50, length))
        assertNull(squeezeToFit(49, length))
    }
}
