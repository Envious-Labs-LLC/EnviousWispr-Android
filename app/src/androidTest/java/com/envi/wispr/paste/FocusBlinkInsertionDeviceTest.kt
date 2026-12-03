package com.envi.wispr.paste

import android.app.UiAutomation
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.envi.wispr.FocusBlinkActivity
import com.envi.wispr.history.EnviousWisprDatabase
import com.envi.wispr.history.HistoryRow
import com.envi.wispr.history.TranscriptEntity
import com.envi.wispr.insertion.ClipboardInsertionPolicy
import com.envi.wispr.insertion.InsertionResults
import com.envi.wispr.insertion.WordsKept
import com.envi.wispr.ui.SettingsActivity
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import java.io.FileInputStream
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * PRODUCT OUTCOME (#589, Telegram): a take whose message editor drops input focus for a moment at the take's start still
 * lands its words in that editor, exactly once, through the editor's own input (COMMIT), never the clipboard. When this
 * fails, a Telegram user's dictation ends on the clipboard (or nowhere) instead of in the message box.
 *
 * The blink is staged by [FocusBlinkActivity] at the pin, in the two shapes seen on the S26: focus goes to NOTHING
 * (`focus=NONE`), or Telegram parks it on its non-editable chat view (`focus=PARKED`). The editor takes focus back 70 ms
 * or 650 ms after the pin, the two return times measured there, scheduled on the one uptime clock and checked on
 * arrival. The pin and the insertion are the product's own ([PasteAccessibilityService.pinTargetForDictation],
 * [PasteAccessibilityService.pasteWhenTargetReturns]), the calls a take makes at its start and its end; speech is not in
 * the loop, so the rows run on any phone, Test Lab included, with no model or audio driver. Each row proves the blink
 * was in place at the pin (the pin found no editor, and the service's own `Pin refocus check` armed the wait for the
 * expected focus) before it judges the product. The editors' text is read live from the rig, token-checked.
 *
 * The negative row: focus moves to a DIFFERENT editor during the wait. The service must end the wait on that move, no
 * late pin may follow, and the words must land in neither editor.
 *
 * REVERT: remove the refocus wait (`armRefocusWait` returning false at once): no late pin, the positive rows fail on
 * `latePin`. Let any focus event adopt the wait: the negative row's original editor gains the words.
 */
