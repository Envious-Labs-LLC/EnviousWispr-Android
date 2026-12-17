package com.envi.wispr.models

import android.content.Context
import java.io.File

/** Shared app-private model paths for the main process and isolated model processes. */
internal object ModelStorage {
    fun root(context: Context): File = File(context.applicationContext.noBackupFilesDir, "models")
    /** Final-folder writers share this notification; readers do not need to subscribe. */
    fun deliveryStore(context: Context): ModelDeliveryStore = ModelDeliveryStore(root(context)) { model ->
        if (model.id == ModelManifest.s1.id || model.id == ModelManifest.eg1Micro.id || model in ModelManifest.DICTIONARY) {
            com.envi.wispr.dictionary.DictionaryConsent.sharedModelChanged(context)
        }
    }
    fun directory(context: Context, model: ModelDescriptor): File = File(root(context), model.id)
    /** The CURRENT revision is installed and verified: the question for cards, downloads and updates. */
    fun isReady(context: Context, model: ModelDescriptor): Boolean = ModelDeliveryStore(root(context)).isVerified(model)

    /** A pinned revision this build can load is installed and verified (#108): the question for "can I dictate". */
    fun usable(context: Context, model: ModelDescriptor): ModelDescriptor? = ModelDeliveryStore(root(context)).usableDescriptor(model)

    /** [usable] for screens: it does not re-read unchanged files or wait for a transfer. Never the check before loading a model. */
    fun installed(context: Context, model: ModelDescriptor): ModelDescriptor? = ModelDeliveryStore(root(context)).installedDescriptor(model)

    /**
     * Ensures [directory] exists without racing concurrent callers (#502): calls `mkdirs()` directly and checks
     * `isDirectory` afterwards, so a second caller whose `mkdirs()` returns false because another worker created
     * the path first still succeeds, while a regular file or unwritable parent still fails.
     */
    fun ensureDirectory(directory: File): Boolean {
        directory.mkdirs()
        return directory.isDirectory
    }
}
