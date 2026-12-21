package dev.hivens.solibfinder

/**
 * A shared library the system provides, and how to find it.
 *
 * @property fileName The file to look for when the library is not found by
 *   name, as its soname, such as `libdbus-1.so.3`. A file whose name goes on
 *   from there with a dot, such as `libdbus-1.so.3.38.3`, counts as well.
 * @property names What the dynamic linker is asked for first, in order, as
 *   `SymbolLookup.libraryLookup` takes them. On most systems the first of
 *   these already works, and nothing else is tried.
 * @property property The system property a user or packager sets to the
 *   library's path when nothing else finds it. Every library that loads the
 *   same system library uses the same property, so setting it once is enough.
 */
public class SystemLibrary(
    public val fileName: String,
    public val names: List<String>,
    public val property: String,
) {
    init {
        require(fileName.isNotBlank()) { "fileName must not be blank" }
        require('/' !in fileName) { "fileName is a file name, not a path" }
        require(names.isNotEmpty() && names.none { it.isBlank() }) { "names must not be empty or blank" }
        require(property.isNotBlank()) { "property must not be blank" }
    }

    override fun toString(): String = fileName

    public companion object {
        /** libdbus, the reference D-Bus client library. */
        @JvmField
        public val DBUS: SystemLibrary =
            SystemLibrary("libdbus-1.so.3", listOf("dbus-1", "dbus-1.so.3", "libdbus-1.so.3"), "dev.hivens.libdbus")

        /** The PulseAudio client library, also what PipeWire's PulseAudio server is spoken to with. */
        @JvmField
        public val PULSE: SystemLibrary =
            SystemLibrary("libpulse.so.0", listOf("libpulse.so.0", "libpulse.so", "libpulse.0.dylib"), "dev.hivens.libpulse")

        /** The PipeWire client library. */
        @JvmField
        public val PIPEWIRE: SystemLibrary =
            SystemLibrary("libpipewire-0.3.so.0", listOf("libpipewire-0.3.so.0", "libpipewire-0.3.so"), "dev.hivens.libpipewire")
    }
}
