package org.alex_melan.strata.agent;

import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_PRIVATE;
import static java.lang.classfile.ClassFile.ACC_PUBLIC;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.constant.ConstantDescs.CD_int;
import static java.lang.constant.ConstantDescs.CD_void;
import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.lang.classfile.ClassBuilder;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassModel;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.FieldModel;
import java.lang.classfile.attribute.SignatureAttribute;
import java.lang.classfile.Signature;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.util.function.Consumer;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

/**
 * What the agent does with class files that are not the ones it knows: nothing. (Paper's real classes are changed in
 * the adapters' {@code agentTest}, {@code ModeBOnPaperTest}.)
 */
class PaperTransformerTest {

    private static final ClassDesc MAP = ClassDesc.of("it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap");
    private static final ClassDesc TAG = ClassDesc.of("net.minecraft.nbt.CompoundTag");
    private static final ClassDesc NBT_IO = ClassDesc.of("net.minecraft.nbt.NbtIo");
    private static final ClassDesc ACCOUNTER = ClassDesc.of("net.minecraft.nbt.NbtAccounter");
    private static final ClassDesc PATH = ClassDesc.of("java.nio.file.Path");
    private static final ClassDesc DIRECTORY =
            ClassDesc.of("net.minecraft.world.level.storage.LevelStorageSource$LevelDirectory");
    private static final MethodTypeDesc WRITE = MethodTypeDesc.of(CD_void, TAG, PATH);
    private static final MethodTypeDesc READ = MethodTypeDesc.of(TAG, PATH, ACCOUNTER);

    private final ByteArrayOutputStream printed = new ByteArrayOutputStream();
    private AgentLink link;
    private PaperTransformer transformer;

    @BeforeEach
    void agent() {
        link = AgentLink.publish().orElseThrow();
        transformer = new PaperTransformer(link, new PrintStream(printed, true));
    }

    @AfterEach
    void withdraw() {
        System.getProperties().remove(AgentLink.KEY);
    }

    private static byte[] classFile(Transformation transformation, Consumer<ClassBuilder> members) {
        return ClassFile.of().build(ClassDesc.of(transformation.className()), builder -> {
            builder.withFlags(ACC_PUBLIC);
            members.accept(builder);
        });
    }

    private byte[] transform(Transformation transformation, byte[] classFile) {
        return transformer.transform(null, getClass().getClassLoader(), transformation.className().replace('.', '/'),
                null, null, classFile);
    }

    private void assertChanged(Transformation transformation, Consumer<ClassBuilder> members) {
        assertThat(transform(transformation, classFile(transformation, members)))
                .as(() -> link.problem(transformation)).isNotNull();
        assertThat(link.done(transformation)).isTrue();
        assertThat(printed.toString()).isEmpty();
    }

    private void assertLeftAlone(Transformation transformation, String why, Consumer<ClassBuilder> members) {
        assertThat(transform(transformation, classFile(transformation, members))).isNull();
        assertThat(link.done(transformation)).isFalse();
        assertThat(link.problem(transformation)).contains(transformation.className()).contains(why);
        assertThat(printed.toString()).startsWith("[Strata agent] ").contains("left as it is").contains(why);
    }

    // ---- the region cache ----------------------------------------------------------------------------------------

    @Test
    void onlyTheFinalFlagOfTheRegionCacheIsChanged() {
        Signature signature = Signature.parseFrom("Lit/unimi/dsi/fastutil/longs/Long2ObjectLinkedOpenHashMap"
                + "<Ljava/lang/Integer;>;");
        byte[] original = classFile(Transformation.REGION_CACHE, builder -> builder
                .withField("other", CD_int, ACC_PRIVATE | ACC_FINAL)
                .withField("regionCache", MAP, field -> field.withFlags(ACC_PRIVATE | ACC_FINAL)
                        .with(SignatureAttribute.of(signature))));

        ClassModel changed = ClassFile.of().parse(transform(Transformation.REGION_CACHE, original));

        FieldModel other = changed.fields().getFirst();
        FieldModel cache = changed.fields().getLast();
        assertThat(other.flags().flagsMask()).isEqualTo(ACC_PRIVATE | ACC_FINAL);
        assertThat(cache.fieldName().stringValue()).isEqualTo("regionCache");
        assertThat(cache.flags().flagsMask()).isEqualTo(ACC_PRIVATE);
        assertThat(cache.findAttribute(java.lang.classfile.Attributes.signature()).orElseThrow().signature()
                .stringValue()).isEqualTo(signature.signatureString());
        assertThat(link.done(Transformation.REGION_CACHE)).isTrue();
    }

    @Test
    void anotherRegionCacheIsLeftAlone() {
        assertLeftAlone(Transformation.REGION_CACHE, "no field regionCache", builder -> {});
        printed.reset();
        assertLeftAlone(Transformation.REGION_CACHE, "not a final instance field",
                b -> b.withField("regionCache", MAP, ACC_PRIVATE));
        printed.reset();
        assertLeftAlone(Transformation.REGION_CACHE, "not a final instance field",
                b -> b.withField("regionCache", MAP, ACC_PRIVATE | ACC_FINAL | ACC_STATIC));
        printed.reset();
        assertLeftAlone(Transformation.REGION_CACHE, "regionCache is a Path",
                b -> b.withField("regionCache", PATH, ACC_PRIVATE | ACC_FINAL));
    }

