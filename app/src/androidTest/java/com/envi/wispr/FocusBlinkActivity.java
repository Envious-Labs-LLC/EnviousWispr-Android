package com.envi.wispr;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Insets;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.inputmethod.InputMethodManager;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.TextView;


/**
 * #589 rig: a chat-like page whose message editor drops input focus for a moment, the way Telegram's does when a take
 * starts through the trampoline. JAVA ON PURPOSE, like {@link PasteTargetActivity}: this process has no Kotlin stdlib.
 *
 * Views, top to bottom: the message editor (the take's target), a focusable read-only "chat view" (where Telegram parks
 * focus), and with {@link #EXTRA_OTHER_EDITOR} a second editor (for the negative row). The column is padded by the
 * system bars' insets: at targetSdk 36 the window draws edge to edge, and an editor under the status bar may never be
 * seen by the paste service.
 *
 * Protocol (all ORDERED broadcasts to this package, each answered with result code 1 only when the state it asks for
 * holds, 0 otherwise):
 * <ul>
 *   <li>{@link #ACTION_BLINK} with {@link #EXTRA_VARIANT}: {@link #VARIANT_NONE} clears focus so NOTHING in the window
 *   holds input focus (descendants blocked, so the framework cannot hand focus straight back to the editor);
 *   {@link #VARIANT_PARKED} moves focus to the chat view. The window keeps window focus in both.</li>
 *   <li>{@link #ACTION_RETURN} with {@link #EXTRA_AT_UPTIME} and {@link #EXTRA_DESTINATION}: at that uptime, focus goes
 *   to the message editor ({@link #DEST_TARGET}) or to the other editor ({@link #DEST_OTHER}); answered at once. When
 *   it has landed the rig sends {@link #ACTION_FOCUS_ARRIVED} to the notify package.</li>
 * </ul>
 * {@link #ACTION_READ} answers with the editors' live text ({@link #EXTRA_TARGET_TEXT}, {@link #EXTRA_OTHER_TEXT}, absent without that editor) and
 * the run's token, read on main from the views themselves.
 */
public final class FocusBlinkActivity extends Activity {

    public static final String EXTRA_RIG_TOKEN = "rig_token";
    public static final String EXTRA_NOTIFY_PACKAGE = "notify_package";
    public static final String EXTRA_OTHER_EDITOR = "other_editor";

    public static final String ACTION_READY = "com.envi.wispr.test.BLINK_READY";
    public static final String ACTION_BLINK = "com.envi.wispr.test.BLINK";
    public static final String ACTION_RETURN = "com.envi.wispr.test.BLINK_RETURN";
    public static final String ACTION_FOCUS_ARRIVED = "com.envi.wispr.test.BLINK_FOCUS_ARRIVED";
    public static final String ACTION_FINISH = "com.envi.wispr.test.BLINK_FINISH";
    public static final String ACTION_READ = "com.envi.wispr.test.BLINK_READ";
    public static final String EXTRA_TARGET_TEXT = "target_text";
    public static final String EXTRA_OTHER_TEXT = "other_text";
    /** {@link #ACTION_RETURN}: the {@code SystemClock.uptimeMillis()} at which focus returns (one clock for every process). */
    public static final String EXTRA_AT_UPTIME = "at_uptime";
    /** {@link #ACTION_FOCUS_ARRIVED}: the uptime at which the destination editor actually held focus. */
    public static final String EXTRA_ARRIVED_UPTIME = "arrived_uptime";

    public static final String EXTRA_VARIANT = "variant";
    public static final String VARIANT_NONE = "none";
    public static final String VARIANT_PARKED = "parked";
    public static final String EXTRA_DESTINATION = "destination";
    public static final String DEST_TARGET = "target";
    public static final String DEST_OTHER = "other";

    private static final String TAG = "FocusBlink";

    private LinearLayout column;
    private EditText target;
    private TextView chat;
    private EditText other;
    private String notifyPackage;
    private String token;
    private boolean readySent;
    private BroadcastReceiver receiver;
    /** The focus-return timers, cancelled at teardown so none fires into a finishing page. */
    private final Handler timers = new Handler(Looper.getMainLooper());

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        Intent intent = getIntent();
        token = intent.getStringExtra(EXTRA_RIG_TOKEN);
        notifyPackage = intent.getStringExtra(EXTRA_NOTIFY_PACKAGE);
        boolean withOther = intent.getBooleanExtra(EXTRA_OTHER_EDITOR, false);

