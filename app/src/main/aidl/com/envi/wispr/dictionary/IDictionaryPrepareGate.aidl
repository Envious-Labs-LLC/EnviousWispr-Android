package com.envi.wispr.dictionary;

// #574 review r8 #1: the main-process owner's answer, asked synchronously by `:dictionary` right before an EG-1 Micro cache
// build starts its native load (commit = false) and right before it commits (commit = true), ordered against take admission
// and Off in the main process.
interface IDictionaryPrepareGate {
    boolean mayProceed(boolean commit);
}
