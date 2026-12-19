# Strata, этап 1 (контейнер, fast-кодек, плагин режима A, CLI) — план реализации

> **For agentic workers:** REQUIRED SUB-SKILL: Use superpowers:subagent-driven-development (recommended) or superpowers:executing-plans to implement this plan task-by-task. Steps use checkbox (`- [ ]`) syntax for tracking.

**Goal:** Плагин Paper (26.1.2 и 26.3), который без флагов JVM хранит чанки, сущности и POI в собственном
контейнере без выравнивания по 4 КБ со сжатием zstd + словарь, плюс офлайн-CLI для перевода миров
туда и обратно — без потерь и с защитой от открытия мира без Strata.

**Architecture:** Чистая Java-библиотека `strata-format` (контейнер с журналом записей и контрольными
точками, кодек zstd + словари, чтение/запись Anvil, минимальная модель NBT, защита мира) не зависит
от игры. На ней стоят `strata-cli` и `strata-plugin`. Плагин в режиме A на `WorldInitEvent`
подменяет рефлексией кэш регионов в каждом `RegionFileStorage` мира; кэш отдаёт подкласс `RegionFile`,
который делегирует в версионно-независимый `RegionBridge`. Код, привязанный к версии Paper, живёт в
двух тонких модулях-адаптерах.

**Tech Stack:** Java 25, Gradle 9.9.4 (Kotlin DSL), paperweight-userdev 2.0.0-beta.24, zstd-jni
1.6.0-2, lz4-java (at.yawk.lz4) 1.10.1, picocli 4.7.7, JUnit 6.1.3, AssertJ 3.27.7, Shadow 9.6.1.

**Spec:** `docs/superpowers/specs/2026-12-17-strata-design.md` (этот план реализует этап 1 из
раздела 8; этап 1б — режим B, агент — и этап 2 — dense-кодек — получат отдельные планы).

## Global Constraints

- Корневой пакет `org.alex_melan.strata`; подпакеты указаны в задачах.
- Java 25 (toolchain), Gradle wrapper 9.9.4 с `distributionSha256Sum` с services.gradle.org.
- Paper: 26.1.2 build 74 (dev bundle `26.1.2.build.74-stable`) и 26.3 build 277 (`26.3.build.277-stable`).
  Проверенные сборки: `{"26.1.2": [74], "26.3": [277]}`. Другая сборка той же версии Minecraft
  допускается, если её отпечаток (spec 6.2) совпал с отпечатком проверенной сборки; иначе — только
  при `paper-compatibility: allow-untested` в `config.yml` или `-Dstrata.allowUntestedPaper=true`,
  с предупреждением в логе. Режим по умолчанию — `paper-compatibility: fingerprint`; `strict` —
  только список сборок.
- zstd-jni входит в jar плагина и **не перемещается** (relocate ломает JNI). lz4-java и fastutil
  в плагине — `compileOnly` (их даёт Paper); в CLI — `implementation`.
- Без потерь (spec 6.4): на этапе 1 fast-кодек обязан быть побайтно точным — декодированные байты
  NBT равны байтам, которые сериализовал Paper. По умолчанию каждая запись проверяется
  декодированием сразу после кодирования (`verify-writes: true`).
- Режим A никогда не создаёт и не пишет `.mca`. Живые данные никогда не перезаписываются на месте;
  замена файлов — только через временный файл + `ATOMIC_MOVE`.
- Ошибка чтения или порча данных **никогда** не превращается в «чанка нет» (это вызвало бы
  перегенерацию — spec, раздел 5): только `IOException`/`StrataFormatException` наружу.
- Мир самодостаточен: все словари, на которые ссылаются данные мира, лежат в
  `<мир>/strata/dicts/` (копируются туда при первом использовании). Встроенные в jar словари
  обучаются только на сгенерированных мирах (spec 6.7).
- Тексты для администраторов (консоль, команды, CLI) — по-английски (публичный плагин); документация
  проекта — по-русски; комментарии в коде — по-английски. *(Решение Claude.)*
- Тестовые серверы: EULA Mojang принят заказчиком 2026-12-17 — харнесс пишет `eula=true` только в
  своих каталогах `run/`.

## Review Focus

1. **Ошибка чтения вместо «нет данных».** Испорченная запись, недостающий словарь, обрезанный файл —
   ожидание: `IOException`, Paper логирует ошибку, чанк не перегенерируется. Тесты — в задачах 2, 3, 9, 10.
2. **Нехватка места или ошибка записи посреди добавления записи.** Ожидание: прежняя версия чанка
   читается, файл после переоткрытия целый, ошибка уходит в Paper (он повторит запись). Тест — задача 3.
3. **Вытеснение региона из кэша Paper во время записи.** Paper закрывает `RegionFile` при
   переполнении кэша, пока поток ввода-вывода пишет в соседний регион. Ожидание: закрытие ждёт
   незавершённую операцию, данные не теряются, повторное открытие видит запись. Тест — задача 10.
4. **Огромные чанки** (фермы с тысячами сущностей, десятки МБ NBT). Ожидание: пишутся и читаются без
   внешних файлов и без обрезки. Тест (64 МиБ) — задача 3.
5. **Смешанное состояние `.mca` + `.strata` у одного региона** (прерванный перевод, ленивый режим).
   Ожидание: в LAZY данные Strata (включая надгробия) важнее `.mca`; в STRATA_ONLY `.mca`
   игнорируется с предупреждением; CLI доводит прерванный перевод. Тесты — задачи 8 и 9.

---

### Task 1: Каркас сборки

**Files:**
- Create: `settings.gradle.kts`, `build.gradle.kts`, `gradle.properties`, `gradle/wrapper/*`, `gradlew`, `gradlew.bat`
- Create: `strata-format/build.gradle.kts`, `strata-cli/build.gradle.kts`, `strata-plugin/build.gradle.kts`,
  `strata-paper-v26_1_2/build.gradle.kts`, `strata-paper-v26_3/build.gradle.kts`
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/SmokeTest.java`

**Interfaces:**
- Produces: модули `:strata-format`, `:strata-cli`, `:strata-plugin`, `:strata-paper-v26_1_2`,
  `:strata-paper-v26_3`; задача `:strata-plugin:shadowJar` → `strata-plugin/build/libs/strata-<version>.jar`
  (включает format, оба адаптера, zstd-jni); задача `:strata-cli:shadowJar` → `strata-cli-<version>.jar`
  с `Main-Class: org.alex_melan.strata.cli.StrataCli`.

- [ ] **Step 1:** Сгенерировать wrapper 9.9.4 (`gradle wrapper --gradle-version 9.9.4 --gradle-distribution-sha256-sum <sha>`; sha256 взять с `https://services.gradle.org/distributions/gradle-9.9.4-bin.zip.sha256`). Gradle 9.9.4 уже скачан и проверен в `/tmp/claude-1000/s/894850530883/scratchpad/gradle/gradle-9.9.4/bin/gradle` — можно запустить его.
- [ ] **Step 2:** `settings.gradle.kts`: pluginManagement с `gradlePluginPortal()` и `https://repo.papermc.io/repository/maven-public/`; пять модулей. Корневой `build.gradle.kts`: `group = "org.alex_melan.strata"`, `version = "0.1.0-SNAPSHOT"`, для всех Java-модулей toolchain 25, `mavenCentral()` + репозиторий Paper, JUnit 6.1.3 (BOM) + AssertJ 3.27.7 в `testImplementation`, `useJUnitPlatform()`.
- [ ] **Step 3:** Адаптеры: `id("io.papermc.paperweight.userdev") version "2.0.0-beta.24"`, `paperweight.paperDevBundle("26.1.2.build.74-stable")` / `("26.3.build.277-stable")`, `compileOnly(project(":strata-plugin"))` и `compileOnly(project(":strata-format"))` (в итоговый jar их кладёт плагин — шаг 4). Проверено: оба dev bundle собираются в одной сборке (spike `/tmp/claude-1000/s/894850530883/scratchpad/pwspike`).
- [ ] **Step 4:** `strata-plugin`: `compileOnly("io.papermc.paper:paper-api:26.1.2.build.74-stable")`, `compileOnly("at.yawk.lz4:lz4-java:1.10.1")`, `implementation(project(":strata-format"))`, `implementation("com.github.luben:zstd-jni:1.6.0-2")`; shadowJar включает `:strata-paper-v26_1_2` и `:strata-paper-v26_3` (их `jar`, без reobf — в 26.x ремаппинга нет), без relocation. Циклической зависимости нет: адаптеры зависят от `strata-plugin` через `compileOnly`, а shadowJar плагина берёт выход адаптеров через отдельную конфигурацию `adapters`.
- [ ] **Step 5:** Smoke-тест `SmokeTest.zstdNativeLoads()`: `assertThat(Zstd.decompress(Zstd.compress(new byte[]{1,2,3}), 3)).containsExactly(1,2,3)`.
- [ ] **Step 6:** Run: `./gradlew build` → `BUILD SUCCESSFUL`, тест зелёный; `unzip -l strata-plugin/build/libs/strata-*.jar | grep -c "com/github/luben/zstd/Zstd.class"` → `1`.
- [ ] **Step 7:** Commit: `build: Gradle multi-module skeleton (format, cli, plugin, paper adapters)`.

