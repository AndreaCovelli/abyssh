package io.github.andreacovelli.abyssh.service.terminal

import io.github.andreacovelli.abyssh.model.MultiplexerType
import io.github.andreacovelli.abyssh.service.multiplexer.MultiplexerCommandResult
import io.github.andreacovelli.abyssh.service.multiplexer.TmuxMultiplexer
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxClientPanes
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlCommands
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlEvent
import io.github.andreacovelli.abyssh.service.multiplexer.tmux.TmuxControlParser
import java.io.File
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.Parameterized

private const val TIMEOUT_MS = 10_000L
private const val POLL_MS = 20L

/** Names that tmux targets, shells, or the list parser could take for another session's. */
private val NAMES = listOf(
    "other", "$0", "build", "build ", "a", "a:0", "v1", "v1.0", "_", "é", "ü", "50%", "a\\b",
    "two words", " lead", "it's", "say \"hi\"", "`id`", "x\$HOME",
)

/**
 * Runs the tmux commands Abyssh generates as sshd does, through the user's login [shell],
 * against a tmux server of the test's own. The environment sets no locale, as on a server
 * that gets none from Abyssh. A missing tool skips the tests, except in CI, where it fails them.
 */
@RunWith(Parameterized::class)
class TmuxShellTest(private val shell: String) {
    private val directory: Path = Files.createTempDirectory(Path.of("/tmp"), "abyssh")
    private val home = Files.createDirectory(directory.resolve("home"))
    private val clients = mutableListOf<Process>()

    @Before
    fun findTools() {
        val missing = listOf("tmux", "script", "infocmp", "tic", shell).filter { find(it) == null }.ifEmpty {
            // A mise shim is there but can't run without the user's home.
            listOf("tmux").filterNot { tmux("-V").startsWith("tmux ") }
        }
        if (System.getenv("CI") != null) assertEquals(emptyList<String>(), missing)
        assumeTrue("Missing $missing", missing.isEmpty())
        // The only terminfo entry the test's processes find, whatever the machine has.
        addTerminfo("xterm-256color")
    }

    @After
    fun stopServer() {
        // script ends the command it runs when it gets SIGTERM.
        clients.forEach(Process::destroy)
        // By its socket, so this can only ever stop the test's own server.
        directory.toFile().walk().filter { it.name == "default" && it.path.startsWith("$directory/tmux-") }
            .forEach { execute(listOf("tmux", "-S", it.path, "kill-server")) }
        directory.toFile().deleteRecursively()
    }

    @Test
    fun listsEverySessionByItsOwnName() {
        assertEquals(emptyList<String>(), listedNames())
        val sessions = createSessions()
        val listed = listedNames()
        assertEquals(sessions.keys, listed.toSet())
        assertEquals(NAMES.size, listed.size)

        val command = TmuxControlCommands.listSessionsWithVersion(TmuxMultiplexer.listSessionsCommand())
        val (version, list) = TmuxControlCommands.splitVersion(envelope(command).stdout)
        assertEquals(tmux("-V").trim(), version)
        assertEquals(listed, TmuxMultiplexer.parseSessions(list).map { it.name })
    }

    @Test
    fun theLastNameListedKeepsItsTrailingSpaces() {
        tmux("new-session", "-d", "-s", "build  ")
        assertEquals(listOf("build  "), listedNames())
    }

    @Test
    fun endStopsOnlyTheSelectedSession() {
        val left = createSessions().toMutableMap()
        for (name in listedNames()) {
            val id = left.remove(name)
            val result = end(name)
            assertTrue("$name: ${result.stdout}", result.isSuccess && result.stdout.startsWith("$id "))
            assertEquals(name, left.values.toSet(), sessionIds())
        }
        assertEquals(emptyList<String>(), listedNames())
    }