        column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        column.setOnApplyWindowInsetsListener((view, insets) -> {
            Insets bars = insets.getInsets(WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            view.setPadding(bars.left, bars.top, bars.right, bars.bottom);
            return insets;
        });

        target = editor("Message");
        chat = new TextView(this);
        chat.setText("Chat view");
        chat.setTextSize(18f);
        chat.setPadding(48, 48, 48, 48);
        chat.setFocusable(true);
        chat.setFocusableInTouchMode(true);
        column.addView(target, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        column.addView(chat, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        if (withOther) {
            other = editor("Another editor, never the target");
            column.addView(other, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
        }
        setContentView(column);

        receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context context, Intent received) {
                String action = received.getAction();
                if (ACTION_BLINK.equals(action)) {
                    setResultCode(blink(received.getStringExtra(EXTRA_VARIANT)) ? 1 : 0);
                } else if (ACTION_RETURN.equals(action)) {
                    setResultCode(scheduleReturn(received.getLongExtra(EXTRA_AT_UPTIME, -1L),
                            received.getStringExtra(EXTRA_DESTINATION)) ? 1 : 0);
                } else if (ACTION_READ.equals(action)) {
                    Bundle texts = new Bundle();
                    texts.putString(EXTRA_RIG_TOKEN, token);
                    texts.putString(EXTRA_TARGET_TEXT, target.getText().toString());
                    if (other != null) texts.putString(EXTRA_OTHER_TEXT, other.getText().toString());
                    setResultExtras(texts);
                    setResultCode(1);
                } else if (ACTION_FINISH.equals(action)) {
                    timers.removeCallbacksAndMessages(null);
                    finish();
                    setResultCode(isFinishing() ? 1 : 0);
                }
            }
        };
        IntentFilter filter = new IntentFilter();
        filter.addAction(ACTION_BLINK);
        filter.addAction(ACTION_RETURN);
        filter.addAction(ACTION_FINISH);
        filter.addAction(ACTION_READ);
        registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);

        target.requestFocus();
        target.postDelayed(() -> {
            getSystemService(InputMethodManager.class).showSoftInput(target, InputMethodManager.SHOW_IMPLICIT);
            maybeReady();
        }, 250);
    }

    @Override
    public void onWindowFocusChanged(boolean hasFocus) {
        super.onWindowFocusChanged(hasFocus);
        if (hasFocus) maybeReady();
    }

    private void maybeReady() {
        if (readySent || notifyPackage == null || !target.hasFocus() || !hasWindowFocus()) return;
        readySent = true;
        sendBroadcast(new Intent(ACTION_READY).setPackage(notifyPackage).putExtra(EXTRA_RIG_TOKEN, token));
    }

    /** The blink, on main. True only when the editor lost focus, the window kept it, and the variant's state holds. */
    private boolean blink(String variant) {
        if (VARIANT_PARKED.equals(variant)) {
            chat.requestFocus();
            boolean ok = getCurrentFocus() == chat && !target.hasFocus() && hasWindowFocus();
            android.util.Log.i(TAG, "blink variant=parked ok=" + ok);
            return ok;
        }
        if (VARIANT_NONE.equals(variant)) {
            column.setDescendantFocusability(ViewGroup.FOCUS_BLOCK_DESCENDANTS);
            target.clearFocus();
            View focused = getCurrentFocus();
            boolean ok = focused == null && !target.hasFocus() && hasWindowFocus();
            android.util.Log.i(TAG, "blink variant=none ok=" + ok);
            return ok;
        }
        return false;
    }

    private boolean scheduleReturn(final long atUptime, String destination) {
        final EditText dest = DEST_TARGET.equals(destination) ? target : DEST_OTHER.equals(destination) ? other : null;
        if (dest == null || atUptime < 0) return false;
        timers.postDelayed(() -> {
            column.setDescendantFocusability(ViewGroup.FOCUS_AFTER_DESCENDANTS);
            dest.requestFocus();
            // Arrival is the moment the requested editor is the window's focus and the window still holds focus; the
            // keyboard request after it does not count against the row's deadline.
            boolean focused = getCurrentFocus() == dest && hasWindowFocus();
            long arrivedAt = SystemClock.uptimeMillis();
            getSystemService(InputMethodManager.class).showSoftInput(dest, InputMethodManager.SHOW_IMPLICIT);
            android.util.Log.i(TAG, "focus returned dest=" + destination + " focused=" + focused
                    + " lateByMs=" + (arrivedAt - atUptime));
            if (notifyPackage != null) {
                sendBroadcast(new Intent(ACTION_FOCUS_ARRIVED).setPackage(notifyPackage)
                        .putExtra(EXTRA_RIG_TOKEN, token)
                        .putExtra(EXTRA_ARRIVED_UPTIME, arrivedAt)
                        .putExtra(EXTRA_DESTINATION, focused ? destination : "failed"));
            }
        }, Math.max(0L, atUptime - SystemClock.uptimeMillis()));
        return true;
    }

    private EditText editor(String hintText) {
        EditText view = new EditText(this);
        view.setHint(hintText);
        view.setTextSize(18f);
        view.setSingleLine(false);
        view.setGravity(Gravity.TOP);
        view.setPadding(48, 48, 48, 48);
        return view;
    }

    @Override
    protected void onDestroy() {
        timers.removeCallbacksAndMessages(null);
        if (receiver != null) {
            try {
                unregisterReceiver(receiver);
            } catch (IllegalArgumentException ignored) {
                // already unregistered
            }
            receiver = null;
        }
        super.onDestroy();
    }
}
