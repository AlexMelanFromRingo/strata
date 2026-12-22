# Strata: open items, mode B, dense codec, release — Implementation Plan

> **For agentic workers:** each stream below is owned by one implementer in its own git worktree. Steps are outcomes,
> not transcripts: the spec and this file fix the decisions, the implementer writes the code test-first.

**Goal:** close every deferred item of stage 1, add mode B (Java agent), add the dense codec with background
recompression, and publish the project on GitHub.

**Architecture:** three parallel streams with disjoint files — F (strata-format existing packages, strata-cli),
P (strata-plugin, adapters, live tests, then the new strata-agent), D (new package `format.codec.dense`) — merged into
`main` one after another, then integration (recompressor, CLI, docs, measurements) on top.

**Spec:** `docs/superpowers/specs/2026-12-17-strata-design.md`. **Open items:** `docs/superpowers/stage1-open-items.md`.

## Global constraints

- Java 25, Gradle, JUnit 6 + AssertJ; packages under `org.alex_melan.strata`; lines ≤ 120 characters; Javadoc and log
  messages in English, `docs/` and README in Russian (README also gets an English version at release).
- strata-format stays free of Minecraft and Bukkit classes. Decoders never consult live game registries.
- The on-disk format is **unreleased**: change it freely where an item needs it; no migration of development files.
- Paper regenerates a chunk on ANY read exception, and an unchecked exception on write drops the save. An error is never
  turned into "no data". Nothing is deleted before the replacement is proven and forced to disk.
- Never write below `/home/young-developer/Java/26.1_code/world`. Third-party maps (`corpus/built`) are for local
  measurement only: never committed, never used to train anything that ships.
- No Mojang code or decompiled sources in the repository.
- Commits: one topic each, tests in the same commit, message ends with the two attribution lines.

## Stream F — format and CLI (branch `finish-format-cli`)

Every bullet of the open-items sections "strata-format", "strata-cli" and "Сборка", plus these from "Открытые хвосты":
R23 (salvage tool), R23/R30 (rot vs crash), R24 (header recalculation), R31 (quarantine restore), R32 (dictionary
hash), R33 (nonce recovery), R37 (both, the `WorldGuard`/`RegionContainer` part), N3. Decisions:

- **R23/R30:** the file header gets a flag "every append since the last checkpoint was forced". It is cleared (header
  rewritten and forced) before the first unforced append and set again only at a checkpoint in a sync session. With the
  flag set, a damaged record that has an intact record after it is bit rot (corrupt slot, quarantine), not a crash hole.
  With the flag clear, or the header itself damaged, R23/R30 stay as they are.
- **R33:** when the header CRC fails and no record verifies with the nonce bytes read, solve the nonce from a record's
  header CRC (CRC32C is linear, 64 unknown bits need two records' 32-bit CRCs) and confirm it on a third CRC (a body).
  Used by `RegionContainer.open` and by the salvage tool.
- **R23 tool:** `strata-cli salvage <region file | world>`: for a region that cannot be opened, copies every record that
  verifies into a new container (newest intact version per slot), keeps the damaged original in
  `<world>/strata/quarantine/`, reports each lost or rolled-back slot. Dry run by default, `--apply` changes files.
- **R31 tool:** `strata-cli restore-quarantine <world> [<file.rec>...]`: lists quarantined records, decodes them, and
  with `--apply` writes the chosen ones back into their regions (refuses when the record does not decode).
- **R24:** for chunk storage, a region whose header has overlapping allocations or slots whose decoded position is
  another chunk's is recalculated in memory by a sector scan the way Paper does it (position from the data, newest
  timestamp/`LastUpdate` wins); entities use `Position`; POI has no position and stays an error.
- **R32:** `<world>/strata/dicts/` keeps a CRC or hash of each dictionary's content; mismatch → bundled copy with the
  same id and content hash, else `MissingDictionaryException`.
