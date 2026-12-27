package com.envi.wispr.models

import org.junit.Assert.assertEquals
import org.junit.Test

/**
 * Product Outcome: maps model download, verification, repair, removal, Wi-Fi wait, pause, and stale
 * installed states to user-facing labels, actions, and health.
 */
class ModelDeliveryUiTest {
    @Test fun runningWorkShowsProgressAndPause() {
        val state = modelUiState(false, "RUNNING", "DOWNLOADING", 50L, 100L)
        assertEquals(ModelUiAction.PAUSE, state.action)
        assertEquals("Downloading", state.label)
        assertEquals(50L, state.bytes)
        assertEquals(100L, state.total)
    }

    @Test fun failedOrCancelledWorkOffersRetryAndReason() {
        val failed = modelUiState(false, "FAILED", reason = "checksum mismatch")
        val cancelled = modelUiState(false, "CANCELLED")
        assertEquals(ModelUiAction.RETRY, failed.action)
        assertEquals("checksum mismatch", failed.reason)
        assertEquals(ModelUiAction.RETRY, cancelled.action)
    }

    @Test fun removeIsAvailableOnlyForVerifiedReadyModel() {
        assertEquals(ModelUiAction.REMOVE, modelUiState(true, null).action)
        assertEquals(ModelUiAction.DOWNLOAD, modelUiState(false, null).action)
        assertEquals(ModelUiAction.NONE, modelUiState(false, "SUCCEEDED").action)
    }

    /**
     * S26, build 246: Remove on Parakeet left the card on "Checking" with no button and no way to download it
     * again. A finished removal (its work SUCCEEDED on the download chain, the control already cleared, as the
     * worker leaves it) offers Download; a finished download still verifying keeps Checking.
     */
    @Test fun aFinishedRemovalOffersDownloadAgain() {
        val removed = modelUiState(false, "SUCCEEDED", controlState = ModelDeliveryControlState.ACTIVE.name, removed = true)
        assertEquals("Missing", removed.label)
        assertEquals(ModelUiAction.DOWNLOAD, removed.action)
        assertEquals(ModelHealth.NOT_READY, removed.health)
        assertEquals(ModelUiAction.NONE, modelUiState(false, "SUCCEEDED", controlState = ModelDeliveryControlState.ACTIVE.name).action)
    }

    @Test fun repairNeededProgressOffersRepair() {
        val state = modelUiState(false, null, "REPAIR_NEEDED", reason = "integrity check failed")
        assertEquals("Repair needed", state.label)
        assertEquals(ModelUiAction.REPAIR, state.action)
    }

    @Test fun failedWorkWithRepairNeededOutputOffersRepairUnlessStaleInstalled() {
        val failedRepair = modelUiState(false, "FAILED", "REPAIR_NEEDED", bytes = 541_898_240L, total = 541_898_240L, reason = "model integrity check failed")
        assertEquals("Repair needed", failedRepair.label)
        assertEquals(ModelHealth.BROKEN, failedRepair.health)
        assertEquals(ModelUiAction.REPAIR, failedRepair.action)
        assertEquals(541_898_240L, failedRepair.bytes)
        val staleUpdateRepair = modelUiState(false, "FAILED", "REPAIR_NEEDED", reason = "model integrity check failed", staleInstalled = true)
        assertEquals("Update failed", staleUpdateRepair.label)
        assertEquals(ModelUiAction.UPDATE, staleUpdateRepair.action)
    }

    /**
     * #108: an update whose download failed its check, with the previous revision still installed, must not offer
     * Repair, which deletes the model still dictating. REVERT: drop the `staleInstalled` branch before Repair.
     */
    @Test fun aFailedUpdateNeverOffersRepairOverTheInstalledModel() {
        val state = modelUiState(false, null, "REPAIR_NEEDED", reason = "integrity check failed", staleInstalled = true)
        assertEquals("Update failed", state.label)
        assertEquals(ModelUiAction.UPDATE, state.action)
    }

    @Test fun persistedPauseOffersResume() {
        val state = modelUiState(false, "CANCELLED", controlState = ModelDeliveryControlState.PAUSED.name)
        assertEquals("Paused", state.label)
        assertEquals(ModelUiAction.RESUME, state.action)
    }

    @Test fun staleAdmittedModelOffersUpdate() {
        val state = modelUiState(false, "SUCCEEDED", staleInstalled = true)
        assertEquals("Update available", state.label)
        assertEquals(ModelUiAction.UPDATE, state.action)
    }

