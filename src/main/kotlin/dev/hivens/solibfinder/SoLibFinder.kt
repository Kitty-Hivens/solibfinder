package dev.hivens.solibfinder

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.Path

/**
 * Opens a system shared library, also where the dynamic linker does not find
 * it by name.
 *
 * `SymbolLookup.libraryLookup(name)` is a `dlopen` by name, and that only
 * searches what the dynamic linker knows of: `LD_LIBRARY_PATH`, the binary's
 * own run path and the system's library cache. NixOS has no system library
 * directory and its glibc reads no such cache, so a plain jar or a jlinked
 * runtime there finds nothing, though the library is on the machine and in
 * use by the desktop. When the name finds nothing, these are tried in order:
 *
 * 1. The path in the library's [SystemLibrary.property].
 * 2. The directories in `java.library.path`, which `System.loadLibrary`
 *    reads and `libraryLookup` does not. Packagers often set it.
 * 3. The directories in `NIX_LD_LIBRARY_PATH`, which NixOS sets where nix-ld
 *    is enabled.
 * 4. The copy of the library that other processes of this user have open,
 *    read from their `/proc/<pid>/maps`. Nothing is read but the paths of
 *    mapped files. A copy is taken only when it belongs to root or to this
 *    user and nobody else may write to it, since opening a library runs its
 *    code: a process running as root can read every user's memory maps, and
 *    must not run a file one of them put in place.
 *
 * Each candidate is opened with `libraryLookup(path)`, and the first that
 * opens is taken. One that the C library refuses, as one built for another
 * glibc may be, is skipped. A library found nowhere is logged at info, as it
 * is the ordinary answer for an optional one. Copies that were found and
 * refused, or a property that names a file that does not open, are logged as
 * warnings. Where native access is not granted to this library, that is
 * logged as a warning naming the flag, and nothing is opened.
 */
public object SoLibFinder {
    private val finder = Finder(
        environment = System::getenv,
        properties = System::getProperty,
        procRoot = Path.of("/proc"),
        log = LoggerFactory.getLogger("solibfinder"),
        ownUid = { Finder.uidOf(Path.of("/proc/self")) },
    )

    /**
     * The opened [library] with its symbols, kept loaded for as long as
     * [arena] is open, or null when no copy opened, which is logged, at info
     * when there was nothing to find and as a warning when copies were found
     * and refused.
     * Restricted, like the `libraryLookup` it calls: the caller's module needs
     * native access.
     */
    @JvmStatic
    public fun open(library: SystemLibrary, arena: Arena): SymbolLookup? = finder.open(library, arena)
}

