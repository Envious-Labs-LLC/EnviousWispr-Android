package com.envi.wispr.polish;

// One-way lifecycle notifications for #711: main observes active EG-1 cold-cache builds and orderly runtime close.
oneway interface IPolishLoadObserver {
    void onColdCacheLoadFinished(boolean cacheBuilt);
    void onOrderlyRuntimeClosed();
}
