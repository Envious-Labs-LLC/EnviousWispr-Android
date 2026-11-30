package com.envi.wispr.dictionary;

import com.envi.wispr.dictionary.IDictionaryEditResult;

oneway interface IDictionaryEngine {
    void judgeEdit(String original, String replacement, String context, long deadlineElapsedMs, IDictionaryEditResult callback);
    void checkUse(String word, String original, String rewritten, long deadlineElapsedMs, IDictionaryEditResult callback);
    // #574 Phase A lab timing arm: load the S1 checker base now so the next checkUse skips the load.
    void warmUse(IDictionaryEditResult callback);
}
