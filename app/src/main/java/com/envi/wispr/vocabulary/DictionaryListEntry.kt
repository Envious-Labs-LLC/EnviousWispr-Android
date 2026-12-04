package com.envi.wispr.vocabulary


/**
 * One word in the Dictionary tab's single list, as on macOS: a My Words entry, a learned word, or a My Words entry
 * that also carries fixes learned from the user's edits. [learnedPairs] non-empty marks the row as learned (the
 * sparkle); [heardForms] are those fixes' heard spellings, counted with the entry's own aliases.
 */
internal data class DictionaryListEntry(
    val spelling: String,
    val record: CustomTermRecord?,
    val learnedPairs: List<LearnedDictionaryPair>,
) {
    /** The word's comparison form; a learned-only row is acted on by this, never by a snapshot of its fixes. */
    val learnedForm: String get() = normalizedLearnedForm(spelling)
    val key: String get() = record?.let { "term:${it.id}" } ?: "learned:$learnedForm"
    val isLearned: Boolean get() = learnedPairs.isNotEmpty()
    val heardForms: List<String> get() = learnedPairs.mapNotNull(LearnedDictionaryPair::heard).distinct()
    val aliasCount: Int get() = (record?.term?.aliases.orEmpty() + heardForms).distinctBy(::normalizedLearnedForm).size
    val learnedRevisions: List<String> get() = learnedPairs.map(LearnedDictionaryPair::revision)
}

/**
 * Folds learned pairs into the user's words. A pair whose replacement is an entry's spelling (the save path stores it
 * in that entry's exact form) joins that entry's row; the rest group by replacement into learned-only rows. Sorted
 * like the macOS list: case-insensitive by spelling. [search] matches spelling, alias, category or heard form.
 */
internal fun dictionaryListEntries(
    terms: List<CustomTermRecord>,
    learned: List<LearnedDictionaryPair>,
    search: String = "",
): List<DictionaryListEntry> {
    // Sorted here, not by the caller's query, so the screen and the write fold to identical rows and spellings.
    val active = learned.filter { it.heard != null && it.replacement != null }
        .sortedWith(compareBy({ it.replacement }, { it.revision }))
    val byForm = active.groupBy { normalizedLearnedForm(it.replacement!!) }
    val claimed = mutableSetOf<String>()
    val entries = terms.map { record ->
        val form = normalizedLearnedForm(record.term.spelling)
        val pairs = if (claimed.add(form)) byForm[form].orEmpty() else emptyList()
        DictionaryListEntry(record.term.spelling, record, pairs)
    } + byForm.filterKeys { it !in claimed }.map { (_, pairs) ->
        DictionaryListEntry(pairs.first().replacement!!, null, pairs)
    }
    val needle = search.trim()
    return entries
        .filter { entry -> needle.isEmpty() || entry.matches(needle) }
        .sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER, DictionaryListEntry::spelling))
}

private fun DictionaryListEntry.matches(needle: String): Boolean {
    fun String.hit() = contains(needle, ignoreCase = true)
    val term = record?.term
    val needleForm = normalizedLearnedForm(needle)
    return spelling.hit() || heardForms.any { it.hit() } ||
        learnedPairs.any { pair -> pair.replacement?.let { normalizedLearnedForm(it).contains(needleForm) } == true } ||
        term?.aliases?.any { it.hit() } == true || term?.category?.hit() == true
}
