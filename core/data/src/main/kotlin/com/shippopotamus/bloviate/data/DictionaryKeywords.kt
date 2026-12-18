package com.shippopotamus.bloviate.data

import com.shippopotamus.bloviate.application.port.DictionaryPort

/**
 * The dictionary's canonical terms as recognition-biasing hints: the
 * words themselves plus the replacement side of each correction,
 * trimmed and deduplicated. Shared by every cloud path (streaming and
 * one-shot) so the biasing vocabulary can never drift between them;
 * each transport applies its own length and count caps on top. The
 * dictionary post-replacement still runs on the returned transcript
 * downstream, exactly as it does for the on-device engines.
 */
internal fun shapedDictionaryKeywords(dictionary: DictionaryPort): List<String> {
    val current = dictionary.dictionary.value
    return (current.words + current.corrections.map { correction -> correction.replacement })
        .map { term -> term.trim() }
        .filter { term -> term.isNotEmpty() }
        .distinct()
}
