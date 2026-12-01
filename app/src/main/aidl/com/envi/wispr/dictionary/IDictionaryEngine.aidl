package com.envi.wispr.dictionary;

import com.envi.wispr.dictionary.IDictionaryEditResult;

oneway interface IDictionaryEngine {
    void judgeEdit(String original, String replacement, String context, long deadlineElapsedMs, IDictionaryEditResult callback);
    void checkUse(String word, String original, String rewritten, long deadlineElapsedMs, IDictionaryEditResult callback);
    // #574 warm-up (qualification builds): load the S1 checker base and adapter now so the next checkUse skips them.
    void warmUse(IDictionaryEditResult callback);
    // Releases a warm state that no checkUse consumed.
    void retireWarm();
}
