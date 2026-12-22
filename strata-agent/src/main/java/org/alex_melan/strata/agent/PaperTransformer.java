package org.alex_melan.strata.agent;

import static java.lang.classfile.ClassFile.ACC_FINAL;
import static java.lang.classfile.ClassFile.ACC_PRIVATE;
import static java.lang.classfile.ClassFile.ACC_STATIC;
import static java.lang.classfile.ClassFile.ACC_SYNTHETIC;
import static java.lang.constant.ConstantDescs.CD_Object;
import static java.lang.constant.ConstantDescs.CD_Throwable;
import static java.lang.constant.ConstantDescs.CD_void;

import java.lang.classfile.AccessFlags;
import java.lang.classfile.ClassFile;
import java.lang.classfile.ClassHierarchyResolver;
import java.lang.classfile.ClassModel;
import java.lang.classfile.ClassTransform;
import java.lang.classfile.CodeBuilder;
import java.lang.classfile.CodeElement;
import java.lang.classfile.CodeModel;
import java.lang.classfile.CodeTransform;
import java.lang.classfile.FieldElement;
import java.lang.classfile.FieldModel;
import java.lang.classfile.Instruction;
import java.lang.classfile.Label;
import java.lang.classfile.MethodModel;
import java.lang.classfile.instruction.InvokeInstruction;
import java.lang.classfile.instruction.LoadInstruction;
import java.lang.classfile.instruction.ReturnInstruction;
import java.lang.classfile.instruction.StoreInstruction;
import java.lang.constant.ClassDesc;
import java.lang.constant.MethodTypeDesc;
import java.lang.instrument.ClassFileTransformer;
import java.nio.file.Path;
import java.security.ProtectionDomain;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Properties;
import java.util.function.BiFunction;
import org.alex_melan.strata.agent.AgentLink.Transformation;
import org.jspecify.annotations.Nullable;

/**
 * Changes four of Paper's classes while they are loaded (mode B, spec 6.2; Paper 26.1.2 and 26.3):
 *
 * <ul>
 *   <li>{@code RegionFileStorage.regionCache} loses {@code final}, so that the adapters may replace it on a JVM that
 *       refuses to change final fields by reflection (JEP 500);
 *   <li>{@code LevelStorageSource.readLevelDataTagRaw(Path)}, through which the server reads {@code level.dat} (and
 *       {@code level.dat_old}) before it checks the version series, passes what it read to a hook;
 *   <li>{@code LevelStorageAccess.saveLevelData(CompoundTag)}, the only method that writes {@code level.dat}, passes
 *       what it is about to write to a hook;
 *   <li>{@code FileFixerUpper.swapInFixedWorld(...)}, which replaces the world folder by an upgraded copy whose
 *       {@code level.dat} it wrote itself, calls a hook before it touches the world.
 * </ul>
 *
 * <p>The hooks are functions of JDK types that the plugin puts into the {@link AgentLink}; without them (no plugin, or
 * it does not want them) the code does exactly what it did before. The changed code calls them through a small static
 * method added to the same class, which survives whatever they throw.
 *
 * <p>Nothing is changed unless the class looks exactly as expected, down to the instructions the change relies on: any
 * other class file is left as it is and the reason is kept ({@link AgentLink#problem}). The new class file is verified
 * before it is handed to the JVM. A second {@code javaagent} that changed the class before is no problem as long as
 * the expected code is still there.
 */
final class PaperTransformer implements ClassFileTransformer {

