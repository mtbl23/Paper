#!/usr/bin/env bash
# One real-time run on a throwaway copy of a world. Linux (or macOS for small tests), Java 25 runtime only.
# run_load.sh <server.jar> <world dir> <run dir> [load properties: players=24 warm=120 secs=180 seed=1 slots=0.3.6.8.9 farm=true label=folia-2t ...]
# env: JAVA (java), HEAP (8G), JVM (extra flags), THREADS (region threads, Folia family only, default 2), GRID (grid exponent, default 4),
#      KEEP (move the world here after the run; it must not exist; not with OVERLAY),
#      CONFIG (a file to put into config/, Leaf needs its leaf-loader.yml), YML (more lines for config/paper-global.yml), PORT (25871), LIMIT (seconds before the server is killed, default warm + secs + 900), OVERLAY=1 (root on Linux: overlay mount instead of a copy)
set -euo pipefail
JAR=$(realpath "$1"); WORLD=$(realpath "$2"); mkdir -p "$3"; RUN=$(realpath "$3"); shift 3
HERE=$(cd "$(dirname "$0")" && pwd); PLUGIN=${PLUGIN:-$HERE/RegionLoad.jar}; [ -f "$PLUGIN" ] || PLUGIN=$HERE/build/RegionLoad.jar
[ -f "$PLUGIN" ] && [ -f "$WORLD/level.dat" ] || { echo "RegionLoad.jar or level.dat not found" >&2; exit 2; }
[ -e "$RUN/server" ] && { echo "$RUN/server exists, use a new run dir" >&2; exit 2; }
warm=120; secs=180; props=()
for p in "$@"; do props+=("-Dload.$p"); case $p in warm=*) warm=${p#*=};; secs=*) secs=${p#*=};; esac; done
S=$RUN/server; mkdir -p "$S/plugins" "$S/config"
[ -n "${KEEP:-}" ] && { [ -z "${OVERLAY:-}" ] && [ ! -e "$KEEP" ] || { echo "KEEP: must not exist, and not with OVERLAY" >&2; exit 2; }; }
cleanup() { [ -n "${OVERLAY:-}" ] && { umount "$S/world" || umount -l "$S/world"; }; rm -rf "$S"; [ -n "${OVERLAY:-}" ] && rm -rf "$RUN/upper" "$RUN/work"; true; }
if [ -n "${OVERLAY:-}" ]; then
  mkdir -p "$RUN/upper" "$RUN/work" "$S/world"; mount -t overlay overlay -o "lowerdir=$WORLD,upperdir=$RUN/upper,workdir=$RUN/work" "$S/world"
elif [ "$(uname)" = Darwin ]; then cp -Rc "$WORLD" "$S/world"
else cp -a --reflink=auto "$WORLD" "$S/world"; fi
trap cleanup EXIT
rm -f "$S/world/session.lock"
cp "$PLUGIN" "$S/plugins/"
echo "eula=true" > "$S/eula.txt"
[ -n "${CONFIG:-}" ] && cp "$CONFIG" "$S/config/"
cat > "$S/server.properties" <<P
server-ip=127.0.0.1
server-port=${PORT:-25871}
online-mode=false
allow-flight=true
difficulty=easy
max-players=1000
view-distance=10
simulation-distance=10
spawn-protection=0
pause-when-empty-seconds=-1
level-name=world
P
cat > "$S/config/paper-global.yml" <<P
threaded-regions:
  threads: ${THREADS:-2}
  grid-exponent: ${GRID:-4}
${YML:-}
P
# spigot.yml and bukkit.yml stay at each server's defaults, which are the same file in both families
echo "$JAR world=$WORLD THREADS=${THREADS:-2} GRID=${GRID:-4} HEAP=${HEAP:-8G} JVM=${JVM:-} $*" > "$RUN/cmd.txt"
# paperclip unpacks the server into versions/ and libraries/; share one copy per jar so that a run does not start with a download
U=${UNPACKED:-$HERE/unpacked}/$(basename "$JAR" .jar); mkdir -p "$U"; ln -s "$U/versions" "$S/versions"; ln -s "$U/libraries" "$S/libraries"; ln -s "$U/cache" "$S/cache"; mkdir -p "$U/versions" "$U/libraries" "$U/cache"
cd "$S"
"${JAVA:-java}" -Xms${HEAP:-8G} -Xmx${HEAP:-8G} ${JVM:-} --enable-native-access=ALL-UNNAMED -Dload.out="$RUN" "${props[@]}" \
  -Dcom.mojang.eula.agree=true -Dpaper.disableStartupVersionCheck=true -jar "$JAR" --nogui > "$RUN/console.log" 2>&1 < /dev/null &
pid=$!
end=$(( $(date +%s) + ${LIMIT:-$((warm + secs + 900))} ))
while kill -0 $pid 2>/dev/null; do [ "$(date +%s)" -gt $end ] && { echo "time limit, killing $pid"; kill -KILL $pid; }; sleep 1; done
wait $pid || true
grep -q '^DONE' "$RUN/summary.txt" 2>/dev/null && { [ -z "${KEEP:-}" ] || mv "$S/world" "$KEEP"; } && echo "ok $RUN" || { echo "FAILED $RUN"; tail -30 "$RUN/console.log"; exit 1; }
