# Native installers

The JavaFX viewer as a native application, with its own Java runtime, so users don't need Java installed
(GH-147). The build is Gradle only; Maven doesn't build the installers.

| Task | Output | Builds on |
|---|---|---|
| `./gradlew :packaging:appImage` | `packaging/build/app-image/icepdf-viewer/`: run `bin/icepdf-viewer [file.pdf]` | any OS |
| `./gradlew :packaging:linuxDeb` | `packaging/build/dist/deb/icepdf-viewer_<deb version>_amd64.deb` | Linux, with `dpkg-deb` |
| `./gradlew :packaging:linuxRpm` | `packaging/build/dist/rpm/icepdf-viewer-<rpm version>-1.x86_64.rpm` | Linux, with `rpmbuild` (Debian/Ubuntu: `sudo apt install rpm`) |
| `./gradlew :packaging:appImageBundle` | `packaging/build/dist/appimage/icepdf-viewer-<VERSION>-x86_64.AppImage` | Linux |
| `./gradlew :packaging:linuxTarGz` | `packaging/build/dist/tar/icepdf-viewer-<VERSION>-linux-x64.tar.gz` | Linux |
| `./gradlew :packaging:linuxSnap` | `packaging/build/dist/snap/icepdf_<snap version>_amd64.snap` | Linux, with snapcraft (`sudo snap install snapcraft --classic`); LXD unless the host is Ubuntu 24.04 |
| `./gradlew :packaging:windowsMsi` | `packaging/build/dist/msi/icepdf-viewer-<VERSION>-windows-x64.msi` | Windows, with the WiX Toolset 3 |
| `./gradlew :packaging:windowsZip` | `packaging/build/dist/zip/icepdf-viewer-<VERSION>-windows-x64.zip` | Windows |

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
5. **`linuxRpm`** builds an rpm with the same files, taken from the deb's layout, from
   `linux/rpm/icepdf-viewer.spec`. Its requirements come from the native code's sonames
   (`libgtk-3.so.0()(64bit)`...), which resolve on any rpm distribution whatever its package names; the
   libraries the package carries itself are left out. The licence goes in `/usr/share/licenses/icepdf-viewer`.
6. **`appDir` / `appImageBundle`** put the app image in an AppDir, with `linux/appimage/AppRun`, the desktop
   entry and the icons, and pack it with appimagetool. appimagetool and the AppImage runtime are downloaded
   at pinned versions and checked against pinned SHA-256s. appimagetool is itself an AppImage, run with
   `APPIMAGE_EXTRACT_AND_RUN=1` so it needs no FUSE. It checks the AppStream metainfo against the desktop
   entry, with `appstreamcli` when that is on the PATH. The runtime's licences, and where its source is, go in
   `usr/share/doc/icepdf-viewer/appimage-runtime` (from `linux/appimage/licenses`).
   **`linuxTarGz`** packs the same app image as a tarball, for systems where an AppImage can't run.
