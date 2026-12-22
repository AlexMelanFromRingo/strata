package org.alex_melan.strata.paper.v26_3;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.Arrays;
import java.util.Objects;
import net.minecraft.world.level.chunk.storage.RegionFileStorage;
import net.minecraft.world.level.chunk.storage.RegionFileVersion;
import org.alex_melan.strata.format.StrataFormatException;
import org.alex_melan.strata.format.codec.ChunkEnvelope;
import org.alex_melan.strata.format.codec.EncodedChunk;
import org.alex_melan.strata.plugin.ChunkEncoder;
import org.jspecify.annotations.Nullable;

/**
 * Strata's {@link RegionFileVersion}: the "compression" Paper applies in {@code RegionFile.moonrise$startWrite} (on its
 * compression pool) is Strata's encoder, so a chunk reaches {@code RegionFile.write(ChunkPos, ByteBuffer)} as
 * {@code [u32 length][u8 id 83][ChunkEnvelope]}.
 *
 * <p>{@code RegionFileVersion}'s constructor and its {@code StreamWrapper} interface are private: the instance is made
 * through reflection, with {@link Proxy} wrappers. It is never registered in {@code RegionFileVersion}'s static maps
 * (id {@value #ID} is unknown to Paper), so it is used only by the region files Strata creates. The input side is the
 * identity: Strata's region files hand Paper decoded streams, and nothing else reads through this version.
 *
 * <p>The private members are resolved once ({@link #resolve()}, called when the adapter is created); every proxy is
 * created when a world is installed, so no class is defined later (Paper closes the plugin's class loader before the
 * final save: see {@code ClassPreloader}). No lambdas, for the same reason.
 */
final class StrataRegionFileVersion {

    /** The id Paper writes into the chunk buffer; not a vanilla compression id. */
    static final int ID = 83;

    private static final String STREAM_WRAPPER = "net.minecraft.world.level.chunk.storage.RegionFileVersion$StreamWrapper";

    /** The resolved private members of {@code RegionFileVersion}. */
    private record Members(Constructor<RegionFileVersion> constructor, Class<?> streamWrapper, Method wrap,
            Object identity) {}

    private static @Nullable Members members;

    private StrataRegionFileVersion() {}

    /**
     * Resolves {@code RegionFileVersion}'s private constructor and {@code StreamWrapper}, once.
     *
     * @throws IllegalStateException naming the member that this Paper build does not have as expected
     */
    static synchronized void resolve() {
        if (members != null) {
            return;
        }
        Class<?> streamWrapper = null;
        for (Class<?> nested : RegionFileVersion.class.getDeclaredClasses()) {
            if (nested.getName().equals(STREAM_WRAPPER)) {
                streamWrapper = nested;
            }
        }
        if (streamWrapper == null || !streamWrapper.isInterface()) {
            throw new IllegalStateException(missing("interface " + STREAM_WRAPPER));
        }
        Method wrap;
        try {
            wrap = streamWrapper.getDeclaredMethod("wrap", Object.class);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(missing("method " + STREAM_WRAPPER + ".wrap(Object)"), e);
        }
        int abstractMethods = 0;
        for (Method m : streamWrapper.getDeclaredMethods()) {
            if (Modifier.isAbstract(m.getModifiers())) {
                abstractMethods++;
            }
        }
        if (abstractMethods != 1) {
            throw new IllegalStateException(missing(STREAM_WRAPPER + " with wrap(Object) as its only abstract method"
                    + " (it has " + abstractMethods + ")"));
        }
        String ctorName = "constructor RegionFileVersion(int, String, StreamWrapper, StreamWrapper)";
        Constructor<RegionFileVersion> constructor;
        try {
            constructor = RegionFileVersion.class.getDeclaredConstructor(int.class, String.class, streamWrapper,
                    streamWrapper);
            constructor.setAccessible(true);
        } catch (NoSuchMethodException e) {
            throw new IllegalStateException(missing(ctorName), e);
        } catch (RuntimeException e) { // InaccessibleObjectException, SecurityException
            throw new IllegalStateException("Cannot access " + ctorName + " of this Paper build: " + e, e);
        }
        Object identity;
        try {
            identity = proxy(streamWrapper, new Wrapper(wrap, null));
        } catch (RuntimeException e) {
            throw new IllegalStateException("Cannot implement " + STREAM_WRAPPER + " with a java.lang.reflect.Proxy: "
                    + e, e);
        }
        members = new Members(constructor, streamWrapper, wrap, identity);
    }

    /**
     * A new {@code RegionFileVersion} whose output wrapper encodes with {@code encoder}. Call once per world and storage
     * type, when installing (not per region file).
     *
     * @throws IllegalStateException if the members cannot be resolved, or the constructor fails
     */
    static RegionFileVersion create(ChunkEncoder encoder) {
        Objects.requireNonNull(encoder, "encoder");
        resolve();
        Members m = Objects.requireNonNull(members);
        Object output = proxy(m.streamWrapper(), new Wrapper(m.wrap(), encoder));
        RegionFileVersion version;
        try {
            version = m.constructor().newInstance(ID, null, m.identity(), output);
        } catch (InvocationTargetException e) {
            throw new IllegalStateException("RegionFileVersion(int, String, StreamWrapper, StreamWrapper) failed: "
                    + e.getCause(), e.getCause());
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException("Cannot call RegionFileVersion(int, String, StreamWrapper, StreamWrapper):"
                    + " " + e, e);
        }
        if (version.getId() != ID) {
            throw new IllegalStateException("RegionFileVersion(int, ...) did not keep its id: " + version.getId()
                    + " instead of " + ID);
        }
        return version;
    }

