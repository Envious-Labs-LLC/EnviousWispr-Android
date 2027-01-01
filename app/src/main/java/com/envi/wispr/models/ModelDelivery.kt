package com.envi.wispr.models

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.URI
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption
import java.nio.file.StandardCopyOption
import java.util.UUID
import java.nio.file.Files
import java.nio.file.LinkOption
import java.security.MessageDigest

/** STAGED (#108): the new revision is complete and verified in staging, and applying it waits for an idle moment. */
internal enum class DownloadState { DOWNLOADING, PAUSED, VERIFYING, READY, FAILED, CANCELLED, REPAIR_NEEDED, STAGED }
internal data class DownloadStatus(
    val state: DownloadState,
    val bytes: Long = 0,
    val total: Long = 0,
    val message: String? = null,
    /** Why the attempt did not end READY, decided where the cause is known (issue #176); null on READY and progress. */
    val reason: DeliveryFailureReason? = null,
)
private val MODEL_CONTROL_LOCK = Any()
private val MODEL_OPERATION_LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()

internal enum class ModelDeliveryControlState { ACTIVE, PAUSED, CANCELLED }

/** Small app-private control record shared by the UI, WorkManager, and the downloader. */
internal class ModelDeliveryControlStore(private val root: File) {
    fun read(model: ModelDescriptor): ModelDeliveryControlState = synchronized(MODEL_CONTROL_LOCK) {
        runCatching { File(directory(), "${model.id}.state").readText().trim() }
            .mapCatching { ModelDeliveryControlState.valueOf(it) }
            .getOrDefault(ModelDeliveryControlState.ACTIVE)
    }

    fun write(model: ModelDescriptor, state: ModelDeliveryControlState) = synchronized(MODEL_CONTROL_LOCK) {
        directory().mkdirs()
        val target = File(directory(), "${model.id}.state")
        val temporary = File(directory(), ".${model.id}.state.tmp")
        temporary.writeText(state.name)
        if (!temporary.renameTo(target)) {
            temporary.delete()
            throw IOException("could not persist model control state")
        }
    }

    fun clear(model: ModelDescriptor) = synchronized(MODEL_CONTROL_LOCK) {
        File(directory(), "${model.id}.state").delete()
    }

    /**
     * #458: carries a user's Pause or Cancel from a retired model id over to [model], under the same lock as every
     * read and write. The retired value is inherited only when [model] has no record of its own (an explicit Resume,
     * Download or Update on the current card wins), and the retired record is deleted either way, so a run interrupted
     * between the two steps finishes on the next call and an obsolete stop can never come back after a Resume.
     */
    fun inheritRetired(retiredId: String, model: ModelDescriptor) = synchronized(MODEL_CONTROL_LOCK) {
        val retired = File(directory(), "$retiredId.state")
        if (!retired.exists()) return@synchronized
        val state = runCatching { ModelDeliveryControlState.valueOf(retired.readText().trim()) }.getOrNull()
        val stopped = state == ModelDeliveryControlState.PAUSED || state == ModelDeliveryControlState.CANCELLED
        if (stopped && !File(directory(), "${model.id}.state").exists()) write(model, state!!)
        retired.delete()
    }

    private fun directory() = File(root, ".model-controls")
}

internal interface DownloadControl {
    fun isPaused(): Boolean = false
    fun isCancelled(): Boolean = false
    fun isStopped(): Boolean = false
}

internal data class TransportResponse(val stream: InputStream, val resumed: Boolean)
internal fun interface ModelTransport { fun open(url: String, offset: Long): TransportResponse }