---

### Task 2: Кодек чанков и конверт

**Files:**
- Create (все в `strata-format/src/main/java/org/alex_melan/strata/format/`): `StorageType.java`,
  `StrataFormatException.java`, `codec/CodecId.java`, `codec/EncodedChunk.java`, `codec/ZstdDictionary.java`,
  `codec/DictionaryResolver.java`, `codec/ChunkCodec.java`, `codec/ChunkEnvelope.java`
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/codec/ChunkCodecTest.java`, `ChunkEnvelopeTest.java`

**Interfaces:**
- Produces:
  - `enum StorageType { CHUNK("region"), ENTITIES("entities"), POI("poi"); String dirName(); static Optional<StorageType> fromDirName(String) }`
  - `class StrataFormatException extends IOException` (конструкторы `(String)`, `(String, Throwable)`)
  - `enum CodecId { RAW(0), ZSTD(1); int id(); static CodecId of(int id) throws StrataFormatException }` (id 2 зарезервирован под dense)
  - `record EncodedChunk(CodecId codec, int dictId, int rawLength, byte[] body)`; `dictId == 0` — без словаря
  - `final class ZstdDictionary { ZstdDictionary(byte[] bytes); int id(); byte[] bytes(); }` — `id` читается из заголовка словаря zstd (`Zstd.getDictIdFromDict`); объекты `ZstdDictCompress` (по уровню) и `ZstdDictDecompress` кешируются, потокобезопасно
  - `interface DictionaryResolver { Optional<ZstdDictionary> resolve(int dictId); }`
  - `final class ChunkCodec { static EncodedChunk encode(byte[] raw, int off, int len, CodecId codec, int level, @Nullable ZstdDictionary dict); static byte[] decode(EncodedChunk chunk, DictionaryResolver dicts) throws StrataFormatException; }`
  - `final class ChunkEnvelope { static byte[] wrap(EncodedChunk c); static EncodedChunk unwrap(ByteBuffer buf) throws StrataFormatException; }` — формат: `u8 magic 0x5A`, `u8 codec`, `u32 dictId`, `u32 rawLength`, тело до конца буфера (big-endian)

- [ ] **Step 1: Write the failing tests**

```java
@Test void zstdWithDictRoundTripsBytesExactly() throws Exception {
    byte[] raw = SampleNbt.chunkLike(42);            // test helper: deterministic NBT-like bytes, ~14 KiB
    ZstdDictionary dict = TestDicts.trained(StorageType.CHUNK); // trained in test from SampleNbt.chunkLike(0..199)
    EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
    assertThat(e.dictId()).isEqualTo(dict.id());
    assertThat(e.rawLength()).isEqualTo(raw.length);
    assertThat(ChunkCodec.decode(e, id -> Optional.of(dict))).isEqualTo(raw);
}
@Test void rawCodecStoresBytesVerbatim()      // body == raw, decode == raw
@Test void zeroLengthPayloadRoundTrips()      // raw = new byte[0] for RAW and ZSTD
@Test void missingDictionaryIsAnErrorNotEmpty() {
    EncodedChunk e = ChunkCodec.encode(raw, 0, raw.length, CodecId.ZSTD, 3, dict);
    assertThatThrownBy(() -> ChunkCodec.decode(e, id -> Optional.empty()))
        .isInstanceOf(StrataFormatException.class).hasMessageContaining("dictionary").hasMessageContaining(Integer.toHexString(dict.id()));
}
@Test void corruptedBodyIsAnError()           // flip one byte in body → StrataFormatException
@Test void rawLengthMismatchIsAnError()        // EncodedChunk with rawLength+1 → StrataFormatException
@Test void envelopeRoundTrip()                 // unwrap(wrap(e)) equals e field-by-field, body by content
@Test void envelopeWithBadMagicIsAnError()
```

- [ ] **Step 2:** Run `./gradlew :strata-format:test` → FAIL (классов нет).
- [ ] **Step 3:** Реализовать типы из блока Interfaces. Тестовые помощники `SampleNbt`, `TestDicts` — в `src/test/java/.../testutil/` (NBT-подобные байты: повторяющиеся имена ключей, палитры строк `minecraft:...`, упакованные `long[]`; детерминированный `Random(seed)`).
- [ ] **Step 4:** Run `./gradlew :strata-format:test` → PASS.
- [ ] **Step 5:** Commit: `feat(format): zstd chunk codec with dictionaries and envelope`.

---

### Task 3: Контейнер региона — журнал записей и восстановление

**Files:**
- Create: `strata-format/src/main/java/org/alex_melan/strata/format/container/RegionContainer.java`,
  `ContainerOptions.java`, `ChunkEntry.java`, `RecordCodec.java` (package-private)
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/container/RegionContainerTest.java`,
  `RegionContainerCrashTest.java`

**Interfaces:**
- Consumes: `EncodedChunk`, `CodecId`, `StrataFormatException` (Task 2).
- Produces:
  - `record ContainerOptions(boolean sync, int checkpointEvery, double compactGarbageRatio, long compactMinGarbageBytes)`; `ContainerOptions.DEFAULT = new ContainerOptions(true, 256, 0.25, 262_144)`
  - `record ChunkEntry(int index, boolean tombstone, CodecId codec, int dictId, int rawLength, long offset, int bodyLength, int timestamp)`
  - `final class RegionContainer implements AutoCloseable`:
    `static RegionContainer open(Path file, int regionX, int regionZ, ContainerOptions opts) throws IOException` (не создаёт файл до первой записи),
    `Optional<ChunkEntry> entry(int localX, int localZ)`, `@Nullable EncodedChunk read(int localX, int localZ) throws IOException` (null — нет записи или надгробие),
    `void write(int localX, int localZ, EncodedChunk chunk, int timestampSec) throws IOException`,
    `void delete(int localX, int localZ, int timestampSec) throws IOException` (пишет надгробие),
    `void flush() throws IOException`, `void close() throws IOException`, `long fileBytes()`, `long garbageBytes()`,
    `IntStream presentIndexes()` (индексы `localZ*32+localX` с живыми данными, без надгробий),
    `static String fileName(int regionX, int regionZ)` → `"r.<x>.<z>.strata"`.
    Все публичные методы `synchronized`.

Формат файла v1 (решение плана; big-endian, CRC32C из `java.util.zip.CRC32C`):

```
Заголовок файла, 64 байта по смещению 0:
  [0..8)   magic "STRATA\r\n"
  [8..10)  u16 formatVersion = 1        [10..12) u16 flags = 0
  [12..16) i32 regionX                  [16..20) i32 regionZ
  [20..28) u64 checkpointOffset (0 = нет контрольной точки)
  [28..60) нули (резерв)                [60..64) u32 crc32c(байты 0..60)
Записи с 64-го байта, подряд, без выравнивания. Заголовок записи 32 байта:
  u32 magic 0x53524331 ("SRC1") | u8 type (1=CHUNK, 2=TOMBSTONE, 3=CHECKPOINT) | u8 codec
  u16 index (0..1023; для CHECKPOINT = 0xFFFF) | u32 dictId | u32 timestamp | u32 rawLength
  u32 bodyLength | u32 headerCrc = crc32c(первые 24 байта) | u32 bodyCrc = crc32c(тело)
затем тело (bodyLength байт).
(Ruling R6, после рецензии Task 3: отдельный CRC заголовка — иначе повреждённые `bodyLength`/`index`
записи посреди файла молча перескакивают целые записи или приписывают запись чужому слоту.)
```

Восстановление (в этой задаче — без контрольных точек), правила R6: заголовок с неверным `headerCrc` —
поля не доверены: если дальше есть целая запись — `open` отказывает, иначе это хвост; заголовок верен,
но тело выходит за конец файла — хвост (оборванная запись); заголовок верен, тело целиком на месте, но
`bodyCrc` неверен — «повреждённая запись посередине» с доверенными `index`/`bodyLength`, если за ней есть
целая запись, иначе — хвост (после сбоя хвостовые блоки могут оказаться нулями; неподтверждённая запись
теряется, слот откатывается к прежней версии). Хвост логически отрезается, физически — `truncate` перед
следующей записью. Последняя запись каждого
индекса побеждает. Новый формат (formatVersion > 1) → `StrataFormatException("unsupported format version …")`.
Ошибка записи посреди добавления: позиция конца файла в памяти не сдвигается, исключение пробрасывается.

