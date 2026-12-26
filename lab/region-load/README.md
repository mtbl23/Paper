# Region load: one scripted load for Paper-family and Folia-family servers

A plugin (`RegionLoad.jar`) that joins scripted players through the real packet pipeline (encode, compress, frame) and a loopback TCP
connection of an unmodified server and moves them in real time. Same players, places and paths as the replay harness (`LabReplay`) for the same seed.
Use it to compare region threading with a single-threaded build. Use the replay harness, not this, for small differences between two
single-threaded builds: this load is real time, so runs are not tick-for-tick the same.

## What it does

- 20 script steps per second of wall time for every player, whatever the server manages. A server that ticks late gets several steps in
  one tick, as with real clients. No step is ever dropped. A player that could not move (terrain not loaded, teleport under way, slow
  ticks) catches up at no more than twice the normal speed, and the seconds it is still behind are reported (`behind`).
- Each player's steps run on that player's entity scheduler: on a Folia-family server the thread of the region that owns the player,
  on a Paper-family server the server thread. Chunks that are not loaded are never loaded from there; a player at the edge of the loaded
  world waits (`held_ticks`). The driver asks the same question as the server: every chunk within 3 blocks of the move must be loaded.
  Folia always refuses other moves, Paper by default does not, so the driver waits on both.