- Unbounded allocations on forged input get limits (500 MiB like Paper; `level.dat` 64 MiB).
- `mcc` folder listings happen once per folder, not per region.
- Dependency verification: `gradle/verification-metadata.xml` with sha256.
- Tests named as missing in the open items are written. An item that turns out to be wrong or not worth code is closed
  with a one-line reason in the report, not silently dropped.

## Stream P — plugin, adapters, live tests; then mode B (branch `finish-plugin-agent`)

**P1.** Every bullet of "strata-plugin", "Адаптеры Paper", "Живые тесты и замеры", R20 (overlayfs is measurable without
root through `unshare -Urm`), R37's `StrataBootstrap` part. R22 is measured at the end by the controller.

**P2. Mode B, module `strata-agent`** (spec 6.2, simplified by ruling S1): the agent does not re-implement the IO path. It
removes what blocks mode A and closes the guard windows; the same adapters then install the same backend.

- `Premain-Class` in the one plugin jar; `-javaagent:plugins/strata-<version>.jar`. JDK ClassFile API (final since Java
  24), no ASM. Paper's classes are loaded by Paperclip's own loader, whose parent does not see the agent: hooks use JDK
  types only (for example a function object published in `System.getProperties()`), or a bootstrap-appended bridge.
- Transformation 1: `RegionFileStorage.regionCache` loses `ACC_FINAL`. The adapters accept a non-final field when the
  agent says it did this. Result: no JEP 500 warning, works under `--illegal-final-field-mutation=deny`.
- Transformation 2 (closes T12-a): the code that writes `Data.Version.Series` into `level.dat` and the code that reads it
  for the compatibility check go through hooks. The hooks are identity until the bootstrapper activates them (it does so
  instead of lifting the guard on disk). While active, an armed world's `level.dat` is always written with
  `Series="strata"` and read as the original series, so it is never unprotected on disk, not even after `kill -9`.
  Without the plugin, or when the bootstrapper decides "stays", the hooks stay identity and Paper refuses the world.
- A transformation that does not find exactly what it expects changes nothing, logs why, and mode A runs as before.
- The fingerprint check stays meaningful: it must hash the original bytes, not the transformed classes.
- `/strata status` shows the mode (A, or B with what the agent transformed).
- Unit tests on the real Paper classes of both dev bundles; live scenarios for both versions: whole life cycle with the
  agent, `kill -9` during startup and right after a save leaves the guard armed, agent without plugin refuses an armed
  world, and a JDK ≥ 26 run with `--illegal-final-field-mutation=deny` (mode A refuses cleanly, mode B works).

## Stream D — dense codec (branch `stage2-dense`, controller)

- Research on the real corpus first (`docs/research/`), then `org.alex_melan.strata.format.codec.dense` and the frozen
  model resources; `CodecId.DENSE = 2`. Budget: decode p50 ≤ 1 ms, p99 ≤ 3 ms per chunk on one core (spec 3).
- Integer arithmetic only; the bitstream depends on nothing but the record and the model it names.
- Encode verifies by decoding and semantic comparison (spec 6.4); on any mismatch or unsupported shape the chunk stays
  fast.

## Integration (after F, P, D are merged)

- Recompressor (spec 6.9): `cold-after`, one low-priority thread, CPU share limit, pause on MSPT, coordination with the
  region's lock; online conversion of leftover `.mca` in the background (spec 6.8, opt-in); `strata-cli recompress`,
  `convert --dense`; status, metrics, live scenarios.
- Measurements: size on the corpus, decode and encode times, MSPT with recompression running, R22.
- Spec "as built", README (Russian and English), results document; open items closed.

## Release

Public GitHub repository, description, topics, README with a visual identity, CI, release with the jars.

## Review focus

1. A dimension or world folder nobody thought of (names, links, permissions): never reads as "no data".
2. Crash at any byte of the new code paths (salvage, restore, recompress): old or new state, never neither.
3. Blocks, biomes and NBT keys the model has never seen (mods, datapacks, other versions): lossless, merely larger.
4. A model or dictionary file that is missing or damaged: stops the server, never regenerates.
5. A chunk rewritten by the game while the recompressor holds its old bytes: the new version always wins.