- [ ] **Step 1: Write the failing tests** (`RegionContainerTest`)

```java
@Test void writeThenReadAcrossReopen(@TempDir Path dir)  // write 3 chunks, close, reopen → read equals (codec, dictId, rawLength, body)
@Test void negativeRegionCoordinates(@TempDir Path dir) {
    assertThat(RegionContainer.fileName(-1, -2)).isEqualTo("r.-1.-2.strata");
    // open(file, -1, -2) → write/read round trip; reopen with wrong coords (0,0) → StrataFormatException("region coordinates")
}
@Test void latestWriteWins()                 // write v1, write v2 same index → read == v2 after reopen
@Test void tombstoneHidesChunk()             // write, delete → read == null, entry().get().tombstone() == true, presentIndexes() lacks it
@Test void openingMissingFileDoesNotCreateIt() // open(nonexistent) → read==null; Files.exists(file) == false; after write → exists
@Test void hugeChunk64MiB()                  // body of 64 MiB random bytes round-trips; fileBytes() < 64 MiB + 1 KiB
@Test void futureFormatVersionIsRejected()   // patch header version=2 (recompute crc) → open throws StrataFormatException containing "format version"
```

- [ ] **Step 2: Write the failing crash tests** (`RegionContainerCrashTest`)

```java
@Test void truncationAtEveryByteOfLastRecordKeepsPreviousVersion(@TempDir Path dir) {
    // write A(v1) and B(v1); remember size S; write A(v2) (size S2); close.
    // for cut in S..S2-1: copy file, truncate copy to `cut`, open copy:
    //   read(A) == v1 body, read(B) == v1 body; then write A(v3) on the copy, reopen → read(A) == v3
}
@Test void flippedByteInLastRecordFallsBackToPreviousVersion()  // corrupt a byte in A(v2) body → read(A) == v1
@Test void ioErrorMidAppendLeavesContainerConsistent() {
    // FaultyFileSystem (test helper wrapping FileChannel) throws IOException after N bytes of the next write
    // write A(v2) → throws IOException; same container instance: read(A) == v1; write A(v3) → ok; reopen → read(A) == v3
}
@Test void corruptedRecordIsAnErrorWhenItIsTheOnlyVersion() // only version of A corrupted in the MIDDLE of the file
    // (a later valid record for B follows) → read(A) throws StrataFormatException, never returns null
```

Для `ioErrorMidAppend…` контейнер принимает фабрику каналов: package-private
`static RegionContainer open(Path, int, int, ContainerOptions, ChannelFactory)` и
`interface ChannelFactory { FileChannel open(Path p, OpenOption... o) throws IOException; }`.

Примечание к последнему тесту: CRC-ошибка у записи в середине файла не обрезает хвост (после неё
есть валидные записи). Индекс запоминает эту запись как «повреждённую», и `read` бросает
исключение. Обрезка допустима только для невалидного **хвоста**.

- [ ] **Step 3:** Run `./gradlew :strata-format:test --tests '*RegionContainer*'` → FAIL.
- [ ] **Step 4:** Реализовать `RegionContainer` и `RecordCodec` по формату выше (без контрольных точек: `checkpointOffset` всегда 0, при открытии — полное сканирование).
- [ ] **Step 5:** Run тот же набор → PASS.
- [ ] **Step 6:** Commit: `feat(format): append-only region container with crash recovery`.

---

### Task 4: Контейнер — контрольные точки и уплотнение

**Files:**
- Modify: `strata-format/src/main/java/org/alex_melan/strata/format/container/RegionContainer.java`, `RecordCodec.java`
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/container/CheckpointTest.java`, `CompactionTest.java`

**Interfaces:**
- Consumes: Task 3.
- Produces: `boolean needsCompaction()`; `void compact(IntPredicate keepTombstone) throws IOException`
  (`keepTombstone.test(index)` — сохранять ли надгробие; LAZY передаёт «у `.mca` есть этот чанк»).

Контрольная точка: запись `CHECKPOINT`, тело = zstd(уровень 3) от таблицы 1024 × 30 байт
(`u64 offset`, `u32 bodyLength`, `u32 rawLength`, `u32 dictId`, `u32 timestamp`, `u8 codec`, `u8 state`
(0 нет, 1 чанк, 2 надгробие, 3 повреждено), `u32 crc записи`) + `u64 garbageBytes`. Пишется в `close()`,
в `flush()` и автоматически после каждых `checkpointEvery` записей. Порядок: добавить запись →
(fsync, если `sync`) → переписать заголовок файла с новым `checkpointOffset` → (fsync). Открытие:
заголовок валиден и указывает на валидную CHECKPOINT → таблица из неё + сканирование записей после
неё; иначе — полное сканирование (Task 3).

Уплотнение: пишет живые записи (и надгробия, где `keepTombstone` истинно) в `<file>.compact.tmp`,
контрольная точка, fsync, `Files.move(tmp, file, ATOMIC_MOVE, REPLACE_EXISTING)`, переоткрытие канала.
`needsCompaction()` = `garbage >= compactMinGarbageBytes && garbage >= compactGarbageRatio * fileBytes`.
Брошенный `*.compact.tmp` при открытии удаляется. Если после уплотнения не осталось ни одной записи —
файл удаляется.

- [ ] **Step 1: Write the failing tests**

```java
@Test void reopenUsesCheckpointWithoutFullScan()   // 300 writes (checkpointEvery=256), close; reopen with a ChannelFactory
    // that counts bytes read → bytesRead < 64 KiB; all 300 reads correct
@Test void recordsAfterCheckpointAreReplayed()     // 10 writes, flush(), 5 more writes, NO close (simulate crash: drop instance,
    // copy file) → reopen copy: all 15 latest versions readable
@Test void tornHeaderFallsBackToFullScan()         // corrupt byte 25 of header → reopen still reads everything
@Test void garbageIsTracked()                      // write A 10× with 1 KiB bodies → garbageBytes() >= 9 * 1024
@Test void compactionPreservesDataAndShrinks()     // write 1000 chunks, rewrite 500 of them 3×; compact(i -> false)
    // → every read equals latest; fileBytes() < before/2; garbageBytes() == 0
@Test void compactionDropsOrKeepsTombstones()      // delete 2 chunks; compact(i -> i == idxKeep) → entry(keep).tombstone()==true, entry(drop).isEmpty()
@Test void staleCompactTmpIsRemovedOnOpen()        // create "<file>.compact.tmp" junk → open → tmp gone, data intact
@Test void emptyAfterCompactionDeletesFile()       // write+delete one chunk; compact(i -> false) → Files.exists(file) == false
```

- [ ] **Step 2:** Run `./gradlew :strata-format:test --tests '*Checkpoint*' --tests '*Compaction*'` → FAIL.
- [ ] **Step 3:** Реализовать.
- [ ] **Step 4:** Run `./gradlew :strata-format:test` → PASS (вместе с тестами Task 3).
- [ ] **Step 5:** Commit: `feat(format): checkpoints and compaction for region container`.

---

### Task 5: Словари — хранилище и обучение

**Files:**
- Create: `strata-format/src/main/java/org/alex_melan/strata/format/dict/DictionaryStore.java`, `DictionaryTrainer.java`
- Create: `strata-format/src/main/resources/org/alex_melan/strata/dicts/index.properties` (пока пустой; заполняется в Task 14)
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/dict/DictionaryStoreTest.java`

**Interfaces:**
- Consumes: `ZstdDictionary`, `DictionaryResolver`, `StorageType` (Task 2).
- Produces:
  - `final class DictionaryTrainer { static ZstdDictionary train(List<byte[]> samples, int dictSizeBytes) throws StrataFormatException; }` (по умолчанию 112 640 байт = 110 КиБ)
  - `final class DictionaryStore implements DictionaryResolver`:
    `static DictionaryStore forWorld(Path worldRoot)` (папка `worldRoot/strata/dicts/`),
    `Optional<ZstdDictionary> resolve(int id)` (сначала папка мира, затем встроенные ресурсы),
    `Optional<ZstdDictionary> defaultFor(StorageType t) throws IOException` — словарь по умолчанию
    (переопределение мира `strata/dicts/default.properties` → иначе встроенный `index.properties`);
    при первом обращении **копирует** выбранный словарь в папку мира, если его там нет,
    `void install(StorageType t, ZstdDictionary d, boolean makeDefault) throws IOException`.
  - Имена файлов: `<dirName типа>-<id в hex, 8 знаков>.zdict`, например `region-1a2b3c4d.zdict`.

