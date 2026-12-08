package com.envi.wispr.dictionary;

// #574 phone finish signals: the edit judge's score, so the app holds a fix finished by weak evidence to the Mac's
// weak-evidence bar and can still save it when the text later ends strongly (Mac #3101).
oneway interface IDictionaryEditScore {
    void scored(boolean decided, double probability);
}