/** [SoLibFinder] with its sources passed in, so tests can set each one. */
internal class Finder(
    private val environment: (String) -> String?,
    private val properties: (String) -> String?,
    private val procRoot: Path,
    private val log: Logger,
    private val ownUid: () -> Int?,
) {

    fun open(library: SystemLibrary, arena: Arena): SymbolLookup? = try {
        search(library, arena)
    } catch (e: IllegalCallerException) {
        // Restricted, like the libraryLookup it calls. Logged here, as
        // "not found" would send the reader looking for the library.
        log.warn(
            "{} is not opened, as native access is not granted to solibfinder: {}. Pass " +
                "--enable-native-access=solibfinder on the module path, or ALL-UNNAMED on the class path.",
            library, e.message,
        )
        null
    }

    private fun search(library: SystemLibrary, arena: Arena): SymbolLookup? {
        for (name in library.names) {
            lookupOrNull { SymbolLookup.libraryLookup(name, arena) }?.let { return it }
        }

        val explicit = properties(library.property)?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            val path = try {
                Path.of(explicit)
            } catch (_: InvalidPathException) {
                null
            }
            path?.let { openPath(it, arena) }?.let {
                log.debug("{} opened from {}={}", library, library.property, explicit)
                return it
            }
            log.warn("{} is set to {}, which does not open as {}", library.property, explicit, library)
        }
        // Once the property is set, it is no advice to set it.
        val advice = if (explicit != null) "" else " Set -D${library.property}=/path/to/${library.fileName} if it is installed."

        // Found but refused by the C library, for the warning: a copy built
        // against another glibc, or with dependencies this linker cannot find.
        val refused = ArrayList<Path>()
        val sources = sequenceOf(
            "java.library.path" to { inDirectories(properties("java.library.path"), library.fileName) },
            "NIX_LD_LIBRARY_PATH" to { inDirectories(environment("NIX_LD_LIBRARY_PATH"), library.fileName) },
            "another process" to { mappedByOthers(library.fileName) },
        )
        for ((source, candidates) in sources) {
            for (path in candidates()) {
                openPath(path, arena)?.let {
                    log.debug("{} opened from {}, found through {}", library, path, source)
                    return it
                }
                // A path another process maps need not exist here: it names
                // the file in that process's mount namespace, as a Flatpak
                // app's does.
                if (Files.isRegularFile(path)) refused.add(path)
            }
        }

        // Not found anywhere is the ordinary answer for an optional library,
        // such as a sound server's client on a machine without that server, so
        // it is information. Copies that exist and do not open are a setup
        // problem worth a warning.
        if (refused.isEmpty() && !Files.isDirectory(procRoot)) {
            log.info("{} is not found by {}.{}", library, library.names, advice)
        } else if (refused.isEmpty()) {
            log.info(
                "{} is not found: the dynamic linker does not know it by {}, and neither java.library.path, " +
                    "NIX_LD_LIBRARY_PATH nor any process of this user has it.{}",
                library, library.names, advice,
            )
        } else {
            log.warn(
                "{} does not open: the dynamic linker does not know it by {}, and the copies found at {} were " +
                    "refused, as one built for another C library or with dependencies this linker cannot find " +
                    "is. Set -D{}=/path/to/{} to one built for this runtime.",
                library, library.names, refused.take(MAX_LISTED), library.property, library.fileName,
            )
        }
        return null
    }

    private fun openPath(path: Path, arena: Arena): SymbolLookup? {
        if (!Files.isRegularFile(path)) return null
        return lookupOrNull { SymbolLookup.libraryLookup(path, arena) }
    }

    /**
     * What [lookup] opens, or null where the dynamic linker refuses it. Only
     * that refusal is caught: a closed arena is the caller's mistake, and
     * missing native access is [open]'s to report.
     */
    private inline fun lookupOrNull(lookup: () -> SymbolLookup): SymbolLookup? = try {
        lookup()
    } catch (_: IllegalArgumentException) {
        null
    }

    /** [fileName] in each directory of the path list [list], where it exists. */
    private fun inDirectories(list: String?, fileName: String): Sequence<Path> =
        list.orEmpty().split(File.pathSeparatorChar).asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { runCatching { Path.of(it, fileName) }.getOrNull() }
            .filter { Files.isRegularFile(it) }

    /**
     * The paths of files named like [fileName] that processes of this user
     * have mapped, each once, read lazily so the search stops at the first
     * that opens. This process comes first, as it may have the library open
     * by a path already. A file is passed over unless it is [trusted].
     */
    private fun mappedByOthers(fileName: String): Sequence<Path> {
        val uid = ownUid() ?: return emptySequence()
        val seen = HashSet<String>()
        return processes(uid).flatMap { mapped(it, fileName) }
            .filter { seen.add(it) }
            .mapNotNull { runCatching { Path.of(it) }.getOrNull() }
            .filter { path ->
                trusted(path, uid).also { if (!it && Files.exists(path)) log.debug("{} is not trusted, passed over", path) }
            }
    }

    /** This process, then every other one that runs as [uid]. */
    private fun processes(uid: Int): Sequence<Path> = sequence {
        yield(procRoot.resolve("self"))
        val listed = runCatching {
            Files.newDirectoryStream(procRoot) { dir -> dir.fileName.toString().all(Char::isDigit) }.use { it.toList() }
        }.getOrDefault(emptyList())
        yieldAll(listed.filter { uidOf(it) == uid })
    }

    /**
     * The files named like [fileName] in the memory map of [process]. Empty
     * when it cannot be read. A path that is not UTF-8 spoils its own line,
     * not the whole map.
     */
    private fun mapped(process: Path, fileName: String): Sequence<String> {
        val text = runCatching { String(Files.readAllBytes(process.resolve("maps")), Charsets.UTF_8) }.getOrDefault("")
        return text.lineSequence().mapNotNull { mappedPath(it) }.filter { matches(it, fileName) }.distinct()
    }

    internal companion object {
        /** How many refused paths the warning lists. */
        private const val MAX_LISTED = 5

        /** The bits that let the group or others write to a file. */
        private const val GROUP_OR_OTHER_WRITE = 0b000_010_010

        /** The user id that owns [path], or null where the file system does not say. */
        fun uidOf(path: Path): Int? = runCatching { Files.getAttribute(path, "unix:uid") as Int }.getOrNull()

        /**
         * Whether the file at [path], following links, belongs to root or to
         * [uid] and no one else may write to it. Anybody else could have put
         * anything there.
         */
        fun trusted(path: Path, uid: Int): Boolean = runCatching {
            val owner = Files.getAttribute(path, "unix:uid") as Int
            val mode = Files.getAttribute(path, "unix:mode") as Int
            (owner == 0 || owner == uid) && mode and GROUP_OR_OTHER_WRITE == 0
        }.getOrDefault(false)

        /**
         * The file path in one line of a maps file, or null for a mapping of
         * no file. A line is address, permissions, offset, device and inode,
         * then the path, which can contain spaces. A file deleted since it was
         * mapped ends in " (deleted)" and is skipped.
         */
        fun mappedPath(line: String): String? {
            var rest = line
            repeat(5) {
                rest = rest.trimStart()
                val space = rest.indexOf(' ')
                if (space < 0) return null
                rest = rest.substring(space)
            }
            val path = rest.trim()
            if (!path.startsWith("/") || path.endsWith(" (deleted)")) return null
            return path
        }

        /** Whether the file at [path] is [fileName] or a version of it, such as `libdbus-1.so.3.38.3`. */
        fun matches(path: String, fileName: String): Boolean {
            val name = path.substringAfterLast('/')
            return name == fileName || (name.startsWith(fileName) && name[fileName.length] == '.')
        }
    }
}