- [ ] **Step 1: Write the failing tests**

```java
@Test void trainedDictionaryHasNonZeroIdAndHelps()   // ratio with dict > 1.3 × ratio without on SampleNbt chunks
@Test void defaultDictIsCopiedIntoWorld(@TempDir Path world) // bundled test resource dict as default for CHUNK →
    // defaultFor(CHUNK) returns it AND file world/strata/dicts/region-<id>.zdict now exists with identical bytes
@Test void worldDictWinsOverBundled()                 // same id in both places with different bytes → world bytes
@Test void unknownIdResolvesEmpty()                   // resolve(0xDEADBEEF).isEmpty()
@Test void installAsDefaultIsPersisted()              // install(POI, d, true) → new store instance: defaultFor(POI).id()==d.id()
@Test void noDefaultMeansNoDictionary()               // empty index → defaultFor(ENTITIES).isEmpty()
```

Встроенный словарь для теста — `src/test/resources/org/alex_melan/strata/dicts/` (отдельный от main
`index.properties`), загрузчик ресурсов `DictionaryStore` принимает `ClassLoader` в package-private перегрузке.

- [ ] **Step 2:** Run → FAIL. **Step 3:** Реализовать. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit: `feat(format): dictionary store (world-local copies) and trainer`.

---

### Task 6: Чтение и запись Anvil (`.mca`)

**Files:**
- Create: `strata-format/src/main/java/org/alex_melan/strata/format/anvil/AnvilRegionReader.java`,
  `AnvilRegionWriter.java`, `RegionFileNames.java`
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/anvil/AnvilRoundTripTest.java`

**Interfaces:**
- Consumes: `StrataFormatException` (Task 2). lz4-java (`net.jpountz.lz4.LZ4BlockInputStream`) — `compileOnly` + `testImplementation`.
- Produces:
  - `record RegionCoords(int x, int z)`; `final class RegionFileNames { static Optional<RegionCoords> parse(String fileName, String ext); static String name(int x, int z, String ext); }`
  - `final class AnvilRegionReader implements AutoCloseable { static AnvilRegionReader open(Path mca) throws IOException; boolean has(int localX, int localZ); @Nullable byte[] readRaw(int localX, int localZ) throws IOException /* распакованный NBT */; int timestamp(int localX, int localZ); IntStream presentIndexes(); }` —
    сжатия 1 gzip, 2 zlib, 3 none, 4 lz4; внешние `c.<x>.<z>.mcc` (флаг 128); 127 (custom) → `StrataFormatException("unsupported custom compression …")`; повреждения → исключение, не null
  - `final class AnvilRegionWriter implements AutoCloseable { static AnvilRegionWriter create(Path mca) throws IOException /* пишет в <mca>.tmp, close() → ATOMIC_MOVE */; void write(int localX, int localZ, byte[] rawNbt, int timestamp) throws IOException; }` — zlib, сектора 4 КиБ, ≥ 256 секторов → внешний `.mcc`, как ванилла (`RegionFile.write` в `~/Java/26.1_code/core_src/net/minecraft/world/level/chunk/storage/RegionFile.java`)
  - `static List<Path> externalFiles(Path mca)` в `AnvilRegionReader` — все `.mcc` этого региона (для удаления после перевода)

- [ ] **Step 1: Write the failing tests**

```java
@Test void writerOutputIsReadByReader(@TempDir Path d)       // 50 random chunks (1..40 KiB) round-trip, timestamps preserved
@Test void oversizedChunkGoesToMcc(@TempDir Path d)          // 2 MiB incompressible payload → c.<x>.<z>.mcc exists; reader returns it
@Test void lz4CompressedChunksAreReadable(@TempDir Path d)   // hand-build an .mca whose chunk uses type 4 (LZ4BlockOutputStream)
@Test void customCompressionIsAnError(@TempDir Path d)       // type 127 → StrataFormatException containing "custom compression"
@Test void sectorLayoutIsValid(@TempDir Path d)              // every offset ≥ 2, no overlaps, file size % 4096 == 0
@Test void realWorldRegionsAreReadable()                     // @EnabledIfSystemProperty(named="strata.it.world", matches=".+")
    // read every chunk of every .mca under the given world; count > 0; no exceptions
```

- [ ] **Step 2:** Run → FAIL. **Step 3:** Реализовать. **Step 4:** Run `./gradlew :strata-format:test` и
  `./gradlew :strata-format:test -Dstrata.it.world=$HOME/Java/26.1_code/world --tests '*realWorld*'`
  (системное свойство пробросить в задачу `test`) → PASS; 7 240 чанков прочитаны.
- [ ] **Step 5:** Commit: `feat(format): Anvil region reader/writer`.

---

### Task 7: Минимальная модель NBT

**Files:**
- Create: `strata-format/src/main/java/org/alex_melan/strata/format/nbt/` — `Tag.java` (sealed),
  `CompoundTag.java`, `ListTag.java`, `NumericTags.java` (записи Byte/Short/Int/Long/Float/Double),
  `ArrayTags.java` (ByteArray/IntArray/LongArray), `StringTag.java`, `NbtIo.java`, `NbtEquality.java`
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/nbt/NbtIoTest.java`

**Interfaces:**
- Produces: `NbtIo.readNamedRoot(DataInput) → CompoundTag`, `NbtIo.writeNamedRoot(DataOutput, String name, CompoundTag)`,
  `NbtIo.readGzip(Path) → CompoundTag`, `NbtIo.writeGzipAtomic(Path, CompoundTag)` (через `<file>.strata.tmp` + ATOMIC_MOVE),
  `NbtEquality.semanticEquals(Tag a, Tag b)` (spec 6.4: порядок ключей не важен, типы важны, float/double — по сырым битам),
  `CompoundTag`: `get(String)`, `put(String, Tag)`, `getCompound(String) → Optional<CompoundTag>`, `getString(String) → Optional<String>`.
  Используется Task 12 (защита в `level.dat`) и этапом 2.

- [ ] **Step 1: Write the failing tests**

```java
@Test void roundTripsEveryTagType()                // tree with all 12 tag types; write→read → semanticEquals
@Test void bytesMatchMinecraftForRealChunks()      // @EnabledIfSystemProperty strata.it.world: for 200 real chunks
    // (AnvilRegionReader.readRaw) → readNamedRoot → writeNamedRoot → reparse → semanticEquals(original parse)
@Test void semanticEqualsIgnoresKeyOrderOnly()     // same entries, different insertion order → true; IntTag(1) vs LongTag(1) → false;
    // list order swapped → false; Float NaN with different payload bits → false
@Test void levelDatGzipRoundTrip(@TempDir Path d)  // writeGzipAtomic then readGzip → equal; no *.tmp left
```

- [ ] **Step 2:** Run → FAIL. **Step 3:** Реализовать (имена ключей — модифицированный UTF-8, как в `DataInput.readUTF`). **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit: `feat(format): minimal NBT model with semantic equality`.

---

### Task 8: CLI — convert, export, verify, stats, train-dict

**Files:**
- Create: `strata-cli/src/main/java/org/alex_melan/strata/cli/` — `StrataCli.java`, `WorldScanner.java`,
  `ConvertCommand.java`, `ExportCommand.java`, `VerifyCommand.java`, `StatsCommand.java`, `TrainDictCommand.java`
- Test: `strata-cli/src/test/java/org/alex_melan/strata/cli/ConvertExportTest.java`, `WorldScannerTest.java`

**Interfaces:**
- Consumes: Tasks 2–7.
- Produces:
  - `record StorageDir(Path dir, StorageType type)`; `WorldScanner.scan(Path worldRoot) → List<StorageDir>` — все
    каталоги `region`, `entities`, `poi` на любой глубине (раскладка 26.x `dimensions/<ns>/<dim>/region` и старая `region`, `DIM-1/region`);
    `worldRoot` — каталог с `level.dat` (иначе ошибка `"not a world folder (no level.dat)"`).
  - Команды (picocli): `strata convert <world> [--keep-original] [--level 3] [--no-dict]`,
    `strata export <world> [--region <type>:<x>,<z>]... [--keep-strata]`, `strata verify <world>`,
    `strata stats <world>`, `strata train-dict <world> --type region|entities|poi [--size 112640] [--sample 20000] [--set-default]`.
    Код выхода: 0 — успех, 1 — ошибки данных, 2 — неверные аргументы.

