package org.alex_melan.strata.format.codec;

import java.util.Optional;

/** Finds the dictionary a chunk was compressed with. An empty result makes decoding fail; it never means "no data". */
@FunctionalInterface
public interface DictionaryResolver {

    /**
     * The dictionary with this id (never 0), or empty if there is no such dictionary at all.
     *
     * @throws java.io.UncheckedIOException if a dictionary with this id exists but cannot be loaded (unreadable or
     *     damaged file); the cause carries the details. This is an error, never to be read as "not available".
     */
    Optional<ZstdDictionary> resolve(int dictId);
}
