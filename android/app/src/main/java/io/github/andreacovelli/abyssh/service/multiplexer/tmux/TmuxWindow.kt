package io.github.andreacovelli.abyssh.service.multiplexer.tmux

// The fields of a line of TmuxWindow.LIST.
private const val WINDOW_FIELDS = 10

/**
 * A window in the attached session: its number in the session's list, its name, its
 * active pane, where each of its panes sits, and the process tmux started in each.
 */
internal data class TmuxWindow(
    val id: Int,
    val active: Boolean,
    val paneId: Int,
    val layout: TmuxWindowLayout,
    val index: Int = 0,
    val name: String = "",
    val pids: Map<Int, Int> = emptyMap(),
) {
    /** The window as tmux's status line shows it: `0:zsh`. */
    val label: String get() = "$index:$name"

    companion object {
        /**
         * Lists the windows with the layout they show, which has only the zoomed pane while
         * one is zoomed, the layout with every pane, each pane's process, and their name last,
         * since a name can hold spaces.
         */
        const val LIST =
            "list-windows -F '#{window_id} #{window_index} #{window_active} #{pane_id} #{pane_width} #{pane_height} " +
                "#{window_visible_layout} #{window_layout} #{P:#{pane_id}=#{pane_pid}/} #{window_name}'"

        /** Reads [LIST] in window order; a window whose layout can't be read shows just its active pane. */
        fun parse(lines: List<String>): List<TmuxWindow> = lines.mapNotNull { line ->
            val parts = line.trimStart().split(' ', limit = WINDOW_FIELDS)
            if (parts.size < WINDOW_FIELDS - 1) return@mapNotNull null
            val paneId = paneId(parts[3]) ?: return@mapNotNull null
            val size = TmuxPaneSize(
                parts[4].toIntOrNull() ?: return@mapNotNull null,
                parts[5].toIntOrNull() ?: return@mapNotNull null,
            )
            val layout = TmuxLayout.parse(visible = parts[6], full = parts[7])?.takeIf { it.pane(paneId) != null }
            TmuxWindow(
                id = windowId(parts[0]) ?: return@mapNotNull null,
                active = parts[2] == "1",
                paneId = paneId,
                layout = layout ?: TmuxWindowLayout.single(paneId, size),
                index = parts[1].toIntOrNull() ?: return@mapNotNull null,
                name = parts.getOrNull(WINDOW_FIELDS - 1).orEmpty(),
                pids = parsePids(parts[8]),
            )
        }.sortedBy { it.index }
    }
}

/** Reads the processes in a line of [TmuxWindow.LIST], such as `%1=4021/%2=4077/`, by pane. */
private fun parsePids(field: String): Map<Int, Int> = field.split('/').mapNotNull { entry ->
    val paneId = paneId(entry.substringBefore('=')) ?: return@mapNotNull null
    val pid = entry.substringAfter('=', "").toIntOrNull() ?: return@mapNotNull null
    paneId to pid
}.toMap()