Поведение `convert` для региона: прочитать все чанки `.mca` → закодировать (ZSTD, уровень, словарь
`DictionaryStore.defaultFor(type)`) → записать в `r.x.z.strata.tmp` → закрыть → перечитать каждый чанк и
сравнить байты с исходными → `ATOMIC_MOVE` в `r.x.z.strata` → удалить `.mca` и его `.mcc` (если нет
`--keep-original`). Если `.strata` уже есть и `.mca` тоже (прерванный перевод) — проверить `.strata`
против `.mca`; совпало → удалить `.mca`; нет → ошибка с именем региона, ничего не удалять.
`export` — обратное, `.mca` через `AnvilRegionWriter`; `.strata` удаляется только после проверки.
Переключение защиты мира (Task 12) сюда добавит Task 12.

- [ ] **Step 1: Write the failing tests**

```java
@Test void convertThenExportRestoresIdenticalChunkBytes(@TempDir Path w) {
    // TestWorlds.synthetic(w): level.dat + dimensions/minecraft/overworld/{region,entities,poi} with 3 regions
    // (incl. negative coords, one oversized chunk → .mcc), record all raw chunk bytes
    assertThat(run("convert", w.toString())).isZero();
    assertThat(glob(w, "**/*.mca")).isEmpty(); assertThat(glob(w, "**/*.mcc")).isEmpty();
    assertThat(run("verify", w.toString())).isZero();
    assertThat(run("export", w.toString())).isZero();
    assertThat(glob(w, "**/*.strata")).isEmpty();
    assertThat(TestWorlds.allRawChunks(w)).isEqualTo(recorded);   // map (type,region,index) → bytes
}
@Test void keepOriginalLeavesMca()
@Test void interruptedConvertIsCompleted()    // pre-create a valid .strata for one region while its .mca remains → convert → .mca removed, data equal
@Test void mismatchedLeftoverIsReportedNotDeleted() // .strata with one chunk altered + .mca → exit 1, both files still present
@Test void verifyDetectsCorruption()          // flip a byte inside a record body → verify exit 1, message names the region file
@Test void notAWorldFolder()                  // no level.dat → exit 2, message "not a world folder"
@Test void trainDictSetsWorldDefault()        // train-dict --type region --set-default → world/strata/dicts/default.properties has region=<id>
@Test void realWorldRoundTrip()               // @EnabledIfSystemProperty strata.it.world: copy world to @TempDir, convert, verify, export, compare bytes
```

- [ ] **Step 2:** Run `./gradlew :strata-cli:test` → FAIL. **Step 3:** Реализовать. **Step 4:** Run → PASS;
  `realWorldRoundTrip` с `-Dstrata.it.world=$HOME/Java/26.1_code/world` → PASS.
- [ ] **Step 5:** Commit: `feat(cli): convert/export/verify/stats/train-dict`.

---

### Task 9: Ядро плагина (без привязки к версии Paper)

**Files:**
- Create: `strata-plugin/src/main/java/org/alex_melan/strata/plugin/` — `StrataPlugin.java`, `StrataConfig.java`,
  `Mode.java`, `PaperVersionGate.java`, `PaperFingerprint.java`, `PaperAdapter.java`, `AdapterLoader.java`, `StrataBackend.java`,
  `ChunkEncoder.java`, `RegionBridge.java`, `ContainerRegistry.java`, `LazyDecodingInputStream.java`,
  `WorldInitListener.java`, `StrataCommand.java`
- Create: `strata-plugin/src/main/resources/paper-plugin.yml`, `config.yml`
- Test: `strata-plugin/src/test/java/org/alex_melan/strata/plugin/` — `PaperVersionGateTest.java`,
  `StrataConfigTest.java`, `RegionBridgeTest.java`, `ChunkEncoderTest.java`

**Interfaces:**
- Consumes: Tasks 2–6.
- Produces (их используют адаптеры, Tasks 10–11):
  - `enum Mode { OFF, LAZY, STRATA_ONLY }`
  - `interface PaperAdapter { void install(org.bukkit.World world, StrataBackend backend) throws Exception; }`;
    реализации — `org.alex_melan.strata.paper.v26_1_2.Adapter`, `org.alex_melan.strata.paper.v26_3.Adapter`
    с публичным конструктором без аргументов.
  - `enum Compatibility { STRICT, FINGERPRINT, ALLOW_UNTESTED }` (ключ `paper-compatibility`, по умолчанию `FINGERPRINT`)
  - `final class PaperVersionGate { record Decision(boolean allowed, @Nullable String adapterClass, String reason) {} static Decision decide(String mcVersion, OptionalInt build, Compatibility mode, boolean jvmOverride, Supplier<Optional<String>> runningFingerprint, Map<String, String> testedFingerprints); }` —
    порядок: нет адаптера для версии → запрет; сборка в списке → разрешено; `ALLOW_UNTESTED` или
    `jvmOverride` → разрешено (reason с предупреждением); `FINGERPRINT` и отпечаток совпал с
    `testedFingerprints.get(mcVersion)` → разрешено (reason «fingerprint match»); иначе запрет
    (reason называет сборку и способ переопределения). `runningFingerprint` вызывается только когда нужен.
  - `final class PaperFingerprint { static String compute(Path serverJar) throws IOException; static Optional<Path> locateServerJar(ClassLoader serverLoader); static Map<String,String> loadTested() /* ресурс /org/alex_melan/strata/paper-fingerprints.properties: <mcVersion>=<hex> */; }` —
    алгоритм отпечатка — spec 6.2, п. 2: отсортированные строки `<className> <sha256(class bytes)>` для
    ядра ввода-вывода + отсортированные имена всех классов jar, чей пул констант содержит
    `net/minecraft/world/level/chunk/storage/RegionFile` или `…/RegionFileStorage`; итог — SHA-256 hex.
    Запуск как инструмент: `main(String[] args)` печатает отпечаток jar → им заполнить ресурс для
    26.1.2 b74 и 26.3 b277 (jar уже скачаны: `/home/young-developer/Java/WorldsCompresser/run/cache/paper/26.1.2/versions/26.1.2/paper-26.1.2.jar`,
    `/home/young-developer/Java/WorldsCompresser/run/cache/paper/26.3/versions/26.3/paper-26.3.jar`).
  - `final class StrataBackend { Mode mode(); ChunkEncoder encoder(StorageType t); RegionBridge acquire(StorageType t, Path storageDir, int regionX, int regionZ, boolean sync) throws IOException; void release(RegionBridge b) throws IOException; DictionaryStore dictionaries(); }`
  - `final class ChunkEncoder { EncodedChunk encode(byte[] raw, int off, int len) throws IOException; }` —
    ZSTD с уровнем из конфига и словарём `defaultFor(type)`; при `verify-writes` декодирует результат и
    сравнивает байты, при несовпадении — `StrataFormatException("verify-writes mismatch …")`; сырой NBT
    больше 500 МиБ (предел Paper, spec 6.5) → `StrataFormatException("chunk exceeds 500 MiB …")` — в файле
    остаётся прежняя версия чанка.
  - `final class RegionBridge` (один на файл региона; ссылки считает `ContainerRegistry`):
    `@Nullable InputStream openRead(int lx, int lz) throws IOException` — на потоке ввода-вывода читает
    только тело записи, возвращает `LazyDecodingInputStream` (декодирование при первом `read`, т. е. в
    `finishRead` на пуле сжатия Paper); при надгробии — `null`; при `Mode.LAZY` и отсутствии записи —
    поток из `.mca` через `AnvilRegionReader`;
    `void writeEnvelope(int lx, int lz, ByteBuffer envelope) throws IOException` (`ChunkEnvelope.unwrap` → `RegionContainer.write`);
    `OutputStream openWrite(int lx, int lz)` (буфер сырого NBT; в `close()` — `encode` + `write`);
    `void delete(int lx, int lz) throws IOException` (надгробие, если в `.mca` есть чанк, иначе тоже надгробие — его уберёт уплотнение);
    **карантин (Ruling R8):** Paper при любой ошибке чтения пишет «chunk data will be lost» и генерирует чанк
    заново (`ChunkLoadTask`, 26.3), а потом сохраняет его поверх. Поэтому слот, чьи данные не удалось
    декодировать (повреждённая запись, нет словаря, ошибка кодека), запоминается, и перед первой перезаписью
    или удалением такого слота сырые байты записи копируются в
    `<мир>/strata/quarantine/<type>-r.<x>.<z>-<index>-<epochSec>.rec` (+ `.txt` с причиной), в лог — ERROR,
    счётчик в `/strata status`. Настройка `on-corrupt-chunk: quarantine` (по умолчанию) или `shutdown`
    (`Bukkit.shutdown()` при первом недекодируемом чтении);
    `boolean has(int lx, int lz)`; `void flush() throws IOException`; `void close() throws IOException` —
    после записи вызывает `compact(i -> mcaHas(i))`, если `needsCompaction()`; при закрытии в LAZY,
    если все чанки `.mca` перекрыты записями Strata, удаляет `.mca` и его `.mcc`.
  - `config.yml` (значения по умолчанию): `mode: LAZY`, `zstd-level: 3`, `verify-writes: true`,
    `checkpoint-every: 256`, `compaction.garbage-ratio: 0.25`, `compaction.min-garbage-bytes: 262144`,
    `worlds: ["*"]`, `paper-compatibility: fingerprint`, `on-corrupt-chunk: quarantine`.
  - `paper-plugin.yml`: `name: Strata`, `main: org.alex_melan.strata.plugin.StrataPlugin`,
    `bootstrapper: org.alex_melan.strata.plugin.StrataBootstrap` (класс появится в Task 12; до него — пустая реализация `PluginBootstrap`),
    `load: STARTUP`, `api-version: '26.1'`, команда `strata` с правом `strata.admin` (что обе версии Paper
    принимают этот файл, подтверждает Task 13).

