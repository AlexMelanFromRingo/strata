package org.alex_melan.strata.format;

import java.io.IOException;

/**
 * Stored data is malformed, corrupt or cannot be interpreted (unknown codec, missing dictionary, failed checksum...).
 * Callers must surface it as an error and never treat it as "the data does not exist".
 */
public class StrataFormatException extends IOException {

    private static final long serialVersionUID = 1L;

    public StrataFormatException(String message) {
        super(message);
    }

    public StrataFormatException(String message, Throwable cause) {
        super(message, cause);
    }
}
