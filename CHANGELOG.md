# Changelog

All notable changes to solibfinder will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

### Changed
- A library found nowhere is logged at info instead of as a warning, as it is
  the ordinary answer for an optional one, such as a sound server's client on a
  machine without that server. Copies that were found and refused, and a
  property that names a file that does not open, are still warnings. Where
  there is no `/proc`, as on macOS and Windows, the line no longer mentions the
  sources that do not exist there.

## [0.1.0]

The first release.

### Added
- `SoLibFinder.open`, which opens a system shared library by name and, where
  the dynamic linker does not find it, from the library's system property,
  `java.library.path`, `NIX_LD_LIBRARY_PATH` or the copy another process of
  the session has open.
- `SystemLibrary` with `DBUS`, `PULSE` and `PIPEWIRE`, whose properties are
  `dev.hivens.libdbus`, `dev.hivens.libpulse` and `dev.hivens.libpipewire`.
