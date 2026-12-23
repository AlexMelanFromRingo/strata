# Strata guide

[Українською](guide.uk.md) · [По-русски](guide.ru.md) · [Back to the overview](../README.md)

- [Requirements](#requirements)
- [Installation](#installation)
- [Modes](#modes)
- [Recompression](#recompression)
- [Mode B: the Java agent](#mode-b-the-java-agent)
- [Settings](#settings)
- [Commands](#commands)
- [The command-line tool](#the-command-line-tool)
- [Dictionaries and models](#dictionaries-and-models)
- [World protection](#world-protection)
- [Which Paper builds work](#which-paper-builds-work)
- [Damaged data](#damaged-data)
- [Third-party tools](#third-party-tools)
- [Power loss and `sync-chunk-writes`](#power-loss-and-sync-chunk-writes)
- [Load on the server](#load-on-the-server)
- [Known limits](#known-limits)
- [Building from source](#building-from-source)

Strata covers all three kinds of storage, `region/`, `entities/` and `poi/`, in every dimension.

## Requirements

- Paper **26.1.2** or **26.3** (see [which builds work](#which-paper-builds-work)).
- Java 25, the same as Paper 26.x itself.
- A platform for which zstd-jni ships a native library: Linux, Windows and macOS on x86-64 and arm64, and some others.

## Installation

1. Stop the server and back up the world.
2. Put `strata-0.1.0.jar` into `plugins/`.
3. Start the server. No JVM flags are needed: the main way of hooking into Paper (mode A) works as an ordinary plugin.
   If you can change the start command, [mode B](#mode-b-the-java-agent) protects the world on disk without any gaps.

The first start creates `plugins/Strata/config.yml` with the default settings: mode `LAZY` for all worlds. From then on
all new and changed chunks go to `r.<x>.<z>.strata` files next to the `.mca` files, and chunks that Strata does not have
yet are read from the old `.mca`. When Strata has every chunk of a region, it deletes the region's `.mca`. To convert a
whole world at once, use [`strata-cli convert`](#the-command-line-tool) while the server is stopped.

## Modes

The key `mode` in `config.yml` sets the mode:

| Mode | What it does |
|---|---|
| `LAZY` (default) | Everything the server writes goes to Strata. A chunk that Strata does not have is read from the `.mca`. A deleted chunk is recorded as deleted for as long as the `.mca` still has a copy. The `.mca` is deleted once Strata has all its chunks. An existing world moves to Strata gradually, without downtime. |
| `STRATA_ONLY` | For worlds that `strata-cli convert` has converted completely: only Strata is written and read. If a region still has an `.mca` (the conversion was not finished, a file was restored from a backup, the server once ran without Strata), that region is served as in `LAZY`, and one warning per region advises you to run `strata-cli convert`. To really give up the data in the `.mca` files, delete them yourself. |
| `OFF` | Strata does nothing and worlds are stored as usual. If a world already has Strata data, the server stops: without Strata its chunks would be generated anew. Turn the world back into `.mca` first (`strata-cli export`). |

## Recompression

Chunks are stored in two forms:

- **fast**: zstd with a dictionary. The server writes every chunk this way.
- **dense**: a codec made for chunks that predicts blocks, light and height maps with a model. It is three to
  four times smaller, takes about 10 ms to encode and about 2 ms to decode.

A background thread turns *cold* chunks, those nobody has changed for `cold-after`, from fast into dense. It starts one
minute after the server, goes through the region files one by one and rests for ten minutes after each round. It takes
at most `cpu-percent` of one core and pauses while the average tick is longer than `max-mspt`. On a machine with 12
threads tick times with and without it did not differ measurably; a host with one or two cores has not been measured.

- Each chunk is decoded again and compared before it replaces the old form. The old one stays in the file until the
  file is compacted, so a crash at any moment leaves one of the two intact.
- If the server saves the chunk in the meantime, the server's version always wins.
- A chunk that changes again is simply written in the fast form.
- Chunks that the codec cannot represent, or that would not get smaller, stay in the fast form.
- Files shrink when they are compacted, right after their cold chunks have been converted.
- The thread leaves the server room on the disk: it pauses while less than 1 GiB plus twice the size of the next region
  file is free, and rests for a while if a write fails.
- A chunk that the server failed to read is left alone, so that its data can still go into
  [quarantine](#damaged-data).

With `convert-mca: true` the thread also moves chunks from old `.mca` files into Strata without waiting for the server to
save them. This is off by default because it touches every region of the world. An `.mca` with a damaged header is not
converted this way and is never deleted; `strata-cli convert` handles it.

To do all this at once on a stopped server: `strata-cli recompress <world>`, or `strata-cli convert <world> --dense`
for a world that is still in `.mca` files.

`/strata status` shows what the thread is doing and how much it has saved so far.

## Mode B: the Java agent

The same jar also works as a Java agent. File format, settings and commands stay the same; only the way Strata hooks
into Paper differs. To turn mode B on, add `-javaagent` with the path of the plugin's jar to the start command,
**before** `-jar`:

```
java -javaagent:plugins/strata-0.1.0.jar -jar paper.jar nogui
```

You do not need a second jar, and this one stays in `plugins/`. The startup log and the first line of `/strata status`
say which mode is active: `Paper integration: mode B (Strata agent)`. To go back to mode A, remove the flag; the worlds
need no change.

When it is worth it:

- **A newer Java.** Mode A replaces a `final` field of Paper through reflection. Java 26 warns about this in the console
  and forbids it with `--illegal-final-field-mutation=deny`; a later version will forbid it by default. Strata in mode A
  then stops the server before any world is loaded and recommends mode B. The agent removes `final` while the class is
  being loaded, so the ban does not affect it.
- **A server that may be killed at any moment** (`kill -9`, power loss, a container that runs out of memory). In mode A
  `level.dat` is [unprotected](#known-limits) during startup and for milliseconds after each save. In mode B Paper itself
  writes `level.dat` protected, and these gaps do not exist.
- **A slow disk.** In mode B `level.dat` is not written a second time after each save. In mode A that costs 14 ms or more
  on the server thread.

If you cannot change the start command, mode A is enough: chunks are stored in the same way.

Good to know:

- The start command now contains the jar's name. When you update the plugin, change it there too, or name the file
  without a version: `plugins/strata.jar`. If the file does not exist, Java refuses to start and says so.
- Update the jar while the server is stopped (on Windows a running server keeps it open).
- If you update through `plugins/update/`, the new file must have exactly the name that the start command uses. Paper gives
  the plugin the name of the new file, and with another name the start after the next one fails; Strata warns about that
  in the log. On Windows this folder does not work in mode B.
- The agent changes four classes of Paper, and only if their code is exactly what it knows. Otherwise the class is left
  alone, the console shows `[Strata agent] … was left as it is: …`, and Strata works as it would without the agent. An
  agent without the plugin, an agent of another Strata version and a repeated `-javaagent` do no harm.
- Start Paper the usual way, with `-jar paper.jar`. If its classes are listed in `-cp` directly, Strata does not work
  together with the agent, and a protected world does not open.

## Settings

`plugins/Strata/config.yml`:

| Key | Default | Meaning |
|---|---|---|
| `mode` | `LAZY` | `OFF`, `LAZY` or `STRATA_ONLY` (case and `-`/`_` do not matter). |
| `zstd-level` | `8` | zstd level, 1 to 22. The default is the highest level at which encoding a chunk is no slower than Paper's own deflate. |
| `verify-writes` | `true` | Decode every chunk right after encoding and compare it with the original before writing it. |
| `checkpoint-every` | `256` | Number of records between index checkpoints in a region file (they make opening the file fast). |
| `compaction.garbage-ratio` | `0.25` | Share of outdated bytes at which a file is rewritten without them… |
| `compaction.min-garbage-bytes` | `262144` | …provided there are at least this many of them. |
| `recompression.enabled` | `true` | Whether to store cold chunks anew in the [dense form](#recompression). |
| `recompression.cold-after` | `7d` | How long a chunk must have stayed unchanged: a number with `s`, `m`, `h` or `d`. |
| `recompression.cpu-percent` | `25` | How much of one processor core the work may take, 1 to 100. |
| `recompression.max-mspt` | `40` | The work pauses while the average tick takes longer than this many milliseconds. |
| `recompression.convert-mca` | `false` | Also move chunks out of old `.mca` files without waiting for the server to save them. |
| `worlds` | `["*"]` | Names of the worlds that use Strata (case does not matter, a space equals `_`); `"*"` means all. Use the Bukkit name or the name of the dimension's folder: `dimensions/minecraft/arena` is `arena`. |
| `paper-compatibility` | `fingerprint` | `fingerprint`, `strict` or `allow-untested` (see [which builds work](#which-paper-builds-work)). |
| `on-corrupt-chunk` | `quarantine` | `quarantine` or `shutdown` (see [damaged data](#damaged-data)). |

A wrong value, or a file that is not valid YAML, is an error that names the file and the key. Strata then does not turn
on, and if worlds already hold Strata data, it stops the server so that they are not opened without it. Strata never
replaces a broken file with defaults. An unknown key (a typo) gives one warning, and the setting it was meant for keeps
its default. `compaction.garbage-ratio: 0` together with `compaction.min-garbage-bytes: 0`, compacting after every
write, is an error too.

## Commands

The permission is `strata.admin`, by default for operators only.

| Command | What it does |
|---|---|
| `/strata status` | The integration mode (A or B) and what the recompression is doing. For each world: mode, open region files, chunks read, written and generated, bytes of NBT and what they take on disk, encoding and decoding times (p50/p99), recompressed chunks, errors and quarantined chunks. |
| `/strata export <world> <region\|entities\|poi> <x> <z>` | Writes one region, as the server sees it now, to an ordinary `.mca` in `<world>/strata/export/...` without stopping the server. An existing export is not overwritten. |
| `/strata verify <world>` | Reads and decodes every Strata chunk of the world and reports damaged ones (file and chunk). |

## The command-line tool

An offline tool that converts a world to Strata and back, checks it, shows statistics and trains dictionaries:

```
java -jar strata-cli-0.1.0.jar <command> <world folder> [options]
```

The world folder is the one that contains `level.dat`. Commands that change files (`convert`, `recompress`, `export`,
`train-dict`, and `salvage` and `restore-quarantine` with `--apply`) refuse to touch a world that a running server holds
(`session.lock`): **stop the server first**. They hold that lock themselves while they work, so a server started on the
world meanwhile refuses to run. Exit codes: 0 is success, 1 means data errors (each on its own line with file and chunk;
the rest of the world is still processed), 2 means wrong arguments or a folder that is not a world. A folder that cannot
be read does not stop the work: where the server keeps regions it is an error, elsewhere in the world a warning.

A region that has both an `.mca` and a `.strata`, the normal state of a world that the plugin converts in `LAZY`, is read
the way the server reads it: a record in Strata wins, a deletion recorded in Strata hides the chunk, otherwise the chunk
in the `.mca` counts.

| Command | What it does |
|---|---|
| `convert` | All `.mca` → `.strata`. Each region is read back and compared byte by byte before its `.mca`/`.mcc` files are deleted. Options: `--dense` (store chunks in the dense form right away), `--threads <n>` (for `--dense`; default: all cores), `--keep-original` (do not delete the `.mca`; see the warning below), `--level <n>` (zstd level, default 8), `--no-dict`, `--quarantine-unreadable` (see below). The world is protected before the first region. An interrupted run can simply be repeated. |
| `recompress` | Stores all chunks of the `.strata` files in the dense form and compacts the files. Every chunk is decoded and compared first. `--threads <n>`: default all cores. A region with an unreadable chunk is left entirely as it is and reported. |
| `export` | All `.strata` → ordinary `.mca` (and `.mcc` for huge chunks) that any Minecraft or Paper reads without Strata. Options: `--region <type>:<x>,<z>` (only this region, repeatable), `--keep-strata` (do not delete the `.strata`), `--quarantine-unreadable`. When no `.strata` is left in the world, its protection is removed. |
| `verify` | Reads every chunk of every region that has a `.strata` file and reports damaged ones. Warns if the world lacks an intact copy of a dictionary its chunks refer to. Changes nothing, and works on read-only media. `--threads <n>`: default all cores; `--allow-live` reads the world of a running server. |
| `stats` | For each type of storage: regions and chunks, bytes in `.mca`/`.mcc` and `.strata`, the ratio (over regions that have both), which codecs are used. |
| `salvage` | Rescues intact chunks from `.strata` files that no longer open, in a whole world or one file (`salvage <file r.X.Z.strata>`). Names every lost chunk and every chunk of which only an older version is left. Changes nothing without `--apply`; with it, replaces the damaged file and puts a copy of it into quarantine (see [rescuing a region](#rescuing-a-damaged-region)). |
| `restore-quarantine` | Lists the chunks that the plugin put aside in `strata/quarantine/` and returns the ones you name to the world: `restore-quarantine <world> <file.rec>... --apply`. Changes nothing without `--apply`. |
| `train-dict` | Trains a zstd dictionary on this world's chunks (`--type region\|entities\|poi`, `--sample <chunks>`, default 20,000, `--size <bytes>`, default 110 KiB) and puts it into `<world>/strata/dicts/`. With `--set-default` it becomes the dictionary for new chunks of this world. |

**A world from a server older than 26.** Such a server keeps the nether, the end and the worlds of plugins in folders of
their own (`world_nether`, `world_the_end`), and Paper 26.x moves them into the main world when it first starts. Start the
server with Paper 26.x once, then convert the main world. `convert` refuses such a folder when it recognises one, because
Paper could no longer move it.

**`--keep-original` is not a backup.** The `.mca` files stay next to the `.strata` files. If you then start the server
with Strata in `LAZY` or `STRATA_ONLY`, the plugin deletes the `.mca` of each region the server opens, as soon as the
`.strata` holds everything the `.mca` had and it can be read. If you want to keep the old files, copy the world
elsewhere before you convert it.

**`--quarantine-unreadable`.** Without this option `convert` and `export` do not touch a region whose old `.mca` has an
unreadable chunk, even if the `.strata` already has a newer version of it, nor an `.mca` with a truncated header (less
than 8 KiB) and no `.mcc` files. The region stays mixed and the world stays protected. With the option, the old `.mca`
and its `.mcc` files are first copied to `<world>/strata/quarantine/<command>-<date-time>/` together with a description,
and the region is processed. A chunk that cannot be read and that Strata does not have either still stops the region,
because this may be its only copy.

Two kinds of files are copied there without any option, before `convert` or `export` deletes or replaces them: a
`.strata` with data left unreadable by a power cut (its chunks are taken in their last intact versions), and an `.mca`
with a [damaged header](#known-limits), together with its `.mcc` files. The copies are ordinary files: if something was
recovered wrongly, put them back by hand while the server is stopped.

Examples:

```bash
# Convert a stopped world and keep the .mca files until the result has been checked
# (a server with Strata deletes them later, see above; a backup is a separate thing)
java -jar strata-cli.jar convert /srv/mc/world --keep-original
java -jar strata-cli.jar verify /srv/mc/world
java -jar strata-cli.jar stats /srv/mc/world

# As small as possible, right away
java -jar strata-cli.jar convert /srv/mc/world --dense

# Back to ordinary .mca files, for example before removing the plugin
java -jar strata-cli.jar export /srv/mc/world

# Only one region (region coordinates)
java -jar strata-cli.jar export /srv/mc/world --region region:0,-1 --keep-strata

# Train a dictionary on your own world and make it the default
java -jar strata-cli.jar train-dict /srv/mc/world --type region --set-default
```

## Dictionaries and models

The jar contains zstd dictionaries for `region`, `entities` and `poi`, and the model of the dense codec. All of them were
trained **only on worlds generated for this purpose** (seeds 12345 and 8675309, Paper 26.1.2 and 26.3): a dictionary
contains pieces of its training data, so nothing from anybody's world gets into the jar.

**Dictionaries travel with the world.** When a dictionary is first used, it is copied to `<world>/strata/dicts/`.
Dictionaries never change and are never deleted while chunks refer to them. **Do not delete the folder `strata/dicts/`,
do not move it away from the world, and include it in backups**: without a dictionary, the chunks that refer to it cannot
be read. Next to each dictionary lies its SHA-256 (`<dictionary>.sha256`, the format of `sha256sum`), by which Strata
notices a dictionary that is damaged inside.

- If the world's copy of a bundled dictionary is damaged or missing, Strata uses the copy in the jar, and the plugin puts
  it back into `strata/dicts/` (a damaged file is renamed to `<name>.damaged`) and logs this.
- If a dictionary is neither in the world nor in the jar (for example, one made by `train-dict` was lost), the first read
  of such a chunk **stops the server**, whatever `on-corrupt-chunk` says. Put the file back into `<world>/strata/dicts/`
  from a backup and start the server again. If the dictionary equals the one in the backup, its hash is what is
  damaged: delete the `.sha256` file, and the server writes it anew.

**Models stay in the program.** A dense chunk names the model it was written with. Every model that any release has
written chunks with remains part of all later releases, so a newer Strata always reads older worlds. An older Strata may
not know the model of a newer one: it then stops the server as it does for a missing dictionary.

`strata-cli train-dict` trains a dictionary on your own world. This usually saves a few percent more in the fast form
(5.5 % on the built world in the measurements). Such a dictionary contains pieces of your world, such as texts of signs
and books and names and UUIDs of players, and stays in the world's folder.

## World protection

If a world is stored in Strata but the server runs without it (the plugin was removed, mode `OFF`, an unsupported Paper
build), Minecraft would see empty regions, generate their chunks anew and save them. To prevent this, Strata **protects**
the world: the version series `Data.Version.Series` in `level.dat` (and `level.dat_old`) is set to `strata`. Ordinary
Paper and vanilla refuse to open such a world before they load anything:

```
This world was created by an incompatible version.
```

The original value is kept in `<world>/strata/guard.properties`; the rest of `level.dat` does not change.

- In mode A the plugin removes the protection only while it is running: during bootstrap, before Paper checks the
  version. It puts it back after the server has started, after each save of `level.dat` and when the JVM exits.
- In [mode B](#mode-b-the-java-agent) `level.dat` is protected on disk all the time.
- `strata-cli convert` protects the world before it converts it; `strata-cli export` removes the protection when no
  `.strata` is left.
- If another process holds the world's `session.lock`, Strata does not touch `level.dat` at all, and Paper itself
  refuses to open a world in use.
- If Strata cannot work in a world that already has its data (an unsupported Paper build, an error in `config.yml`, `mode:
  OFF`, a failed installation, a plugin that did not load), the server stops with an explanation and the names of the
  worlds: immediately while it is starting, before any world is loaded, or with a normal, saving shutdown if it is
  already running.
- Strata looks for its data only in worlds that the server opens and only where it writes: `region/`, `entities/`, `poi/`
  in the world's root, in `DIM-1`, in `DIM1` and at any depth under `dimensions/`, and `<world>/strata/`. Other folders
  in the world do not matter. A folder under `dimensions/` that cannot be read counts as "may contain Strata data": give
  the server permission to read it.
- `.strata` files that you put back from another folder are not protected until Strata has seen them. Start the server
  with Strata first, or run `strata-cli convert`.
- **To return a world to ordinary Paper**: stop the server, run `java -jar strata-cli.jar export <world>`, then remove
  the plugin. After that any server opens the world.

## Which Paper builds work

Strata hooks into Paper's internal region I/O, so each Minecraft version has its own adapter (26.1.2 and 26.3), and the
Paper build is checked at startup:

1. **A tested build**, 26.1.2 build 74 or 26.3 build 277: Strata works.
2. **Another build of the same Minecraft version**: Strata takes a **fingerprint** of the running Paper (a SHA-256 of the
   bytecode of the region I/O classes and the list of classes that refer to them) and compares it with a tested build. If
   they match, Strata works and logs a warning. This way an automatic update of Paper does not turn into downtime as long
   as Paper has not changed its storage code. The fingerprint does not see everything: classes that merely use the
   storage, such as `ServerLevel`, are covered by name, not by content. If you want certainty, use
   `paper-compatibility: strict`.
3. **The fingerprint differs**: Strata does not turn on. If worlds already have Strata data, they stay protected and the
   server stops with an explanation; otherwise the plugin just disables itself.
4. **Another Minecraft version** is not supported.

`paper-compatibility` has these values:

- `fingerprint` (default): as described above;
- `strict`: tested builds only;
- `allow-untested`: any build of a supported Minecraft version, with a loud warning, at your own risk. The JVM flag
  `-Dstrata.allowUntestedPaper=true` does the same.

## Damaged data

A read error in Strata never turns into "there is no chunk". But when Paper cannot read a chunk, it logs "chunk data will
be lost", generates the chunk anew and later saves it over the old one. Therefore Strata copies the raw bytes of a slot
that could not be read to `<world>/strata/quarantine/` (a `.rec` file and a description in `.txt`) **before it is first
overwritten**, and says so loudly. If the copy fails, nothing is overwritten. `/strata status` shows the count.

- `on-corrupt-chunk: quarantine` (default): put it into quarantine and go on;
- `on-corrupt-chunk: shutdown`: the same, and stop the server at the first such read.

**A missing dictionary or model always stops the server**, whatever the setting: such an error affects not one chunk but
all that use it, and each in turn would be replaced by new terrain. Paper may still save the one chunk that failed while
the server stops; its old record is in the quarantine.

**A file written by a newer version of Strata also stops the server**, so after a downgrade nothing is generated anew.
Such a file is not changed; install the newer version again.

**Returning a chunk from quarantine.** `java -jar strata-cli.jar restore-quarantine <world>`, on a stopped server, lists
all quarantined records: which chunk, when it was saved, whether it can be read now, and what the world has in its place.
Give the names of files and `--apply` to put them back:

```bash
java -jar strata-cli.jar restore-quarantine <world> region-r.0.0-68-1766400000.rec --apply
```

Only a record that can be read completely and certainly belongs to that chunk can be returned. What is in its place now
goes into quarantine first, so the step can be undone the same way. Nothing is ever deleted from the quarantine.

For an `.mca` that cannot be read in `LAZY`, the file itself is the copy: Strata does not delete it while it has such a
chunk.

### Rescuing a damaged region

Damage to records that had already reached the disk is a disk fault. Usually it shows when the chunk is read, and the
chunk goes into quarantine. But if the checkpoint is damaged too, and a record header in the middle of the file with it,
Strata cannot tell whose chunk that was and does not open the region file at all. Paper then shows newly generated chunks
there but cannot save them, and the file stays as it is. Strata treats a file that has lost its end (an incomplete copy,
a disk fault) in the same way, because nothing tells which chunks were in it. In that case:

1. stop the server;
2. run `java -jar strata-cli.jar salvage <world>`: it says which files do not open and what is intact in them, and
   changes nothing;
3. if you have a recent backup of the region, better restore that;
4. if not, run `java -jar strata-cli.jar salvage <world> --apply`. The damaged file is first copied to
   `<world>/strata/quarantine/salvage-<date-time>/` with a report, then replaced by a new one made of the intact records.

The command names each chunk that is lost or left only in an older version. If damage cannot be attributed to a chunk, it
gives the place in the file, and if the file was cut short, it says that chunks may be missing that it cannot name. Exit code 1 means that something was lost.

## Third-party tools

Programs that read world files directly do not know the `.strata` format:

- map renderers that read world files (BlueMap and similar; plugins that get chunks from the server work as usual);
- WorldEdit snapshots (restoring from a backup of the world);
- MCA Selector, Amulet, NBT editors for regions;
- opening the world in single player.

For them, **export** first:

- a whole world or some regions offline: `java -jar strata-cli.jar export <world> [--region ...] [--keep-strata]` (on a
  copy of the world, or with `--keep-strata` if the server goes on using Strata);
- one region on a running server: `/strata export <world> <type> <x> <z>`; the result is in `<world>/strata/export/`.

The library `strata-format` (plain Java, no game code) reads `.strata` directly; with it, other tools can support the
format themselves.

## Power loss and `sync-chunk-writes`

Strata calls `fsync` after each write exactly when Paper itself does: if synchronous chunk writes are on. Note that
**Paper 26.x ignores `sync-chunk-writes=true` in `server.properties` unless the JVM runs with
`-DPaper.enable-sync-chunk-writes=true`**. Without the flag neither Paper nor Strata syncs each write. If you need chunks
to survive a power cut, add it:

```
java -DPaper.enable-sync-chunk-writes=true -jar paper.jar nogui
```

Surviving a crash of the process (`kill -9`, a JVM failure) does not depend on the flag: a torn tail of the log is
dropped when the file is opened.

## Load on the server

Compression runs on Paper's compression pool and writing on its I/O thread, as in Paper itself. Encoding a chunk in the
fast form takes less time than Paper's deflate, and decoding is 2 to 3 times faster. Tick times were measured while
generating chunks on Paper 26.3:

- with equal work per tick there is no statistically significant difference from Paper without Strata (two series of 20
  pairs);
- in mode A Strata protects `level.dat` again on the server thread after each save of the world (every 5 minutes by
  default): 13.7 ms at the median and 20 ms at most on ext4, nearly all of it `fsync`. This is one longer tick per save;
  on a slow or busy disk it is longer. Mode B does not do this.

Loading a dense chunk takes about 2 ms (p99 3.5 to 5 ms) on Paper's worker threads, against 0.2 ms for a fast one. The
details are in the [measurements](research/2026-12-stage2-results.md).

## Known limits

- **Gaps in the protection in mode A.** `level.dat` is unprotected on disk (1) from the plugin's bootstrap until the
  worlds are loaded (seconds to tens of seconds), (2) for milliseconds after each save of `level.dat`, (3) for
  milliseconds between the last save and the exit. After `kill -9` or a power cut in such a gap, the world can be opened
  without Strata until the next start with it. [Mode B](#mode-b-the-java-agent) has no such gaps.
- **Upgrading a world to a new Minecraft version.** Paper builds the upgraded world in a folder next to it, deletes the
  old `level.dat` and swaps the folders. If the server is killed in these milliseconds, the upgraded world is left in
  `<world> upgraded`: give it back its name before the next start, or the server begins a new world. Paper without Strata
  behaves the same. Make a copy before you upgrade.
- **Unusual launchers.** Strata reads the server's arguments from `sun.java.command`, which the standard `java` launcher
  sets. With a launcher that does not, a world with Strata data stays protected and does not open.
- **Not tested on a live server**: network file systems (NFS, SMB) and macOS. On Windows the live tests ran with Paper
  26.3, on Linux with both versions.
- **Files in use on Windows.** Windows does not replace a file while another program (a backup, a virus scanner) has it
  open. Strata tries for a second. After that a region stays as it is until the next compaction, and an error about
  `level.dat` or a file in `strata/` is in the log.
- **Open files.** In `LAZY` Strata keeps up to three files open for each region in Paper's cache, which holds up to 256
  regions for each storage of each dimension: up to about 2,300 files per dimension. If the process hits its limit
  (`ulimit -n`), a region does not open, and Paper generates its chunks anew, as it does without Strata. Make sure the
  hard limit is generous, for example 65,536.
- **Without synchronous writes, damage to the newest records is rolled back.** Damage after the last checkpoint of a
  region file looks the same as a power cut without `fsync`: such chunks return to their previous intact version, and a
  warning names the file and the offsets. With `-DPaper.enable-sync-chunk-writes=true` the same damage counts as a disk
  fault: the chunk goes into quarantine instead of quietly becoming older.
- **An `.mca` with a damaged header.** If the header of an old `.mca` gives a chunk the data of another one, Strata looks
  for such chunks itself by reading the whole file, and says so in the log or report; the `.mca` is not changed. Chunks
  that the header locates correctly are read from there, even if the file has another copy. A chunk whose data is damaged
  or nowhere in the file is an error: `convert` and `export` leave the region alone, and in `LAZY` the chunk is generated
  anew (the old `.mca` is kept). A deleted terrain chunk may come back, because it looks just like one whose header entry
  was erased. Deleted entities do not come back, but the report names them. POI data has no coordinates, so for POI files
  with two slots that point at the same place this is always an error.
- **`.mca` files with an empty header but data inside** are never deleted: a damaged header looks the same. Vanilla leaves
  such files when all entities have disappeared from a region. `convert` reports each of them and exits with code 1; the
  rest of the world is converted. If you are sure, delete them yourself.
- **Java 26 and later** warn about, and later forbid, what mode A does. Use [mode B](#mode-b-the-java-agent).
- **`--forceUpgrade`, `--eraseCache`, `--recreateRegionFiles`**: a world that is upgraded this way stays protected.
  Paper 26.x does not support these modes and vanilla does not know Strata. Run `strata-cli export` first.
- Only Paper 26.1.2 and 26.3 are supported; Spigot, Folia, Fabric and vanilla are not.

## Building from source

`./gradlew build` with a JDK 25 makes `strata-plugin/build/libs/strata-0.1.0.jar` (the plugin and agent) and
`strata-cli/build/libs/strata-cli-0.1.0.jar` (the command-line tool). `./gradlew exhaustiveTest` runs the slow crash and
corruption tests, `./gradlew :strata-live-tests:liveTest` starts real Paper servers.

Gradle compares every file it downloads (build plugins, Paper, libraries) with the SHA-256 in
`gradle/verification-metadata.xml` and refuses anything that does not match. After changing the version of a dependency,
add the new checksums and look at them in the diff:
`./gradlew --write-verification-metadata sha256 build -x test` with an empty `GRADLE_USER_HOME`.
