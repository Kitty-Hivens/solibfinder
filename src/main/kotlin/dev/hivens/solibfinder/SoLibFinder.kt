package dev.hivens.solibfinder

import org.slf4j.Logger
import org.slf4j.LoggerFactory
import java.io.File
import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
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
 * 4. The copy of the library that other processes of the session have open,
 *    read from their `/proc/<pid>/maps`. Only processes this user may read
 *    are looked at, and nothing is read but the paths of mapped files.
 *
 * Each candidate is opened with `libraryLookup(path)`, and the first that
 * opens is taken. One that the C library refuses, as one built for another
 * glibc may be, is skipped. A library found nowhere is logged at info, as it
 * is the ordinary answer for an optional one. Copies that were found and
 * refused, or a property that names a file that does not open, are logged as
 * warnings. Either line names the property that would fix it.
 */
public object SoLibFinder {
    private val finder = Finder(
        environment = System::getenv,
        properties = System::getProperty,
        procRoot = Path.of("/proc"),
        log = LoggerFactory.getLogger("solibfinder"),
    )

    /**
     * The opened [library] with its symbols, kept loaded for as long as
     * [arena] is open, or null when it is not found anywhere, which is logged,
     * at info when there was nothing to find and as a warning when copies were
     * found and refused.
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
) {

    fun open(library: SystemLibrary, arena: Arena): SymbolLookup? {
        for (name in library.names) {
            val lookup = runCatching { SymbolLookup.libraryLookup(name, arena) }.getOrNull()
            if (lookup != null) return lookup
        }

        val explicit = properties(library.property)?.takeIf { it.isNotBlank() }
        if (explicit != null) {
            openPath(Path.of(explicit), arena)?.let {
                log.debug("{} opened from {}={}", library, library.property, explicit)
                return it
            }
            log.warn("{} is set to {}, which does not open as {}", library.property, explicit, library)
        }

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
                refused.add(path)
            }
        }

        // Not found anywhere is the ordinary answer for an optional library,
        // such as a sound server's client on a machine without that server, so
        // it is information. Copies that exist and do not open are a setup
        // problem worth a warning.
        if (refused.isEmpty() && !Files.isDirectory(procRoot)) {
            log.info(
                "{} is not found by {}. If it is installed elsewhere, set -D{}=/path/to/{}.",
                library, library.names, library.property, library.fileName,
            )
        } else if (refused.isEmpty()) {
            log.info(
                "{} is not found: the dynamic linker does not know it by {}, and neither java.library.path, " +
                    "NIX_LD_LIBRARY_PATH nor any process of this session has it. If it is installed, " +
                    "set -D{}=/path/to/{}.",
                library, library.names, library.property, library.fileName,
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
        return runCatching { SymbolLookup.libraryLookup(path, arena) }.getOrNull()
    }

    /** [fileName] in each directory of the path list [list], where it exists. */
    private fun inDirectories(list: String?, fileName: String): Sequence<Path> =
        list.orEmpty().split(File.pathSeparatorChar).asSequence()
            .filter { it.isNotBlank() }
            .mapNotNull { runCatching { Path.of(it, fileName) }.getOrNull() }
            .filter { Files.isRegularFile(it) }

    /**
     * The paths of files named like [fileName] that processes have mapped,
     * each once, read lazily so the search stops at the first that opens.
     * This process comes first, as it may have the library open by a path
     * already.
     */
    private fun mappedByOthers(fileName: String): Sequence<Path> {
        val seen = HashSet<String>()
        return processes().flatMap { mapped(it, fileName) }.filter { seen.add(it) }.map { Path.of(it) }
    }

    private fun processes(): Sequence<Path> = sequence {
        yield(procRoot.resolve("self"))
        val listed = runCatching {
            Files.newDirectoryStream(procRoot) { dir -> dir.fileName.toString().all(Char::isDigit) }.use { it.toList() }
        }.getOrDefault(emptyList())
        yieldAll(listed)
    }

    /** The files named like [fileName] in the memory map of [process]. Empty when it cannot be read. */
    private fun mapped(process: Path, fileName: String): Sequence<String> {
        val lines = runCatching { Files.readAllLines(process.resolve("maps")) }.getOrDefault(emptyList())
        return lines.asSequence().mapNotNull { mappedPath(it) }.filter { matches(it, fileName) }.distinct()
    }

    internal companion object {
        /** How many refused paths the warning lists. */
        private const val MAX_LISTED = 5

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