internal class ModelDeliveryStore(
    private val root: File,
    private val onFileHashed: () -> Unit = {},
    private val onInstalledFilesChanging: (ModelDescriptor) -> Unit = {},
) {
    /** Per-instance verified staging stamps (never persisted or shared across worker runs). Guarded by `lock(model)`. */
    private val verifiedStaging = HashMap<String, Checked>()
    // Mutations of the same canonical model directory serialize across store instances.
    // Control records have a separate short lock so Pause can interrupt a blocked transfer.
    private fun lock(model: ModelDescriptor): Any = MODEL_OPERATION_LOCKS.computeIfAbsent(
        File(root.canonicalFile, model.id).path,
    ) { Any() }

    fun finalDirectory(model: ModelDescriptor) = File(root, model.id)

    /** Saved transfer progress only. Never a readiness or integrity claim; no mutation lock needed. */
    fun stagedBytes(model: ModelDescriptor): Long = runCatching {
        if (!model.isAvailable) return@runCatching 0L
        val staging = File(root, ".${model.id}.download")
        // A complete STAGED download replaces STAGING_REVISION with RECEIPT before waiting for idle admission.
        if (directoryStamp(staging, model) != null) {
            return@runCatching model.files.sumOf { it.expectedBytes }
        }
        if (File(staging, STAGING_REVISION).readText() != model.pinnedRevision) return@runCatching 0L
        model.files.sumOf { entry ->
            val verifiedPart = File(staging, entry.name)
            val partial = File(staging, entry.name + ".part")
            (if (verifiedPart.isFile) verifiedPart.length() else partial.length()).coerceIn(0L, entry.expectedBytes)
        }
    }.getOrDefault(0L)

    /** Worker-only space accounting: complete files must hash-verify before their bytes can be reused. */
    fun resumableBytes(model: ModelDescriptor): Long = synchronized(lock(model)) {
        val staging = File(root, ".${model.id}.download")
        if (!model.isAvailable || Files.isSymbolicLink(staging.toPath()) ||
            runCatching { File(staging, STAGING_REVISION).readText() }.getOrNull() != model.pinnedRevision) return@synchronized 0L
        model.files.sumOf { entry ->
            val complete = File(staging, entry.name)
            val part = File(staging, entry.name + ".part")
            when {
                verifiedFile(complete, entry) -> entry.expectedBytes
                !Files.isRegularFile(part.toPath(), LinkOption.NOFOLLOW_LINKS) -> 0L
                part.length() in 1 until entry.expectedBytes -> part.length()
                verifiedFile(part, entry) -> entry.expectedBytes
                else -> 0L
            }
        }
    }

    private fun verifiedFile(file: File, entry: ModelFile): Boolean =
        Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == entry.expectedBytes &&
            sha256(file) == entry.sha256!!.lowercase()

    /** Full receipt verification. Call from a worker or service executor, never the UI thread. */
    fun isVerified(model: ModelDescriptor): Boolean = synchronized(lock(model)) { verifies(finalDirectory(model), model) }

    /**
     * Which pinned descriptor the installed files fully verify against, the current one first, then each of
     * [ModelDescriptor.previous] (#108); null when none does. Nothing is relaxed: the same names, receipt, sizes and
     * hashes, against a descriptor compiled into this build. "Can I dictate" reads this; download and update decisions
     * keep reading [isVerified], which means the CURRENT revision.
     */
    fun usableDescriptor(model: ModelDescriptor): ModelDescriptor? = synchronized(lock(model)) {
        (listOf(model) + model.previous).firstOrNull { verifies(finalDirectory(model), it) }
    }

    /**
     * [usableDescriptor] for screens (#644): a full check in this process stands while the files keep their
     * [installationStamp], and a missing model answers at once. So a screen neither re-reads gigabytes after every change
     * nor waits for the transfer that holds this model's lock. Loading a model still takes the full check.
     */
    fun installedDescriptor(model: ModelDescriptor): ModelDescriptor? {
        val final = finalDirectory(model)
        if (!Files.exists(final.toPath(), LinkOption.NOFOLLOW_LINKS)) return null
        remembered(model)?.let { return it }
        // On a cold start a transfer may already own the monitor. Verify the previous installation
        // independently of staging. If a rename intervenes, take the normal locked path below.
        for (previous in model.previous) {
            val before = stampOf(previous) ?: continue
            val valid = runCatching { verifies(final, previous) }.getOrDefault(false)
            if (stampOf(previous) == before) {
                if (valid) remember(previous, before)
                return previous.takeIf { valid }
            }
        }
        return synchronized(lock(model)) {
            // Asked again: another screen's check may have finished while this one waited.
            remembered(model) ?: (listOf(model) + model.previous).firstOrNull { candidate ->
                val before = stampOf(candidate)
                verifies(final, candidate).also { if (it) remember(candidate, before) }
            }
        }
    }

    private fun remembered(model: ModelDescriptor): ModelDescriptor? = FULLY_CHECKED[finalDirectory(model).canonicalPath]
        ?.takeIf { (it.model == model || it.model in model.previous) && stampOf(it.model) == it.stamp }?.model

    /** Keeps a full check only when the files did not change under it. Readers recheck the stamp on every hit. */
    private fun remember(model: ModelDescriptor, before: String?) {
        if (before != null && stampOf(model) == before) FULLY_CHECKED[finalDirectory(model).canonicalPath] = Checked(model, before)
    }

    private class Checked(val model: ModelDescriptor, val stamp: String)

    /** [directory] holds exactly [model]'s files plus its receipt, every size and hash matching. */
    private fun verifies(directory: File, model: ModelDescriptor): Boolean {
        val receipt = File(directory, RECEIPT)
        val names = directory.listFiles()?.map { it.name }?.toSet()
        // A linked receipt could borrow another folder's (#492 review round 2), so it is refused like a linked model file.
        return model.isAvailable && !Files.isSymbolicLink(directory.toPath()) && names == (model.files.map { it.name }.toSet() + RECEIPT) && receipt.isFile && !Files.isSymbolicLink(receipt.toPath()) && receipt.readText() == receiptText(model) && model.files.all { entry ->
            val file = File(directory, entry.name)
            file.isFile && !Files.isSymbolicLink(file.toPath()) && file.length() == entry.expectedBytes && sha256(file) == entry.sha256!!.lowercase()
        }
    }

    /**
     * Finishes or undoes an admission a process death interrupted (#492). Admission renames final to `.<id>.old`,
     * then staging to final, then deletes `.old`; a death between the renames left final absent with the previous
     * model in `.old` and the new one in staging, and the next download used to delete `.old` first and staging after
     * it, losing both. Main process only (app start, and before any download or adoption); returns whether it changed
     * anything.
     *
     * Final is judged without following links, and only a final that fully verifies counts as a finished admission:
     * - final verifies: a leftover `.old` is removed;
     * - final missing, or present but not verifying (a corrupt folder, a file, a dangling link): a staging or adoption
     *   folder that fully verifies against [model] replaces it, and `.old` then goes;
     * - final missing and nothing verified to replace it: `.old` is put back, unverified, since every reader verifies
     *   final before trusting it;
     * - anything else is left exactly as found: nothing here deletes the only copy of a model.
     *
     * #108: a final holding a previous revision is in use, never broken; its update waits in staging for the gated
     * admission. Only start-up recovery (before the swap gate opens, so before any engine binds) admits a finished
     * folder itself; a download or adoption leaves it for its own gated admission.
     */
    fun reconcile(model: ModelDescriptor): Boolean = synchronized(lock(model)) { reconcileLocked(model, admitFinished = true) }

    /** Startup recovery that never promotes staging: an interrupted rename is undone, staged bytes stay for delivery (r4 #1). */
    fun restoreOnly(model: ModelDescriptor): Boolean = synchronized(lock(model)) { reconcileLocked(model, admitFinished = false) }

    /** Every artifact the installer keeps beside the final folder (staging, `.old`, quarantine): what Remove deletes. */
    fun hasArtifacts(model: ModelDescriptor): Boolean =
        root.listFiles()?.any { it.name.startsWith(".${model.id}.") } == true

    /** Runs [block] holding this model's store monitor, so a mutation can take it before the swap gate (Play route G2). */
    fun <T> withModelLock(model: ModelDescriptor, block: () -> T): T = synchronized(lock(model)) { block() }

    /**
     * Whether start-up must recover [model] before the swap gate opens (cheap, no hashing): an admission left `.old`
     * behind, or a staging or adoption folder holds a receipt (written only once every file verified), which recovery
     * may admit.
     */
    /** An admission's renames were interrupted (`.old` present); staged transfers are normal delivery's to finish or repair. */
    fun interruptedRename(model: ModelDescriptor): Boolean =
        Files.exists(File(root, ".${model.id}.old").toPath(), LinkOption.NOFOLLOW_LINKS)

    fun interruptedAdmission(model: ModelDescriptor): Boolean =
        listOf(".${model.id}.old", ".${model.id}.download/$RECEIPT", ".${model.id}.adopt/$RECEIPT")
            .any { Files.exists(File(root, it).toPath(), LinkOption.NOFOLLOW_LINKS) }

    /** A complete, verified download waits in staging for its admission (#108): only the renames remain. */
    fun hasVerifiedDownload(model: ModelDescriptor): Boolean = synchronized(lock(model)) {
        verifyStagingLocked(File(root, ".${model.id}.download"), model)
    }

    /** Removes failed-download quarantines for [model] under the model lock without touching final or staging. */
    fun reclaimQuarantines(model: ModelDescriptor): Boolean = synchronized(lock(model)) {
        cleanupQuarantines(model)
    }

    /** Removes a prior legacy-adoption scratch folder for [model] under the model lock before retrying a copy. */
    fun reclaimAdoptionStaging(model: ModelDescriptor): Boolean = synchronized(lock(model)) {
        ModelTree.delete(File(root, ".${model.id}.adopt"))
    }

    private fun reconcileLocked(model: ModelDescriptor, admitFinished: Boolean): Boolean {
        val final = finalDirectory(model)
        val old = File(root, ".${model.id}.old")
        val oldPresent = Files.exists(old.toPath(), LinkOption.NOFOLLOW_LINKS)
        val finalPresent = Files.exists(final.toPath(), LinkOption.NOFOLLOW_LINKS)
        if (!oldPresent && !admitFinished) return false
        if (finalPresent && (listOf(model) + model.previous).any { verifies(final, it) }) return oldPresent && ModelTree.delete(old)
        val mayPromote = admitFinished &&
            ModelDeliveryControlStore(root).read(model) == ModelDeliveryControlState.ACTIVE
        val finished = if (mayPromote) {
            listOf(File(root, ".${model.id}.download"), File(root, ".${model.id}.adopt"))
                .firstOrNull { verifies(it, model) }
        } else {
            null
        }
        if (finished != null) {
            verifiedStaging.remove(model.id)
            onInstalledFilesChanging(model)
            // The verified copy is the one kept; whatever sits at final (broken, or nothing) makes way for it.
            if (finalPresent && !ModelTree.delete(final)) return false
            if (!finished.renameTo(final)) return false
            if (oldPresent) ModelTree.delete(old)
            cleanupQuarantines(model)
            return true
        }
        if (finalPresent) return false
        // Outside the gate on purpose: final is missing, so no engine can hold it open, and every reader verifies what
        // appears there; a download in this state keeps the previous model dictating even if its transfer fails (#492).
        if (!Files.isDirectory(old.toPath(), LinkOption.NOFOLLOW_LINKS)) return false
        onInstalledFilesChanging(model)
        return old.renameTo(final)
    }

    /** Cheap installation identity for reusing an already verified native instance. Not first-load verification. */
    fun installationStamp(model: ModelDescriptor): String? = synchronized(lock(model)) { stampOf(model) }

    /** Identify derived files without waiting behind a transfer. Never authorizes a native load. */
    fun cacheIdentity(model: ModelDescriptor): CacheIdentity? =
        (listOf(model) + model.previous).firstNotNullOfOrNull { pin ->
            stampOf(pin)?.let { CacheIdentity(pin, it) }
        }

    data class CacheIdentity(val model: ModelDescriptor, val stamp: String)

    private fun stampOf(model: ModelDescriptor): String? = directoryStamp(finalDirectory(model), model)

    private fun directoryStamp(directory: File, model: ModelDescriptor): String? = runCatching {
        val receipt = File(directory, RECEIPT)
        val names = directory.listFiles()?.map { it.name }?.toSet()
        if (!model.isAvailable || Files.isSymbolicLink(directory.toPath()) ||
            names != model.files.map { it.name }.toSet() + RECEIPT ||
            !receipt.isFile || Files.isSymbolicLink(receipt.toPath()) ||
            receipt.readText() != receiptText(model)
        ) return@runCatching null
        val parts = model.files.map { entry ->
            val file = File(directory, entry.name)
            val attributes = Files.readAttributes(
                file.toPath(),
                java.nio.file.attribute.BasicFileAttributes::class.java,
                LinkOption.NOFOLLOW_LINKS,
            )
            if (!attributes.isRegularFile || attributes.size() != entry.expectedBytes) return@runCatching null
            "${entry.name}:${attributes.fileKey()}:${attributes.lastModifiedTime()}:${attributes.size()}"
        }
        receiptText(model) + "|" + parts.joinToString("|")
    }.getOrNull() // Files can be renamed away mid-read when no lock is held.

    private fun verifyStagingLocked(staging: File, model: ModelDescriptor): Boolean {
        if (matchesVerifiedStaging(staging, model)) return true
        verifiedStaging.remove(model.id)
        val before = directoryStamp(staging, model)
        return verifies(staging, model).also { ok ->
            if (ok) rememberVerifiedStaging(staging, model, before)
        }
    }

    private fun matchesVerifiedStaging(staging: File, model: ModelDescriptor): Boolean =
        verifiedStaging[model.id]?.let { it.model == model && directoryStamp(staging, model) == it.stamp } == true

    private fun rememberVerifiedStaging(staging: File, model: ModelDescriptor, before: String?) {
        if (before != null && directoryStamp(staging, model) == before) {
            verifiedStaging[model.id] = Checked(model, before)
        } else {
            verifiedStaging.remove(model.id)
        }
    }

    /** True when an admitted model belongs to an older pinned manifest revision. */
    fun needsUpdate(model: ModelDescriptor): Boolean = runCatching {
        val final = finalDirectory(model)
        val receipt = File(final, RECEIPT)
        final.isDirectory && !Files.isSymbolicLink(final.toPath()) && receipt.isFile &&
            runCatching { receipt.readText() != receiptText(model) }.getOrDefault(false)
    }.getOrDefault(false)

    /**
     * [admission] runs the final-folder renames: the worker passes `ModelSwap.exclusive` (#108), which pauses dictation
     * and stops the engines first, and answers null when that cannot happen now; the download then ends STAGED, with
     * the complete new revision kept in staging for the next attempt.
     */
    fun download(model: ModelDescriptor, transport: ModelTransport, control: DownloadControl = object : DownloadControl {}, now: () -> Long = { System.currentTimeMillis() }, onProgress: (DownloadStatus) -> Unit = {}, onSource: (file: String, host: String) -> Unit = { _, _ -> }, admission: (mutation: () -> Boolean) -> Boolean? = { it() }): DownloadStatus = synchronized(lock(model)) {
        if (!model.isAvailable) return DownloadStatus(DownloadState.FAILED, message = "model manifest is unavailable", reason = DeliveryFailureReason.MANIFEST_UNAVAILABLE)
        root.mkdirs()
        val total = model.files.sumOf { it.expectedBytes }
        // An interrupted admission is settled before anything below deletes `.old` or the staging folder (#492);
        // when that completed the current model there is nothing left to fetch.
        if (reconcileLocked(model, admitFinished = false) && verifies(finalDirectory(model), model)) {
            verifiedStaging.remove(model.id)
            cleanupQuarantines(model)
            return DownloadStatus(DownloadState.READY, total, total)
        }
        val staging = File(root, ".${model.id}.download")
        // A revision an earlier attempt finished but could not apply (#108): nothing to fetch, only the admission.
        if (verifyStagingLocked(staging, model)) {
            if (control.isCancelled()) return DownloadStatus(DownloadState.CANCELLED, total, total, reason = DeliveryFailureReason.CANCELLED)
            if (control.isPaused()) return DownloadStatus(DownloadState.PAUSED, total, total, reason = DeliveryFailureReason.PAUSED)
            if (control.isStopped()) return DownloadStatus(DownloadState.STAGED, total, total)
            return try {
                admitStaged(model, staging, stagedFilesHashed = true, admission)
            } catch (e: IOException) {
                verifiedStaging.remove(model.id)
                DownloadStatus(DownloadState.FAILED, total, total, message = "model download interrupted", reason = DeliveryFailureReason.of(e))
            }
        }
        // A revision bump keeps the model id and every staging file name, so the PREVIOUS revision's
        // partials are still sitting here. Resuming them mixes two revisions' bytes into one file. The
        // stamp closes that window at the source rather than reasoning about each partial's length:
        // a partial longer than the new file wedges on an HTTP 416, and a SHORTER one is worse to reason
        // about because it looks resumable, downloads the new suffix onto old bytes, and only fails at the
        // hash, having spent the whole transfer (#36 review rounds 4 and 5, 2026-09-02).
        val stamp = File(staging, STAGING_REVISION)
        if (staging.exists() && runCatching { stamp.readText() }.getOrNull() != model.pinnedRevision) {
            ModelTree.delete(staging)
        }
        var verifiedBytes = 0L
        var activePartial: File? = null
        try {
            staging.mkdirs()
            stamp.writeText(model.pinnedRevision)
            for (entry in model.files) {
                val part = File(staging, entry.name + ".part")
                activePartial = part
                val stagedSoFar = if (Files.isRegularFile(part.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    part.length().coerceAtMost(entry.expectedBytes)
                } else {
                    0L
                }
                if (control.isCancelled()) {
                    val status = DownloadStatus(DownloadState.CANCELLED, verifiedBytes + stagedSoFar, total, reason = DeliveryFailureReason.CANCELLED)
                    onProgress(status)
                    return status
                }
                if (control.isPaused()) {
                    val status = DownloadStatus(DownloadState.PAUSED, verifiedBytes + stagedSoFar, total, reason = DeliveryFailureReason.PAUSED)
                    onProgress(status)
                    return status
                }
                val completed = File(staging, entry.name)
                // An earlier attempt may have finished file one before file two was interrupted (#493).
                if (verifiedFile(completed, entry)) {
                    if (!ModelTree.delete(part)) throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not remove redundant partial")
                    verifiedBytes += entry.expectedBytes
                    onProgress(DownloadStatus(DownloadState.VERIFYING, verifiedBytes, total))
                    continue
                }
                if (Files.isSymbolicLink(part.toPath()) && !part.delete()) {
                    throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not remove linked partial")
                }
                // A death after the last write but before rename must not refetch a verified full part.
                if (verifiedFile(part, entry)) {
                    if (!part.renameTo(completed)) throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not finalize model file")
                    verifiedBytes += entry.expectedBytes
                    onProgress(DownloadStatus(DownloadState.VERIFYING, verifiedBytes, total))
                    continue
                }
                part.parentFile?.mkdirs()
                var offset = part.length()
                // Belt to the stamp's braces, and a DIFFERENT question: the stamp knows which revision a
                // partial belongs to, this knows whether it is a valid prefix at all. Within one revision
                // an oversized partial means local corruption, and resuming it asks for
                // `Range: bytes=<size>-`, which is an HTTP 416 that throws before verification can
                // quarantine anything. Cost: a transfer that finished but died before the rename starts
                // over, which is rare and recoverable.
                if (offset >= entry.expectedBytes) {
                    part.delete()
                    offset = 0
                }
                var opened = openFirstSource(entry, transport, offset)
                var response = opened.response
                if (offset > 0 && !response.resumed) {
                    response.stream.close()
                    part.delete()
                    offset = 0
                    opened = openFirstSource(entry, transport, 0)
                    response = opened.response
                }
                onSource(entry.name, opened.host)
                onProgress(DownloadStatus(DownloadState.DOWNLOADING, verifiedBytes + offset, total))
                var exceededExpectedBytes = false
                response.stream.use { input ->
                    FileOutputStream(part, offset > 0).use { output ->
                        val buffer = ByteArray(64 * 1024)
                        while (true) {
                            if (control.isStopped() || control.isCancelled()) {
                                val status = DownloadStatus(DownloadState.CANCELLED, verifiedBytes + offset, total, reason = DeliveryFailureReason.CANCELLED)
                                onProgress(status)
                                return status
                            }
                            if (control.isPaused()) {
                                val status = DownloadStatus(DownloadState.PAUSED, verifiedBytes + offset, total, reason = DeliveryFailureReason.PAUSED)
                                onProgress(status)
                                return status
                            }
                            val count = input.read(buffer)
                            if (count < 0) break
                            if (count > entry.expectedBytes - offset) {
                                exceededExpectedBytes = true
                                break
                            }
                            output.write(buffer, 0, count)
                            offset += count
                            onProgress(DownloadStatus(DownloadState.DOWNLOADING, verifiedBytes + offset, total))
                        }
                    }
                }
                if (!exceededExpectedBytes) {
                    onProgress(DownloadStatus(DownloadState.VERIFYING, verifiedBytes + offset, total))
                }
                if (exceededExpectedBytes || offset != entry.expectedBytes || sha256(part) != entry.sha256!!.lowercase()) {
                    quarantine(model, staging, now())
                    return DownloadStatus(DownloadState.REPAIR_NEEDED, verifiedBytes + offset, total, "model integrity check failed", DeliveryFailureReason.INTEGRITY_MISMATCH)
                }
                val admittedFile = File(staging, entry.name)
                if (!part.renameTo(admittedFile)) throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not finalize model file")
                verifiedBytes += entry.expectedBytes
            }
            activePartial = null
            // The stamp is staging-only bookkeeping and must not be admitted: `isVerified` requires the
            // directory to hold EXACTLY the manifest's files plus the receipt, so one extra file makes an
            // otherwise perfect model read as not ready.
            // Keep the revision stamp until receipt writing succeeds: a death or write failure must
            // leave enough identity to reuse the verified files on the next attempt (#493).
            File(staging, RECEIPT).writeText(receiptText(model))
            if (!stamp.delete()) throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not finalize staging verification")
            rememberVerifiedStaging(staging, model, directoryStamp(staging, model))
            if (control.isCancelled()) return DownloadStatus(DownloadState.CANCELLED, total, total, reason = DeliveryFailureReason.CANCELLED)
            if (control.isPaused()) return DownloadStatus(DownloadState.PAUSED, total, total, reason = DeliveryFailureReason.PAUSED)
            if (control.isStopped()) return DownloadStatus(DownloadState.STAGED, total, total)
            admitStaged(model, staging, stagedFilesHashed = true, admission)
        } catch (e: IOException) {
            val reason = DeliveryFailureReason.of(e)
            if (reason == DeliveryFailureReason.DISK_FULL) {
                // Mid-transfer ENOSPC: delete .part files immediately so storage is not left pinned at 0 bytes free (F-09).
                cleanupPartialsOnDiskFull(model, staging, verifiedBytes)
                return DownloadStatus(
                    DownloadState.FAILED,
                    verifiedBytes,
                    total,
                    message = "not enough storage",
                    reason = DeliveryFailureReason.DISK_FULL,
                )
            }
            // Transport and non-storage interruptions keep the .part file for a later range resume. The
            // reason is read off the exception, which was typed where the cause was decided (#176).
            val partialBytes = activePartial?.takeIf { Files.isRegularFile(it.toPath(), LinkOption.NOFOLLOW_LINKS) }?.length() ?: 0L
            DownloadStatus(DownloadState.FAILED, verifiedBytes + partialBytes, total, message = "model download interrupted", reason = reason)
        }
    }

    /**
     * Retries admission of a staging directory verified earlier in this store instance without re-hashing
     * unchanged files. Falls back to full SHA-256 verification whenever the file identity stamp is absent
     * or changed, and honors user Pause/Cancel without converting WorkManager `isStopped` into `CANCELLED`.
     */
    fun admitVerifiedStaging(
        model: ModelDescriptor,
        control: DownloadControl = object : DownloadControl {},
        admission: (mutation: () -> Boolean) -> Boolean? = { it() },
    ): DownloadStatus = synchronized(lock(model)) {
        if (!model.isAvailable) {
            return DownloadStatus(DownloadState.FAILED, message = "model manifest is unavailable", reason = DeliveryFailureReason.MANIFEST_UNAVAILABLE)
        }
        val total = model.files.sumOf { it.expectedBytes }
        if (control.isCancelled()) return DownloadStatus(DownloadState.CANCELLED, total, total, reason = DeliveryFailureReason.CANCELLED)
        if (control.isPaused()) return DownloadStatus(DownloadState.PAUSED, total, total, reason = DeliveryFailureReason.PAUSED)
        if (control.isStopped()) return DownloadStatus(DownloadState.STAGED, total, total)
        if (reconcileLocked(model, admitFinished = false) && verifies(finalDirectory(model), model)) {
            verifiedStaging.remove(model.id)
            cleanupQuarantines(model)
            return DownloadStatus(DownloadState.READY, total, total)
        }
        val staging = File(root, ".${model.id}.download")
        if (!verifyStagingLocked(staging, model)) {
            if (verifies(finalDirectory(model), model)) {
                cleanupQuarantines(model)
                return DownloadStatus(DownloadState.READY, total, total)
            }
            return DownloadStatus(
                DownloadState.FAILED,
                stagedBytes(model).coerceAtMost(total),
                total,
                message = "staged model is unavailable",
                reason = DeliveryFailureReason.STAGING_FAILED,
            )
        }
        try {
            admitStaged(model, staging, stagedFilesHashed = true, admission)
        } catch (e: IOException) {
            verifiedStaging.remove(model.id)
            DownloadStatus(DownloadState.FAILED, total, total, message = "model download interrupted", reason = DeliveryFailureReason.of(e))
        }
    }

    /** The complete [staging] folder replaces final through [admission]; STAGED when the admission could not run now. */
    private fun admitStaged(model: ModelDescriptor, staging: File, stagedFilesHashed: Boolean, admission: (mutation: () -> Boolean) -> Boolean?): DownloadStatus {
        val total = model.files.sumOf { it.expectedBytes }
        val admitted = admission {
            onInstalledFilesChanging(model)
            val final = finalDirectory(model)
            val old = File(root, ".${model.id}.old")
            ModelTree.delete(old)
            if (final.exists() && !final.renameTo(old)) throw ModelDeliveryException(DeliveryFailureReason.STAGING_FAILED, "could not stage existing model")
            if (!staging.renameTo(final)) {
                old.renameTo(final)
                throw ModelDeliveryException(DeliveryFailureReason.ADMISSION_FAILED, "could not admit model atomically")
            }
            ModelTree.delete(old)
            // A rename keeps the identity of the files that were hashed.
            if (stagedFilesHashed) remember(model, stampOf(model))
            true
        } ?: return DownloadStatus(DownloadState.STAGED, total, total)
        if (!admitted) return DownloadStatus(DownloadState.STAGED, total, total)
        verifiedStaging.remove(model.id)
        cleanupQuarantines(model)
        return DownloadStatus(DownloadState.READY, total, total)
    }

    fun remove(model: ModelDescriptor): Boolean = synchronized(lock(model)) {
        verifiedStaging.remove(model.id)
        val final = finalDirectory(model)
        if (Files.exists(final.toPath(), LinkOption.NOFOLLOW_LINKS)) onInstalledFilesChanging(model)
        val removedFinal = ModelTree.delete(final)
        removedFinal && cleanupArtifacts(model)
    }
    /** Cleanup is committed once per WorkManager request, before it can write any fresh download bytes. */
    fun repair(
        model: ModelDescriptor,
        requestId: UUID,
        control: DownloadControl = object : DownloadControl {},
        exclusive: (mutation: () -> Boolean) -> Boolean? = { it() },
    ): Boolean? = synchronized(lock(model)) {
        if (!model.isAvailable || repairStopped(control)) return@synchronized false
        val record = File(root, ".model-controls/${model.id}.repair")
        val expected = requestId.toString() + "\n" + MessageDigest.getInstance("SHA-256")
            .digest(receiptText(model).toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
        when (repairState(record, expected)) {
            RepairState.COMPLETE -> return@synchronized runCatching { syncRepairDirectories(record.parentFile!!); true }.getOrDefault(false)
            RepairState.UNREADABLE -> return@synchronized false
            RepairState.PENDING -> Unit
        }
        // Same lock order as download admission: model first, then swap; never the reverse.
        exclusive {
            // Pause/Cancel can arrive while the swap is stopping engines, under its separate control lock.
            if (repairStopped(control)) false else try {
                Files.createDirectories(record.parentFile!!.toPath())
                syncRepairDirectories(record.parentFile!!)
                if (repairStopped(control) || !remove(model)) false else {
                    val temporary = Files.createTempFile(record.parentFile!!.toPath(), ".repair-", ".tmp")
                    try {
                        FileOutputStream(temporary.toFile()).use { output ->
                            output.write(expected.toByteArray(Charsets.UTF_8))
                            output.fd.sync()
                        }
                        Files.move(temporary, record.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
                        syncRepairDirectories(record.parentFile!!)
                        true
                    } finally { Files.deleteIfExists(temporary) }
                }
            } catch (_: IOException) { false }
        }
    }

    private enum class RepairState { PENDING, COMPLETE, UNREADABLE }

    private fun repairStopped(control: DownloadControl) = control.isStopped() || control.isPaused() || control.isCancelled()

    private fun repairState(record: File, expected: String): RepairState {
        val directory = record.parentFile!!
        if (!Files.notExists(directory.toPath(), LinkOption.NOFOLLOW_LINKS) &&
            !Files.isDirectory(directory.toPath(), LinkOption.NOFOLLOW_LINKS)) return RepairState.UNREADABLE
        if (Files.notExists(record.toPath(), LinkOption.NOFOLLOW_LINKS)) return RepairState.PENDING
        if (!Files.isRegularFile(record.toPath(), LinkOption.NOFOLLOW_LINKS)) return RepairState.UNREADABLE
        return try {
            val text = record.readText()
            val fields = text.split('\n')
            if (fields.size != 2 || runCatching { UUID.fromString(fields[0]).toString() }.getOrNull() != fields[0] ||
                !fields[1].matches(Regex("[0-9a-f]{64}"))) RepairState.UNREADABLE
            else if (text == expected) RepairState.COMPLETE else RepairState.PENDING
        } catch (_: IOException) { RepairState.UNREADABLE }
    }

    private fun syncRepairDirectories(directory: File) {
        // Persist first-use directory creation as well as the record rename. The framework owns noBackupFilesDir.
        for (parent in listOf(root.absoluteFile.parentFile!!, root, directory)) {
            if (!Files.isDirectory(parent.toPath(), LinkOption.NOFOLLOW_LINKS)) throw IOException("model control directory unavailable")
            FileChannel.open(parent.toPath(), StandardOpenOption.READ).use { it.force(true) }
        }
    }

    /** Verifies and copies an existing legacy model without modifying its source. */
    fun adoptExisting(model: ModelDescriptor, legacyDirectory: File, now: () -> Long = { System.currentTimeMillis() }, admission: (mutation: () -> Boolean) -> Boolean? = { it() }): DownloadStatus = synchronized(lock(model)) {
        if (!model.isAvailable || !legacyDirectory.isDirectory || Files.isSymbolicLink(legacyDirectory.toPath())) {
            return DownloadStatus(DownloadState.REPAIR_NEEDED, message = "legacy model is unavailable")
        }
        val names = legacyDirectory.listFiles()?.map { it.name }?.toSet() ?: emptySet()
        if (names != model.files.map { it.name }.toSet()) return DownloadStatus(DownloadState.REPAIR_NEEDED, message = "legacy model file set is incomplete")
        reconcileLocked(model, admitFinished = false)
        val staging = File(root, ".${model.id}.adopt")
        ModelTree.delete(staging)
        try {
            staging.mkdirs()
            for (entry in model.files) {
                val source = File(legacyDirectory, entry.name)
                if (!source.isFile || Files.isSymbolicLink(source.toPath()) || source.length() != entry.expectedBytes || sha256(source) != entry.sha256!!.lowercase()) {
                    ModelTree.delete(staging)
                    return DownloadStatus(DownloadState.REPAIR_NEEDED, message = "legacy model integrity check failed")
                }
                Files.copy(source.toPath(), File(staging, entry.name).toPath())
            }
            File(staging, RECEIPT).writeText(receiptText(model))
            // The sources were hashed, not these copies. The same gated admission as a download (#108); after STAGED, a later attempt copies again.
            admitStaged(model, staging, stagedFilesHashed = false, admission)
        } catch (_: IOException) {
            ModelTree.delete(staging)
            DownloadStatus(DownloadState.FAILED, message = "legacy model adoption failed")
        }
    }

    private fun cleanupPartialsOnDiskFull(model: ModelDescriptor, staging: File, verifiedBytes: Long) {
        verifiedStaging.remove(model.id)
        if (verifiedBytes == 0L) {
            ModelTree.delete(staging)
        } else {
            model.files.forEach { entry ->
                ModelTree.delete(File(staging, entry.name + ".part"))
            }
        }
    }

    private fun cleanupQuarantines(model: ModelDescriptor): Boolean {
        val prefix = ".${model.id}.download.quarantine-"
        val candidates = root.listFiles()?.filter { it.name.startsWith(prefix) } ?: return true
        return candidates.all { ModelTree.delete(it) }
    }

    private fun cleanupArtifacts(model: ModelDescriptor): Boolean {
        val candidates = root.listFiles()?.filter { it.name.startsWith(".${model.id}.") } ?: return true
        return candidates.all { ModelTree.delete(it) }
    }

    private fun receiptText(model: ModelDescriptor) = model.pinnedRevision + "\n" + model.files.joinToString("\n") { "${it.name}=${it.expectedBytes}:${it.sha256}" }

    private companion object {
        const val RECEIPT = ".verified-receipt"
        /** Which manifest revision the staging partials belong to. Staging-only; never admitted. */
        const val STAGING_REVISION = ".staging-revision"
        /** This process's full checks, by final folder. Never persisted, so each start checks again. */
        val FULLY_CHECKED = java.util.concurrent.ConcurrentHashMap<String, Checked>()
    }

    private fun quarantine(model: ModelDescriptor, staging: File, stamp: Long) {
        verifiedStaging.remove(model.id)
        if (!staging.exists()) return
        // Bound diagnostic quarantines to at most one per model across repeated failures and avoid stamp collisions.
        cleanupQuarantines(model)
        val target = File(root, "${staging.name}.quarantine-$stamp")
        if (!staging.renameTo(target)) {
            ModelTree.delete(staging)
        }
    }
    private class OpenedSource(val response: TransportResponse, val host: String)

    /**
     * Our host first, Hugging Face second. The fallback is tried only when the primary cannot be
     * OPENED at all; once bytes flow, a failure mid-stream surfaces as before, and the next attempt
     * resumes from the partial against the primary again. The same file lives on both hosts, so a
     * partial written from one and resumed from the other is still one file; the byte count and hash
     * check admits or quarantines it regardless of which host served (#168).
     */
    private fun openFirstSource(entry: ModelFile, transport: ModelTransport, offset: Long): OpenedSource {
        var last: IOException? = null
        for (url in entry.sources) {
            try {
                return OpenedSource(transport.open(url, offset), URI(url).host ?: url)
            } catch (error: IOException) {
                last = error
            }
        }
        throw last ?: IOException("model has no source")
    }

    private fun sha256(file: File): String {
        onFileHashed()
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) { val n = input.read(buffer); if (n < 0) break; digest.update(buffer, 0, n) }
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }
}

/** The two hosts a model may come from, and nothing else; a redirect may not leave its host either. */
internal const val MODEL_HOST_OWN = "models.enviouslabs.co"
internal const val MODEL_HOST_HUGGING_FACE = "huggingface.co"

/** A pinned revision: a full 40-character lowercase commit hash, never a branch, a tag or a short hash (#284). */
private val REVISION = Regex("\\A[0-9a-f]{40}\\z")

/** Versioned first-party artifact revision under our `eg1/` prefix (e.g. `eg1-micro-1.0-g3d`). */
private val EG1_ARTIFACT_REVISION = Regex("\\Aeg1-[a-z0-9][a-z0-9._-]*\\z")

/** One path segment of a model address: no separator, no escape, no dot segment. */
private val SEGMENT = Regex("\\A[A-Za-z0-9][A-Za-z0-9._-]*\\z")

/**
 * [url] is a source for [fileName] at [revision] (#284): parsed ONCE, https on the default port with no user info or
 * fragment, on one of the two hosts, and in that host's exact path shape, where the revision is one whole segment in
 * its place and the last segment is the file's own name. Our bucket is `/<prefix>/<revision>/<file>` with no query;
 * Hugging Face is `/<owner>/<repo>/resolve/<revision>/<file>` with no query or `download=true`. A revision that is
 * not a full commit hash admits nothing, except `eg1/` artifacts hosted on our own domain under [EG1_ARTIFACT_REVISION].
 * The byte count and SHA-256 checks still judge what arrives.
 */
internal fun validateModelSource(url: String, revision: String, fileName: String): Boolean = runCatching {
    val uri = URI(url)
    // The raw path equal to the decoded one: an escaped separator or dot cannot hide inside a segment.
    val rawPath = uri.rawPath ?: return@runCatching false
    if (rawPath != uri.path || !rawPath.startsWith("/")) return@runCatching false
    val segments = rawPath.removePrefix("/").split("/")
    if (segments.any { !SEGMENT.matches(it) }) return@runCatching false
    val validOwnRevision = REVISION.matches(revision) ||
        (segments.size == 3 && segments[0] == "eg1" && EG1_ARTIFACT_REVISION.matches(revision))
    uri.scheme == "https" && uri.userInfo == null && uri.fragment == null && (uri.port == -1 || uri.port == 443) &&
        when (uri.host) {
            MODEL_HOST_OWN -> validOwnRevision && uri.rawQuery == null && segments.size == 3 && segments[1] == revision && segments[2] == fileName
            MODEL_HOST_HUGGING_FACE -> REVISION.matches(revision) && (uri.rawQuery == null || uri.rawQuery == "download=true") && segments.size == 5 &&
                segments[2] == "resolve" && segments[3] == revision && segments[4] == fileName
            else -> false
        }
}.getOrDefault(false)
