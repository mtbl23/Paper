#!/bin/sh
# Lab only. Generates the fixed chunk set headless and writes one hash line per chunk.
# usage: run.sh <paperclip jar> <work dir> <output file> [extra JVM flags...]
# Compare two outputs with cmp or diff: they must be identical.
set -eu
jar=$(cd "$(dirname "$1")" && pwd)/$(basename "$1"); work=$2; out=$3; shift 3
here=$(cd "$(dirname "$0")" && pwd)
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
mkdir -p "$work/plugins"
work=$(cd "$work" && pwd)
case $out in /*) ;; *) out=$PWD/$out ;; esac
cd "$work"
# let paperclip unpack the server and its libraries, then compile the plugin against them
"$JAVA_HOME/bin/java" -Dpaperclip.patchonly=true -jar "$jar" >/dev/null
cp=$(find libraries versions -name '*.jar' | tr '\n' ':')
rm -rf classes && mkdir classes
"$JAVA_HOME/bin/javac" -nowarn -proc:none -d classes -cp "$cp" "$here"/src/lab/genhash/*.java
"$JAVA_HOME/bin/jar" cf plugins/genhash.jar -C classes . -C "$here/src" paper-plugin.yml
rm -rf world gen_* 
echo 'eula=true' > eula.txt
cat > server.properties <<P
server-ip=127.0.0.1
server-port=${GENHASH_PORT:-25871}
online-mode=false
level-type=minecraft\:flat
level-name=world
P
exec perl -e 'alarm shift; exec @ARGV' "${GENHASH_LIMIT:-1500}" \
    "$JAVA_HOME/bin/java" -Xms2G -Xmx3G -Dgenhash.out="$out" "$@" -jar "$jar" --nogui
