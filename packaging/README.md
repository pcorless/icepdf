# Native installers

The JavaFX viewer as a native application, with its own Java runtime, so users don't need Java installed
(GH-147). The build is Gradle only; Maven doesn't build the installers.

| Task | Output | Builds on |
|---|---|---|
| `./gradlew :packaging:appImage` | `packaging/build/app-image/icepdf-viewer/`: run `bin/icepdf-viewer [file.pdf]` | any OS |
| `./gradlew :packaging:linuxDeb` | `packaging/build/dist/deb/icepdf-viewer_<version>_amd64.deb` | Linux, with `dpkg-deb` and `fakeroot` |
| `./gradlew :packaging:linuxRpm` | `packaging/build/dist/rpm/icepdf-viewer-<version>-1.x86_64.rpm` | Linux, with `rpmbuild` (Debian/Ubuntu: `sudo apt install rpm`) |

jpackage can't cross-build: each OS builds its own installers.

## How it's built

1. **`javafxJmods`** downloads Gluon's JavaFX jmods for this OS and architecture (`JAVAFX_VERSION` in
   `gradle.properties`) and checks them against the SHA-256 pinned in `build.gradle`. A new JavaFX version
   needs its checksums added there. The jmods, unlike the Maven jars, carry the native libraries and
   JavaFX's legal notices.
2. **`jlinkRuntime`** links a Java runtime (about 80 MB) from the packaging JDK's jmods and the JavaFX
   jmods. The packaging JDK is a Gradle toolchain, Java 21, and must be a full JDK with a `jmods` folder;
   the viewer itself stays compiled for Java 17. The module list in `build.gradle` is what jdeps finds,
   plus modules that are only reached at run time (charsets, locales). Re-check it when the dependencies
   change:
   ```
   ./gradlew :viewer:viewer-fx:launcherLibs
   jdeps --multi-release 17 --ignore-missing-deps --print-module-deps \
       --module-path viewer/viewer-fx/build/launcher/lib -m org.icepdf.fx
   ```
3. **`appImage`** runs jpackage on that runtime with the viewer jar and its jars (from
   `:viewer:viewer-fx:launcherLibs`, JavaFX left out) on the class path. icepdf's licence, NOTICE and the
   bundled libraries' licences go in `lib/legal`; the runtime's are in `lib/runtime/legal`. The JVM gets
   `-XX:MaxRAMPercentage=50` instead of a fixed `-Xmx`.
4. **`linuxDeb` / `linuxRpm`** package the app image, installed to `/opt/icepdf-viewer`.

## Linux package resources

`linux/jpackage/` overrides jpackage's templates by file name:

- `icepdf-viewer.desktop`: the menu entry. Unlike jpackage's own it passes the files to open (`%F`), and
  its `StartupWMClass` matches the viewer's window class, so the dock groups the window with its icon.
  There is no `--file-associations`: the entry's `MimeType` is enough for "Open With", and jpackage would
  also install a MIME definition of its own for `application/pdf`.
- `control` (deb): the libraries the runtime's native code links directly, each with its pre-t64 name as
  an alternative (`libgtk-3-0t64 | libgtk-3-0`). jpackage's own list comes from the build host, so a
  package built on Ubuntu 24.04 wouldn't install on 22.04 or Debian 12. Re-check it when the JDK or
  JavaFX changes:
  ```
  for f in $(find packaging/build/app-image -name '*.so') packaging/build/app-image/icepdf-viewer/bin/icepdf-viewer; do
      objdump -p "$f" | awk '/NEEDED/{print $2}'; done | sort -u
  ```
- `postinst` / `prerm` (deb): jpackage's scripts, plus the `/usr/bin/icepdf-viewer` link.

Still to do (see the plan): the rpm spec override for the `/usr/bin` link, AppImage, Windows, CI.

## Package metadata

- `PACKAGE_MAINTAINER` in `gradle.properties` is the deb's Maintainer address; jpackage writes the field as `icepdf <address>`.
- The version comes from `VERSION`, without any suffix: jpackage takes only numbers, so `8.1.0-SNAPSHOT`
  is packaged as `8.1.0`.
