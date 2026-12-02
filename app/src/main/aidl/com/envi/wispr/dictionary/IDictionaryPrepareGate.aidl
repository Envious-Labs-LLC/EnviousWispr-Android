package com.envi.wispr.dictionary;

// #574 review r8 #1: the main-process owner's answer, asked synchronously by `:dictionary` right before an EG-1 Micro cache
// build starts its native load (commit = false) and right before it commits (commit = true), ordered against take admission
// and Off in the main process.
interface IDictionaryPrepareGate {
    // Before the native load: true when no take is admitted and the request is still wanted.
    boolean mayStart();
    // After the build: the main-process owner authorizes AND performs the commit rename in one step ordered with Off
    // (review r9 #1). [generation] names the exact completed build (r11 #2). True when the cache was published.
    boolean commit(String generation);
}
