package org.alex_melan.strata.format;

/**
 * A chunk names a zstd dictionary that cannot be resolved: no file for its id exists, or the world's copy is damaged
 * or unreadable and there is no intact bundled copy with the same id (controller ruling R25).
 *
 * <p>Unlike other {@link StrataFormatException}s this is not damage to one chunk: every chunk compressed with that
 * dictionary fails the same way. A server must therefore not treat it as a corrupt chunk (quarantine it and let Paper
 * regenerate it, one chunk at a time as players walk), but stop until the dictionary is restored.
 */
public class MissingDictionaryException extends StrataFormatException {

    private static final long serialVersionUID = 1L;

    private final int dictId;

    public MissingDictionaryException(int dictId, String message) {
        super(message);
        this.dictId = dictId;
    }

    public MissingDictionaryException(int dictId, String message, Throwable cause) {
        super(message, cause);
        this.dictId = dictId;
    }

    /** The id of the dictionary that cannot be resolved (ids above {@link Integer#MAX_VALUE} read negative). */
    public int dictId() {
        return dictId;
    }

    /** Whether {@code error} or one of its causes is a {@link MissingDictionaryException}. */
    public static boolean isCauseOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof MissingDictionaryException) {
                return true;
            }
            if (t.getCause() == t) {
                break;
            }
        }
        return false;
    }
}