7. **`snapProject` / `linuxSnap`** build the Snap Store package from `snap/snapcraft.yaml`. See [The snap](#the-snap).
8. **`windowsMsi` / `windowsZip`** (on Windows only):
   - The app image there is named `icepdf`, which the launcher, the Start menu entry and the install
     folder all take, and its icon is `windows/icepdf.ico`.
   - The MSI installs per user, without admin rights, with a Start menu entry (in an "icepdf" group), a
     desktop shortcut and .pdf under "Open with" (`windows/pdf-association.properties`).
   - Its upgrade UUID in `build.gradle` must never change: it's what makes a newer MSI replace the
     installed one.
   - The zip is the app image, to run without installing.

## Settings across upgrades

The viewer keeps its settings in files in `~/.icepdf/fx` (`%USERPROFILE%\.icepdf\fx` on Windows), and the
core's font list in `java.util.prefs` (`~/.java`, or the registry under `HKEY_CURRENT_USER`). No package
writes or removes them, so they outlive an upgrade and an uninstall, `apt purge` included; the snap keeps
its own (see [The snap](#the-snap)). CI checks it: the Linux install test purges the package and finds a
settings file still there, the snap job refreshes the snap and finds its folder carried over, and the
Windows job installs the MSI, upgrades it with a newer one (`-PinstallerAppVersion=8.1.999`), checks there
is one entry in Installed apps, and uninstalls it.

## Source builds without network

Builders that compile from source with no network access (Flathub, distributions) can build and install
the viewer with three switches, all off by default:

- **`-PofflineRepo=<folder>`**: every plugin and dependency comes from that Maven-layout folder, and the
  projects' own repositories are ignored (`settings.gradle`). Run with `--offline` too.
- **`-PsingleJdk`**: one JDK, the one running Gradle, instead of a toolchain each for Java 11, 17 and 21.
  Each module is compiled for its own version with `--release`. The JDK must be 21 or newer and have its
  `jmods` folder, which jlink needs.
- **`-PjavafxJmodsZip=<file>`**: Gluon's JavaFX jmods zip for the platform
  (`openjfx-<JAVAFX_VERSION>_linux-x64_bin-jmods.zip`), instead of downloading it. It's checked against
  the SHA-256 pinned in `build.gradle`.

**`:packaging:linuxInstall -PinstallPrefix=<prefix>`** then installs it, as `make install` would:

```
<prefix>/bin/icepdf-viewer                 a relative link to the launcher
<prefix>/lib/icepdf-viewer/                the app image: launcher, app jars, jlinked runtime
<prefix>/share/applications/io.github.pcorless.icepdf.desktop
<prefix>/share/metainfo/io.github.pcorless.icepdf.metainfo.xml
<prefix>/share/icons/hicolor/*/apps/io.github.pcorless.icepdf.{png,svg}
<prefix>/share/licenses/icepdf-viewer/LICENSE
```

Without `-PinstallPrefix` it installs into `packaging/build/install-root`. Other files already in the
prefix are left alone. For example, with the Gradle 9.4 distribution on the `PATH` and a JDK 21 as
`JAVA_HOME`:

```
gradle --offline -PofflineRepo=$PWD/maven -PsingleJdk \
    -PjavafxJmodsZip=$PWD/openjfx-22.0.2_linux-x64_bin-jmods.zip \
    :packaging:linuxInstall -PinstallPrefix=/app
```

The offline folder needs only what that task resolves: the build's plugins and the viewer's runtime
dependencies, not the tests', examples' or QA tools'. **`packaging/flathub/generate-sources.sh`** lists
them for flatpak-builder: it runs the
[flatpak-gradle-generator](https://github.com/jwharm/flatpak-gradle-generator) plugin in the projects
that build compiles (the root `build.gradle` names them) and merges their lists into one
`flatpak-sources.json`, with each file's URL, sha512 and place in the folder. `-a` sets the architecture
the entries are marked for (default x86_64), `-r` the folder (default `offline-repository`, the same
value the manifest passes in `-PofflineRepo`) and `-o` the output file. JavaFX's jars are
platform-specific, so run it on the architecture it's for. Run it again when a dependency or plugin
changes.

## CI

`.github/workflows/installers.yml` builds everything on GitHub's hosted runners, which are free for a
public repository:

- **Linux job** (ubuntu-22.04): deb, rpm, AppImage, tarball, and the deb's and rpm's metadata in the log.
- **Install test:** installs the deb on Ubuntu 22.04 and 24.04 and Debian 12, and the rpm on Fedora and
  openSUSE Leap 16.0, in clean containers. It checks the link, menu entry and icon, that every library the
  native code needs resolves (`ldd`), and that removing the package leaves nothing behind.
- **Snap job** (ubuntu-24.04, core24's release, so snapcraft builds on the host without LXD): builds the
  snap, installs it with `--dangerous`, starts it under Xvfb (it must still be running after 30 s) and
  logs any AppArmor denials.
- **Windows job** (windows-2022, which has WiX 3): MSI, zip, and the argument-handling tests, which have
  Windows-only cases.
- **Snap publish job:** uploads the snap to the Snap Store with the `SNAPCRAFT_STORE_CREDENTIALS` secret.
  A release tag goes to `candidate`, to promote to `stable` by hand once tried (`snapcraft promote`, or the
  dashboard's Releases page); a release candidate's tag (grade `devel`) to `beta`; a manual run with the
  *snap-edge* box ticked to `edge`. Never from a pull request. The secret comes from
  `snapcraft export-login --snaps=icepdf --acls package_access,package_push,package_update,package_release -`,
  and expires: renew it when the job fails to log in.
- **Triggers:** a `v*` tag, a pull request touching the packaging, or a manual run.
- **On a tag**, the `release` job attaches the installers and a `SHA256SUMS` to that tag's GitHub release,
  creating a draft release if there's none yet. Otherwise the installers are the run's artifacts.

## What the packages carry from others

| What | Licence | Where |
|---|---|---|
| OpenJDK runtime (Temurin 21, jlinked) | GPLv2 with the Classpath Exception | every package; notices in `lib/runtime/legal` |
| OpenJFX (Gluon jmods) | GPLv2 with the Classpath Exception | every package; notices in `lib/runtime/legal/javafx.*` |
| AppImage runtime (type2-runtime 20251108, unmodified) | MIT; statically links libfuse 3.15.0 (LGPL-2.1), squashfuse, zstd, zlib, mimalloc, musl | the AppImage's first bytes; licences and source in `usr/share/doc/icepdf-viewer/appimage-runtime` |
| appimagetool, WiX, jpackage | build tools only, not shipped | |

## The deb

```
/opt/icepdf-viewer/                                      the app image
/usr/bin/icepdf-viewer -> /opt/icepdf-viewer/bin/icepdf-viewer
/usr/share/applications/io.github.pcorless.icepdf.desktop
/usr/share/icons/hicolor/{16..256}/apps/io.github.pcorless.icepdf.png, scalable/.../io.github.pcorless.icepdf.svg
/usr/share/metainfo/io.github.pcorless.icepdf.metainfo.xml
/usr/share/doc/icepdf-viewer/copyright
DEBIAN/control, DEBIAN/md5sums
```

- `linux/io.github.pcorless.icepdf.desktop` is the menu entry. Its name is the app ID that AppStream,
  Flathub and Snap use. It passes the files to open (`%F`), lists `application/pdf` for "Open With",
  and its `StartupWMClass` matches the viewer's window class, so the dock groups the window with its icon.
- `linux/io.github.pcorless.icepdf.metainfo.xml` is the AppStream metainfo: the name, description,
  screenshots (from the site, `docs/assets/img`) and releases that GNOME Software, KDE Discover, the Snap
  Store and Flathub show. The deb, rpm and AppImage install it to `/usr/share/metainfo`. On release day add
  a `<release>`, then check it: `appstreamcli validate packaging/linux/io.github.pcorless.icepdf.metainfo.xml`.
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

## The snap

The snap is named `icepdf` (the command is `icepdf`). It is a strict snap on core24, with the deb's files
dumped in as they are:

- **The gnome extension** brings GTK 3, fonts, themes and the `desktop`, `wayland`, `x11` and `opengl`
  plugs from the `gnome-46-2404` snap. The snap stages only what neither has: `libgl1`, `libx11-6`,
  `libxext6`, `libxxf86vm1`. Re-check when the JDK or JavaFX changes (any `NEEDED` library of the app image
  not found in `/snap/core24/current` or `/snap/gnome-46-2404/current`).
- **Plugs:** `home`, `removable-media`, `network` (HTTP loading) and `cups` (printing), all connected
  automatically. JavaFX's file chooser is GTK's own dialog, not the desktop portal's, so the viewer reaches
  files in the home folder (not its dot-folders) and under `/media` and `/mnt`, and nowhere else.
- **Settings:** Java takes `user.home` from the passwd entry, the real home, where a strict snap can't make
  dot-folders. `JAVA_TOOL_OPTIONS` points the viewer's folder (`org.icepdf.fx.viewer.home`) and
  `java.util.prefs` at `$SNAP_USER_COMMON` (`~/snap/icepdf/common`): one folder for every revision, so a
  refresh doesn't copy them and `snap revert` doesn't roll them back. `snap remove` deletes them, after
  snapd saves a snapshot. The snap doesn't share settings with a deb install.
- **Store listing:** the title, summary and description are in `snapcraft.yaml`, which wins over the
  metainfo, so the Snap Store's text can differ from Flathub's. The icon comes from the metainfo (`adopt-info`). The desktop entry is
  rewritten to run `icepdf` and to name the icon inside the snap.
- **Version and grade:** the deb's version without `-1`. Snapshots and release candidates are `devel`, which
  the store only allows in the beta and edge channels; releases are `stable`.

To try a build: `sudo snap install --dangerous packaging/build/dist/snap/icepdf_*.snap`, then `icepdf`.

Publishing (not automated yet): register the name once (`snapcraft register icepdf`, with an Ubuntu One
account), then `snapcraft upload --release=edge <snap>`. For CI, export a store credential
(`snapcraft export-login`) into the repository secret `SNAPCRAFT_STORE_CREDENTIALS`.

## Package metadata

- `PACKAGE_MAINTAINER` in `gradle.properties` is the deb's Maintainer address; jpackage writes the field as `icepdf <address>`.
- The app image's version is `VERSION` without its suffix, since jpackage takes only numbers.
- The deb's and rpm's version (the rpm's Release is the `-1`): a release is `8.1.0-1`; a snapshot is `8.1.0~snapshot.<UTC yyyyMMddHHmm>-1`; a
  `RELEASE_TYPE` such as `rc1` gives `8.1.0~rc1-1`. The tilde sorts before the release, so apt upgrades
  a snapshot or release candidate to the release, and later snapshots sort after earlier ones.