    @Test
    fun attachShowsTheSelectedSession() {
        for ((name, id) in createSessions()) {
            for (command in listOf(plain(name), TmuxControlCommands.attach(name, createIfMissing = false))) {
                val client = Client(command)
                assertEquals(name, id, client.awaitAttached().substringBefore(' '))
                tmux("detach-client", "-s", id)
                assertTrue(name, client.process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS))
            }
        }
    }

    @Test
    fun controlModeSwitchesToTheSelectedSession() {
        val sessions = createSessions()
        val client = Client(TmuxControlCommands.attach("other", createIfMissing = false))
        client.awaitSession(sessions.getValue("other"))
        client.send(TmuxControlCommands.LIST_SESSIONS)
        val listed = TmuxMultiplexer.parseSessions(client.awaitListedSessions().joinToString("\n")).map { it.name }
        assertEquals(sessions.keys, listed.toSet())
        for (name in listed - "other") {
            client.send(TmuxControlCommands.LIST_SESSION_IDS)
            val found = TmuxMultiplexer.parseSessionId(client.awaitListedSessions(), name)
            assertEquals(name, sessions[name], "$$found")
            client.send(TmuxControlCommands.switchClient(checkNotNull(found)))
            client.awaitSession(sessions.getValue(name))
        }
    }

    @Test
    fun controlModeStaysWhenTheSelectedSessionIsGone() {
        val sessions = createSessions()
        val client = Client(TmuxControlCommands.attach("other", createIfMissing = false))
        client.awaitSession(sessions.getValue("other"))
        client.send(TmuxControlCommands.LIST_SESSION_IDS)
        val listed = client.awaitListedSessions()
        assertEquals(null, TmuxMultiplexer.parseSessionId(listed, "gone"))

        // One that ends between the lookup and the switch.
        tmux("kill-session", "-t", sessions.getValue("a"))
        client.send(TmuxControlCommands.switchClient(checkNotNull(TmuxMultiplexer.parseSessionId(listed, "a"))))
        client.awaitFailure()
        assertEquals(sessions["other"], tmux("list-clients", "-F", "#{session_id}").trim())
    }

    @Test
    fun aLaunchInsideTmuxSwitchesItsClient() {
        val sessions = createSessions()
        Client(plain("other")).awaitAttached()
        val server = tmux("display-message", "-p", "#{socket_path},#{pid},0").trim()
        val _ = run(plain("$0"), mapOf("TMUX" to server, "TMUX_PANE" to "%0"))
        assertEquals(sessions["$0"], tmux("list-clients", "-F", "#{session_id}").trim())
    }

    @Test
    fun aMissingSessionStaysMissing() {
        tmux("new-session", "-d", "-s", "other")
        for (name in listOf("gone", "$0", "other ", "oth", "other:0")) {
            val result = end(name)
            assertFalse(name, result.isSuccess)
            assertEquals("tmux session $name is no longer available", result.stdout)
            for (command in listOf(plain(name), TmuxControlCommands.attach(name, createIfMissing = false))) {
                Client(command).awaitOutput("tmux session $name is no longer available")
            }
            assertEquals(
                name,
                "\$0 other 0",
                tmux("list-sessions", "-F", "#{session_id} #{session_name} #{session_attached}").trim(),
            )
        }
    }

    @Test
    fun aNewSessionIsCreatedOnceAndThenAttached() {
        assertTrue(envelope(TmuxMultiplexer.availabilityCommand()).isSuccess)
        assertTrue(Client(plain("abyssh-1", create = true)).awaitAttached().startsWith("$0 "))
        val control = Client(TmuxControlCommands.attach("abyssh-1", createIfMissing = true))
        control.awaitSession("$0")
        assertEquals(setOf("$0"), sessionIds())
    }

    @Test
    fun controlModeUsesATermTheServerKnows() {
        fun termOf(environment: Map<String, String> = emptyMap()): String {
            val client = Client(TmuxControlCommands.attach("abyssh-1", createIfMissing = true), environment)
            return client.awaitAttached().substringAfter(' ').also {
                tmux("detach-client", "-s", "abyssh-1")
                client.process.waitFor(TIMEOUT_MS, TimeUnit.MILLISECONDS)
            }
        }
        assertEquals("xterm-256color", termOf())

        addTerminfo("xterm-ghostty")
        assertEquals("xterm-ghostty", termOf())

        val bin = Files.createDirectory(directory.resolve("bin"))
        listOf("sh", "env", "tmux").forEach {
            Files.createSymbolicLink(bin.resolve(it), checkNotNull(find(it)).toPath())
        }
        assertEquals("xterm-256color", termOf(mapOf("PATH" to "$bin")))
    }

    @Test
    fun sideCommandsReadTheSelectedSession() {
        val sessions = createSessions()
        for ((name, id) in sessions) {
            val panes = TmuxClientPanes.parse(run(TmuxClientPanes.command(name)))
            val expected = tmux("list-panes", "-t", "$id:", "-F", "#{pane_id}").trim()
            assertEquals(name, listOf(expected), panes?.map { "%${it.rect.paneId}" })
        }
        val inventory = TmuxImageInventory.parse(
            TabSpec(multiplexer = MultiplexerType.Tmux),
            byteArrayOf(1),
            run(TmuxImageInventory.COMMAND),
        )
        assertEquals(sessions.size, inventory?.second?.size)
    }

    @Test
    fun plainModeFindsTheWindowItsClientShows() = runBlocking {
        val id = createSessions().getValue("$0")
        Client(plain("other")).awaitAttached()
        // The marker with the client's process ID comes before anything tmux draws.
        val output = Client(plain("$0")).awaitOutput("\u001b[")
        val spec = TabSpec(multiplexer = MultiplexerType.Tmux)
        val key = byteArrayOf(1)
        val verified = CompletableDeferred<String>()
        val images = PlainTmuxImages(
            spec,
            key,
            this,
            update = { state -> (state as? PlainTmuxImages.State.Verified)?.let { verified.complete(it.prefix) } },
            query = { run(it) },
        )
        val _ = images.read(output.toByteArray())

        val window = tmux("display-message", "-p", "-t", "$id:", "#{window_id}").trim().removePrefix("@").toInt()
        val identity = tmux("display-message", "-p", "-t", "$id:", TmuxMultiplexer.IDENTITY_FORMAT).trim()
        val expected = TmuxImageSession.parse(spec, key, identity)?.window(window)
        assertEquals(expected, withTimeout(TIMEOUT_MS) { verified.await() })
    }

    /**
     * Creates a session for each of [NAMES] and returns their IDs by the names tmux gave them:
     * it doubles a backslash, and before 3.7 turns `:` and `.` into `_`.
     */
    private fun createSessions(): Map<String, String> = NAMES.associate { name ->
        val created = tmux("new-session", "-d", "-P", "-F", "#{session_id} #{session_name}", "-s", name)
        created.removeSuffix("\n").substringAfter(' ') to created.substringBefore(' ')
    }

    private fun sessionIds(): Set<String> =
        tmux("list-sessions", "-F", "#{session_id}").lines().filter { it.startsWith("$") }.toSet()

    private fun listedNames(): List<String> {
        val result = envelope(TmuxMultiplexer.listSessionsCommand())
        assertTrue(result.output, result.isSuccess)
        return TmuxMultiplexer.parseSessions(result.stdout).map { it.name }
    }

    private fun end(name: String) = envelope("${TmuxMultiplexer.killSessionCommand(name)} 2>&1")

    private fun plain(name: String, create: Boolean = false): String = checkNotNull(
        TabSpec(
            multiplexer = MultiplexerType.Tmux,
            multiplexerSessionName = name,
            multiplexerCreateIfMissing = create,
        ).multiplexerStartupCommand(),
    )

    private fun envelope(command: String): MultiplexerCommandResult =
        parseCommandEnvelope(run(withExitEnvelope(command)))

    private fun run(command: String, environment: Map<String, String> = emptyMap()): String =
        execute(listOf(checkNotNull(find(shell)).path, "-c", command), environment)

    private fun tmux(vararg arguments: String): String = execute(listOf("tmux", "-u") + arguments)

    private fun execute(command: List<String>, environment: Map<String, String> = emptyMap()): String {
        val process = start(command, environment)
        process.outputStream.close()
        return process.inputStream.readBytes().decodeToString().also { process.waitFor() }
    }

    private fun start(command: List<String>, environment: Map<String, String>): Process =
        ProcessBuilder(command).redirectErrorStream(true).also {
            it.environment().clear()
            it.environment() += mapOf(
                "PATH" to System.getenv("PATH"),
                "HOME" to "$home",
                "SHELL" to checkNotNull(find(shell)).path,
                "TERM" to "xterm-256color",
                "TERMINFO_DIRS" to "$home/.terminfo",
                "TMUX_TMPDIR" to "$directory",
                // Keeps fish from reading every man page into the new home, which outlives the test.
                "FISH_UNIT_TESTS_RUNNING" to "1",
            ) + environment
        }.start()

    /** Gives the test's processes a terminfo entry for [term], a copy of the machine's xterm-256color. */
    private fun addTerminfo(term: String) {
        val machine = mapOf("TERMINFO_DIRS" to System.getenv("TERMINFO_DIRS").orEmpty())
        val entry = execute(listOf("infocmp", "-x", "xterm-256color"), machine).lines().filterNot { it.startsWith("#") }
        val source = directory.resolve("$term.ti").toFile()
        source.writeText((listOf("$term,") + entry.drop(1)).joinToString("\n"))
        execute(listOf("tic", "-x", "-o", "$home/.terminfo", source.path))
    }

    private fun find(tool: String): File? =
        checkNotNull(System.getenv("PATH")).split(':').map { File(it, tool) }.firstOrNull(File::canExecute)

    /** [command] on a terminal of its own, which `script` runs in `$SHELL -c`. */
    private inner class Client(command: String, environment: Map<String, String> = emptyMap()) {
        val process = start(listOf("script", "-qfec", command, "/dev/null"), environment).also(clients::add)
        private val events = LinkedBlockingQueue<TmuxControlEvent>()
        private val output = StringBuffer()

        init {
            thread(isDaemon = true) {
                val parser = TmuxControlParser()
                val buffer = ByteArray(4096)
                // Reading fails once the test ends the process.
                val _ = runCatching {
                    while (true) {
                        val length = process.inputStream.read(buffer)
                        if (length < 0) break
                        output.append(buffer.decodeToString(0, length))
                        parser.feed(buffer, length, events::add)
                    }
                }
            }
        }

        fun send(command: String) {
            process.outputStream.write("$command\n".toByteArray())
            process.outputStream.flush()
        }

        /** The client's session ID and TERM, once it is attached. */
        fun awaitAttached(): String = await("a client") {
            tmux("list-clients", "-F", "#{session_id} #{client_termname}").trim().takeIf { it.startsWith("$") }
        }

        fun awaitOutput(text: String): String = await(text) { "$output".takeIf { text in it } }

        fun awaitFailure() {
            await("a failed command") { events.poll()?.takeIf { it is TmuxControlEvent.Reply && it.failed } }
        }

        fun awaitSession(id: String) {
            await("session $id") {
                events.poll()?.takeIf {
                    it is TmuxControlEvent.SessionChanged &&
                        "$${it.sessionId}" == id
                }
            }
        }

        fun awaitListedSessions(): List<String> = await("the sessions") {
            (events.poll() as? TmuxControlEvent.Reply)?.lines?.takeIf { it.size == NAMES.size }
        }

        private fun <T : Any> await(what: String, poll: () -> T?): T {
            val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(TIMEOUT_MS)
            while (System.nanoTime() < deadline) {
                poll()?.let { return it }
                if (events.isEmpty()) Thread.sleep(POLL_MS)
            }
            throw AssertionError("No sign of $what in: $output")
        }
    }

    companion object {
        @JvmStatic
        @Parameterized.Parameters(name = "{0}")
        fun shells(): List<String> = listOf("bash", "fish", "zsh")
    }
}