@RunWith(AndroidJUnit4::class)
class FocusBlinkInsertionDeviceTest {

    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext
    private val dao by lazy { EnviousWisprDatabase.get(context).transcriptDao() }
    private var savedA11yServices = ""
    private var savedA11yEnabled = ""
    private var a11ySnapshotTaken = false
    private var savedClip: ClipData? = null
    private var clipSnapshotTaken = false
    private val syntheticRowIds = mutableListOf<Long>()
    /** Rows handed to the insertion runner: cleanup waits for each to settle before touching the clipboard. */
    private val scheduledRowIds = mutableListOf<Long>()
    private val sentinel = "sentinel-${UUID.randomUUID()}"
    private val token = UUID.randomUUID().toString().replace("-", "")
    private val ready = CountDownLatch(1)
    private val arrived = AtomicReference<CountDownLatch>(CountDownLatch(1))
    private val arrivedAt = AtomicReference<String?>(null)
    private val arrivedUptime = AtomicReference<Long>(-1L)
    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            if (intent.getStringExtra(FocusBlinkActivity.EXTRA_RIG_TOKEN) != token) return
            when (intent.action) {
                FocusBlinkActivity.ACTION_READY -> ready.countDown()
                FocusBlinkActivity.ACTION_FOCUS_ARRIVED -> {
                    arrivedAt.set(intent.getStringExtra(FocusBlinkActivity.EXTRA_DESTINATION))
                    arrivedUptime.set(intent.getLongExtra(FocusBlinkActivity.EXTRA_ARRIVED_UPTIME, -1L))
                    arrived.get().countDown()
                }
            }
        }
    }
    private var receiverRegistered = false
    private var rigLaunched = false

    @Before
    fun stage() {
        shell("input keyevent KEYCODE_WAKEUP")
        shell("wm dismiss-keyguard")
        savedA11yServices = shell("settings get secure enabled_accessibility_services").trim()
        savedA11yEnabled = shell("settings get secure accessibility_enabled").trim()
        a11ySnapshotTaken = true
        // Always clear first: an instrumentation restart kills the app's process, and the system then lists the service
        // as CRASHED and will not rebind it on a re-put of the same setting (emulator, 2026-12-03). Removing it clears that.
        shell("settings delete secure enabled_accessibility_services")
        shell("settings put secure accessibility_enabled 0")
        if (PasteAccessibilityService.isBound.value) {
            val unbound = runBlocking { withTimeoutOrNull(10_000) { PasteAccessibilityService.isBound.first { !it } } }
            assertTrue("staging: the paste service never unbound for its fresh bind", unbound == false)
        }
        shell("settings put secure enabled_accessibility_services $SERVICE")
        shell("settings put secure accessibility_enabled 1")
        val bound = runBlocking { withTimeoutOrNull(30_000) { PasteAccessibilityService.isBound.first { it } } }
        assertTrue("staging: the paste service never bound", bound == true)

        inForeground { clipboard ->
            savedClip = clipboard.primaryClip
            clipSnapshotTaken = true
            clipboard.setPrimaryClip(ClipData.newPlainText("sentinel", sentinel))
        }
        val filter = IntentFilter().apply {
            addAction(FocusBlinkActivity.ACTION_READY)
            addAction(FocusBlinkActivity.ACTION_FOCUS_ARRIVED)
        }
        context.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
        receiverRegistered = true
    }

    @After
    fun restore() {
        val failures = mutableListOf<String>()
        fun step(name: String, block: () -> Unit) {
            try { block() } catch (error: Throwable) { failures += "$name: ${error.message}" }
        }
        var drained = true
        step("scheduled insertions settle") {
            try { scheduledRowIds.forEach { awaitFinalised(it) } } catch (error: Throwable) { drained = false; throw error }
        }
        if (!drained) {
            // An insertion may still be running: unbind the service, which ends its runner, before its row is deleted
            // or the clipboard restored. The snapshot restore below binds it again if it was on before.
            step("quiesce the paste service") {
                shell("settings put secure accessibility_enabled 0")
                shell("settings delete secure enabled_accessibility_services")
                val unbound = runBlocking { withTimeoutOrNull(10_000) { PasteAccessibilityService.isBound.first { !it } } }
                check(unbound == false) { "the paste service did not unbind" }
            }
        }
        if (rigLaunched) {
            step("finish rig") {
                check(ordered(Intent(FocusBlinkActivity.ACTION_FINISH).setPackage(TEST_PACKAGE)).first == 1) { "the rig did not finish" }
            }
        }
        step("receiver") { if (receiverRegistered) context.unregisterReceiver(receiver); receiverRegistered = false }
        step("pin") { PasteAccessibilityService.releasePinnedTarget() }
        step("synthetic history rows") {
            runBlocking { syntheticRowIds.forEach { id -> dao.deleteById(id) } }
            syntheticRowIds.clear()
        }
        if (a11ySnapshotTaken) {
            step("accessibility services") { restoreSecure("enabled_accessibility_services", savedA11yServices) }
            step("accessibility enabled") { restoreSecure("accessibility_enabled", savedA11yEnabled) }
            a11ySnapshotTaken = false
        }
        step("clipboard") {
            if (clipSnapshotTaken) {
                inForeground { clipboard ->
                    val previous = savedClip
                    if (previous != null) clipboard.setPrimaryClip(previous) else clipboard.clearPrimaryClip()
                }
                clipSnapshotTaken = false
            }
        }
        if (failures.isNotEmpty()) throw AssertionError("cleanup failed: ${failures.joinToString("; ")}")
    }

    @Test fun focusToNothingBackIn70MsLandsInTheEditorOnce() = blinkThenInsert(FocusBlinkActivity.VARIANT_NONE, 70L)

    @Test fun focusToNothingBackIn650MsLandsInTheEditorOnce() = blinkThenInsert(FocusBlinkActivity.VARIANT_NONE, 650L)

    @Test fun focusParkedOnChatViewBackIn70MsLandsInTheEditorOnce() = blinkThenInsert(FocusBlinkActivity.VARIANT_PARKED, 70L)

    @Test fun focusParkedOnChatViewBackIn650MsLandsInTheEditorOnce() = blinkThenInsert(FocusBlinkActivity.VARIANT_PARKED, 650L)

    /**
     * Focus goes to another editor during the wait, then back to the original editor while the wait would still be open.
     * The move must END the wait: the original's return is then the user's own move, not the blink, so nothing is
     * late-pinned and the words land in neither editor. The OUTCOME is the verdict: if the product ignored
     * the move (a dropped event, an expired wait, a wait that any focus event adopts), the original's in-window return
     * would late-pin it and the words would land there.
     */
    @Test
    fun focusMovedToAnotherEditorDuringTheWaitNeverLandsInTheOriginal() {
        val payload = "blink negative ${UUID.randomUUID().toString().take(8)}"
        launchRig(withOther = true)
        val stamp = logStamp()
        val pinAt = blinkAndPin(FocusBlinkActivity.VARIANT_NONE)
        val pinWallMs = System.currentTimeMillis() - (SystemClock.uptimeMillis() - pinAt)
        returnFocus(pinAt, 70L, FocusBlinkActivity.DEST_OTHER)
        // STAGING, in log ORDER (one service, one process): the other editor's focus event must be fully HANDLED before
        // the original returns: the wait's `focus_moved` end, then that same event's `Remembered` line (the tracker logs
        // them in that order, `rememberEditableTarget`). The next `Remembered` line can then only be the original's
        // return. requestFocus makes no clicks.
        val moved = "Pin refocus wait ended: check=focus_moved"
        val remembered = "Remembered editable target package=$TEST_PACKAGE"
        fun afterArm(): List<Pair<Long, String>> = pasteLines(stamp).let { lines ->
            lines.drop(lines.indexOfLast { "Pin refocus check:" in it.second } + 1)
        }
        /** The lines after the other editor's handled event, or null while it is not handled yet. */
        fun afterOther(): List<Pair<Long, String>>? {
            val lines = afterArm()
            val movedAt = lines.indexOfFirst { moved in it.second }
            if (movedAt < 0) return null
            val otherAt = lines.drop(movedAt + 1).indexOfFirst { remembered in it.second }
            return if (otherAt < 0) null else lines.drop(movedAt + 1 + otherAt + 1)
        }
        while (afterOther() == null && SystemClock.uptimeMillis() < pinAt + ORIGINAL_BACK_MS - 20L) Thread.sleep(15)
        assertNotNull("staging: the service had not handled the other editor's focus before the original's return; log: ${pasteLog(stamp)}",
            afterOther())
        // Well inside the 1.5 s wait.
        returnFocus(pinAt, ORIGINAL_BACK_MS, FocusBlinkActivity.DEST_TARGET)
        assertArmed(FocusBlinkActivity.VARIANT_NONE, stamp)
        // STAGING: the service handled the original's return while the wait would still have been open, or an expired
        // wait could explain the empty editor. It logs `Remembered` as it handles the editor's focus event, before any
        // wait decision. The deadline is read on the pin's clock mapped once to wall time (logcat's clock).
        fun handledReturn() = afterOther()?.firstOrNull { remembered in it.second }
        while (handledReturn() == null && SystemClock.uptimeMillis() < pinAt + REFOCUS_WAIT_MS + 1_000L) Thread.sleep(25)
        val handled = handledReturn()
        assertNotNull("staging: the service never handled the original editor's return; log: ${pasteLog(stamp)}", handled)
        assertTrue("staging: the service handled the original's return ${handled!!.first - pinWallMs} ms after the pin, " +
            "past the ${REFOCUS_WAIT_MS} ms wait", handled.first - pinWallMs < REFOCUS_WAIT_MS)
        // Past the whole wait, measured from the pin: a late pin of the original would have happened by now.
        val settle = pinAt + REFOCUS_WAIT_MS + 500L - SystemClock.uptimeMillis()
        if (settle > 0) Thread.sleep(settle)
        assertNull("PRODUCT: the original editor was late-pinned after focus moved to another editor; log: ${pasteLog(stamp)}", PasteAccessibilityService.latePin())

        val rowId = insertPendingRow(payload)
        val handoff = PasteAccessibilityService.pasteWhenTargetReturns(row = rowHandle(rowId), text = payload, policy = POLICY)
        if (handoff == InsertionHandoff.SCHEDULED) {
            scheduledRowIds += rowId
            awaitFinalised(rowId)
        }
        val (target, other) = readEditors()
        assertNotNull("staging: the rig's second editor is missing from the read", other)
        assertEquals("PRODUCT: the original editor received the words after focus moved away; log: ${pasteLog(stamp)}", "", target)
        assertEquals("the other editor received the words", "", other)
        assertEquals("nothing was pinned, so insertion had no target; log: ${pasteLog(stamp)}", InsertionHandoff.NO_PINNED_TARGET, handoff)
    }

    private fun blinkThenInsert(variant: String, returnAfterMs: Long) {
        val payload = "blink $variant $returnAfterMs ${UUID.randomUUID().toString().take(8)}"
        launchRig(withOther = false)
        val stamp = logStamp()
        val pinAt = blinkAndPin(variant)
        returnFocus(pinAt, returnAfterMs, FocusBlinkActivity.DEST_TARGET)
        assertArmed(variant, stamp)

        // The late pin is a @Volatile value with no completion callback: a bounded poll up to the wait's own deadline.
        val deadline = pinAt + REFOCUS_WAIT_MS + 1_000L
        while (PasteAccessibilityService.latePin() == null && SystemClock.uptimeMillis() < deadline) Thread.sleep(20)
        assertNotNull("PRODUCT: the editor took focus back $returnAfterMs ms after the pin and was never pinned; log: ${pasteLog(stamp)}",
            PasteAccessibilityService.latePin())

        val rowId = insertPendingRow(payload)
        val handoff = PasteAccessibilityService.pasteWhenTargetReturns(row = rowHandle(rowId), text = payload, policy = POLICY)
        if (handoff == InsertionHandoff.SCHEDULED) scheduledRowIds += rowId
        assertEquals("PRODUCT: the late-pinned take was not scheduled; log: ${pasteLog(stamp)}", InsertionHandoff.SCHEDULED, handoff)
        val row = awaitFinalised(rowId)
        val text = readEditors().first
        assertEquals("PRODUCT: the editor's whole text is the take; log: ${pasteLog(stamp)}", payload, text)
        assertEquals("the words appear exactly once", 1, Regex(Regex.escape(payload)).findAll(text).count())
        assertEquals("PRODUCT: the words went in through the editor (COMMIT); log: ${pasteLog(stamp)}", InsertionResults.COMMITTED, row.insertionResult)
        var clipAfter: String? = null
        inForeground { clipboard -> clipAfter = clipboard.primaryClip?.getItemAt(0)?.text?.toString() }
        assertEquals("the user's clipboard was left alone", sentinel, clipAfter)
    }

    private fun launchRig(withOther: Boolean) {
        rigLaunched = true
        context.startActivity(
            Intent()
                .setClassName(TEST_PACKAGE, "com.envi.wispr.FocusBlinkActivity")
                .putExtra(FocusBlinkActivity.EXTRA_OTHER_EDITOR, withOther)
                .putExtra(FocusBlinkActivity.EXTRA_NOTIFY_PACKAGE, context.packageName)
                .putExtra(FocusBlinkActivity.EXTRA_RIG_TOKEN, token)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK),
        )
        assertTrue("staging: the rig's editor never held focus in a focused window", ready.await(15, TimeUnit.SECONDS))
        val observed = runBlocking {
            withTimeoutOrNull(15_000) { PasteAccessibilityService.observedField.first { it?.packageName == TEST_PACKAGE } }
        }
        assertNotNull("staging: the paste service never observed the rig's editor", observed)
        instrumentation.waitForIdleSync()
    }

    /** Stages the blink, then pins as a take's start does; answers the uptime the pin returned at. */
    private fun blinkAndPin(variant: String): Long {
        assertEquals("staging: the rig could not stage the '$variant' blink", 1, ordered(
            Intent(FocusBlinkActivity.ACTION_BLINK).setPackage(TEST_PACKAGE).putExtra(FocusBlinkActivity.EXTRA_VARIANT, variant)).first)
        // The service reads input focus through its accessibility cache, which learns of the blink only from the
        // rig's events (batched every 50 ms, `notificationTimeout`). A pin 15 ms after the blink read the stale cache
        // and pinned the editor as if nothing had happened (emulator, 2026-12-03). In a real take the trampoline
        // opens before the pin, so the blink is already delivered; this settle stages that order. It stays inside
        // the parked proof's 250 ms (`PARKED_EVIDENCE_MS`), and the NO_TARGET and ARM checks prove it was enough.
        Thread.sleep(BLINK_SETTLE_MS)
        val pin = PasteAccessibilityService.pinTargetForDictation()
        val pinnedAt = SystemClock.uptimeMillis()
        assertEquals("staging: the editor was pinned at once, so the blink was not in place at the pin", DictationTargetPin.NO_TARGET, pin)
        return pinnedAt
    }

    /** Read AFTER the timed return, so the log dump cannot delay it: the pin armed the wait for the variant's focus. */
    private fun assertArmed(variant: String, stamp: Long) {
        val expectedFocus = if (variant == FocusBlinkActivity.VARIANT_PARKED) "PARKED" else "NONE"
        val check = pasteLog(stamp).lineSequence().lastOrNull { "Pin refocus check:" in it }
        assertTrue("staging or PRODUCT: the pin did not arm the refocus wait for focus=$expectedFocus; check=[$check] log: ${pasteLog(stamp)}",
            check != null && "step=ARM" in check && "focus=$expectedFocus " in check)
    }

    /**
     * Focus goes to [destination] [afterMs] after [pinAt], on the one uptime clock; the actual arrival must be on time.
     * Answers the arrival's uptime.
     */
    private fun returnFocus(pinAt: Long, afterMs: Long, destination: String): Long {
        val latch = CountDownLatch(1).also { arrived.set(it) }
        arrivedAt.set(null)
        arrivedUptime.set(-1L)
        assertEquals("staging: the rig refused the focus return", 1, ordered(
            Intent(FocusBlinkActivity.ACTION_RETURN).setPackage(TEST_PACKAGE)
                .putExtra(FocusBlinkActivity.EXTRA_AT_UPTIME, pinAt + afterMs)
                .putExtra(FocusBlinkActivity.EXTRA_DESTINATION, destination)).first)
        assertTrue("staging: focus never returned to the $destination editor", latch.await(afterMs + 5_000, TimeUnit.MILLISECONDS))
        assertEquals("staging: the $destination editor did not take focus", destination, arrivedAt.get())
        val tookMs = arrivedUptime.get() - pinAt
        assertTrue("staging: focus was meant to return $afterMs ms after the pin and returned after $tookMs ms",
            tookMs >= afterMs && tookMs <= afterMs + RETURN_TOLERANCE_MS)
        return arrivedUptime.get()
    }

    /**
     * The editors' live text from the rig, checked against this run's token: (message editor, other editor, or null when
     * the rig has none).
     */
    private fun readEditors(): Pair<String, String?> {
        val (code, extras) = ordered(Intent(FocusBlinkActivity.ACTION_READ).setPackage(TEST_PACKAGE))
        assertEquals("staging: the rig did not answer the editor read", 1, code)
        assertEquals("staging: the editor read came from another rig", token, extras?.getString(FocusBlinkActivity.EXTRA_RIG_TOKEN))
        val target = extras?.getString(FocusBlinkActivity.EXTRA_TARGET_TEXT)
        assertNotNull("staging: the editor read carried no message editor text", target)
        return target!! to extras.getString(FocusBlinkActivity.EXTRA_OTHER_TEXT)
    }

    private fun ordered(intent: Intent): Pair<Int, Bundle?> {
        val answered = CountDownLatch(1)
        var code = -1
        var extras: Bundle? = null
        context.sendOrderedBroadcast(intent, null, object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) {
                code = resultCode
                extras = getResultExtras(false)
                answered.countDown()
            }
        }, null, 0, null, null)
        assertTrue("staging: the rig never answered ${intent.action}", answered.await(10, TimeUnit.SECONDS))
        return code to extras
    }

    private fun awaitFinalised(rowId: Long): TranscriptEntity {
        val row = runBlocking {
            withTimeoutOrNull(10_000) {
                dao.observeAll().first { rows -> rows.firstOrNull { it.id == rowId }?.insertionResult.let { it != null && it != "pending" } }
                    .first { it.id == rowId }
            }
        }
        assertNotNull("the history row never finalised its insertion outcome", row)
        return row!!
    }

    private fun insertPendingRow(text: String): Long = runBlocking {
        dao.insert(
            TranscriptEntity(
                originalText = text,
                finalText = text,
                createdAtMs = System.currentTimeMillis(),
                durationMs = 0L,
                speechEngine = "Test",
                polishEngine = "Off",
                polishLatencyMs = 0L,
                insertionResult = "pending",
                status = TranscriptEntity.STATUS_READY_FOR_INSERTION,
                takeId = "blink-${UUID.randomUUID()}",
            ),
        ).also { syntheticRowIds += it }
    }

    private fun rowHandle(rowId: Long) = object : HistoryRow {
        override fun resolveOnQueue(): Long = rowId
        override val savedNow: Boolean = true
        override fun wordsKept(): WordsKept = WordsKept.KEPT
    }

    private fun inForeground(block: (ClipboardManager) -> Unit) {
        ActivityScenario.launch(SettingsActivity::class.java).use { scenario ->
            val focusLatch = CountDownLatch(1)
            scenario.onActivity { activity ->
                val decor = activity.window.decorView
                if (decor.hasWindowFocus()) {
                    focusLatch.countDown()
                } else {
                    lateinit var listener: ViewTreeObserver.OnWindowFocusChangeListener
                    listener = ViewTreeObserver.OnWindowFocusChangeListener { focused ->
                        if (focused) {
                            decor.viewTreeObserver.removeOnWindowFocusChangeListener(listener)
                            focusLatch.countDown()
                        }
                    }
                    decor.viewTreeObserver.addOnWindowFocusChangeListener(listener)
                }
            }
            assertTrue("staging: foreground settings window never focused", focusLatch.await(5, TimeUnit.SECONDS))
            scenario.onActivity { activity -> block(activity.getSystemService(ClipboardManager::class.java)!!) }
        }
    }

    /** Wall-clock milliseconds now; log lines at or after it belong to this row. */
    private fun logStamp(): Long = System.currentTimeMillis()

    /**
     * The paste service's own lines since [stamp] as (epoch ms, line), from this process only: the service runs in the
     * app's process, the one this test runs in. `-v epoch` prints `<seconds>.<millis> <pid> <tid> <level> <tag>: ...`.
     */
    private fun pasteLines(stamp: Long): List<Pair<Long, String>> {
        val pid = Process.myPid().toString()
        return shell("logcat -d -v epoch -t 3000 PasteService:V *:S").lineSequence().mapNotNull { line ->
            val fields = line.trim().split(Regex("\\s+"), limit = 3)
            if (fields.size < 3 || fields[1] != pid) return@mapNotNull null
            val ms = fields[0].toBigDecimalOrNull()?.movePointRight(3)?.toLong() ?: return@mapNotNull null
            if (ms < stamp) null else ms to line
        }.toList()
    }

    /** [pasteLines] as text, for failure messages (`Pin refocus`, `No editor pinned`, `Insertion completed`, ...). */
    private fun pasteLog(stamp: Long): String = pasteLines(stamp).joinToString("\n") { it.second }

    private fun restoreSecure(key: String, value: String) {
        if (value == "null" || value.isEmpty()) shell("settings delete secure $key") else shell("settings put secure $key $value")
        val expected = if (value.isEmpty()) "null" else value
        val now = shell("settings get secure $key").trim()
        check(now == expected) { "$key reads '$now', expected '$expected'" }
    }

    private fun shell(command: String): String {
        val descriptor = instrumentation
            .getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
            .executeShellCommand(command)
        return FileInputStream(descriptor.fileDescriptor).bufferedReader().use { it.readText() }
            .also { descriptor.close() }
    }

    private companion object {
        const val TEST_PACKAGE = "com.envi.wispr.test"
        const val SERVICE = "com.envi.wispr/com.envi.wispr.paste.PasteAccessibilityService"
        /** The product's wait (`EditorTargetTracker.REFOCUS_WAIT_MS`, private there). */
        const val REFOCUS_WAIT_MS = 1_500L
        /** Two event batches, well inside the parked proof's 250 ms window. */
        const val BLINK_SETTLE_MS = 120L
        /** How late the rig's focus return may land and still be the row's 70 or 650 ms; 650 + this stays inside the wait. */
        const val RETURN_TOLERANCE_MS = 250L
        /** The negative row's return to the original editor, after the pin: past the other editor's event, inside the wait. */
        const val ORIGINAL_BACK_MS = 500L
        val POLICY = ClipboardInsertionPolicy(smartInsertion = false, autoCopyToClipboard = false, restoreClipboardAfterPaste = true)
    }
}
