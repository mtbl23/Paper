#!/usr/bin/env bash
# build.sh <server dir>: compile RegionLoad.jar. <server dir> is where a Folia paperclip jar was unpacked with
# java -Dpaperclip.patchonly=true -jar folia.jar (it holds versions/ and libraries/). Needs JAVA_HOME = JDK 25.
set -euo pipefail
S=$(cd "$1" && pwd); cd "$(dirname "$0")"
: "${JAVA_HOME:?Set JAVA_HOME to a JDK 25 installation}"
cp=$(find "$S/versions" "$S/libraries" -name '*.jar' | paste -sd ':' -)
rm -rf build; mkdir -p build/classes
"$JAVA_HOME/bin/javac" --release 25 -nowarn -cp "$cp" -d build/classes src/lab/load/*.java
cp plugin.yml build/classes/
cp -R native/lib build/classes/native # prebuilt, see native/build.sh
printf 'paperweight-mappings-namespace: mojang\n' > build/manifest.txt
"$JAVA_HOME/bin/jar" --create --file build/RegionLoad.jar --manifest build/manifest.txt -C build/classes .
rm -rf build/classes build/manifest.txt; ls -l build/RegionLoad.jar