    private static String missing(String member) {
        return "This Paper build has no " + member + ", which the Strata adapter for Paper 26.3 needs; update Strata";
    }

    private static Object proxy(Class<?> streamWrapper, Wrapper handler) {
        // StreamWrapper is not public: the proxy class must be defined by its class loader (Paper's), in its package
        return Proxy.newProxyInstance(streamWrapper.getClassLoader(), new Class<?>[] {streamWrapper}, handler);
    }

    /** The {@code StreamWrapper} implementation: identity (input side) or Strata's encoder (output side). */
    private static final class Wrapper implements InvocationHandler {
        private final Method wrap;
        private final @Nullable ChunkEncoder encoder;

        Wrapper(Method wrap, @Nullable ChunkEncoder encoder) {
            this.wrap = wrap;
            this.encoder = encoder;
        }

        @Override
        public @Nullable Object invoke(Object proxy, Method method, Object @Nullable [] args) {
            if (method.equals(wrap)) {
                Object stream = Objects.requireNonNull(args)[0];
                ChunkEncoder e = encoder;
                return e == null ? stream : new EncodingOutputStream((OutputStream) stream, e);
            }
            switch (method.getName()) {
                case "hashCode":
                    return System.identityHashCode(proxy);
                case "equals":
                    return proxy == Objects.requireNonNull(args)[0];
                case "toString":
                    return encoder == null ? "Strata identity stream wrapper"
                            : "Strata encoding stream wrapper (" + encoder.type() + ")";
                default:
                    throw new UnsupportedOperationException(method.toString());
            }
        }
    }

    /**
     * Buffers the raw NBT Paper writes; on {@link #close()} encodes it with Strata's encoder and writes the
     * {@link ChunkEnvelope} into Paper's chunk buffer. Every failure is an {@link IOException}, so that Paper fails the
     * save and the region keeps the previous version of the chunk:
     *
     * <ul>
     *   <li>more than {@link ChunkEncoder#MAX_RAW_BYTES} of NBT is refused as it is written;
     *   <li>an envelope that overflows Paper's chunk buffer (raw NBT up to that limit that does not compress) makes the
     *       buffer throw {@code RegionFileStorage.RegionFileSizeException}, an unchecked exception that
     *       {@code moonrise$startWrite} would answer by deleting the chunk from disk; it is wrapped instead.
     * </ul>
     */
    static final class EncodingOutputStream extends OutputStream {
        private final OutputStream target;
        private final ChunkEncoder encoder;
        private byte[] buffer = new byte[8192];
        private int count;
        private boolean closed;
        private @Nullable IOException failure;

        EncodingOutputStream(OutputStream target, ChunkEncoder encoder) {
            this.target = Objects.requireNonNull(target, "target");
            this.encoder = Objects.requireNonNull(encoder, "encoder");
        }

        @Override
        public void write(int b) throws IOException {
            reserve(1);
            buffer[count++] = (byte) b;
        }

        @Override
        public void write(byte[] b, int off, int len) throws IOException {
            Objects.checkFromIndexSize(off, len, b.length);
            reserve(len);
            System.arraycopy(b, off, buffer, count, len);
            count += len;
        }

        private void reserve(int more) throws IOException {
            IOException failed = failure;
            if (failed != null) {
                throw failed;
            }
            if (closed) {
                throw new IOException("stream closed");
            }
            long needed = (long) count + more;
            if (needed > ChunkEncoder.MAX_RAW_BYTES) {
                buffer = new byte[0];
                failed = new StrataFormatException("chunk exceeds " + ChunkEncoder.LIMIT + " (" + needed + "+ bytes of "
                        + encoder.type().dirName() + " NBT), Paper's limit for one chunk; it was not written and the"
                        + " region keeps its previous version");
                failure = failed;
                throw failed;
            }
            if (needed > buffer.length) {
                long grown = Math.max(needed, Math.min((long) buffer.length * 2, ChunkEncoder.MAX_RAW_BYTES));
                buffer = Arrays.copyOf(buffer, (int) grown);
            }
        }

        /** Nothing is written before {@link #close()}: a chunk is encoded whole. */
        @Override
        public void flush() {}

        @Override
        public void close() throws IOException {
            if (closed) {
                return;
            }
            closed = true;
            IOException failed = failure;
            if (failed != null) {
                throw new IOException("nothing was written: " + failed.getMessage(), failed);
            }
            byte[] data = buffer;
            buffer = new byte[0];
            EncodedChunk chunk = encoder.encode(data, 0, count); // StrataFormatException: a failed save
            byte[] envelope = ChunkEnvelope.wrap(chunk);
            try {
                target.write(envelope);
                target.close(); // Paper's chunk buffer fills in its length header
            } catch (RuntimeException e) { // RegionFileSizeException: Paper would delete the chunk, never let it
                boolean tooLarge = e instanceof RegionFileStorage.RegionFileSizeException;
                throw new IOException("the encoded " + encoder.type().dirName() + " chunk (" + envelope.length
                        + " bytes) could not be put into Paper's chunk buffer"
                        + (tooLarge ? ": it exceeds the buffer's own limit" : "") + " (" + e + "); it was not written"
                        + " and the region keeps its previous version", e);
            }
        }
    }
}
