package org.alex_melan.strata.format.codec;

import java.util.Optional;

/** Finds the dictionary a chunk was compressed with. An empty result makes decoding fail; it never means "no data". */
@FunctionalInterface
public interface DictionaryResolver {

    /** The dictionary with this id (never 0), or empty if it is not available. */
    Optional<ZstdDictionary> resolve(int dictId);
}
