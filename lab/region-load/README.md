# Region load: one scripted load for Paper-family and Folia-family servers

A plugin (`RegionLoad.jar`) that joins scripted in-process players through the real packet pipeline (encode, compress, frame) of an
unmodified server and moves them in real time. Same players, places and paths as the replay harness (`LabReplay`) for the same seed.
Use it to compare region threading with a single-threaded build. Use the replay harness, not this, for small differences between two
single-threaded builds: this load is real time, so runs are not tick-for-tick the same.

## What it does

- 20 script steps per second of wall time for every player, whatever the server manages. A server that ticks late gets several steps in
  one tick, as with real clients. More than 40 steps behind (2 s): the rest is dropped and counted as `skipped`.
- Each player's steps run on that player's entity scheduler: on a Folia-family server the thread of the region that owns the player,
  on a Paper-family server the server thread. Chunks that are not loaded are never loaded from there; a player at the edge of the loaded
  world waits (`held`).
- Teleports: load the target chunk, read its height on the region that owns it, then `teleportAsync` from the region that owns the
  player. Both servers take the same path.
- Midnight, clear weather, time and weather stopped, view and simulation distance 10.

Differences from `LabReplay`: real time instead of a drained tick, `teleportAsync` instead of a blocking teleport, no pinned random
numbers, and a player in front of a cliff rises 8 blocks per step before moving on. The server refuses a move of over 10 blocks and sends the player back.

## Output of a run

- `ticks.csv`, one row per region tick that ended in the window (Paper: per server tick, region 0, world `all`): start and duration (ms),
  CPU time of the tick (ms), region id, world, players, entities, creatures (mobs, counted every 20 ticks), loaded chunks, thread, and
  the players in it. Folia gives a region a new id when it splits. Work done between ticks (chunk tasks) is not in the duration on
  either server; it does show in the ticks per second and in the CPU total.
- `players.csv`, one row per player per second, running totals. `x`,`z` show that the player really moves.
- `summary.txt`: ticks per second per player, CPU seconds of the process and per kind of thread, GC time, spawner block spawns. The last line is `DONE`,
  or `BAD` when a player was lost or the script failed. The report leaves such runs out.

## Commands (Linux, Java 25 runtime only)

Put `RegionLoad.jar` next to `run_load.sh`. The first run of a server jar downloads the Mojang jar, later runs reuse `unpacked/`.

    # single-threaded build; OVERLAY=1 needs root and avoids copying the world
    OVERLAY=1 HEAP=8G JVM="-XX:+AlwaysPreTouch -XX:+UseTransparentHugePages" ./run_load.sh next.jar /path/to/world runs/next-24-1 players=24 warm=180 secs=300 label=next
    # Folia, 2 region threads (its own default on 4 cores is 1), grid exponent 4 or 2
    OVERLAY=1 HEAP=8G THREADS=2 GRID=4 JVM="-XX:+AlwaysPreTouch -XX:+UseTransparentHugePages" ./run_load.sh folia.jar /path/to/world runs/folia-2t-g4-24-1 players=24 warm=180 secs=300 label=folia-2t-g4
    # report; -v adds a line per player and per region
    java -cp RegionLoad.jar lab.load.Report -v runs/*-24-*

`farm=true` builds a small zombie spawner farm (spawner, fall shaft, 81 hoppers, chest) and a hopper line in the air at 3008, 200, 3008,
puts player 0 next to it and adds `farm ...` lines to the summary.

Report columns: share of players with at least 19 ticks per second over the window; share of player time (5 s pieces) at that speed; median and
lowest player; tick time p50 and p95 of the median player and p95 of the worst; share of player ticks over 50 ms; CPU cores used; CPU
seconds; regions with players in a 5 s piece.

## Build

    java -Dpaperclip.patchonly=true -jar folia.jar     # in an empty folder; unpacks versions/ and libraries/
    JAVA_HOME=<jdk 25> ./build.sh <that folder>        # writes build/RegionLoad.jar

It is compiled against Folia and runs on both. Tested on Folia 78a3f62 and Paper 26.3 (`lab/next`).