`StrataPlugin.onEnable`: `PaperVersionGate.decide(ServerBuildInfo.buildInfo().minecraftVersionId(), buildNumber(), config.paperCompatibility(), Boolean.getBoolean("strata.allowUntestedPaper"), () -> PaperFingerprint.locateServerJar(...).map(PaperFingerprint::compute), PaperFingerprint.loadTested())`;
не разрешено → если в каталоге миров есть `.strata` — `Bukkit.shutdown()` с сообщением, что обновить;
иначе плагин выключается сам. Разрешено и `mode != OFF` → регистрирует `WorldInitListener`, который
для миров из `worlds` вызывает `adapter.install(world, backend)`; исключение установки → `Bukkit.shutdown()`
(мир не должен открыться без Strata, spec раздел 5). Команды: `/strata status` (по мирам: режим,
число открытых регионов, записанные/прочитанные чанки, сгенерированные чанки (`ChunkLoadEvent#isNewChunk`), байты до и после сжатия, время кодирования и
декодирования p50/p99, ошибки — spec 6.10), `/strata export <world> <type> <x> <z>` (пишет `.mca` региона в
`<world>/strata/export/` через `RegionBridge` + `AnvilRegionWriter`, под той же ссылкой из
`ContainerRegistry`), `/strata verify <world>` (асинхронно декодирует все записи всех `.strata` мира через
`ContainerRegistry`, печатает число проверенных и повреждённых чанков с именами файлов). `/strata compact`
и `/strata dict train` из spec 6.10 относятся к фоновому пересжатию и моделям — в план этапа 2.

- [ ] **Step 1: Write the failing tests**

```java
// PaperVersionGateTest — tested = Map.of("26.1.2","aa..","26.3","bb..")
assertThat(decide("26.1.2", OptionalInt.of(74), FINGERPRINT, false, fp("zz"), tested).adapterClass()).isEqualTo("org.alex_melan.strata.paper.v26_1_2.Adapter");
assertThat(decide("26.3", OptionalInt.of(277), STRICT, false, fp("zz"), tested).allowed()).isTrue();
assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp("bb.."), tested).allowed()).isTrue();   // reason "fingerprint match"
assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, false, fp("cc"), tested).allowed()).isFalse();    // reason mentions "278" and "paper-compatibility: allow-untested"
assertThat(decide("26.3", OptionalInt.of(278), STRICT, false, fp("bb.."), tested).allowed()).isFalse();       // strict ignores fingerprint
assertThat(decide("26.3", OptionalInt.of(278), ALLOW_UNTESTED, false, fp("cc"), tested).allowed()).isTrue();
assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, true, fp("cc"), tested).allowed()).isTrue();      // JVM override
assertThat(decide("26.4.1", OptionalInt.of(72), ALLOW_UNTESTED, true, fp("x"), tested).allowed()).isFalse();  // no adapter at all
assertThat(decide("26.1.2", OptionalInt.empty(), FINGERPRINT, false, fp("aa.."), tested).allowed()).isTrue(); // dev build w/o number, fingerprint matches
assertThat(decide("26.3", OptionalInt.of(278), FINGERPRINT, false, Optional::empty, tested).allowed()).isFalse(); // server jar not locatable
// fingerprint supplier is not invoked for tested builds (counting supplier == 0)

// PaperFingerprintTest (@EnabledIfSystemProperty strata.it.paperJars) — compute() on the two downloaded jars equals the
// committed resource values; compute() on a copy of a jar with one byte changed in RegionFile.class differs;
// adding a synthetic class that references RegionFile changes the fingerprint

// StrataConfigTest: defaults; mode parse case-insensitive; zstd-level outside 1..22 → error naming the key

// RegionBridgeTest (@TempDir region dir, Mode via constructor)
@Test void readIsLazyUntilFirstByte()        // openRead returns stream; decode counter == 0 until read()
@Test void corruptRecordThrowsNeverNull()    // corrupt body → openRead(...).read() throws IOException
@Test void undecodableSlotIsQuarantinedBeforeOverwrite() // corrupt slot; read fails; writeEnvelope(same slot) →
    // quarantine/<type>-r.0.0-<idx>-*.rec equals the original raw record bytes, .txt names the reason; new data readable
@Test void missingDictionarySlotIsQuarantinedBeforeDelete() // unknown dictId; read fails; delete → quarantined
@Test void missingDictionaryThrows()         // record references unknown dictId → IOException mentioning dictionary
@Test void lazyFallsBackToMcaAndStrataWins() // .mca has A,B; openRead(A) == mca bytes; writeEnvelope(A,new); openRead(A)==new;
    // delete(B) → openRead(B)==null; has(B)==false
@Test void strataOnlyIgnoresMca()            // Mode.STRATA_ONLY: .mca has A → openRead(A)==null
@Test void mcaRemovedWhenFullyOverridden()   // LAZY: .mca has A,B; write A and B; close() → .mca and its .mcc gone
@Test void sharedBridgePerFile()             // acquire twice same file → same instance; two releases → closed

// ChunkEncoderTest
@Test void verifyWritesCatchesBrokenCodec()  // encoder with a test hook that corrupts output → StrataFormatException("verify-writes")
@Test void rejectsChunksOver500MiB()         // encode(len = 500 MiB + 1) → StrataFormatException("500 MiB"), checked before allocating output
```

- [ ] **Step 2:** Run `./gradlew :strata-plugin:test` → FAIL. **Step 3:** Реализовать. **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit: `feat(plugin): core backend, region bridge, version gate, commands`.

---

### Task 10: Адаптер Paper 26.1.2 (режим A)

**Files:**
- Create: `strata-paper-v26_1_2/src/main/java/org/alex_melan/strata/paper/v26_1_2/` — `Adapter.java`,
  `StrataRegionCache.java`, `StrataRegionFile.java`, `StrataRegionFileVersion.java`
- Test: `strata-paper-v26_1_2/src/test/java/org/alex_melan/strata/paper/v26_1_2/PaperIoPathTest.java`

**Interfaces:**
- Consumes: `PaperAdapter`, `StrataBackend`, `RegionBridge`, `ChunkEncoder` (Task 9); `ChunkEnvelope` (Task 2).
- Produces: `org.alex_melan.strata.paper.v26_1_2.Adapter implements PaperAdapter`.

Факты Paper 26.1.2 build 74 (проверены по байткоду; исходники — `/home/young-developer/Java/WorldsCompresser/run/cache/paper/26.1.2/dec/`):
- Хранилища мира: `MoonriseRegionFileIO.getControllerFor(level, type).getCache()` для
  `RegionFileType.CHUNK_DATA → CHUNK`, `POI_DATA → POI`, `ENTITY_DATA → ENTITIES`; `level = ((CraftWorld) world).getHandle()`.
- `RegionFileStorage.regionCache` — `public final Long2ObjectLinkedOpenHashMap<RegionFile>`; приватные поля `folder`, `sync`, `info`.
- `RegionFile(RegionStorageInfo, Path path, Path externalFileDir, RegionFileVersion, boolean sync)` — публичный;
  открывает `path` с CREATE; финальный `moonrise$startWrite` оборачивает буфер через `this.version.wrap(...)`.
- Открытые для переопределения: `getChunkDataInputStream`, `getChunkDataOutputStream`, `write(ChunkPos, ByteBuffer)`
  (protected), `clear`, `hasChunk`, `doesChunkExist`, `flush`, `close`, `getPath`, `getRecalculateCount`.
