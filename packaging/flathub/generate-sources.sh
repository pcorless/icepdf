#!/usr/bin/env bash
# Writes flatpak-sources.json: every jar, pom and plugin the Flathub source build needs, with its URL and
# sha512, for flatpak-builder to download into the offline repository before the build, which has no
# network. Run it again whenever a dependency or plugin changes.
#
#   packaging/flathub/generate-sources.sh [-a arch] [-r repository] [-o output]
#
#   -a  the architecture the entries are marked for (only-arches), default x86_64. JavaFX jars are
#       platform-specific, and Gradle resolves them for the machine it runs on, so run it on that
#       architecture.
#   -r  the offline repository's folder, as the manifest passes it in -PofflineRepo, default
#       offline-repository
#   -o  the output file, default flatpak-sources.json in the current folder
#
# Needs jq.
set -euo pipefail

arch=x86_64
repo=offline-repository
out=flatpak-sources.json
usage() { sed -n '6,14s/^# \{0,1\}//p' "$0"; exit "${1:-0}"; }
while getopts 'a:r:o:h' opt; do
    case $opt in
        a) arch=$OPTARG ;;
        r) repo=$OPTARG ;;
        o) out=$OPTARG ;;
        h) usage ;;
        *) usage 1 ;;
    esac
done

root=$(cd "$(dirname "$0")/../.." && pwd)
generated=$root/build/flatpak/generated
rm -rf "$generated"

# the generator cannot run with the configuration cache
(cd "$root" && ./gradlew flatpakGradleGenerator --no-configuration-cache \
    -PflatpakArch="$arch" -PflatpakRepo="$repo")

# one list per project; the projects share most entries
jq -s 'add | unique' "$generated"/*.json > "$out"
echo "$(jq length "$out") entries in $out"
