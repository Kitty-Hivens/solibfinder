# Changelog

All notable changes to solibfinder will be documented in this file.
The format is based on [Keep a Changelog](https://keepachangelog.com/en/1.0.0/).

## [Unreleased]

### Security
- A copy another process has mapped is opened only when the file belongs to
  root or to this user and nobody else may write to it, and only processes of
  this user are looked at. Opening a library runs its code, and a process
  running as root can read every user's memory maps, so it could have run a
  file another user put in place, where the name found nothing, as on NixOS.

### Fixed
- A path another process maps that does not exist here, as a Flatpak or
  container process's paths do, no longer counts as a refused copy, so it no
  longer turns "not found" into a warning about a copy built for another C
  library.
- Missing native access is logged as a warning that names
  `--enable-native-access=solibfinder`, instead of being reported as a library
  found nowhere.
- A property whose value is not a valid path is a warning like one naming a
  file that does not open, instead of an exception out of `open`. Once the
  property is set, the line that follows no longer advises setting it.
- A memory map holding a path that is not UTF-8 is still read, where it used
  to be skipped whole.

### Changed
- The jar declares `Automatic-Module-Name: solibfinder`, so renaming the jar
  does not change the module that `--enable-native-access` has to name.

## [0.1.1]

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