- `ByteBuffer` в `write` = `[u32 длина][u8 id версии][полезная нагрузка]`; полезная нагрузка — то, что записал наш `wrap`.
- Ключ кэша — `ChunkPos.pack(regionX, regionZ)`; распаковка `ChunkPos.getX(long)`, `ChunkPos.getZ(long)`.

Решения:
- `Adapter.install`: для каждого типа — проверить, что `regionCache.isEmpty()` (иначе
  `IllegalStateException("region storage already in use: <folder>")`), заменить поле рефлексией на
  `StrataRegionCache` (снять `final` через `setAccessible`; при отказе JVM — исключение с текстом про режим B).
- `StrataRegionCache extends Long2ObjectLinkedOpenHashMap<RegionFile>`: `getAndMoveToFirst(long key)` при
  промахе создаёт `StrataRegionFile`, кладёт `putAndMoveToFirst` и возвращает его. Остальное поведение карты
  (вытеснение `removeLast().close()` в Paper) не меняется.
- `StrataRegionFile extends RegionFile`: конструктор `super(info, stubPath, folder, StrataRegionFileVersion.create(encoder), sync)`,
  `stubPath = folder.resolve(".strata-stub")` (пустой файл; создаётся один раз); все переопределения — делегирование в
  `RegionBridge` (`acquire` при создании, `release` в `close()` после `super.close()`); `getPath()` → путь `.strata`.
- `StrataRegionFileVersion.create(ChunkEncoder)`: экземпляр `RegionFileVersion` через приватный конструктор
  `(int id, String optionName, StreamWrapper<InputStream>, StreamWrapper<OutputStream>)`; `StreamWrapper` —
  приватный интерфейс → `java.lang.reflect.Proxy`; id `83`, `optionName = null`, **не** регистрировать в
  статических картах `RegionFileVersion`. Выходная обёртка: буферизует сырой NBT, в `close()` вызывает
  `encoder.encode(...)` и пишет `ChunkEnvelope.wrap(...)` в исходный поток; входная — тождественная (не используется).

- [ ] **Step 1: Write the failing tests** — через настоящие пути Paper, без сервера

```java
// Setup: RegionStorageInfo("test", Level.OVERWORLD, "chunk"); storage = new RegionFileStorage(info, dir, false) {} (constructor protected);
// install StrataRegionCache into it via the same helper Adapter uses; backend = test StrataBackend (LAZY, temp world root).
@Test void moonriseWriteThenReadRoundTrip() {
    CompoundTag tag = sampleChunkTag(3, -7);                       // xPos=3, zPos=-7, some sections
    WriteData wd = storage.moonrise$startWrite(3, -7, tag);        // runs our encoder (compression pool in Paper)
    storage.moonrise$finishWrite(3, -7, wd);                       // IO thread step
    ReadData rd = storage.moonrise$readData(3, -7);
    assertThat(rd.result()).isEqualTo(ReadData.ReadResult.HAS_DATA);
    assertThat(storage.moonrise$finishRead(3, -7, rd)).isEqualTo(tag);
    assertThat(glob(dir, "*.mca")).isEmpty();
    assertThat(dir.resolve("r.0.-1.strata")).exists();
}
@Test void legacyWritePathUsedByEntityStorage()   // storage.write(pos, tag) then storage.read(pos) equals tag
@Test void scanChunkSeesData()                    // storage.scanChunk(pos, visitor collecting "Status") → collected
@Test void deleteViaFinishWrite()                 // startWrite(x,z,null) → DELETE → finishWrite → readData NO_DATA
@Test void corruptRecordSurfacesAsIOException()   // corrupt .strata body → finishRead throws IOException (Paper logs; no regeneration)
@Test void lazyReadsExistingMca()                 // AnvilRegionWriter wrote r.0.0.mca with chunk (1,1) → readData/finishRead returns it
@Test void evictionDuringConcurrentWritesLosesNothing() {
    // GlobalConfiguration absent → cache size 256; write chunks to 300 distinct regions from 4 threads
    // (startWrite+finishWrite like Paper, finishWrite under storage monitor as Paper does) → all 300 read back equal
}
@Test void installRefusesStorageInUse()           // put a vanilla RegionFile into regionCache first → install throws IllegalStateException
```

- [ ] **Step 2:** Run `./gradlew :strata-paper-v26_1_2:test` → FAIL.
- [ ] **Step 3:** Реализовать. Если `new RegionFileStorage(...)`/`Level.OVERWORLD` в тесте требуют
  инициализации игры (`SharedConstants`/`Bootstrap.bootStrap()`), вызвать её в `@BeforeAll`.
- [ ] **Step 4:** Run → PASS.
- [ ] **Step 5:** Commit: `feat(paper-26.1.2): mode A adapter via region cache swap`.

---

### Task 11: Адаптер Paper 26.3 (режим A)

**Files:**
- Create: `strata-paper-v26_3/src/main/java/org/alex_melan/strata/paper/v26_3/` — те же четыре класса, что в Task 10
- Test: `strata-paper-v26_3/src/test/java/org/alex_melan/strata/paper/v26_3/PaperIoPathTest.java`

**Interfaces:**
- Consumes/Produces: как Task 10; класс `org.alex_melan.strata.paper.v26_3.Adapter`.

Отличия 26.3 build 277 (исходники `/home/young-developer/Java/WorldsCompresser/run/cache/paper/26.3/dec/`):
`regionCache` — `private final Long2ObjectLinkedOpenHashMap<Optional<RegionFile>>`, поэтому кэш
возвращает `Optional.of(strataRegionFile)`; конструктор `RegionFileStorage(info, folder, sync)` публичный;
`getRegionFile(ChunkPos)` убран, есть приватный `getRegionFile(ChunkPos, boolean create)`; у `RegionFile`
финальные `moonrise$getRecalculateCount`, `moonrise$tryRecalcHeader`, `moonrise$recalculateHeader`;
oversized-механизма нет. Защищённые и открытые методы `RegionFile` — тот же набор, что в Task 10.

- [ ] **Step 1:** Тот же набор тестов, что в Task 10 (копия с поправками на API 26.3), → FAIL.
- [ ] **Step 2:** Реализовать. Общий код с 26.1.2 не выносить: модули компилируются против разных
  dev bundle; общее уже живёт в `RegionBridge`.
- [ ] **Step 3:** Run `./gradlew :strata-paper-v26_3:test` → PASS; `./gradlew build` → PASS.
- [ ] **Step 4:** Commit: `feat(paper-26.3): mode A adapter`.

---

### Task 12: Защита от открытия мира без Strata (spec 6.6)

**Files:**
- Create: `strata-format/src/main/java/org/alex_melan/strata/format/guard/WorldGuard.java`
- Create: `strata-plugin/src/main/java/org/alex_melan/strata/plugin/StrataBootstrap.java`, `GuardKeeper.java`
- Modify: `strata-cli/.../ConvertCommand.java`, `ExportCommand.java` (вооружить или снять защиту)
- Test: `strata-format/src/test/java/org/alex_melan/strata/format/guard/WorldGuardTest.java`
- Test (живой, в Task 13): сценарии `guardBlocksPlainPaper`, `guardSurvivesKill9`

**Interfaces:**
- Consumes: `NbtIo`, `CompoundTag` (Task 7).
- Produces: `final class WorldGuard { static boolean isArmed(Path worldRoot) throws IOException; static void arm(Path worldRoot) throws IOException; static void disarm(Path worldRoot) throws IOException; static boolean hasStrataData(Path worldRoot) throws IOException; }`

Механизм (по фактам Paper 26.1.2 `net/minecraft/server/Main.java`: `PluginInitializerManager.load(options)`
выполняется **до** чтения `level.dat` и проверки `summary.isCompatible()`; при несовместимости сервер
пишет `"This world was created by an incompatible version."` и завершается, не создавая чанков):
- **Вооружить:** в `level.dat` заменить `Data.Version.Series` на `"strata"` (исходное значение сохранить в
  `<мир>/strata/guard.properties` как `series=<исходное>`), запись через `NbtIo.writeGzipAtomic`. `level.dat_old`
  тоже вооружить, если существует.
- **Снять** — вернуть исходное значение.
- `StrataBootstrap` (выполняется до проверки `level.dat`): для основного мира (`level-name` из
  `server.properties`, каталог мира из `bukkit.yml settings.world-container` или `--universe`) — если
  вооружён и версия Paper разрешена (`PaperVersionGate` с `paper-compatibility` из `plugins/Strata/config.yml`,
  который бутстрапер читает сам, и с отпечатком запущенного jar) и `mode != OFF` — снять защиту на диске. Иначе
  оставить вооружённым и написать в лог, почему сервер не стартует.