    /** The expected code was not found; the message says what. */
    private static final class UnexpectedCodeException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        UnexpectedCodeException(String message) {
            super(message, null, false, false);
        }
    }

    private static final ClassDesc CD_PATH = ClassDesc.of(Path.class.getName());
    private static final ClassDesc CD_MAP = ClassDesc.of(Map.class.getName());
    private static final ClassDesc CD_PROPERTIES = ClassDesc.of(Properties.class.getName());
    private static final ClassDesc CD_SYSTEM = ClassDesc.of(System.class.getName());
    private static final ClassDesc CD_BI_FUNCTION = ClassDesc.of(BiFunction.class.getName());
    private static final ClassDesc CD_LIST = ClassDesc.of(List.class.getName());

    private static final ClassDesc REGION_MAP =
            ClassDesc.of("it.unimi.dsi.fastutil.longs.Long2ObjectLinkedOpenHashMap");
    private static final ClassDesc COMPOUND_TAG = ClassDesc.of("net.minecraft.nbt.CompoundTag");
    private static final ClassDesc NBT_ACCOUNTER = ClassDesc.of("net.minecraft.nbt.NbtAccounter");
    private static final ClassDesc LEVEL_DIRECTORY =
            ClassDesc.of("net.minecraft.world.level.storage.LevelStorageSource$LevelDirectory");
    private static final ClassDesc LEVEL_STORAGE_ACCESS = ClassDesc.of(Transformation.LEVEL_WRITE.className());
    private static final String NBT_IO = "net/minecraft/nbt/NbtIo";

    /** The method added to each class whose code calls a hook. */
    private static final String HOOK = "strata$hook";
    private static final MethodTypeDesc HOOK_TYPE = MethodTypeDesc.of(CD_Object, CD_Object, CD_Object);

    private final AgentLink link;
    private final java.io.PrintStream log;

    PaperTransformer(AgentLink link, java.io.PrintStream log) {
        this.link = Objects.requireNonNull(link, "link");
        this.log = Objects.requireNonNull(log, "log");
    }

    @Override
    public byte @Nullable [] transform(@Nullable Module module, @Nullable ClassLoader loader,
            @Nullable String className, @Nullable Class<?> redefined, @Nullable ProtectionDomain domain,
            byte[] classFile) {
        if (className == null || !className.startsWith("net/minecraft/")) {
            return null;
        }
        for (Transformation transformation : Transformation.values()) {
            if (transformation.className().replace('.', '/').equals(className)) {
                return transform(transformation, loader, classFile);
            }
        }
        return null;
    }

    private byte @Nullable [] transform(Transformation transformation, @Nullable ClassLoader loader,
            byte[] original) {
        try {
            byte[] changed = apply(transformation, loader, original);
            link.report(transformation, null);
            return changed;
        } catch (Throwable t) { // the class is loaded as it is: Paper must run whatever happened here
            String why = t instanceof UnexpectedCodeException ? t.getMessage() : t.toString();
            link.report(transformation, transformation.className() + ": " + why);
            log.println(StrataAgent.PREFIX + transformation.className() + " was left as it is: " + why);
            return null;
        }
    }

    /**
     * The changed class file.
     *
     * @throws RuntimeException if the class is not the expected one, or the result does not verify
     */
    static byte[] apply(Transformation transformation, @Nullable ClassLoader loader, byte[] original) {
        ClassHierarchyResolver resolver = loader == null ? ClassHierarchyResolver.defaultResolver()
                : ClassHierarchyResolver.ofResourceParsing(loader).orElse(ClassHierarchyResolver.defaultResolver());
        ClassFile classFile = ClassFile.of(ClassFile.ClassHierarchyResolverOption.of(resolver));
        ClassModel model = classFile.parse(original);
        ClassTransform change = switch (transformation) {
            case REGION_CACHE -> regionCache(model);
            case LEVEL_READ -> levelRead(model);
            case LEVEL_WRITE -> levelWrite(model);
            case LEVEL_REPLACE -> levelReplace(model);
        };
        byte[] changed = classFile.transformClass(model, change);
        List<VerifyError> errors = classFile.verify(changed);
        if (!errors.isEmpty()) {
            throw new IllegalStateException("the changed class does not verify: " + errors.getFirst().getMessage());
        }
        return changed;
    }

    // ---- the changes ---------------------------------------------------------------------------------------------

    private static ClassTransform regionCache(ClassModel model) {
        List<FieldModel> fields = model.fields().stream()
                .filter(f -> f.fieldName().equalsString("regionCache")).toList();
        require(fields.size() == 1, "it has no field regionCache");
        FieldModel field = fields.getFirst();
        int flags = field.flags().flagsMask();
        require(field.fieldTypeSymbol().equals(REGION_MAP),
                "regionCache is a " + field.fieldTypeSymbol().displayName());
        require((flags & ACC_FINAL) != 0 && (flags & ACC_STATIC) == 0, "regionCache is not a final instance field");
        return (builder, element) -> {
            if (element != field) {
                builder.with(element);
                return;
            }
            builder.withField(field.fieldName(), field.fieldType(), f -> {
                f.withFlags(flags & ~ACC_FINAL);
                for (FieldElement e : field) {
                    if (!(e instanceof AccessFlags)) {
                        f.with(e);
                    }
                }
            });
        };
    }

    /**
     * {@code private static CompoundTag readLevelDataTagRaw(Path dataFile)}: {@code return tag} becomes
     * {@code return (CompoundTag) hook(dataFile, tag)}.
     */
    private static ClassTransform levelRead(ClassModel model) {
        MethodModel method = method(model, "readLevelDataTagRaw", MethodTypeDesc.of(COMPOUND_TAG, CD_PATH));
        require(isStatic(method), "readLevelDataTagRaw is not static");
        CodeModel code = code(method);
        require(count(code, i -> calls(i, NBT_IO, "readCompressed",
                MethodTypeDesc.of(COMPOUND_TAG, CD_PATH, NBT_ACCOUNTER))) == 1,
                "readLevelDataTagRaw does not call NbtIo.readCompressed exactly once");
        require(count(code, i -> i instanceof ReturnInstruction) == 1, "readLevelDataTagRaw returns in several places");
        require(count(code, i -> storesTo(i, 0)) == 0, "readLevelDataTagRaw changes its parameter");
        ClassDesc self = model.thisClass().asSymbol();
        return withHook(method, Transformation.LEVEL_READ, (builder, element) -> {
            if (element instanceof ReturnInstruction) {
                builder.aload(0).swap().invokestatic(self, HOOK, HOOK_TYPE).checkcast(COMPOUND_TAG);
            }
            builder.with(element);
        });
    }

    /**
     * {@code private void saveLevelData(CompoundTag root)} starts with
     * {@code root = (CompoundTag) hook(this.levelDirectory.path(), root)}. It must be the only method of the class that
     * writes NBT, and write {@code root}.
     */
    private static ClassTransform levelWrite(ClassModel model) {
        MethodModel method = method(model, "saveLevelData", MethodTypeDesc.of(CD_void, COMPOUND_TAG));
        require(!isStatic(method), "saveLevelData is static");
        List<Instruction> code = instructions(code(method));
        int writes = -1;
        for (int i = 0; i < code.size(); i++) {
            if (writesNbt(code.get(i))) {
                require(writes < 0, "saveLevelData writes NBT more than once");
                writes = i;
            }
        }
        require(writes >= 2 && calls(code.get(writes), NBT_IO, "writeCompressed",
                MethodTypeDesc.of(CD_void, COMPOUND_TAG, CD_PATH))
                && code.get(writes - 2) instanceof LoadInstruction root && root.slot() == 1,
                "saveLevelData does not write its parameter with NbtIo.writeCompressed");
        require(code.stream().noneMatch(i -> storesTo(i, 1)), "saveLevelData changes its parameter");
        require(code.stream().anyMatch(i -> calls(i, internalName(LEVEL_DIRECTORY), "path",
                MethodTypeDesc.of(CD_PATH))), "saveLevelData does not use the world's folder");
        long writers = model.methods().stream().flatMap(m -> m.code().stream())
                .filter(c -> count(c, PaperTransformer::writesNbt) > 0).count();
        require(writers == 1, "another method writes NBT, too");
        ClassDesc self = model.thisClass().asSymbol();
        return withHook(method, Transformation.LEVEL_WRITE, atStart(builder -> builder
                .aload(0).getfield(self, "levelDirectory", LEVEL_DIRECTORY)
                .invokevirtual(LEVEL_DIRECTORY, "path", MethodTypeDesc.of(CD_PATH))
                .aload(1).invokestatic(self, HOOK, HOOK_TYPE).checkcast(COMPOUND_TAG).astore(1)));
    }

    /**
     * {@code static void swapInFixedWorld(LevelStorageAccess access, List moves, Path fileFixDirectory, Path tempWorld,
     * ...)} starts with {@code hook(access.getLevelDirectory().path(), tempWorld)}.
     */
    private static ClassTransform levelReplace(ClassModel model) {
        List<MethodModel> methods = model.methods().stream()
                .filter(m -> m.methodName().equalsString("swapInFixedWorld")).toList();
        require(methods.size() == 1, "it has no method swapInFixedWorld");
        MethodModel method = methods.getFirst();
        MethodTypeDesc type = method.methodTypeSymbol();
        require(isStatic(method) && type.returnType().equals(CD_void) && type.parameterCount() >= 4
                && type.parameterList().subList(0, 4).equals(List.of(LEVEL_STORAGE_ACCESS, CD_LIST, CD_PATH, CD_PATH)),
                "swapInFixedWorld is " + type.displayDescriptor());
        CodeModel code = code(method);
        MethodTypeDesc directory = MethodTypeDesc.of(LEVEL_DIRECTORY);
        require(count(code, i -> calls(i, internalName(LEVEL_STORAGE_ACCESS), "getLevelDirectory", directory)) > 0
                && count(code, i -> calls(i, internalName(LEVEL_DIRECTORY), "path", MethodTypeDesc.of(CD_PATH))) > 0,
                "swapInFixedWorld does not use the world's folder");
        ClassDesc self = model.thisClass().asSymbol();
        return withHook(method, Transformation.LEVEL_REPLACE, atStart(builder -> builder
                .aload(0).invokevirtual(LEVEL_STORAGE_ACCESS, "getLevelDirectory", directory)
                .invokevirtual(LEVEL_DIRECTORY, "path", MethodTypeDesc.of(CD_PATH))
                .aload(3).invokestatic(self, HOOK, HOOK_TYPE).pop()));
    }

    private static ClassTransform withHook(MethodModel method, Transformation transformation, CodeTransform change) {
        return ClassTransform.transformingMethodBodies(m -> m == method, change)
                .andThen(ClassTransform.endHandler(builder -> builder.withMethodBody(HOOK, HOOK_TYPE,
                        ACC_PRIVATE | ACC_STATIC | ACC_SYNTHETIC, code -> hook(code, transformation.id()))));
    }

    /**
     * The method added to a class:
     * <pre>{@code
     * private static Object strata$hook(Object where, Object value) {
     *     try {
     *         Object x = System.getProperties().get(AgentLink.KEY);
     *         if (x instanceof Map map) {
     *             x = map.get(id);
     *             if (x instanceof BiFunction function) {
     *                 return function.apply(where, value);
     *             }
     *         }
     *     } catch (Throwable t) {
     *         t.printStackTrace(); // the plugin's function reports its own failures; this is the last resort
     *     }
     *     return value;
     * }
     * }</pre>
     */
    private static void hook(CodeBuilder code, String id) {
        Label start = code.newLabel();
        Label end = code.newLabel();
        Label failed = code.newLabel();
        MethodTypeDesc get = MethodTypeDesc.of(CD_Object, CD_Object);
        code.labelBinding(start)
                .invokestatic(CD_SYSTEM, "getProperties", MethodTypeDesc.of(CD_PROPERTIES))
                .ldc(AgentLink.KEY).invokevirtual(CD_PROPERTIES, "get", get).astore(2)
                .aload(2).instanceOf(CD_MAP).ifeq(end)
                .aload(2).checkcast(CD_MAP).ldc(id).invokeinterface(CD_MAP, "get", get).astore(2)
                .aload(2).instanceOf(CD_BI_FUNCTION).ifeq(end)
                .aload(2).checkcast(CD_BI_FUNCTION).aload(0).aload(1)
                .invokeinterface(CD_BI_FUNCTION, "apply", HOOK_TYPE).areturn()
                .labelBinding(end)
                .aload(1).areturn()
                .labelBinding(failed)
                .invokevirtual(CD_Throwable, "printStackTrace", MethodTypeDesc.of(CD_void))
                .aload(1).areturn()
                .exceptionCatchAll(start, end, failed);
    }

    // ---- reading class files -------------------------------------------------------------------------------------

    private static void require(boolean condition, String otherwise) {
        if (!condition) {
            throw new UnexpectedCodeException("not the code the agent knows: " + otherwise);
        }
    }

    private static MethodModel method(ClassModel model, String name, MethodTypeDesc type) {
        List<MethodModel> found = model.methods().stream().filter(m -> m.methodName().equalsString(name)
                && m.methodTypeSymbol().equals(type)).toList();
        require(found.size() == 1, "it has no method " + name + type.displayDescriptor());
        return found.getFirst();
    }

    private static CodeModel code(MethodModel method) {
        return method.code().orElseThrow(() -> new UnexpectedCodeException("not the code the agent knows: "
                + method.methodName().stringValue() + " has no body"));
    }

    private static boolean isStatic(MethodModel method) {
        return (method.flags().flagsMask() & ACC_STATIC) != 0;
    }

    private static List<Instruction> instructions(CodeModel code) {
        return code.elementStream().filter(Instruction.class::isInstance).map(Instruction.class::cast).toList();
    }

    private static long count(CodeModel code, java.util.function.Predicate<Instruction> which) {
        return instructions(code).stream().filter(which).count();
    }

    private static boolean calls(Instruction instruction, String owner, String name, MethodTypeDesc type) {
        return instruction instanceof InvokeInstruction call && call.owner().asInternalName().equals(owner)
                && call.name().equalsString(name) && call.typeSymbol().equals(type);
    }

    private static boolean writesNbt(Instruction instruction) {
        return instruction instanceof InvokeInstruction call && call.owner().asInternalName().equals(NBT_IO)
                && call.name().stringValue().startsWith("write");
    }

    private static boolean storesTo(Instruction instruction, int slot) {
        return instruction instanceof StoreInstruction store && store.slot() == slot;
    }

    private static String internalName(ClassDesc type) {
        String descriptor = type.descriptorString();
        return descriptor.substring(1, descriptor.length() - 1);
    }

    private static CodeTransform atStart(java.util.function.Consumer<CodeBuilder> code) {
        return new CodeTransform() {
            @Override
            public void atStart(CodeBuilder builder) {
                code.accept(builder);
            }

            @Override
            public void accept(CodeBuilder builder, CodeElement element) {
                builder.with(element);
            }
        };
    }
}
