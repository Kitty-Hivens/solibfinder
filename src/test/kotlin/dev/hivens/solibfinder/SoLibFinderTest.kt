package dev.hivens.solibfinder

import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.condition.EnabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import org.slf4j.event.EventRecordingLogger
import org.slf4j.event.Level
import org.slf4j.event.SubstituteLoggingEvent
import org.slf4j.helpers.SubstituteLogger
import java.util.concurrent.LinkedBlockingQueue
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions

/**
 * Each source on its own, with the others empty. The library is this
 * machine's real C library, found through this process's own memory map, and
 * every test asks for it under a name the dynamic linker does not know, so
 * only the source under test can find it.
 */
@EnabledOnOs(OS.LINUX)
class SoLibFinderTest {

    @TempDir
    lateinit var dir: Path

    private val log = LoggerFactory.getLogger("solibfinder.test")

    /** The C library this JVM runs on, as its memory map names it. */
    private val libc: Path = Files.readAllLines(Path.of("/proc/self/maps")).asSequence()
        .mapNotNull { Finder.mappedPath(it) }
        .first { Finder.matches(it, "libc.so.6") }
        .let { Path.of(it) }

    /** A name for the C library that nothing but the source under test knows. */
    private val unknown = SystemLibrary("libsolibfinder-test.so.1", listOf("solibfinder-no-such-library"), "solibfinder.test.path")

    /** The user this test runs as, as the files it makes say. */
    private val uid: Int get() = Finder.uidOf(dir)!!

    private fun finder(
        environment: Map<String, String> = emptyMap(),
        properties: Map<String, String> = emptyMap(),
        procRoot: Path = dir.resolve("no-proc"),
        ownUid: Int? = uid,
    ) = Finder(environment::get, properties::get, procRoot, log) { ownUid }

    /** A directory holding the C library under [unknown]'s file name. */
    private fun libraryDirectory(): Path {
        val holder = Files.createDirectories(dir.resolve("lib"))
        Files.createSymbolicLink(holder.resolve(unknown.fileName), libc)
        return holder
    }

    private fun opensLibc(lookup: SymbolLookup?) {
        lookup.shouldNotBeNull().find("getpid").isPresent shouldBe true
    }

    @Test
    fun `a library the dynamic linker knows is opened by name`() = Arena.ofConfined().use { arena ->
        opensLibc(finder().open(SystemLibrary("libc.so.6", listOf("libc.so.6"), unknown.property), arena))
    }

    @Test
    fun `the property names the library`() = Arena.ofConfined().use { arena ->
        opensLibc(finder(properties = mapOf(unknown.property to libc.toString())).open(unknown, arena))
    }

    @Test
    fun `a property that names nothing is passed over for the next source`() = Arena.ofConfined().use { arena ->
        val properties = mapOf(
            unknown.property to dir.resolve("missing.so").toString(),
            "java.library.path" to libraryDirectory().toString(),
        )
        opensLibc(finder(properties = properties).open(unknown, arena))
    }

    @Test
    fun `a directory in java library path holds the library`() = Arena.ofConfined().use { arena ->
        val path = listOf(dir.resolve("empty").toString(), libraryDirectory().toString()).joinToString(":")
        opensLibc(finder(properties = mapOf("java.library.path" to path)).open(unknown, arena))
    }

    @Test
    fun `a directory in NIX_LD_LIBRARY_PATH holds the library`() = Arena.ofConfined().use { arena ->
        opensLibc(finder(environment = mapOf("NIX_LD_LIBRARY_PATH" to libraryDirectory().toString())).open(unknown, arena))
    }

    /** A fake `/proc` where process 300 has [library] mapped, beside two that have not. */
    private fun procMapping(library: Path): Path {
        val proc = dir.resolve("proc")
        // One process this user may not read, one without the library, one with it.
        Files.createDirectories(proc.resolve("1"))
        Files.createDirectories(proc.resolve("200")).resolve("maps").let {
            Files.writeString(it, "7f0000000000-7f0000001000 r--p 00000000 00:00 0    [heap]\n")
        }
        Files.createDirectories(proc.resolve("300")).resolve("maps").let {
            Files.writeString(it, "7f1234560000-7f1234588000 r--p 00000000 103:02 4567    $library\n")
        }
        return proc
    }

    @Test
    fun `another process has the library mapped`() = Arena.ofConfined().use { arena ->
        opensLibc(finder(procRoot = procMapping(libraryDirectory().resolve(unknown.fileName))).open(unknown, arena))
    }