- `GuardKeeper` (после включения плагина): снова вооружает каждый мир, в который установлен адаптер, после
  каждой записи `level.dat` сервером (`WatchService` на каталог мира: `ENTRY_CREATE`/`ENTRY_MODIFY` для
  `level.dat` → `arm`), плюс проверка раз в 5 с и в `onDisable`. Отклонения от ожидаемого (например,
  `WorldSaveEvent` пишет `level.dat` иначе, чем предполагается) — проверить на живом сервере в Task 13.
- Перед реализацией проверить по декомпиляции 26.3, что порядок «бутстрап → проверка `isCompatible`» и
  сравнение по `Series` (`DataVersion.isCompatible`) те же. Если в 26.3 иначе — остановиться и сообщить.
- CLI: `convert` после успешного перевода — `arm`; `export`, когда в мире не осталось `.strata`, — `disarm`.

- [ ] **Step 1: Write the failing tests**

```java
@Test void armDisarmRoundTrip(@TempDir Path w)   // level.dat with Data.Version.Series="main" → arm → Series=="strata", guard.properties series=main;
    // disarm → Series=="main"; all other tags semanticEquals the original (NbtEquality)
@Test void armIsIdempotent()                     // arm twice → guard.properties still "main"
@Test void armAlsoProtectsLevelDatOld()
@Test void disarmWithoutRecordIsAnError()        // Series=="strata" but no guard.properties → StrataFormatException
@Test void hasStrataDataScansAllDimensions()     // .strata under dimensions/minecraft/the_nether/entities → true
// ConvertExportTest (Task 8) extended:
@Test void convertArmsAndExportDisarms()
```

- [ ] **Step 2:** Run → FAIL. **Step 3:** Реализовать. **Step 4:** Run `./gradlew build` → PASS.
- [ ] **Step 5:** Commit: `feat: world guard against opening Strata worlds without Strata`.

---

### Task 13: Живой харнесс и сквозные проверки на настоящем Paper

**Files:**
- Create: `strata-live-tests/build.gradle.kts` (модуль подключить в `settings.gradle.kts`), задача `liveTest` (не входит в `build`)
- Create: `strata-live-tests/src/test/java/org/alex_melan/strata/live/` — `PaperServer.java` (скачивание, запуск, консоль),
  `LiveScenariosTest.java`
- Modify: `strata-plugin/.../StrataCommand.java` — скрытая `/strata debug pregen <world> <radiusChunks>` (только при `debug: true` в конфиге)

**Interfaces:**
- Consumes: shadow jar плагина (Task 1), CLI (Task 8), `WorldGuard` (Task 12), `AnvilRegionReader`, `RegionContainer`, `NbtIo`.
- Produces: `PaperServer` — `static PaperServer prepare(String version, int build, String sha256, Path runDir)`;
  `start(boolean withPlugin)`, `command(String)`, `awaitLog(Pattern, Duration)`, `stop()`, `kill9()`, `exitCode()`.

`PaperServer`: скачивает Paper из `https://fill.papermc.io/v3/projects/paper/versions/<v>/builds/<b>`, сверяет
sha256 (26.1.2 b74 — `1d70b1dab9cf4a6de615209a536f3a45a2186240253c428213ce2188ab95e5f7`; 26.3 b277 —
`7b1ede07ecd07adea3b6fa1f6438a4e05c9ad7884306f9f91529e702be66c425`), кэш в `run/cache/`; `eula.txt` →
`eula=true`; `server.properties`: `level-seed=12345`, `online-mode=false`, `view-distance=4`,
`simulation-distance=4`, `sync-chunk-writes=true`, `spawn-protection=0`; плагин + `config.yml` с `debug: true`.

Сценарии (каждый — для 26.1.2 и для 26.3, `@ParameterizedTest`):
- [ ] **Step 1:** `pregenWritesOnlyStrata`: старт с плагином → `strata debug pregen world 24` → `save-all flush` → `stop`;
  ожидание: `.strata` во всех трёх хранилищах overworld, ни одного `.mca`/`.mcc`; `WorldGuard.isArmed(world)`.
- [ ] **Step 2:** `restartReadsEverything`: второй запуск, снова `debug pregen` того же радиуса — лог плагина
  показывает 0 перегенерированных чанков (счётчик `/strata status`: `generated=0`, `read>0`); `/strata verify world`
  → `corrupt=0`; после остановки CLI `strata verify` → код 0.
- [ ] **Step 3:** `kill9DuringWritesIsRecoverable`: pregen радиуса 48 и `kill9()` через 5 с после начала записи →
  запуск: сервер стартует, `strata verify` → 0, ошибок чтения в логе нет.
- [ ] **Step 4:** `guardBlocksPlainPaper`: мир после Step 1, старт **без** плагина → процесс завершается, в логе
  `"incompatible version"`, ни одного нового `.mca`; файлы `.strata` не изменились (sha256 до и после).
- [ ] **Step 5:** `exportOpensInPlainPaper`: `strata export` → старт без плагина → `Done (` в логе; чанки из `.mca`
  побайтно равны декодированным из `.strata` до экспорта (сравнение по NBT `semanticEquals`).
- [ ] **Step 6:** `lazyMigrationOfExistingWorld`: мир, созданный чистым Paper (`.mca`) → старт с плагином в LAZY →
  pregen и выход → и старые, и новые чанки читаются; после записи во все чанки региона его `.mca` удалён.
- [ ] **Step 7:** `untestedBuildPolicy`: Paper 26.3 build 276 (скачать так же, sha256 взять из ответа fill API и
  записать в тест). Ожидаемый исход определяется заранее инструментом `PaperFingerprint` (совпадает ли отпечаток
  276 с 277): совпал → сервер с плагином стартует, в логе «fingerprint match»; не совпал → стартует только с
  `paper-compatibility: allow-untested`, без него останавливается с сообщением, а чистый Paper мир не открывает.
- [ ] **Step 8:** Run `./gradlew :strata-live-tests:liveTest` → все сценарии PASS для обеих версий.
- [ ] **Step 9:** Commit: `test(live): end-to-end scenarios on Paper 26.1.2 and 26.3`.

---

### Task 14: Встроенные словари, уровень zstd и отчёт о замерах

**Files:**
- Create: `strata-format/src/main/resources/org/alex_melan/strata/dicts/{region,entities,poi}-<id>.zdict`, заполнить `index.properties`
- Create: `docs/research/2026-12-stage1-results.md`, `docs/research/Stage1Bench.java` (или задача `strata-cli bench`)
- Create: `README.md` (по-русски: что это, установка, режимы, команды, CLI, ограничения, сторонние инструменты через экспорт)

Корпус (только локально, `corpus/` в `.gitignore`):
- **Сгенерированный** (для обучения встроенных словарей): через `PaperServer` + `debug pregen` — миры 26.1.2 и
  26.3, сиды 12345 и 8675309, радиус 64 чанка, все три измерения; обучение `train-dict` по каждому типу на
  объединении версий (словарь общий для 26.1.2 и 26.3, если на корпусе другой версии он хуже не более чем на 3 %; иначе — по словарю на версию, выбор по `DataVersion` мира).
- **Застроенный** (только замеры, spec раздел 9): найти публичные загрузки миров серверов (кандидаты —
  миры сезонов Hermitcraft), проверить условия использования, обновить до 26.3 через Paper 26.3
  `--forceUpgrade`, перевести CLI в Strata.

- [ ] **Step 1:** Сгенерировать корпус, обучить словари, положить в ресурсы; `./gradlew build` → PASS.
- [ ] **Step 2:** Замер уровней zstd 1..9 со словарём на корпусах: размер, время кодирования и декодирования на чанк
  (p50/p99, один поток), против deflate-6 Paper (`Deflater(6)`) на тех же сырых чанках. Уровень по умолчанию —
  самый высокий, у которого кодирование p50 ≤ deflate-6 p50 (spec раздел 3, цель 4). Записать в `config.yml`.
- [ ] **Step 3:** Сравнить размер мира: Paper deflate (сектора 4 КиБ), lz4, Linear-подобный (zstd-19 на регион),
  Strata fast. Ориентир — ≥ 2,5× к deflate Paper; если не достигнут — записать в отчёт, что мешает, и не править цель.
- [ ] **Step 4:** Замер MSPT при `debug pregen` радиуса 48 с Strata и без: 20 пар прогонов, проверка
  `~/Java/26.1_code/scripts/bench_stats.py` (парный Wilcoxon + bootstrap-CI); итог в отчёт.
- [ ] **Step 5:** README по-русски.
- [ ] **Step 6:** Commit: `feat: bundled dictionaries, default zstd level, stage-1 measurements and README`.