    // #64: the meaning beside the label, set in the same branch, one assertion per branch.
    @Test fun everyBranchCarriesItsHealth() {
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "RUNNING").health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "ENQUEUED").health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "RUNNING", controlState = "PAUSED").health)
        assertEquals(ModelHealth.BROKEN, modelUiState(false, "FAILED", reason = "checksum mismatch").health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "CANCELLED").health)
        assertEquals(ModelHealth.BROKEN, modelUiState(false, "FAILED", staleInstalled = true).health)
        assertEquals(ModelHealth.READY, modelUiState(true, "FAILED").health)
        assertEquals(ModelHealth.READY, modelUiState(true, "SUCCEEDED").health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "SUCCEEDED", staleInstalled = true).health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, "SUCCEEDED").health)
        assertEquals(ModelHealth.READY, modelUiState(true, null).health)
        assertEquals(ModelHealth.BROKEN, modelUiState(false, null, progressState = DownloadState.REPAIR_NEEDED.name).health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, null, staleInstalled = true).health)
        assertEquals(ModelHealth.NOT_READY, modelUiState(false, null).health)
        assertEquals("Missing", modelUiState(false, null).label)
    }
    /**
     * #108: a queued download held to Wi-Fi while the phone is off it says so and offers mobile data beside Pause; once
     * it runs, or while it waits for something else, it never claims to wait for Wi-Fi. REVERT: drop the branch.
     */
    @Test fun aDownloadWaitingForWifiSaysSoAndOffersMobileData() {
        val waiting = modelUiState(false, "ENQUEUED", waitingForWifi = true)
        assertEquals("Waiting for Wi-Fi", waiting.label)
        assertEquals(ModelUiAction.PAUSE, waiting.action)
        assertEquals(ModelHealth.NOT_READY, waiting.health)
        assertEquals(true, waiting.offersMobileData)
        assertEquals("Queued", modelUiState(false, "ENQUEUED").label)
        assertEquals(false, modelUiState(false, "ENQUEUED").offersMobileData)
        assertEquals("Downloading", modelUiState(false, "RUNNING", waitingForWifi = true).label)
        assertEquals("Paused", modelUiState(false, "ENQUEUED", controlState = "PAUSED", waitingForWifi = true).label)
    }

    /** #644: a removal shares the download's work; shown as one it offered Pause, which cancelled it. REVERT: drop the early return. */
    @Test fun aRemovalInProgressIsNeverShownAsADownload() {
        for (work in listOf("ENQUEUED", "RUNNING")) for (control in listOf("CANCELLED", "PAUSED")) {
            val removing = modelUiState(true, work, controlState = control, waitingForWifi = true, removing = true)
            assertEquals("Removing", removing.label)
            assertEquals(ModelUiAction.NONE, removing.action)
            assertEquals(false, removing.offersMobileData)
        }
    }

    @Test fun pausedBootstrapRemainsResumableAfterTheWorkerReturns() {
        val paused = modelUiState(false, "SUCCEEDED", controlState = "PAUSED")
        assertEquals("Paused", paused.label)
        assertEquals(ModelUiAction.RESUME, paused.action)
        assertEquals(ModelHealth.NOT_READY, paused.health)
    }

    /** #642: only active non-paused RUNNING work sets `transferRunning`; queued and held jobs keep it false. */
    @Test fun transferRunningIsTrueOnlyForActiveRunningWork() {
        assertEquals(true, modelUiState(false, "RUNNING").transferRunning)
        assertEquals(true, modelUiState(false, "RUNNING", progressState = DownloadState.VERIFYING.name).transferRunning)
        assertEquals(false, modelUiState(false, "ENQUEUED").transferRunning)
        assertEquals(false, modelUiState(false, "ENQUEUED", waitingForWifi = true).transferRunning)
        assertEquals(false, modelUiState(false, "RUNNING", controlState = ModelDeliveryControlState.PAUSED.name).transferRunning)
        assertEquals(false, modelUiState(false, "RUNNING", removing = true).transferRunning)
        assertEquals(false, modelUiState(false, "FAILED").transferRunning)
        assertEquals(false, modelUiState(false, "CANCELLED").transferRunning)
        assertEquals(false, modelUiState(true, "SUCCEEDED").transferRunning)
        assertEquals(false, modelUiState(false, null).transferRunning)
    }

}
