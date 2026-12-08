package com.envi.wispr.dictionary;

import com.envi.wispr.dictionary.IDictionaryEditResult;
import com.envi.wispr.dictionary.IDictionaryEditScore;
import com.envi.wispr.dictionary.IDictionaryPrepareGate;

oneway interface IDictionaryEngine {
    void judgeEdit(String original, String replacement, String context, long deadlineElapsedMs, IDictionaryEditResult callback);
    void checkUse(String word, String original, String rewritten, long deadlineElapsedMs, IDictionaryEditResult callback);
    // #574 warm-up (qualification builds): load the S1 checker base and adapter now so the next checkUse skips them.
    void warmUse(IDictionaryEditResult callback);
    // Releases a warm state that no checkUse consumed.
    void retireWarm();

    // #574 B6-R9, appended. The take's checker route ("s1" or "eg1-micro") and its key (take and authorization generation).
    // prepareUse builds the route's private engine cache outside dictation (EG-1 Micro only; S1 answers true at once).
    void prepareUse(String route, IDictionaryEditResult callback);
    void warmUseFor(String route, String key, IDictionaryEditResult callback);
    void checkUseFor(String route, String key, String word, String original, String rewritten, long deadlineElapsedMs, IDictionaryEditResult callback);
    // Releases the warm state primed for [key]; a no-op for any other key.
    void retireWarmFor(String route, String key);
    // Appended (review r5 #3): drops a queued or running EG-1 Micro cache build before it loads or commits.
    void abortPrepare();
    // Appended (review r8 #1): prepareUse whose native start and commit each ask [gate] in the main process first.
    void prepareUseGated(String route, IDictionaryPrepareGate gate, IDictionaryEditResult callback);
    // Appended (#574 phone finish signals): judgeEdit that answers with the score itself. The app applies the thresholds:
    // a fix finished by weak evidence (a pause, leaving the field, the deadline) must score higher (Mac #3101).
    void judgeEditScored(String original, String replacement, String context, long deadlineElapsedMs, IDictionaryEditScore callback);
}
