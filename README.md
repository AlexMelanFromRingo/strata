<p align="center">
  <img src="docs/images/banner.svg" width="100%" alt="Strata: a cross-section of a Minecraft mountain with the word STRATA cut into layers that get thinner with depth">
</p>

<p align="center">
  <b>A Paper plugin that keeps Minecraft worlds in a fraction of the space.</b><br>
  Players, plugins and the game itself notice nothing, and one command turns a world back into ordinary <code>.mca</code> files.
</p>

<p align="center">
  <a href="https://github.com/AlexMelanFromRingo/strata/releases/latest"><img alt="Latest release" src="https://img.shields.io/github/v/release/AlexMelanFromRingo/strata?style=flat-square&label=release&labelColor=34333c&color=a56be8"></a>
  <a href="https://github.com/AlexMelanFromRingo/strata/actions/workflows/build.yml"><img alt="Build" src="https://img.shields.io/github/actions/workflow/status/AlexMelanFromRingo/strata/build.yml?branch=main&style=flat-square&label=build&labelColor=34333c"></a>
  <img alt="Paper 26.1.2 and 26.3" src="https://img.shields.io/badge/Paper-26.1.2%20%7C%2026.3-a56be8?style=flat-square&labelColor=34333c">
  <a href="LICENSE"><img alt="MIT licence" src="https://img.shields.io/badge/licence-MIT-a56be8?style=flat-square&labelColor=34333c"></a>
</p>

<p align="center">
  <a href="https://github.com/AlexMelanFromRingo/strata/releases/latest">Download</a> &nbsp;&nbsp;
  <a href="docs/guide.md">Guide</a> &nbsp;&nbsp;
  <a href="#how-it-gets-this-small">How it works</a> &nbsp;&nbsp;
  <a href="README.uk.md">Українською</a> &nbsp;&nbsp;
  <a href="README.ru.md">По-русски</a>
</p>

<br>

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/size-en-dark.svg">
  <img src="docs/images/size-en-light.svg" width="100%" alt="The same world takes 415 MB as .mca files, 179 MB in Strata right after saving and 43 MB after recompression">
</picture>

One generated world of 68,000 chunks, drawn to scale. Strata stores every chunk compactly the moment the server saves it.
Once a chunk has been left alone for a week, a background thread packs it again, far tighter.

| World | Paper `.mca` | Strata, as saved | Strata, recompressed |
|---|--:|--:|--:|
| Freshly generated, Paper 26.3, all three dimensions | 415 MB | 179 MB (2.3×) | **43 MB (9.7×)** |
| Hermitcraft season 10, the whole published world | 1,068 MB | 544 MB (2.0×) | **164 MB (6.5×)** |

The gain depends on the world: the overworld shrinks 5 to 7 times, the nether 7 to 11 times, the nearly empty End more
than 40 times. [How this was measured](docs/research/2026-12-stage2-results.md).

## Install

1. Stop the server and back up the world.
2. Put `strata-0.1.0.jar` into `plugins/`.
3. Start the server.

That is all. No JVM flags, so it also works on hosting where you cannot change the start command. From now on Strata
stores every chunk the server saves and reads the rest from the old `.mca` files. When it has every chunk of a region, it
deletes that `.mca`.

To convert a whole world at once, use the command-line tool while the server is stopped:

```bash
java -jar strata-cli-0.1.0.jar convert /srv/mc/world --dense
```

And to go back to plain Minecraft files, for example before removing the plugin:

```bash
java -jar strata-cli-0.1.0.jar export /srv/mc/world
```

## How it gets this small

Paper compresses each chunk by itself with deflate and pads it to a multiple of 4 KiB, so close to half of an `.mca`
file is padding. Strata improves on that twice.

**When the server saves a chunk**, Strata compresses it with zstd and a dictionary trained on Minecraft terrain, and
appends it to a log without padding. This takes less time than Paper's own compression.

**When nobody has changed a chunk for a week**, a background thread encodes it again with a codec made for chunks. The
codec walks through the blocks and predicts each one from its neighbours, using a small model that ships with the
plugin. A block that was predicted well costs next to nothing. Only the surprises take up space:

<p align="center">
  <img src="docs/images/model.svg" width="100%" alt="A cross-section of a generated mountain, and below it the same blocks, bright where the codec needed many bits: only the outlines of caves, ore veins and the surface remain">
</p>

Above is a slice through a generated mountain. Below are the same blocks, brighter where the codec spent more bits. Four
blocks out of five cost less than a tenth of a bit each; the average is a quarter of a bit. Light and height maps mostly
follow from the blocks, so they are recomputed and only the differences are kept.

## If something goes wrong

A storage plugin has one job that matters more than saving space.

- **Every chunk is checked before it is written.** Strata decodes what it has just encoded and compares it with the
  original. Recompression does the same before it replaces a chunk.
- **A crash cannot tear a chunk.** Region files are append-only logs with checksums. After `kill -9` each chunk is either
  the old version or the new one, never a mixture.
- **A server without Strata refuses to open the world.** Otherwise it would see empty regions and generate new terrain
  over your builds. Strata marks `level.dat` so that Minecraft stops with an error instead.
- **Unreadable data is kept.** When a disk fault damages a chunk, its bytes go to a quarantine folder before the server
  can overwrite them. `strata-cli` can put them back or rescue a damaged region file.
- **An unknown Paper build is not trusted.** At startup Strata compares the storage code of the running Paper with the
  builds it was tested on. If it differs, Strata does not start guessing.

These claims are tested by cutting files at every byte, killing real servers mid-write and flipping bits. The
[guide](docs/guide.md) says what is guaranteed and where the limits are.

## What it costs

- **Loading a recompressed chunk takes longer**: about 2 ms of a worker thread instead of 0.2 ms. The server thread does
  not wait for it, and a chunk becomes quick to load again as soon as somebody changes it.
- **Recompression uses a quarter of one CPU core** while there is something to do, and pauses when ticks get slow. Both
  limits are [settings](docs/guide.md#settings).
- **Tools that read `.mca` files cannot read `.strata`.** Map renderers like BlueMap, MCA Selector and similar programs
  need an exported copy. Plugins that get their chunks from the server are not affected.
- **It has not run on a large production server yet.** This is the first public release. Keep backups, as you should
  anyway.

## Compatibility

| | |
|---|---|
| Server | Paper 26.1.2 and 26.3. Not Spigot, Folia, Fabric or vanilla. |
| Java | 25, the same as Paper itself |
| System | Linux, Windows and macOS on x86-64 and arm64. Tested on live servers on Linux and Windows. |

Hosting that updates Paper by itself is fine: a new build runs as long as its storage code has not changed.

## Documentation

- [Guide](docs/guide.md): settings, commands, the command-line tool, recovery, known limits
- [Measurements](docs/research/2026-12-stage2-results.md) of size and speed (in Russian)
- [Design document](docs/superpowers/specs/2026-12-17-strata-design.md): file format, invariants, decisions (in Russian)

## Build it yourself

```bash
./gradlew build
```

You need a JDK 25. The plugin ends up in `strata-plugin/build/libs/`, the command-line tool in `strata-cli/build/libs/`.
`strata-format` is plain Java without any game code: use it to teach another tool to read `.strata` files.

Bug reports are welcome, especially with the output of `/strata status` and `strata-cli verify`.

## Licence

[MIT](LICENSE). Strata is not affiliated with Mojang, Microsoft or PaperMC. Dictionaries and models that ship with it were
trained only on worlds generated for that purpose.