    @Test
    fun `a process of another user is not looked at`() = Arena.ofConfined().use { arena ->
        val proc = procMapping(libraryDirectory().resolve(unknown.fileName))
        finder(procRoot = proc, ownUid = uid + 1).open(unknown, arena).shouldBeNull()
    }

    @Test
    fun `a mapped copy others may write to is not opened`() = Arena.ofConfined().use { arena ->
        // A copy of the C library this user owns, so its mode is the one thing that changes.
        val copy = Files.createDirectories(dir.resolve("own")).resolve(unknown.fileName)
        Files.copy(libc, copy, StandardCopyOption.REPLACE_EXISTING)
        Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rwxrwxr-x"))
        finder(procRoot = procMapping(copy)).open(unknown, arena).shouldBeNull()
        Files.setPosixFilePermissions(copy, PosixFilePermissions.fromString("rwxr-xr-x"))
        opensLibc(finder(procRoot = procMapping(copy)).open(unknown, arena))
    }

    /** What a finder logs, by level, for the source left to look at. */
    private fun levelsLogged(properties: Map<String, String> = emptyMap(), procRoot: Path = dir.resolve("no-proc")): List<Level> {
        val events = LinkedBlockingQueue<SubstituteLoggingEvent>()
        val recording = EventRecordingLogger(SubstituteLogger("solibfinder.test", events, false), events)
        Arena.ofConfined().use { arena ->
            Finder({ null }, properties::get, procRoot, recording) { uid }.open(unknown, arena).shouldBeNull()
        }
        return events.map { it.level }.filter { it != Level.DEBUG }
    }

    @Test
    fun `nothing anywhere gives null, logged as information`() {
        // An optional library, such as a sound server's client, is often simply not there.
        levelsLogged() shouldBe listOf(Level.INFO)
        levelsLogged(procRoot = Files.createDirectories(dir.resolve("empty-proc"))) shouldBe listOf(Level.INFO)
    }

    @Test
    fun `a file that is no library is skipped, and that copies were refused is a warning`() {
        val holder = Files.createDirectories(dir.resolve("bad"))
        Files.writeString(holder.resolve(unknown.fileName), "not an ELF file")
        levelsLogged(properties = mapOf("java.library.path" to holder.toString())) shouldBe listOf(Level.WARN)
    }

    @Test
    fun `a property naming a file that does not open is a warning`() {
        levelsLogged(properties = mapOf(unknown.property to dir.resolve("missing.so").toString())) shouldBe
            listOf(Level.WARN, Level.INFO)
        levelsLogged(properties = mapOf(unknown.property to "bad\u0000path")) shouldBe listOf(Level.WARN, Level.INFO)
    }

    @Test
    fun `a path another process maps that does not exist here is not counted as refused`() {
        // Such as a Flatpak app's, which names the file inside its own sandbox.
        levelsLogged(procRoot = procMapping(dir.resolve("elsewhere").resolve(unknown.fileName))) shouldBe listOf(Level.INFO)
    }
}

class MapsParsingTest {

    @Test
    fun `the path is read from a maps line, spaces and all`() {
        Finder.mappedPath("7f1-7f2 r-xp 00001000 103:02 4567                       /usr/lib/libdbus-1.so.3.38.3") shouldBe
            "/usr/lib/libdbus-1.so.3.38.3"
        Finder.mappedPath("7f1-7f2 r--p 00000000 103:02 4567 /home/user/My Apps/lib/libpulse.so.0.24.2") shouldBe
            "/home/user/My Apps/lib/libpulse.so.0.24.2"
    }

    @Test
    fun `mappings of no file and of deleted files have no path`() {
        Finder.mappedPath("7f1-7f2 rw-p 00000000 00:00 0").shouldBeNull()
        Finder.mappedPath("7f1-7f2 rw-p 00000000 00:00 0    [stack]").shouldBeNull()
        Finder.mappedPath("7f1-7f2 r-xp 00000000 103:02 4567    /usr/lib/libdbus-1.so.3.38.3 (deleted)").shouldBeNull()
    }

    @Test
    fun `a file matches its soname and its versions, not a longer name`() {
        Finder.matches("/nix/store/x-dbus-lib/lib/libdbus-1.so.3.38.3", "libdbus-1.so.3") shouldBe true
        Finder.matches("/usr/lib/libdbus-1.so.3", "libdbus-1.so.3") shouldBe true
        Finder.matches("/usr/lib/libdbus-1.so.30", "libdbus-1.so.3") shouldBe false
        Finder.matches("/usr/lib/libdbus-1.so", "libdbus-1.so.3") shouldBe false
    }
}
