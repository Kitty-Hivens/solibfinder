# solibfinder

Find and open a system shared library by its soname from the JVM, also where
`dlopen` by name finds nothing.

`SymbolLookup.libraryLookup("dbus-1")` asks the dynamic linker, which only
knows `LD_LIBRARY_PATH`, the binary's own run path and the system's library
cache. That covers every usual Linux distribution. It does not cover NixOS:
there is no system library directory, and the C library of a JDK from nixpkgs
reads no such cache. A plain jar, or a runtime made with `jlink`, then finds
no libdbus, though the desktop it runs on has it open.

solibfinder tries the name first, so nothing changes where that works. Only
when it fails does it look further, and it opens the first copy that loads.

Requires JDK 22 or later (`java.lang.foreign`).

## Install

```kotlin
dependencies {
    implementation("dev.hivens:solibfinder:0.1.1")
}
```

## Use

```kotlin
val lookup: SymbolLookup? = SoLibFinder.open(SystemLibrary.DBUS, arena)
```

```java
SymbolLookup lookup = SoLibFinder.open(SystemLibrary.DBUS, arena);
```

The library stays loaded for as long as `arena` is open. `null` means no copy
opened, because none was found or every one found was refused, which is
logged through SLF4J with what was tried and how to fix it.

`open` is restricted, like the `libraryLookup` it calls. On the class path
`--enable-native-access=ALL-UNNAMED` covers it. On the module path, grant it
to `solibfinder`, the module name its jar declares, as well as to your own
module. Without it `open` logs a warning naming the flag and returns `null`.

## Where it looks

1. The names in `SystemLibrary.names`, through the dynamic linker as usual.
2. The path in the library's system property, see below.
3. The directories in `java.library.path`. `System.loadLibrary` reads them and
   `libraryLookup` does not, and packagers often set them.
4. The directories in `NIX_LD_LIBRARY_PATH`, which NixOS sets where nix-ld is
   enabled.
5. The copy other processes of the same user have open, read from their
   `/proc/<pid>/maps`. On a desktop the library is nearly always open
   somewhere, and that copy is built for the system it runs on. Opening a
   library runs its code, so a copy is taken only when it belongs to root or
   to this user and nobody else may write to it. That matters for a process
   running as root, which can read every user's memory maps.

A copy the C library refuses, as one built for another glibc or with
dependencies the linker cannot find is, is skipped for the next one.

## Properties

One property per library, shared by every library that loads it, so setting
it once is enough. The value is the library's path.

| Library    | Property                 | File                   |
|------------|--------------------------|------------------------|
| libdbus    | `dev.hivens.libdbus`     | `libdbus-1.so.3`       |
| PulseAudio | `dev.hivens.libpulse`    | `libpulse.so.0`        |
| PipeWire   | `dev.hivens.libpipewire` | `libpipewire-0.3.so.0` |

```
java -Ddev.hivens.libdbus=/nix/store/...-dbus-1.16.4-lib/lib/libdbus-1.so.3 -jar app.jar
```

Other libraries are described with `SystemLibrary(fileName, names, property)`.

## Scope

Only libraries the system provides, loaded by soname. solibfinder ships no
native code and unpacks none. On macOS and Windows there is no `/proc` and no
`NIX_LD_LIBRARY_PATH`, so the names, the property and `java.library.path` are
all there is to it.

## License

Apache License 2.0.
