package org.alex_melan.strata.format;

/**
 * A file was written by a newer version of Strata: its header names a format version or a flag, or one of its intact
 * records a codec, that this version does not know.
 *
 * <p>This is not damage. Nothing in the file may be changed, and a server must not treat its chunks as corrupt ones
 * (quarantine them and let Paper generate them anew), but stop until Strata is updated.
 */
public class NewerFormatException extends StrataFormatException {

    private static final long serialVersionUID = 1L;

    public NewerFormatException(String message) {
        super(message);
    }

    /** Whether {@code error} or one of its causes is a {@link NewerFormatException}. */
    public static boolean isCauseOf(Throwable error) {
        for (Throwable t = error; t != null; t = t.getCause()) {
            if (t instanceof NewerFormatException) {
                return true;
            }
        }
        return false;
    }
}