    // ---- writing level.dat ---------------------------------------------------------------------------------------

    private static void save(ClassBuilder builder, String name, Consumer<CodeBuilder> body) {
        builder.withMethodBody(name, MethodTypeDesc.of(CD_void, TAG), ACC_PRIVATE, body);
    }

    private static void write(CodeBuilder code, int tagSlot) {
        code.aload(0).getfield(ClassDesc.of(Transformation.LEVEL_WRITE.className()), "levelDirectory", DIRECTORY)
                .invokevirtual(DIRECTORY, "path", MethodTypeDesc.of(PATH)).astore(2)
                .aload(tagSlot).aload(2).invokestatic(NBT_IO, "writeCompressed", WRITE);
    }

    @Test
    void theExpectedSaveGetsAHook() {
        assertChanged(Transformation.LEVEL_WRITE, b -> save(b, "saveLevelData", code -> {
            write(code, 1);
            code.return_();
        }));
    }

    @Test
    void anotherSaveIsLeftAlone() {
        assertLeftAlone(Transformation.LEVEL_WRITE, "no method saveLevelData", b -> save(b, "saveAll", code -> {
            write(code, 1);
            code.return_();
        }));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_WRITE, "more than once", b -> save(b, "saveLevelData", code -> {
            write(code, 1);
            write(code, 1);
            code.return_();
        }));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_WRITE, "does not write its parameter",
                b -> save(b, "saveLevelData", CodeBuilder::return_));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_WRITE, "does not write its parameter",
                b -> save(b, "saveLevelData", code -> {
                    code.aload(1).astore(3);
                    write(code, 3);
                    code.return_();
                }));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_WRITE, "changes its parameter", b -> save(b, "saveLevelData", code -> {
            code.aconst_null().checkcast(TAG).astore(1);
            write(code, 1);
            code.return_();
        }));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_WRITE, "another method writes NBT", b -> {
            save(b, "saveLevelData", code -> {
                write(code, 1);
                code.return_();
            });
            save(b, "saveBackup", code -> {
                write(code, 1);
                code.return_();
            });
        });
    }

    // ---- reading level.dat ---------------------------------------------------------------------------------------

    private static void read(ClassBuilder builder, Consumer<CodeBuilder> body) {
        builder.withMethodBody("readLevelDataTagRaw", MethodTypeDesc.of(TAG, PATH), ACC_PRIVATE | ACC_STATIC, body);
    }

    @Test
    void theExpectedReadGetsAHook() {
        assertChanged(Transformation.LEVEL_READ, b -> read(b, code -> code.aload(0).aconst_null()
                .invokestatic(NBT_IO, "readCompressed", READ).areturn()));
    }

    @Test
    void anotherReadIsLeftAlone() {
        assertLeftAlone(Transformation.LEVEL_READ, "no method readLevelDataTagRaw", b -> {});
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_READ, "NbtIo.readCompressed",
                b -> read(b, code -> code.aconst_null().areturn()));
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_READ, "changes its parameter", b -> read(b, code -> code.aload(0)
                .aconst_null().invokestatic(NBT_IO, "readCompressed", READ).aconst_null().astore(0).areturn()));
    }

    // ---- replacing the world folder ------------------------------------------------------------------------------

    @Test
    void anotherSwapIsLeftAlone() {
        assertLeftAlone(Transformation.LEVEL_REPLACE, "no method swapInFixedWorld", b -> {});
        printed.reset();
        assertLeftAlone(Transformation.LEVEL_REPLACE, "swapInFixedWorld is (Path,Path)void",
                b -> b.withMethodBody("swapInFixedWorld", MethodTypeDesc.of(CD_void, PATH, PATH), ACC_STATIC,
                        CodeBuilder::return_));
    }

    // ---- anything else -------------------------------------------------------------------------------------------

    @Test
    void otherClassesAreNotEvenLookedAt() {
        byte[] garbage = {1, 2, 3};
        ClassLoader loader = getClass().getClassLoader();
        assertThat(transformer.transform(null, loader, null, null, null, garbage)).isNull();
        assertThat(transformer.transform(null, null, "java/lang/String", null, null, garbage)).isNull();
        assertThat(transformer.transform(null, loader, "net/minecraft/nbt/NbtIo", null, null, garbage)).isNull();
        assertThat(printed.toString()).isEmpty();
    }

    @Test
    void aClassFileThatCannotBeReadIsLeftAlone() {
        for (Transformation transformation : Transformation.values()) {
            assertThat(transform(transformation, new byte[] {1, 2, 3})).isNull();
            assertThat(link.done(transformation)).isFalse();
            assertThat(link.problem(transformation)).contains(transformation.className());
        }
    }
}
