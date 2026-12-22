package dev.hivens.solibfinder

import java.lang.foreign.Arena
import java.lang.foreign.SymbolLookup
import java.nio.file.Files
import java.nio.file.Path
import kotlin.system.exitProcess

/**
 * Opens libdbus with [SoLibFinder] on whatever JDK runs this, for the
 * `liveCheck` task. CI runs it on a headless JDK from nixpkgs, whose C library
 * does not read the system's library cache, while a process from nixpkgs has
 * libdbus open from the Nix store: what a plain jar meets on NixOS.
 *
 * With `--expect-unknown-name` it first makes sure the dynamic linker really
 * does not know libdbus by name, so the check cannot pass without the finder.
 * With `--expect-from <prefix>` the copy this process ends up with has to lie
 * under that prefix, so a runner's own libdbus cannot stand in for the store's.
 * Exit code 0 means libdbus opened and has the symbol asked for.
 */
fun main(args: Array<String>) {
    Arena.ofConfined().use { arena ->
        if ("--expect-unknown-name" in args) {
            val byName = SystemLibrary.DBUS.names.firstNotNullOfOrNull { name ->
                runCatching { SymbolLookup.libraryLookup(name, arena) }.getOrNull()?.let { name }
            }
            if (byName != null) {
                System.err.println("[live] FAIL: the dynamic linker opens $byName by name, so this run checks nothing")
                exitProcess(1)
            }
            println("[live] the dynamic linker does not know libdbus by name")
        }
        val lookup = SoLibFinder.open(SystemLibrary.DBUS, arena)
        if (lookup == null || !lookup.find("dbus_bus_get_private").isPresent) {
            System.err.println("[live] FAIL: libdbus did not open")
            exitProcess(1)
        }
        val expectedFrom = args.indexOf("--expect-from").takeIf { it >= 0 }?.let { args[it + 1] }
        if (expectedFrom != null) {
            val mapped = Files.readAllLines(Path.of("/proc/self/maps")).asSequence()
                .mapNotNull { Finder.mappedPath(it) }
                .filter { Finder.matches(it, SystemLibrary.DBUS.fileName) }
                .toSet()
            if (mapped.none { it.startsWith(expectedFrom) }) {
                System.err.println("[live] FAIL: libdbus opened from $mapped, not from under $expectedFrom")
                exitProcess(1)
            }
            println("[live] libdbus is the copy under $expectedFrom: $mapped")
        }
        println("[live] PASS: libdbus opened and has dbus_bus_get_private")
    }
    exitProcess(0)
}