- A move that the server refuses is not counted: the script stays where the player really is and tries again a little higher.
- Teleports: load the 3x3 chunks at the target (urgent, as the servers' own teleports do), read its height on the region that owns it, then `teleportAsync` from the region that owns the
  player. Both servers take the same path.
- Midnight, clear weather, time and weather stopped, view and simulation distance 10.

Differences from `LabReplay`: real time instead of a drained tick, `teleportAsync` instead of a blocking teleport, no pinned random
numbers, and a player in front of a cliff rises 8 blocks per step before moving on. The server refuses a move of over 10 blocks and sends the player back.

## Connections

Every player has a TCP connection over 127.0.0.1, on the server's own event loops with its own socket options. One thread
(`load-clients`) reads all of them, answers keep-alives, teleports and chunk batches, and throws the rest away; its CPU time is
reported apart. Nothing of the driver sits in the server's pipeline except an inbound handler: a handler that sees outgoing packets
switches off shared packet encoding in our builds. A flight recording does that too. `packets` counts frames. No encryption unless asked for, see below. What players send goes
straight to the server's handlers, not over the socket. `wire=local` brings back the in-process connections used until 2026-12-24. Do
not use it for crowds: its clients share the server's network threads and have no flow control, so with 200 players in one place their
inboxes filled the heap, and it doubles the network CPU.

`summary.txt` has `send_delay_ms_*` (once per second and player, how long a new task waits behind the packets already queued for that
player's network thread) and `unsent_mb_max` (the most that all players together had waiting for their sockets).

## Encryption and checks of the stream

- `encrypt=real`: `Connection.setEncryptionKey` with a key per player at the moment the server does it, before compression is switched on. That is the
  cipher of an online-mode server, on every jar. The clients decrypt before they read. `native/cfb8_decrypt.c` does that with the AES instructions, many
  bytes of a stream at once. Of a frame longer than 1 KB only the start and the last 16 bytes are decrypted, because that is all the client looks at.
  Linux and Macs, x86_64 (not Macs) and arm64; without the instructions the run fails. What players
  send does not go over the socket, so it is not encrypted, and the server's decryption is not part of the load.
- `encrypt=true`: Velocity's cipher runs on a copy that is thrown away, the clients get plain bytes (`PaidCipher`). It never uses the server's own batching.
- `verify=true`: every client unpacks and decodes each frame with the server's codecs, to the last byte, so it also decrypts everything.
  `chunks.csv` has a hash of each chunk (blocks, biomes, heightmaps, light; not block entities, which count down) to compare runs. Terrain that
  changes while it is loaded differs between any two runs, so compare with a pair of equal runs as well. Not for measurements: the clients need
  much more time. `verify.dump=<folder>` keeps the first chunk packets.
- `churn=<s>`: every so many seconds one player is kicked and joins again. The summary counts those whose last packet was the reason of the kick.

`summary.txt` has `encrypt ...` (which cipher the server used; for our batching also calls, streams and bytes since the start) and
`client_decryption encrypted_mb .. decrypted_mb .. seconds ..`, which is part of the CPU time of `load-clients`.

`native/build.sh` builds the libraries in `native/lib` in Docker, `native/build.sh check` builds them again and compares the bytes.

## Output of a run

- `ticks.csv`, one row per region tick that ended in the window (Paper: per server tick, region 0, world `all`): start and duration (ms),
  CPU time of the tick (ms), region id, world, players, entities, creatures (mobs), loaded chunks, how many of these
  entities, creatures and chunks tick, thread, and the players in it. Creatures and ticking entities are counted every 20 ticks. An
  entity ticks when its chunk is within simulation distance; the activation range can still make its tick a short one. Folia gives a region a new id when it splits. Work done between ticks (chunk tasks) is not in the duration on
  either server; it does show in the ticks per second and in the CPU total.
- `players.csv`, one row per player per second, running totals. `x`,`z` show that the player really moves.
- `summary.txt`: ticks per second, distance, seconds behind and refused moves per player, chunks loaded and generated per second, CPU seconds of the process and per kind of thread, GC time, spawner block spawns. The last line is `DONE`,
  or `BAD` when a player was lost or the script failed. The report leaves such runs out.

## Commands (Linux, Java 25 runtime only)

Put `RegionLoad.jar` next to `run_load.sh`. The first run of a server jar downloads the Mojang jar, later runs reuse `unpacked/`.

    # single-threaded build; OVERLAY=1 needs root and avoids copying the world
    OVERLAY=1 HEAP=8G JVM="-XX:+AlwaysPreTouch -XX:+UseTransparentHugePages" ./run_load.sh next.jar /path/to/world runs/next-24-1 players=24 warm=180 secs=300 label=next
    # Folia, 2 region threads (its own default on 4 cores is 1), grid exponent 4 or 2
    OVERLAY=1 HEAP=8G THREADS=2 GRID=4 JVM="-XX:+AlwaysPreTouch -XX:+UseTransparentHugePages" ./run_load.sh folia.jar /path/to/world runs/folia-2t-g4-24-1 players=24 warm=180 secs=300 label=folia-2t-g4
    # report; -v adds a line per player and per region
    java -cp RegionLoad.jar lab.load.Report -v runs/*-24-*

`locatorbar=false` switches the game rule LOCATOR_BAR off in the overworld, so that players are not told where the others are.

`farm=true` builds a small zombie spawner farm (spawner, fall shaft, 81 hoppers, chest) and a hopper line in the air at 3008, 200, 3008,
puts player 0 next to it and adds `farm ...` lines to the summary.

Report columns: share of players with at least 19 ticks per second over the window; share of player time (5 s pieces) at that speed; median and
lowest player; tick time p50 and p95 of the median player and p95 of the worst; share of player ticks over 50 ms; CPU cores used; CPU
seconds; regions with players in a 5 s piece.

A second table shows the work done, so that a server cannot look fast by doing less: blocks per second of the explorers (5.6 when on
time), seconds behind the script at the end, teleports per player and how long one took, chunks loaded and generated per second, and
entity, creature and chunk ticks per second summed over all regions. Compare tick times only when explorer distance and chunk
ticks both agree. `behind` says how much a server could not keep up. Explorers can also be on time while the terrain around them is
still filling in: then `chunk_t/s` is lower, and that server's ticks look cheap because they had less to do. When the chunk worker
threads are at 100% (`thread_cpu_seconds`, `Paper Common Worker`), use a world where the paths are already generated. A server at fewer ticks per second also has fewer entity ticks per second.

## Build

    java -Dpaperclip.patchonly=true -jar folia.jar     # in an empty folder; unpacks versions/ and libraries/
    JAVA_HOME=<jdk 25> ./build.sh <that folder>        # writes build/RegionLoad.jar

It is compiled against Folia and runs on both. Tested on Folia 78a3f62 and Paper 26.3 (`lab/next`).

## Pre-explored world

`KEEP=<new world dir> ./run_load.sh <jar> <world> <run dir> players=96 pregen=320` joins no players: it generates every chunk that the
scripted players come near in 320 seconds and keeps the world. A later run on that world with the same seed, at most that many players and
at most that long (join + warm + secs) loads chunks and generates almost none.

`crowd=<0-8>` puts every player at one machine area, `crowd=0.2.6` deals them out over several (these three are over 1,000 blocks apart).
