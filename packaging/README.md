# Native installers

The JavaFX viewer as a native application, with its own Java runtime, so users don't need Java installed
(GH-147). The build is Gradle only; Maven doesn't build the installers.

| Task | Output | Builds on |
|---|---|---|
| `./gradlew :packaging:appImage` | `packaging/build/app-image/icepdf-viewer/`: run `bin/icepdf-viewer [file.pdf]` | any OS |
| `./gradlew :packaging:linuxDeb` | `packaging/build/dist/deb/icepdf-viewer_<deb version>_amd64.deb` | Linux, with `dpkg-deb` |
| `./gradlew :packaging:linuxRpm` | `packaging/build/dist/rpm/icepdf-viewer-<version>-1.x86_64.rpm` | Linux, with `rpmbuild` (Debian/Ubuntu: `sudo apt install rpm`) |

jpackage can't cross-build: each OS builds its own installers.

## How it's built

1. **`javafxJmods`** downloads Gluon's JavaFX jmods for this OS and architecture (`JAVAFX_VERSION` in
   `gradle.properties`) and checks them against the SHA-256 pinned in `build.gradle`. A new JavaFX version
   needs its checksums added there. The jmods, unlike the Maven jars, carry the native libraries and
   JavaFX's legal notices.
2. **`jlinkRuntime`** links a Java runtime (about 71 MB) from the packaging JDK's jmods and the JavaFX
   jmods. The packaging JDK is a Gradle toolchain, Java 21, and must be a full JDK with a `jmods` folder;
   the viewer itself stays compiled for Java 17. The module list in `build.gradle` is what jdeps finds,
   plus modules that are only reached at run time (charsets, locales). The locale data is cut to the
   viewer's translations (`runtimeLocales`), which saves 9 MB; other locales format dates and numbers as
   English does. Re-check the modules when the dependencies change:
   ```
   ./gradlew :viewer:viewer-fx:launcherLibs
   jdeps --multi-release 17 --ignore-missing-deps --print-module-deps \
       --module-path viewer/viewer-fx/build/launcher/lib -m org.icepdf.fx
   ```
3. **`appImage`** runs jpackage on that runtime with the viewer jar and its jars (from
   `:viewer:viewer-fx:launcherLibs`, JavaFX left out) on the class path. icepdf's licence, NOTICE and the
   bundled libraries' licences go in `lib/legal`; the runtime's are in `lib/runtime/legal`. The JVM gets
   `-XX:MaxRAMPercentage=50` instead of a fixed `-Xmx`.
4. **`debRoot` / `linuxDeb`** lay out the deb's files and build it with `dpkg-deb`. jpackage's own deb
   isn't used: it installs the menu entry and any `/usr/bin` link from maintainer scripts, so dpkg doesn't
   know those files and a failed script leaves them behind. Here every file belongs to the package, and
   the system's desktop, icon and MIME triggers update their caches. The deb has no maintainer scripts.
5. **`linuxRpm`** is still jpackage's rpm, with the menu entry from `linux/jpackage/`. It gets tried and
   brought in line with the deb when CI builds it.

## The deb

```
/opt/icepdf-viewer/                                      the app image
/usr/bin/icepdf-viewer -> /opt/icepdf-viewer/bin/icepdf-viewer
/usr/share/applications/io.github.pcorless.icepdf.desktop
/usr/share/icons/hicolor/{16..256}/apps/io.github.pcorless.icepdf.png, scalable/.../io.github.pcorless.icepdf.svg
/usr/share/doc/icepdf-viewer/copyright
DEBIAN/control, DEBIAN/md5sums
```

- `linux/io.github.pcorless.icepdf.desktop` is the menu entry. Its name is the app ID that AppStream,
  Flathub and Snap use. It passes the files to open (`%F`), lists `application/pdf` for "Open With",
  and its `StartupWMClass` matches the viewer's window class, so the dock groups the window with its icon.
- `linux/deb/control`: `Installed-Size` is counted when the files are laid out. `Depends` lists the
  libraries the runtime's native code links directly, each with its pre-t64 name as an alternative
  (`libgtk-3-0t64 | libgtk-3-0`), so one package installs on Ubuntu 22.04 and 24.04 and on Debian 12.
  Re-check it when the JDK or JavaFX changes:
  ```
  for f in $(find packaging/build/app-image -name '*.so') packaging/build/app-image/icepdf-viewer/bin/icepdf-viewer; do
      objdump -p "$f" | awk '/NEEDED/{print $2}'; done | sort -u
  ```
- Modes are set to 755 for folders and programs and 644 for everything else, and files are owned by
  root, whatever the build's umask.

## Package metadata

- `PACKAGE_MAINTAINER` in `gradle.properties` is the deb's Maintainer address; jpackage writes the field as `icepdf <address>`.
- The app image's version is `VERSION` without its suffix, since jpackage takes only numbers.
- The deb's version: a release is `8.1.0-1`; a snapshot is `8.1.0~snapshot.<UTC yyyyMMddHHmm>-1`; a
  `RELEASE_TYPE` such as `rc1` gives `8.1.0~rc1-1`. The tilde sorts before the release, so apt upgrades
  a snapshot or release candidate to the release, and later snapshots sort after earlier ones.
