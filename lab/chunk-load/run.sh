#!/bin/sh
# Lab only. In-process players load and generate chunks through the normal chunk system; for profiling the chunk worker.
# With -Dchunkload.hash=<file> there are no players: saved chunks are read, hashed, saved and read again, see LoadHash. Compare the
# files of two servers on copies of one world.
# usage: run.sh <paperclip jar> <work dir (its world is kept)> <log file> [extra JVM flags...]
set -eu
jar=$(cd "$(dirname "$1")" && pwd)/$(basename "$1"); work=$2; log=$3; shift 3
here=$(cd "$(dirname "$0")" && pwd)
: "${JAVA_HOME:?set JAVA_HOME to a JDK 25}"
mkdir -p "$work/plugins"
work=$(cd "$work" && pwd)
case $log in /*) ;; *) log=$PWD/$log ;; esac
cd "$work"
"$JAVA_HOME/bin/java" -Dpaperclip.patchonly=true -jar "$jar" >/dev/null
cp=$(find libraries versions -name '*.jar' | tr '\n' ':')
rm -rf classes && mkdir classes
"$JAVA_HOME/bin/javac" -nowarn -proc:none -d classes -cp "$cp" "$here"/src/lab/chunkload/*.java "$here"/../worldgen-hash/src/lab/genhash/Hashes.java
"$JAVA_HOME/bin/jar" cf plugins/chunkload.jar -C classes . -C "$here/src" paper-plugin.yml
echo 'eula=true' > eula.txt
cat > server.properties <<P
server-ip=127.0.0.1
server-port=${CHUNKLOAD_PORT:-25881}
online-mode=false
level-seed=${CHUNKLOAD_SEED:-4242}
level-name=world
view-distance=10
simulation-distance=10
max-players=100
P
exec perl -e 'alarm shift; exec @ARGV' "${CHUNKLOAD_LIMIT:-900}" \
    "$JAVA_HOME/bin/java" -Xms2G -Xmx4G "$@" -jar "$jar" --nogui > "$log" 2>&1 < /dev/null
