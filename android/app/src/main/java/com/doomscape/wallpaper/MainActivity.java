package com.doomscape.wallpaper;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ComponentName;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.text.Editable;
import android.text.InputFilter;
import android.text.InputType;
import android.text.SpannableString;
import android.text.Spanned;
import android.text.TextWatcher;
import android.text.method.LinkMovementMethod;
import android.text.style.URLSpan;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.Button;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ProgressBar;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.lang.ref.WeakReference;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Settings screen: prepare the game data, choose how the game fills the
 * screen, set the presentation rate, and apply the wallpaper.
 */
public class MainActivity extends Activity {
    private static final String TAG = "DoomScape";
    private static final int REQUEST_IWAD_DOCUMENT = 0x5741;
    private static final String DIAGNOSTICS_CONTENT =
            "Diagnostics may include your device model, game file names, paths and hashes, "
                    + "app settings, logs, and crash details. Review them before sharing.";
    private static final Handler WAD_UI = new Handler(Looper.getMainLooper());
    private static final ExecutorService WAD_IMPORT_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread t = new Thread(r, "doom-iwad-import");
                t.setDaemon(true);
                return t;
            });
    private static final ExecutorService DIAGNOSTICS_WORKER =
            Executors.newSingleThreadExecutor(task -> {
                Thread thread = new Thread(task, "DoomScapeDiagnostics");
                thread.setDaemon(true);
                return thread;
            });
    private static final Object WAD_STATE_LOCK = new Object();
    private static volatile WeakReference<MainActivity> wadActiveActivity =
            new WeakReference<>(null);
    private static String wadPendingSelectionId;
    private static String wadPendingSelectionName;
    private static volatile boolean wadRestartAuthorized = false;
    /** Process-local operation state survives Activity recreation during I/O. */
    private static volatile boolean wadOperationInProgress = false;
    private static volatile String wadOperationMessage = "";
    private static volatile String wadOperationStatus = "";
    private static volatile WadUiSnapshot wadUiSnapshot;
    private static volatile boolean wadSnapshotLoading = false;
    private static volatile boolean wadListDialogPending = false;
    private static boolean wadSnapshotRefreshAgain = false;
    private static boolean wadSnapshotRefreshMaps = false;

    private static final class WadUiSnapshot {
        final String selectedId;
        final String selectedName;
        final String selectedError;
        final WadLibrary.Selection selection;
        final List<WadLibrary.Entry> games;

        WadUiSnapshot(String selectedId, String selectedName, String selectedError,
                      WadLibrary.Selection selection, List<WadLibrary.Entry> games) {
            this.selectedId = selectedId;
            this.selectedName = selectedName;
            this.selectedError = selectedError;
            this.selection = selection;
            this.games = Collections.unmodifiableList(new ArrayList<>(games));
        }
    }

    private static final int BG = 0xFF121212;
    private static final int CARD = 0xFF1E1E1E;
    /** Buttons and other filled surfaces. White on this is 5.1:1. */
    private static final int ACCENT = 0xFFB71C1C;
    /*
     * Section headings are a DIFFERENT colour from the buttons, and lighter.
     *
     * They used to share ACCENT, which is 2.54:1 against the card — below the
     * 4.5:1 WCAG AA needs for text this size, and well below it for anyone with
     * reduced contrast sensitivity. A heading is the one piece of text a reader
     * scans by, so it is the worst place in the screen to be the least legible.
     *
     * This is 7.75:1. It keeps the red family, so the screen still looks like
     * itself, and it is measurably readable.
     */
    private static final int HEADING = 0xFFEF9A9A;
    private static final int TEXT = 0xFFEDEDED;
    private static final int MUTED = 0xFF9E9E9E;

    /**
     * Marks a view as an accessibility heading.
     *
     * The settings screen is built in code, so nothing in it is a heading by
     * construction: a screen reader saw one flat list of a hundred controls with
     * no way to jump between sections. Android's own heading API is the fix, and
     * it is also what "navigate by headings" in TalkBack reads.
     *
     * GUARDED AT API 28, which is where setHeading was added. The app's minSdk is
     * 21, and an unguarded call would throw NoSuchMethodError the moment the
     * settings screen opened on API 21-27 — which is the same defect as the tile's
     * unguarded setSubtitle, found the same way: by reading the platform's own
     * api-versions.xml instead of assuming. The heading is a progressive
     * enhancement; the text and its contrast are not, and neither is guarded.
     */
    private static void markHeading(View v) {
        if (Build.VERSION.SDK_INT < 28) return;
        v.setAccessibilityDelegate(new View.AccessibilityDelegate() {
            @Override
            public void onInitializeAccessibilityNodeInfo(View host,
                                                          android.view.accessibility.AccessibilityNodeInfo info) {
                super.onInitializeAccessibilityNodeInfo(host, info);
                info.setHeading(true);
            }
        });
    }

    private TextView status;
    private TextView engineRates;
    private TextView fpsValue;
    private TextView statsBody;
    private TextView gameDataSummary;
    private TextView gameDataNotice;
    private Button importIwadButton;
    private Button selectImportedIwadButton;
    private boolean wadConfirmDialogShowing = false;

    /** Diagnostics card: the log summary line. */
    private TextView diagSummary;
    /** Shown only when the engine thread has ended. See engineSummary(). */
    private LinearLayout engineExitRow;
    private TextView engineExitText;
    /** Diagnostics card: the crash notice, hidden when there is nothing to say. */
    private LinearLayout crashCard;
    private TextView crashText;

    /**
     * Radio ids for the log-level picker.
     *
     * RadioGroup needs non-zero ids, and they must not collide with the ids the
     * other radio groups in this screen generate, so they start well clear of
     * the small numbers those use.
     */
    private static final int LEVEL_ID_BASE = 9100;
    private int fps = Settings.DEFAULT_FPS;

    private boolean trackingGameSpeed;
    private TextView renderDetailFeedback;
    private TextView gameSpeedFeedback;
    private TextView activeBotGoal;
    private TextView botGoalFeedback;
    private TextView campaignSettingFeedback;
    private TextView difficultyFeedback;
    private TextView checkpointDifficulty;
    private Button liveCheckpointChoice;
    private TextView liveNudgeFeedback;
    private TextView campaignNudgeFeedback;
    private TextView levelActionFeedback;
    private final Runnable gameSettingListener = this::refreshGameSettingFeedback;

    private static final long NUDGE_POLL_INTERVAL_MS = 500L;
    private static final long NUDGE_RESUME_TIMEOUT_MS = 60_000L;
    private static final int NUDGE_PROGRESS_TICS = 4 * 35;
    private int nudgeGeneration = 0;
    private static final long LEVEL_START_POLL_INTERVAL_MS = 500L;
    private static final long LEVEL_START_CONFIRM_TIMEOUT_MS = 30_000L;
    private int levelStartGeneration = 0;
    private Settings.LevelRequest observedLevelRequest;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DoomEngine.init(this);

        fps = Settings.getTargetFps(this);

        scroll = new ScrollView(this);
        scroll.setBackgroundColor(BG);
        // Let content scroll under the system bars while still keeping the
        // last control reachable above them.
        scroll.setClipToPadding(false);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        final int pad = dp(20);
        final int padTop = dp(32);
        final int padBottom = dp(48);
        root.setPadding(pad, padTop, pad, padBottom);
        scroll.addView(root, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        // Reserve space for the navigation bar (and any display cutout). Without
        // this the "Set as wallpaper" button sits underneath the nav bar and
        // cannot be tapped at its centre - the button is drawn, but the taps
        // land on the system gesture area. This uses the platform insets API
        // rather than AndroidX, because this project has no dependency
        // resolution in its hand-rolled javac/aapt2 build.
        // Apply to the ScrollView's own padding as well as the content's, and
        // request insets so they are delivered even if the decor consumed them.
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = insets.getSystemWindowInsetBottom();
            int top = insets.getSystemWindowInsetTop();
            // Floor the reserve: some configurations report zero insets, and
            // the controls must still clear the gesture area.
            int resolvedBottom = Math.max(bottom, dp(96));
            int resolvedTop = Math.max(top, 0);
            // Padding on the ScrollView itself (with clipToPadding=false) keeps
            // the scrollable content clear of the bars while still allowing it
            // to draw underneath them.
            v.setPadding(0, 0, 0, resolvedBottom);
            root.setPadding(pad + insets.getSystemWindowInsetLeft(), padTop + resolvedTop,
                    pad + insets.getSystemWindowInsetRight(), padBottom);
            return insets;
        });

        // Make sure an inset pass actually happens on API 20+.
        scroll.requestApplyInsets();

        // Title
        TextView title = new TextView(this);
        title.setText("DoomScape");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 30);
        title.setTextColor(TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Rook plays on your home screen");
        /*
         * Five taps opens the header inspector. This is the reflex that solved
         * the red/blue swap — reading the frame file's raw bytes — made into a
         * product surface, so the next question of that kind does not need a
         * rebuild and a logcat scrape.
         */
        subtitle.setOnClickListener(new View.OnClickListener() {
            private int taps = 0;
            private long firstTapMs = 0;

            @Override
            public void onClick(View v) {
                long now = android.os.SystemClock.elapsedRealtime();
                if (now - firstTapMs > 3000L) { taps = 0; firstTapMs = now; }
                if (++taps >= 5) {
                    taps = 0;
                    showHeaderInspector();
                }
            }
        });
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setTextColor(MUTED);
        subtitle.setPadding(0, dp(4), 0, dp(20));
        root.addView(subtitle);

        /*
         * A live status card, above everything else.
         *
         * The status line below is overwritten by every control and by the
         * engine-state poll. This card is the one place that always answers
         * "where is the bot right now?" — the question a user opens the app to
         * ask — instead of making them go to the home screen to find out.
         */
        /*
         * Set up first, and at the top.
         *
         * The two things this product needs from a new user — game data on disk
         * and the wallpaper applied — were a "Prepare game data" button in the
         * middle of the page and a "Set as wallpaper" button at the very bottom,
         * below thirty-six map radio buttons and a licence card. A first run that
         * has to be found is a first run that does not happen.
         *
         * The card carries one primary action that is always the next thing to
         * do, so there is no state in which the obvious button is the wrong one,
         * and the help line says what that next thing is.
         */
        setupCard = card(root);
        setupCard.addView(sectionLabel("Set up DoomScape"));

        setupStatus = new TextView(this);
        setupStatus.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        setupStatus.setTextColor(TEXT);
        setupStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        setupCard.addView(setupStatus);

        setupHelp = new TextView(this);
        setupHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        setupHelp.setTextColor(MUTED);
        setupHelp.setLinkTextColor(HEADING);
        setupHelp.setPadding(0, dp(4), 0, 0);
        setupCard.addView(setupHelp);

        /*
         * Real progress, not a spinner.
         *
         * Only the engine resources come from the application. The selected
         * IWAD is imported separately through the local document picker.
         */
        setupProgress = new ProgressBar(this, null,
                android.R.attr.progressBarStyleHorizontal);
        setupProgress.setMax(1000);
        setupProgress.setVisibility(View.GONE);
        LinearLayout.LayoutParams plp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        plp.topMargin = dp(8);
        setupProgress.setLayoutParams(plp);
        setupCard.addView(setupProgress);

        setupProgressText = new TextView(this);
        setupProgressText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        setupProgressText.setTextColor(TEXT);
        setupProgressText.setPadding(0, dp(4), 0, 0);
        setupProgressText.setVisibility(View.GONE);
        setupCard.addView(setupProgressText);

        setupButton = actionButton("Set up DoomScape");
        setupButton.setOnClickListener(v -> applyWallpaper());
        setupCard.addView(setupButton);

        Button editWallpaper = actionButton("Edit wallpaper");
        editWallpaper.setOnClickListener(v -> startActivity(
                new Intent(MainActivity.this, WallpaperEditorActivity.class)));
        LinearLayout.LayoutParams editWallpaperParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        editWallpaperParams.topMargin = dp(6);
        setupCard.addView(editWallpaper, editWallpaperParams);

        addGameDataCard(root);

        /*
         * A crash notice belongs at the top, not inside Diagnostics.
         *
         * It was the first row of the diagnostics card — near the bottom of a
         * screen that is already a hundred controls long — so the one message
         * that says "this app stopped unexpectedly, here is why" was the one a
         * user had to go looking for. The roadmap asks for it near the top for
         * exactly that reason.
         */
        crashCard = card(root);
        crashCard.setVisibility(View.GONE);

        crashText = new TextView(this);
        crashText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        crashText.setTextColor(0xFFFFB74D);
        crashCard.addView(crashText);

        /*
         * Two buttons on one row, not two rows of buttons.
         *
         * A notice card is not the place to spend a screenful: stacked, these two
         * pushed the advanced-settings toggle past the end of the scrollable
         * content, where it could not be reached at all. The notice is important;
         * its layout is not.
         */
        LinearLayout crashActions = new LinearLayout(this);
        crashActions.setOrientation(LinearLayout.HORIZONTAL);
        crashActions.setPadding(0, dp(4), 0, 0);

        Button viewCrash = actionButton("View crash report");
        viewCrash.setOnClickListener(v -> showCrashReport());
        LinearLayout.LayoutParams vlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        vlp.rightMargin = dp(4);
        viewCrash.setLayoutParams(vlp);
        crashActions.addView(viewCrash);

        Button dismissCrash = actionButton("Dismiss");
        dismissCrash.setOnClickListener(v -> {
            CrashRecorder.acknowledge(MainActivity.this);
            refreshDiagSummary();
            feedback("Crash notice dismissed. The report stays in diagnostics.");
        });
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        dlp.leftMargin = dp(4);
        dismissCrash.setLayoutParams(dlp);
        crashActions.addView(dismissCrash);

        crashCard.addView(crashActions);

        LinearLayout liveCard = card(root);
        liveCard.addView(sectionLabel("Right now"));

        liveNow = new TextView(this);
        liveNow.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        liveNow.setTextColor(TEXT);
        liveCard.addView(liveNow);

        liveDetail = new TextView(this);
        liveDetail.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        liveDetail.setTextColor(MUTED);
        liveDetail.setPadding(0, dp(4), 0, 0);
        liveCard.addView(liveDetail);

        checkpointDifficulty = addSettingFeedback(liveCard);
        liveCheckpointChoice = actionButton("Review checkpoint difficulty");
        liveCheckpointChoice.setVisibility(View.GONE);
        liveCheckpointChoice.setOnClickListener(v -> chooseCheckpointDifficulty());
        liveCard.addView(liveCheckpointChoice);

        /*
         * The fix, next to the warning that needs it.
         *
         * The card already said "probably stuck; try Nudge the bot below" — and
         * "below" meant past the map list, the difficulty radios and the whole
         * campaign card, several screens down. A warning that names a remedy the
         * reader has to go and find is a warning that gets ignored. This button
         * appears with the warning and does the same thing the one below does.
         */
        liveNudge = actionButton("Nudge the bot now");
        liveNudge.setVisibility(View.GONE);
        liveNudge.setOnClickListener(v -> nudgeBot());
        liveCard.addView(liveNudge);
        liveNudgeFeedback = addSettingFeedback(liveCard);

        Button startAtLevel = actionButton("Choose a level to start now");
        startAtLevel.setOnClickListener(v -> revealCampaignPicker());
        liveCard.addView(startAtLevel);

        /*
         * What happened while you were away.
         *
         * The feed is drawn on the wallpaper, and the engine is suspended the
         * moment this screen comes to the front — so the feed is empty at
         * exactly the moment a user wants to know what the bot did. The events
         * are persisted to a small ring, and this card is the reader.
         *
         * It was a writer with no reader: the ring existed, the wallpaper seeded
         * its own feed from it, and nothing ever showed it to a person. Item 44
         * is that half.
         */
        LinearLayout feedCard = card(root);
        feedCard.addView(sectionLabel("While you were away"));

        feedBody = new TextView(this);
        feedBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        feedBody.setTextColor(TEXT);
        feedCard.addView(feedBody);

        feedNote = new TextView(this);
        feedNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
        feedNote.setTextColor(MUTED);
        feedNote.setPadding(0, dp(4), 0, 0);
        feedCard.addView(feedNote);

        // Status card
        LinearLayout statusCard = card(root);
        status = new TextView(this);
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        status.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        status.setTextColor(TEXT);
        statusCard.addView(status);

        engineRates = new TextView(this);
        engineRates.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        engineRates.setTextColor(MUTED);
        engineRates.setVisibility(View.GONE);
        statusCard.addView(engineRates);

        /*
         * Action feedback, deliberately its own line.
         *
         * Every control used to report into the status line above, and the
         * engine-state poll rewrites that line on resume and twice more a few
         * seconds later. So "Level restarted", "Bot re-planned and is making
         * progress" and "Lifetime stats cleared" were each visible for at most a
         * few seconds and could be replaced before the user looked — while the
         * line that replaced them was not about the action at all.
         *
         * A persistent engine state and a transient answer to a tap are
         * different kinds of message. Giving them a line each is what makes
         * "the action was accepted" distinguishable from "the engine is
         * running", which is what the v1.9.0 nudge work was about.
         */
        actionFeedback = new TextView(this);
        actionFeedback.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        actionFeedback.setTextColor(TEXT);
        actionFeedback.setPadding(0, dp(6), 0, 0);
        actionFeedback.setVisibility(View.GONE);
        statusCard.addView(actionFeedback);

        /*
         * The fault breaker's reset, where the message about it is.
         *
         * The status line already said "Restarts paused after 3 faults this hour;
         * tap Reset to try again" — and the only Reset was a neutral button
         * inside the frame-header inspector, which opens by tapping the subtitle
         * five times. A message that names a control the reader cannot find is
         * worse than no message: it tells them the app is broken AND that they
         * are holding it wrong.
         *
         * Shown only when there is something to reset, for the same reason the
         * nudge button is: a control that is always present is a control nobody
         * reads.
         */
        resetFaults = actionButton("Reset the fault counter");
        resetFaults.setVisibility(View.GONE);
        resetFaults.setOnClickListener(v -> {
            EngineHealth.clearFaults(MainActivity.this);
            feedback("Fault counter cleared. DoomScape will try to restart the "
                    + "engine again.");
            refreshEngineStatus();
            refreshDiagSummary();
        });
        statusCard.addView(resetFaults);

        /*
         * Everything from here down is optional, and starts folded away.
         *
         * The screen had one flat list of cards: setup, live state, display,
         * frame rate, overlays, render detail, game speed, campaign, stats,
         * diagnostics and licences, in that order, with nothing to say which of
         * them a first run needs. A user who has just set the wallpaper has to
         * scroll past a hundred controls to find out whether there is anything
         * else to do — and the answer is no.
         *
         * The divider records the index where the optional cards begin, so the
         * toggle can hide exactly those and nothing above them. Recording an
         * index rather than wrapping them in a container keeps every card's
         * existing construction unchanged, which is the smaller change.
         */
        advancedToggle = actionButton("Show advanced settings");
        // Placed immediately after the status card, before any card that can grow
        // a button. The status card itself is the last thing above it, and it
        // gains controls (the fault reset) as the product does; each addition
        // used to push this control further down until it left the scrollable
        // content entirely. Putting it first means the only thing above it is the
        // one card whose length is bounded.
        advancedToggle.setOnClickListener(v -> setAdvancedVisible(!advancedVisible));
        root.addView(advancedToggle);

        /*
         * One line, not two.
         *
         * An earlier revision had a paragraph above the button and a different
         * paragraph below it when expanded, which pushed the button off the first
         * screen — the opposite of the point. The line below the button says what
         * the defaults are, in both states, and nothing above it competes for the
         * space.
         */
        advancedDivider = new TextView(this);
        advancedDivider.setText("The defaults are fine. Nothing here needs "
                + "changing for DoomScape to work.");
        advancedDivider.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        advancedDivider.setTextColor(MUTED);
        advancedDivider.setPadding(0, dp(6), 0, dp(4));
        root.addView(advancedDivider);

        // Display mode card
        LinearLayout displayCard = optionalCard(root);
        displayCard.addView(sectionLabel("Full Screen display"));

        TextView displayHelp = new TextView(this);
        displayHelp.setText("Fill covers the wallpaper and crops the game to fit. "
                + "Fit shows the whole game view with black bars. Room and photo scenes "
                + "use their screen openings.");
        displayHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        displayHelp.setTextColor(MUTED);
        displayHelp.setPadding(0, 0, 0, dp(8));
        displayCard.addView(displayHelp);

        RadioGroup group = new RadioGroup(this);
        group.setOrientation(RadioGroup.VERTICAL);

        RadioButton fill = radio("Fill screen");
        fill.setId(View.generateViewId());
        group.addView(fill);

        RadioButton fit = radio("Fit (whole view)");
        fit.setId(View.generateViewId());
        group.addView(fit);

        int savedMode = Settings.getDisplayMode(this);
        group.check(savedMode == Settings.DISPLAY_FIT ? fit.getId() : fill.getId());
        group.setOnCheckedChangeListener((g, checkedId) -> {
            Settings.setDisplayMode(this,
                    checkedId == fit.getId() ? Settings.DISPLAY_FIT : Settings.DISPLAY_FILL);
            feedback("Full Screen display set to "
                    + (checkedId == fit.getId() ? "Fit" : "Fill") + ".");
        });
        displayCard.addView(group);

        // Frame rate card
        LinearLayout fpsCard = optionalCard(root);
        fpsCard.addView(sectionLabel("Frame rate"));

        TextView fpsHelp = new TextView(this);
        fpsHelp.setText("Set the maximum wallpaper frame rate. Display refresh, Battery Saver "
                + "and heat can lower it. Game speed stays the same.");
        fpsHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        fpsHelp.setTextColor(MUTED);
        fpsHelp.setPadding(0, 0, 0, dp(8));
        fpsCard.addView(fpsHelp);

        fpsValue = new TextView(this);
        refreshFpsSetting();
        fpsValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        fpsValue.setTextColor(TEXT);
        fpsValue.setTypeface(Typeface.DEFAULT_BOLD);
        fpsCard.addView(fpsValue);

        final int minFps = Settings.MIN_FPS;
        final int maxFps = Settings.MAX_FPS;
        SeekBar seek = new SeekBar(this);
        /*
         * A SeekBar announces its percentage and nothing else. Without a
         * description a screen reader says "50 percent, slider" and the user has
         * no idea which of the two sliders on this screen they are on.
         */
        seek.setContentDescription("Requested wallpaper frame rate");
        seek.setMax(maxFps - minFps);
        seek.setProgress(Math.max(0, Math.min(maxFps - minFps, fps - minFps)));
        final boolean[] fpsTrackingTouch = { false };
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                fps = minFps + progress;
                refreshFpsSetting();
                if (fromUser) {
                    // onStopTrackingTouch is not sent for keyboard or
                    // accessibility adjustments. Persist every actual user
                    // change here so all input methods have the same effect.
                    Settings.setTargetFps(MainActivity.this, fps);
                    if (!fpsTrackingTouch[0]) {
                        feedback("Requested wallpaper cap set to " + fps + " FPS.");
                    }
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                fpsTrackingTouch[0] = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                fpsTrackingTouch[0] = false;
                feedback("Requested wallpaper cap set to " + fps + " FPS.");
            }
        });
        fpsCard.addView(seek);

        // HUD card
        LinearLayout hudCard = optionalCard(root);
        hudCard.addView(sectionLabel("Overlay"));

        android.widget.CheckBox hudBox = new android.widget.CheckBox(this);
        hudBox.setText("Show game status");
        hudBox.setTextColor(TEXT);
        hudBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        hudBox.setChecked(Settings.isHudEnabled(this));
        hudBox.setOnCheckedChangeListener((b, checked) -> {
            Settings.setHudEnabled(MainActivity.this, checked);
            feedback(checked ? "Status overlay on." : "Status overlay off.");
        });
        hudCard.addView(hudBox);

        android.widget.CheckBox performanceBox = new android.widget.CheckBox(this);
        performanceBox.setText("Show performance overlay");
        performanceBox.setTextColor(TEXT);
        performanceBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        performanceBox.setChecked(Settings.isPerformanceOverlayEnabled(this));
        performanceBox.setOnCheckedChangeListener((button, checked) ->
                Settings.setPerformanceOverlayEnabled(this, checked));
        hudCard.addView(performanceBox);
        TextView performanceHelp = new TextView(this);
        performanceHelp.setText("Frame limits, measured game and view FPS, app CPU and RAM. "
                + "CPU 100% equals one core.");
        performanceHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        performanceHelp.setTextColor(MUTED);
        hudCard.addView(performanceHelp);

        /*
         * Where the feed sits.
         *
         * Two anchors rather than a draggable overlay: the feed is drawn into the
         * wallpaper's own canvas, so there is no view to drag, and a position the
         * user can only describe is a position the app has to guess. Two named
         * anchors that are both measured from the canvas cover the two cases that
         * actually occur — a launcher whose dock is tall, and one whose is not.
         */
        TextView feedPosLabel = new TextView(this);
        feedPosLabel.setText("Event feed position");
        feedPosLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        feedPosLabel.setTextColor(MUTED);
        feedPosLabel.setPadding(0, dp(10), 0, dp(4));
        hudCard.addView(feedPosLabel);

        RadioGroup feedPosGroup = new RadioGroup(this);
        feedPosGroup.setOrientation(RadioGroup.VERTICAL);
        RadioButton feedBottom = radio("Above the dock (default)");
        feedBottom.setId(View.generateViewId());
        RadioButton feedTop = radio("Top left, under the status bar");
        feedTop.setId(View.generateViewId());
        feedPosGroup.addView(feedBottom);
        feedPosGroup.addView(feedTop);
        feedPosGroup.check(Settings.getFeedPosition(this) == Settings.FEED_TOP_LEFT
                ? feedTop.getId() : feedBottom.getId());
        feedPosGroup.setOnCheckedChangeListener((g, checkedId) -> {
            int pos = checkedId == feedTop.getId()
                    ? Settings.FEED_TOP_LEFT : Settings.FEED_BOTTOM_RIGHT;
            Settings.setFeedPosition(MainActivity.this, pos);
            feedback(pos == Settings.FEED_TOP_LEFT
                    ? "Event feed moved to the top left."
                    : "Event feed moved above the dock.");
        });
        hudCard.addView(feedPosGroup);

        android.widget.CheckBox feedBox = new android.widget.CheckBox(this);
        feedBox.setText("Show event feed");
        feedBox.setTextColor(TEXT);
        feedBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        feedBox.setChecked(Settings.isFeedEnabled(this));
        feedBox.setOnCheckedChangeListener((b, checked) -> {
            Settings.setFeedEnabled(MainActivity.this, checked);
            feedback(checked ? "Event feed on." : "Event feed off.");
        });
        hudCard.addView(feedBox);

        TextView pauseHelp = new TextView(this);
        /*
         * The most likely complaint about a "live DOOM wallpaper" is "it never
         * progresses". That is the feature, not a bug: the engine pauses at zero
         * viewers and checkpoints, so it is not burning battery in a pocket. A
         * design that explains that only in a roadmap document loses the user.
         */
        pauseHelp.setText("The bot only advances while the wallpaper is on screen. "
                + "Switch apps and it pauses at a saved checkpoint; come back and it "
                + "resumes where it left off.");
        pauseHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        pauseHelp.setTextColor(MUTED);
        pauseHelp.setPadding(0, dp(8), 0, 0);
        hudCard.addView(pauseHelp);

        android.widget.CheckBox lockBox = new android.widget.CheckBox(this);
        lockBox.setText("Show overlays on the lock screen");
        lockBox.setTextColor(TEXT);
        lockBox.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        lockBox.setChecked(Settings.isLockScreenOverlayEnabled(this));
        lockBox.setOnCheckedChangeListener((b, checked) -> {
            Settings.setLockScreenOverlayEnabled(MainActivity.this, checked);
            feedback(checked
                    ? "Overlays shown on the lock screen."
                    : "Overlays hidden on the lock screen.");
        });
        hudCard.addView(lockBox);

        TextView hudHelp = new TextView(this);
        hudHelp.setText("A small strip showing map, health, armour and kills.");
        hudHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        hudHelp.setTextColor(MUTED);
        hudCard.addView(hudHelp);

        // Render resolution card
        LinearLayout resCard = optionalCard(root);
        resCard.addView(sectionLabel("Render detail"));

        TextView resHelp = new TextView(this);
        resHelp.setText("Lower is much cooler and uses less battery. 320\u00d7200 "
                + "is the original DOOM resolution. 640\u00d7480 is the sharpest. "
                + "Classic shapes keep the original 90-degree field of view.");
        resHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        resHelp.setTextColor(MUTED);
        resHelp.setPadding(0, 0, 0, dp(8));
        resCard.addView(resHelp);

        RadioGroup resGroup = new RadioGroup(this);
        resGroup.setOrientation(RadioGroup.VERTICAL);

        /*
         * Built from a table rather than three hand-wired buttons, because the
         * list now holds a fourth entry that is a different LOOK rather than a
         * quality step: 640x400 is one of the two shapes DOOM was authored for,
         * and the engine pins its field of view to 90 degrees instead of
         * widening it for a modern aspect.
         */
        final int[] RES_ORDER = {
                Settings.RES_320x200, Settings.RES_400x300,
                Settings.RES_640x480, Settings.RES_640x400
        };
        final String[] RES_NOTES = {
                "(fastest, period-correct)", "", "(sharpest)",
                "(classic demo look)"
        };
        final java.util.Map<Integer, Integer> resIds = new java.util.HashMap<>();
        int savedRes = Settings.getResolutionIndex(this);

        for (int i = 0; i < RES_ORDER.length; i++) {
            int index = RES_ORDER[i];
            String label = Settings.resolutionLabel(index);
            if (!RES_NOTES[i].isEmpty()) label += "  " + RES_NOTES[i];
            RadioButton rb = radio(label);
            rb.setId(View.generateViewId());
            resIds.put(rb.getId(), index);
            resGroup.addView(rb);
            if (index == savedRes) resGroup.check(rb.getId());
        }

        resGroup.setOnCheckedChangeListener((g, checkedId) -> {
            Integer index = resIds.get(checkedId);
            if (index == null) return;
            DoomGame.get().changeRenderDetail(index);
        });
        resCard.addView(resGroup);
        renderDetailFeedback = addSettingFeedback(resCard);

        // Game speed card
        LinearLayout speedCard = optionalCard(root);
        speedCard.addView(sectionLabel("Game speed"));

        TextView speedHelp = new TextView(this);
        speedHelp.setText("How fast the bot plays. Lower is calmer and cooler; "
                + "the game stays fully playable at every setting.");
        speedHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        speedHelp.setTextColor(MUTED);
        speedHelp.setPadding(0, 0, 0, dp(6));
        speedCard.addView(speedHelp);

        int savedSpeed = Settings.getBotSpeed(this);
        final TextView speedValue = new TextView(this);
        speedValue.setText(speedLabel(savedSpeed));
        speedValue.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        speedValue.setTextColor(TEXT);
        speedValue.setTypeface(Typeface.DEFAULT_BOLD);
        speedCard.addView(speedValue);

        SeekBar speedSeek = new SeekBar(this);
        speedSeek.setContentDescription("Game speed");
        speedSeek.setMax(15); // 25..100 in steps of 5
        speedSeek.setProgress((savedSpeed - 25) / 5);
        speedSeek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                int speed = 25 + progress * 5;
                speedValue.setText(speedLabel(speed));
                if (fromUser) {
                    DoomGame.get().changeGameSpeed(speed, trackingGameSpeed);
                }
            }

            @Override
            public void onStartTrackingTouch(SeekBar bar) {
                trackingGameSpeed = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar bar) {
                trackingGameSpeed = false;
                DoomGame.get().releaseGameSpeed();
            }
        });
        speedCard.addView(speedSeek);
        gameSpeedFeedback = addSettingFeedback(speedCard);

        LinearLayout goalCard = optionalCard(root);
        goalCard.addView(sectionLabel("Rook’s goal"));
        TextView goalHelp = new TextView(this);
        goalHelp.setText("Rook uses AutoDoom to play offline. Choose what Rook should prioritize.");
        goalHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        goalHelp.setTextColor(MUTED);
        goalCard.addView(goalHelp);
        activeBotGoal = addSettingFeedback(goalCard);

        Spinner goalSpinner = new Spinner(this, Spinner.MODE_DROPDOWN);
        goalSpinner.setContentDescription("Rook’s goal");
        goalSpinner.setAdapter(choiceSpinnerAdapter(
                java.util.Arrays.asList(Settings.BOT_GOAL_NAMES)));
        goalSpinner.setSelection(Settings.getBotGoal(this));
        goalSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (position != Settings.getBotGoal(MainActivity.this)) {
                    DoomGame.get().changeBotGoal(position);
                }
            }

            @Override
            public void onNothingSelected(AdapterView<?> parent) {}
        });
        goalCard.addView(goalSpinner);
        botGoalFeedback = addSettingFeedback(goalCard);

        // Campaign start card
        campaignCard = optionalCard(root);
        campaignCard.addView(sectionLabel("Campaign start"));

        TextView campaignHelp = new TextView(this);
        campaignHelp.setText("Choose where the next campaign in the selected game data "
                + "begins. The current run continues.");
        campaignHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        campaignHelp.setTextColor(MUTED);
        campaignHelp.setPadding(0, 0, 0, dp(8));
        campaignCard.addView(campaignHelp);

        campaignPicker = actionButton("Choose a level");
        campaignPicker.setEnabled(false);
        campaignPicker.setOnClickListener(v -> showCampaignLevelPicker());
        campaignCard.addView(campaignPicker);
        campaignSettingFeedback = addSettingFeedback(campaignCard);

        campaignMapNote = new TextView(this);
        campaignMapNote.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        campaignMapNote.setTextColor(MUTED);
        campaignMapNote.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        campaignMapNote.setPadding(0, dp(6), 0, 0);
        /*
         * Loading is a state, and it was invisible.
         *
         * The map list is queried from the engine over the socket, which means a
         * round trip that is instant when the wallpaper is running and never when
         * it is not. The card used to show nothing at all until the answer came
         * back, so "loading" and "no maps" and "the engine is not running" all
         * looked the same: an empty gap.
         */
        /*
         * A retry that re-runs the query rather than telling the user to restart
         * the app. The engine is reachable the moment the wallpaper draws, and
         * "try again" that means "come back later" is not a retry.
         */
        retryMaps = actionButton("Try loading the map list again");
        retryMaps.setVisibility(View.GONE);
        retryMaps.setOnClickListener(v -> requestWadUiSnapshotRefresh(true));

        campaignCard.addView(campaignMapNote);
        campaignCard.addView(retryMaps);

        /* A direct level start replaces the current run, so it is confirmed. */
        Button gotoLevel = actionButton("Start at the selected level");
        gotoLevel.setOnClickListener(v -> {
            if (selectedCampaignLabel == null || campaignMapsWadId == null) {
                feedback("Choose a supported level first.");
                return;
            }
            confirmLevelStart(campaignMapsWadId, selectedCampaignLabel);
        });
        campaignCard.addView(gotoLevel);

        TextView gotoHelp = new TextView(this);
        gotoHelp.setText("Starts the chosen level now and replaces the current run "
                + "and checkpoint after you confirm. It uses the selected difficulty.");
        gotoHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        gotoHelp.setTextColor(MUTED);
        gotoHelp.setPadding(0, 0, 0, dp(8));
        campaignCard.addView(gotoHelp);

        TextView skillLabel = new TextView(this);
        skillLabel.setText("Selected difficulty for new levels");
        skillLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        skillLabel.setTextColor(MUTED);
        skillLabel.setPadding(0, dp(12), 0, dp(4));
        campaignCard.addView(skillLabel);

        RadioGroup skillGroup = new RadioGroup(this);
        skillGroup.setOrientation(RadioGroup.VERTICAL);
        final java.util.Map<Integer, Integer> skillIds = new java.util.HashMap<>();
        for (int i = 0; i < Settings.SKILL_NAMES.length; i++) {
            RadioButton rb = radio(Settings.SKILL_NAMES[i]);
            rb.setId(View.generateViewId());
            skillIds.put(rb.getId(), i);
            skillGroup.addView(rb);
            if (i == Settings.getSkill(this)) skillGroup.check(rb.getId());
        }
        skillGroup.setOnCheckedChangeListener((g, checkedId) -> {
            Integer skill = skillIds.get(checkedId);
            if (skill == null) return;
            DoomGame.get().changeDifficulty(skill);
        });
        campaignCard.addView(skillGroup);

        android.widget.CheckBox adaptive = new android.widget.CheckBox(this);
        adaptive.setText("Adaptive difficulty");
        adaptive.setTextColor(TEXT);
        adaptive.setChecked(Settings.getAutoSkill(this));
        adaptive.setOnCheckedChangeListener((button, enabled) -> DoomGame.get().changeAutoSkill(enabled));
        campaignCard.addView(adaptive);
        difficultyFeedback = addSettingFeedback(campaignCard);

        Button restart = actionButton("Restart this level");
        restart.setOnClickListener(v -> confirmLevelRestart());
        campaignCard.addView(restart);

        TextView restartHelp = new TextView(this);
        restartHelp.setText("Restarts the current level at the selected difficulty after you confirm.");
        restartHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        restartHelp.setTextColor(MUTED);
        restartHelp.setPadding(0, dp(6), 0, 0);
        campaignCard.addView(restartHelp);
        levelActionFeedback = addSettingFeedback(campaignCard);

        /*
         * Nudge the bot before resetting the level.
         *
         * The engine has always had `replan` — it re-runs the bot's navigation
         * from scratch — and nothing in Java had ever sent it. Resetting the
         * level throws away progress; nudging often un-sticks the bot while
         * keeping it. Offered first, because it is the cheaper answer to the
         * same problem.
         */
        Button nudge = actionButton("Nudge the bot");
        nudge.setOnClickListener(v -> nudgeBot());
        campaignCard.addView(nudge);
        campaignNudgeFeedback = addSettingFeedback(campaignCard);

        TextView nudgeHelp = new TextView(this);
        nudgeHelp.setText("Makes the bot work out where to go again without losing "
                + "progress. Try this first when it gets stuck; restart the level "
                + "if that does not help.");
        nudgeHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        nudgeHelp.setTextColor(MUTED);
        nudgeHelp.setPadding(0, dp(6), 0, 0);
        campaignCard.addView(nudgeHelp);

        // Stats card. Lifetime totals live in their own preferences file so
        // "reset stats" cannot disturb the user's settings.
        LinearLayout statsCard = optionalCard(root);
        statsCard.addView(sectionLabel("Lifetime stats"));

        statsBody = new TextView(this);
        statsBody.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        statsBody.setTextColor(TEXT);
        statsBody.setPadding(0, 0, 0, dp(8));
        statsCard.addView(statsBody);

        Button recentAttempts = actionButton("Recent map attempts");
        recentAttempts.setOnClickListener(v -> showRecentAttempts());
        statsCard.addView(recentAttempts);

        Button resetStats = actionButton("Reset stats");
        /*
         * Confirm before destroying the one record that cannot be rebuilt.
         *
         * The lifetime ledger is the only thing in this app that is not derived
         * from something else — the engine's counters reset with the engine, and
         * the feed ring is a rolling window. A single tap used to erase it with
         * no dialog and no undo, sitting directly under the numbers it clears,
         * which is exactly where a mis-tap lands.
         *
         * The negative button is the safe outcome and does nothing at all, which
         * is what makes cancel meaningful: the pending deltas in the accumulator
         * are left alone, so cancelling preserves both the stored totals and the
         * progress not yet flushed.
         */
        resetStats.setOnClickListener(v -> new AlertDialog.Builder(MainActivity.this)
                .setTitle("Clear stats and attempt history?")
                .setMessage("This permanently clears lifetime totals, best kills, "
                        + "and recent map attempts.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Clear", (d, w) -> {
                    Stats.reset(MainActivity.this);
                    statsBody.setText(statsSummary());
                    feedback("Stats and attempt history cleared.");
                })
                .show());
        statsCard.addView(resetStats);

        // ---- Diagnostics card -------------------------------------------------
        /*
         * The surface this release exists to add.
         *
         * Before it, the only way to learn what the app had been doing was adb
         * logcat: unreadable without a PC, and rotated away within minutes on a
         * busy device. Everything here is offline and stays on the device until
         * the user chooses to share it.
         */
        LinearLayout diagCard = optionalCard(root);
        diagCard.addView(sectionLabel("Diagnostics"));

        TextView diagHelp = new TextView(this);
        diagHelp.setText(DIAGNOSTICS_CONTENT);
        diagHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        diagHelp.setTextColor(MUTED);
        diagHelp.setPadding(0, 0, 0, dp(8));
        diagCard.addView(diagHelp);

        /*
         * A crash gets its own row and is only cleared by hand.
         *
         * A notice that disappears on its own is a notice nobody reads, and the
         * whole point of capturing a crash is that someone eventually sees it.
         */

        diagSummary = new TextView(this);
        diagSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        diagSummary.setTextColor(TEXT);
        diagSummary.setPadding(0, 0, 0, dp(8));
        diagCard.addView(diagSummary);

        /*
         * What the numbers above mean, in words.
         *
         * The summary line is written for someone who already knows what
         * "written=740 throttled=0 failed=0 bytes=433384 files=2 level=INFO"
         * means, which is nobody on their first report. The line below says what
         * each figure is for and — more usefully — which of them indicate a
         * problem and which are simply counts.
         */
        TextView diagPlain = new TextView(this);
        diagPlain.setText(
                "Reading this: entries is how many lines have been recorded, and "
                + "file(s) is how many log files they are spread across. "
                + "written is lines saved; throttled is repeats the logger "
                + "collapsed so one noisy message cannot fill the file; failed is "
                + "writes that did not land, and any non-zero value means the log "
                + "is incomplete. Only failed matters on its own — the rest are "
                + "counts. Memory figures elsewhere are the process's resident "
                + "size: the engine keeps about 200 MB of game data mapped while "
                + "it runs, so a figure near that is normal, and one that climbs "
                + "without settling is not.");
        diagPlain.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        diagPlain.setTextColor(MUTED);
        diagPlain.setPadding(0, 0, 0, dp(8));
        diagCard.addView(diagPlain);

        TextView levelLabel = new TextView(this);
        levelLabel.setText("How much to record");
        levelLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        levelLabel.setTextColor(MUTED);
        levelLabel.setPadding(0, 0, 0, dp(4));
        diagCard.addView(levelLabel);

        RadioGroup levelGroup = new RadioGroup(this);
        levelGroup.setOrientation(RadioGroup.VERTICAL);
        for (int i = 0; i < Settings.DIAG_LEVELS.length; i++) {
            RadioButton rb = radio(Settings.DIAG_LEVEL_NAMES[i]);
            // Ids must be non-zero and stable: RadioGroup uses -1 for "none".
            rb.setId(LEVEL_ID_BASE + i);
            rb.setChecked(i == Settings.diagLevelIndex(this));
            levelGroup.addView(rb);
        }
        levelGroup.setOnCheckedChangeListener((lgroup, checkedId) -> {
            int index = checkedId - LEVEL_ID_BASE;
            if (index < 0 || index >= Settings.DIAG_LEVELS.length) return;
            int chosen = Settings.DIAG_LEVELS[index];
            Settings.setDiagLevel(MainActivity.this, chosen);
            DiagLog.setLevel(MainActivity.this, chosen);
            DiagLog.i(TAG, "diagnostic level set to "
                    + DiagLogCore.levelName(chosen));
            refreshDiagSummary();
            feedback("Recording: "
                    + Settings.DIAG_LEVEL_NAMES[index].toLowerCase() + ".");
        });
        diagCard.addView(levelGroup);

        /*
         * Trace the frame loop, once, on demand.
         *
         * The rate on the status card says the wallpaper presents about half the
         * frames it asks for. It cannot say why: a loop that is not being called
         * on time and a loop whose work is slow look identical from a rate. The
         * trace records the interval between ticks and the work inside each one,
         * which separates them — and it is bounded, so pressing this cannot leave
         * a permanent profiler running behind a wallpaper.
         */
        Button trace = actionButton("Trace frame timing");
        trace.setOnClickListener(v -> {
            int asked = DoomWallpaperService.requestFrameTrace();
            if (asked < 0) {
                feedback("No wallpaper viewer is running. Apply the wallpaper "
                        + "and let it draw, then trace again.");
            } else {
                feedback("Tracing " + asked + " viewer(s) for a few hundred "
                        + "frames. The result appears in Diagnostics and in the log.");
            }
        });
        diagCard.addView(trace);

        /*
         * Recovery from an engine exit.
         *
         * There is only one honest recovery, and it is not an in-process
         * restart: the native engine cannot be started twice in a process, so
         * the engine comes back only when the process does. Exiting here is
         * therefore not a cop-out — it is the actual remedy, and the platform
         * restarts the wallpaper service immediately afterwards.
         *
         * Shown only when the engine has genuinely ended, and labelled with what
         * will happen rather than a bare "Restart".
         */
        engineExitRow = new LinearLayout(this);
        engineExitRow.setOrientation(LinearLayout.VERTICAL);
        engineExitRow.setVisibility(View.GONE);
        engineExitRow.setPadding(0, 0, 0, dp(8));

        engineExitText = new TextView(this);
        engineExitText.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        engineExitText.setTextColor(0xFFFF8A80);
        engineExitRow.addView(engineExitText);

        Button restartApp = actionButton("Restart DoomScape");
        restartApp.setOnClickListener(v -> {
            DiagLog.w(TAG, "user requested a restart after the engine ended");
            DiagLog.flush();
            // The wallpaper service is restarted by the platform, and the next
            // process gets a fresh engine and a fresh epoch.
            Runtime.getRuntime().exit(0);
        });
        engineExitRow.addView(restartApp);
        diagCard.addView(engineExitRow);

        Button viewLog = actionButton("View recent log");
        viewLog.setOnClickListener(v -> showLogViewer());
        diagCard.addView(viewLog);

        Button copyDiag = actionButton("Copy diagnostics");
        copyDiag.setOnClickListener(v -> copyDiagnostics());

        /*
         * Read it before you send it.
         *
         * Share diagnostics writes a file and hands it to another app, and the
         * bundle contains the log, the engine's own output and a state snapshot.
         * Until now the only way to know what was in it was to send it to
         * yourself first. The preview is the same text the export writes, shown
         * in a scrollable dialog, so "what am I about to share" has an answer
         * that does not involve sharing it.
         */
        Button previewDiag = actionButton("Preview diagnostics");
        previewDiag.setOnClickListener(v -> showDiagnosticsPreview());
        diagCard.addView(previewDiag);
        diagCard.addView(copyDiag);

        Button sampleNow = actionButton("Sample now");
        sampleNow.setOnClickListener(v -> {
            sampleNow.setEnabled(false);
            DIAGNOSTICS_WORKER.execute(() -> {
                boolean recorded = false;
                try {
                    recorded = DiagSampler.sampleNow(getApplicationContext());
                } catch (RuntimeException e) {
                    DiagLog.e(TAG, "manual sample failed", e);
                }
                boolean complete = recorded;
                runOnUiThread(() -> {
                    if (isFinishing() || isDestroyed()) return;
                    sampleNow.setEnabled(true);
                    refreshDiagSummary();
                    feedback(complete ? "Sample recorded." : "Could not record the complete sample.");
                });
                DiagSnapshot.refreshDamageHistory(true);
            });
        });
        diagCard.addView(sampleNow);

        Button clearLog = actionButton("Clear log");
        clearLog.setOnClickListener(v -> confirmClearLog());
        diagCard.addView(clearLog);

        // Licence and acknowledgement card. The GPL and zlib obligations require
        // these notices to travel with the binary, not just live in the repo.
        LinearLayout legalCard = optionalCard(root);        legalCard.addView(sectionLabel("Licences"));

        TextView legalHelp = new TextView(this);
        legalHelp.setText("DoomScape includes the AutoDoom bot and Eternity Engine "
                + "(GPL-3.0-or-later), SDL2/SDL_mixer/SDL_net (zlib) and libADLMIDI. "
                + "Import your own game IWAD. Tap to read the full notices.");
        legalHelp.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        legalHelp.setTextColor(MUTED);
        legalHelp.setPadding(0, 0, 0, dp(8));
        legalCard.addView(legalHelp);

        Button legal = actionButton("View licences");
        legal.setOnClickListener(v -> showLicences());
        legalCard.addView(legal);

        /*
         * The primary action tells the truth about whether it is already done.
         *
         * It used to say "Set as wallpaper" permanently, so a user who had
         * already applied it saw exactly the same screen as one who never had,
         * tapped again, and landed in a picker they did not need. For a wallpaper
         * the only question that matters at a glance is "is it running on my home
         * screen?", and WallpaperBinding already answers it in three states.
         */
        setButton = actionButton("Set as wallpaper");
        setButton.setOnClickListener(v -> applyWallpaper());
        root.addView(setButton);

        setStatusLine = new TextView(this);
        setStatusLine.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        setStatusLine.setTextColor(MUTED);
        setStatusLine.setPadding(0, dp(4), 0, 0);
        root.addView(setStatusLine);

        Button shot = actionButton("Save screenshot");
        shot.setOnClickListener(v -> saveScreenshot());
        root.addView(shot);

        setContentView(scroll);

        // Extract in the background on first launch. The first thing the user
        // should see is the real engine state, not a promise.
        status.setText(engineSummary());

        // Start folded. Done here, after every card exists.
        setAdvancedVisible(false);
        observePreparation.run();
        Object retained = getLastNonConfigurationInstance();
        if (retained instanceof DiagnosticsReview) {
            DiagnosticsReview review = (DiagnosticsReview) retained;
            if (review.text == null) showDiagnosticsPreview();
            else showDiagnosticsPreview(review.text, review.offset);
        }
    }

    private Button setButton;
    private boolean wallpaperPickerAvailable = true;
    private int wallpaperBinding = WallpaperBinding.UNKNOWN;
    private TextView liveNow;
    private TextView liveDetail;
    private TextView setStatusLine;
    private TextView actionFeedback;
    private LinearLayout setupCard;
    private TextView setupStatus;
    private TextView setupHelp;
    private Button setupButton;
    private Button liveNudge;
    private LinearLayout campaignCard;
    private Button resetFaults;
    private String selectedCampaignLabel;
    private String campaignMapsWadId;
    private int campaignMapsGeneration;
    private Button campaignPicker;
    private TextView campaignMapNote;
    private AlertDialog campaignLevelDialog;
    private String campaignFilter = "";
    private String restoreLevelPickerForWad;
    private boolean advancedVisible = false;
    private TextView advancedDivider;
    private Button advancedToggle;
    private Button retryMaps;
    private ProgressBar setupProgress;
    private TextView setupProgressText;
    private TextView feedBody;
    private TextView feedNote;
    private ScrollView scroll;

    /**
     * Render the events still inside the freshness window, newest first.
     *
     * Two answers, and the second one matters as much as the first. With
     * nothing recent the card says so AND says when the last event actually
     * was, because "nothing happened" and "nothing was recorded" look identical
     * on a blank card — and this project has already shipped one zero that could
     * not explain itself.
     */
    private void refreshFeedHistory() {
        if (feedBody == null) return;
        long now = System.currentTimeMillis();
        java.util.List<TelemetryWatcher.Event> events = TelemetryWatcher.restore(this, now);

        if (events.isEmpty()) {
            // The window is stated rather than implied: "nothing in the last
            // half hour" and "nothing at all" are different answers, and a bare
            // "nothing" would be the second one.
            feedBody.setText("Nothing in the last "
                    + (FeedRing.RESTORE_WINDOW_MS / 60_000L) + " minutes.");
            TelemetryWatcher.Event last = TelemetryWatcher.mostRecent(this);
            if (last == null) {
                feedNote.setText("The bot only records events while the wallpaper "
                        + "is on screen. Nothing has been recorded yet.");
            } else {
                feedNote.setText("Last recorded: " + last.text
                        + " (" + TelemetryWatcher.describeAge(last.atMs, now) + ").");
            }
            return;
        }

        StringBuilder sb = new StringBuilder();
        // Newest first: the most recent event is the one being looked for.
        for (int i = events.size() - 1; i >= 0; i--) {
            TelemetryWatcher.Event e = events.get(i);
            if (sb.length() > 0) sb.append('\n');
            sb.append(TelemetryWatcher.describeAge(e.atMs, now))
              .append("  ").append(e.text);
        }
        feedBody.setText(sb.toString());
        feedNote.setText("Recorded while the wallpaper was visible; kept on this "
                + "device only.");
    }

    /**
     * Report what an action just did, without touching the engine state line.
     *
     * Kept separate from {@link #status} because the engine poll owns that line
     * and rewrites it on a timer. See the comment where the view is created.
     */
    private void feedback(String text) {
        showLifecycleFeedback(actionFeedback, text);
    }

    private TextView addSettingFeedback(LinearLayout card) {
        TextView result = new TextView(this);
        result.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        result.setPadding(0, dp(6), 0, 0);
        result.setVisibility(View.GONE);
        card.addView(result);
        return result;
    }

    private void refreshGameSettingFeedback() {
        if (!activityAlive) return;
        showSettingFeedback(renderDetailFeedback, DoomGame.GameSetting.RENDER_DETAIL, null);
        showSettingFeedback(gameSpeedFeedback, DoomGame.GameSetting.GAME_SPEED, null);
        refreshBotGoalFeedback();
        DoomGame.Telemetry t = DoomGame.get().readCurrentTelemetry();
        refreshCampaignSettingFeedback(t);
        refreshDifficultyFeedback(t);
    }

    private void refreshBotGoalFeedback() {
        if (botGoalFeedback == null) return;
        DoomGame game = DoomGame.get();
        int active = game.getActiveBotGoal();
        String message;
        if (active >= 0) {
            message = "Active goal · " + Settings.BOT_GOAL_NAMES[active];
        } else {
            message = game.getActiveWadId() == null
                    ? "Queued for when the wallpaper engine starts."
                    : "Waiting for the engine to report its active goal.";
        }
        showLifecycleFeedback(activeBotGoal, message);
        DoomGame.SettingFeedback result = game.getSettingFeedback(DoomGame.GameSetting.BOT_GOAL, null);
        if (result == null || (result.status == DoomGame.SettingStatus.CONFIRMED
                && active < 0)) {
            botGoalFeedback.setVisibility(View.GONE);
        } else {
            showSettingFeedback(botGoalFeedback, DoomGame.GameSetting.BOT_GOAL, null);
        }
    }

    private void refreshCampaignSettingFeedback() {
        refreshCampaignSettingFeedback(DoomGame.get().readCurrentTelemetry());
    }

    private void refreshCampaignSettingFeedback(DoomGame.Telemetry t) {
        if (campaignSettingFeedback == null) return;
        DoomGame game = DoomGame.get();
        if (campaignMapsWadId == null || selectedCampaignLabel == null) {
            campaignSettingFeedback.setVisibility(View.GONE);
            return;
        }
        String message = "Saved campaign start: " + selectedCampaignLabel + ".";
        if (campaignMapsWadId.equals(game.getActiveWadId()) && t != null) {
            if (Settings.isValidCampaign(t.campaignStart)) {
                message += "\nEngine's campaign start: " + t.campaignStart + ".";
            }
            if (t.hasLevel()) message += "\nCurrent level: " + t.map + ".";
        }
        DoomGame.SettingFeedback result = game.getSettingFeedback(
                DoomGame.GameSetting.CAMPAIGN_START, campaignMapsWadId);
        if (result != null && result.status == DoomGame.SettingStatus.FAILED) {
            message += "\n" + result.reason;
        }
        showLifecycleFeedback(campaignSettingFeedback, message);
    }

    private void refreshDifficultyFeedback(DoomGame.Telemetry t) {
        if (difficultyFeedback == null) return;
        int selected = Settings.getSkill(this);
        boolean adaptive = Settings.getAutoSkill(this);
        boolean hasLevel = t != null && t.hasLevel();
        String message = "Selected: " + Settings.skillName(selected) + ".";
        if (hasLevel) {
            message += "\nCurrent level " + t.map + ": " + Settings.skillName(t.skill) + ".";
            if (t.selectedSkill != selected) {
                message += "\nQueued for the engine's next level setup.";
            } else if (t.skill != selected && !adaptive) {
                message += "\nQueued for the next new level.";
            }
        } else {
            message += "\nSaved for the next new level. Current difficulty unavailable.";
        }
        if (t != null && adaptive != t.autoSkill) {
            message += "\nAdaptive difficulty change queued.";
        } else if (adaptive) {
            message += "\nAdaptive difficulty may increase it after a level clear.";
        }
        message = addSettingFailure(message, DoomGame.GameSetting.DIFFICULTY);
        message = addSettingFailure(message, DoomGame.GameSetting.AUTO_SKILL);
        showLifecycleFeedback(difficultyFeedback, message);

        boolean choice = DoomGame.get().hasCheckpointDifficultyChoice(t, selected);
        if (liveCheckpointChoice != null) {
            liveCheckpointChoice.setVisibility(choice ? View.VISIBLE : View.GONE);
        }
        if (choice) {
            showLifecycleFeedback(checkpointDifficulty, "Checkpoint on " + t.map + " is at "
                    + Settings.skillName(t.skill) + ". Selected: " + Settings.skillName(selected) + ".");
        } else if (checkpointDifficulty != null) {
            checkpointDifficulty.setVisibility(View.GONE);
        }
    }

    private String addSettingFailure(String message, DoomGame.GameSetting setting) {
        DoomGame.SettingFeedback result = DoomGame.get().getSettingFeedback(setting, null);
        return result != null && result.status == DoomGame.SettingStatus.FAILED
                ? message + "\n" + result.reason : message;
    }

    private void showLifecycleFeedback(TextView view, String message) {
        if (view == null) return;
        if (!message.contentEquals(view.getText())) view.setText(message);
        view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setTextColor(TEXT);
        view.setVisibility(View.VISIBLE);
    }

    private void showSettingFeedback(TextView view, DoomGame.GameSetting setting, String wadId) {
        if (view == null) return;
        DoomGame.SettingFeedback result = DoomGame.get().getSettingFeedback(setting, wadId);
        if (result == null) {
            view.setVisibility(View.GONE);
            return;
        }

        String message;
        switch (result.status) {
            case WAITING:
                message = "Queued — " + result.choice + ". Waiting for engine confirmation.";
                break;
            case DEFERRED:
                message = "Queued — " + result.choice + (wadId == null
                        ? ". Saved for when the wallpaper engine is available."
                        : ". Saved for when this game data is running.");
                break;
            case ACCEPTED:
                message = "Accepted — " + result.choice + ". " + result.reason;
                break;
            case CONFIRMED:
                message = "Applied — " + result.choice + ".";
                break;
            case FAILED:
                message = "Failed — " + result.choice + ". " + result.reason;
                break;
            default:
                return;
        }
        view.setAccessibilityLiveRegion(result.status == DoomGame.SettingStatus.WAITING
                ? View.ACCESSIBILITY_LIVE_REGION_NONE : View.ACCESSIBILITY_LIVE_REGION_POLITE);
        view.setTextColor(result.status == DoomGame.SettingStatus.FAILED ? 0xFFFF8A80 : TEXT);
        if (!message.contentEquals(view.getText())) view.setText(message);
        view.setVisibility(View.VISIBLE);
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putBoolean("advanced_visible", advancedVisible);
        out.putString("campaign_filter", campaignFilter);
        out.putString("level_picker_wad",
                campaignLevelDialog != null && campaignLevelDialog.isShowing()
                        ? campaignMapsWadId : restoreLevelPickerForWad);
        if (scroll == null) return;

        ViewGroup content = (ViewGroup) scroll.getChildAt(0);
        int y = scroll.getScrollY();
        out.putInt("scroll_y", y);
        for (int i = 0; i < content.getChildCount(); i++) {
            View child = content.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE || child.getBottom() <= y) continue;
            out.putInt("scroll_anchor", i);
            out.putFloat("scroll_fraction", child.getHeight() == 0 ? 0f
                    : Math.max(0f, (y - child.getTop()) / (float) child.getHeight()));
            break;
        }
        out.putIntegerArrayList("settings_focus", viewPath(scroll.findFocus()));
        out.putIntegerArrayList("settings_a11y_focus", viewPath(accessibilityFocus(scroll)));
    }

    @Override
    protected void onRestoreInstanceState(Bundle in) {
        super.onRestoreInstanceState(in);
        setAdvancedVisible(in.getBoolean("advanced_visible", false));
        campaignFilter = in.getString("campaign_filter", "");
        restoreLevelPickerForWad = in.getString("level_picker_wad");
        if (scroll == null) return;

        // Use the same section after layout. Its position and height can change when
        // the width, font scale, or visibility of a section above it changes.
        scroll.getViewTreeObserver().addOnGlobalLayoutListener(
                new ViewTreeObserver.OnGlobalLayoutListener() {
                    @Override public void onGlobalLayout() {
                        scroll.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                        ViewGroup content = (ViewGroup) scroll.getChildAt(0);
                        View anchor = content.getChildAt(in.getInt("scroll_anchor", -1));
                        int y = anchor != null && anchor.isShown() ? anchor.getTop()
                                + Math.round(anchor.getHeight() * in.getFloat("scroll_fraction", 0f))
                                : in.getInt("scroll_y", 0);
                        scroll.scrollTo(0, y);
                        if (campaignLevelDialog != null || restoreLevelPickerForWad != null
                                || diagnosticsDialog != null) return;
                        View focus = viewAtPath(in.getIntegerArrayList("settings_focus"));
                        if (focus != null && focus.isShown()) focus.requestFocus();
                        View accessibility = viewAtPath(in.getIntegerArrayList("settings_a11y_focus"));
                        if (accessibility != null && accessibility.isShown()) {
                            accessibility.performAccessibilityAction(
                                    AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null);
                        }
                    }
                });
    }

    private ArrayList<Integer> viewPath(View view) {
        if (view == null || view == scroll) return null;
        ArrayList<Integer> path = new ArrayList<>();
        while (view != scroll) {
            if (!(view.getParent() instanceof ViewGroup)) return null;
            ViewGroup parent = (ViewGroup) view.getParent();
            path.add(parent.indexOfChild(view));
            view = parent;
        }
        return path;
    }

    private View viewAtPath(List<Integer> path) {
        if (path == null) return null;
        View view = scroll;
        for (int i = path.size() - 1; i >= 0; i--) {
            if (!(view instanceof ViewGroup)) return null;
            view = ((ViewGroup) view).getChildAt(path.get(i));
        }
        return view;
    }

    private static View accessibilityFocus(View view) {
        if (!view.isShown()) return null;
        if (view.isAccessibilityFocused()) return view;
        if (view instanceof ViewGroup) {
            ViewGroup parent = (ViewGroup) view;
            for (int i = 0; i < parent.getChildCount(); i++) {
                View focus = accessibilityFocus(parent.getChildAt(i));
                if (focus != null) return focus;
            }
        }
        return null;
    }

    @Override
    protected void onResume() {
        super.onResume();
        DoomGame.get().addSettingListener(gameSettingListener);
        refreshGameSettingFeedback();
        wadActiveActivity = new WeakReference<>(this);
        refreshWallpaperBinding();
        refreshDiagSummary();
        // The engine lives in the wallpaper's process, so this screen cannot be
        // told when it starts or fails. Poll instead, and report the real state
        // rather than a hard-coded "ready" that was wrong whenever a draw was
        // being refused.
        refreshEngineStatus();
        refreshLive();
        refreshFeedHistory();
        statsBody.setText(statsSummary());
        refreshGameDataCard();
        WadUiSnapshot cached = currentWadUiSnapshot();
        if (campaignMapsWadId == null && cached != null && cached.selection != null
                && WadLibrary.hasSelectedFile(this)) {
            showCampaignMaps(cached.selectedId, cached.selection.maps, cached.selection.maps, false);
        }
        requestWadUiSnapshotRefresh(true);
        showPendingWadSelectionIfReady();
        scroll.postDelayed(this::refreshEngineStatus, 800);
        scroll.postDelayed(this::refreshEngineStatus, 3000);
        scroll.postDelayed(this::refreshLive, 800);
        scroll.postDelayed(this::refreshLive, 3000);
    }

    private void restoreLevelAction(WadLibrary.Selection selectedWad) {
        Settings.LevelRequest pending = Settings.getLevelRequest(this, selectedWad.id);
        if (pending != null) {
            observeLevelAction(pending);
        } else if (observedLevelRequest != null && selectedWad.id.equals(observedLevelRequest.wadId)) {
            observeLevelAction(observedLevelRequest);
        } else {
            String legacy = Settings.getUnconfirmedLegacyStart(this, selectedWad.id, selectedWad.maps);
            if (legacy != null) {
                feedback("An older request to start " + legacy + " needs confirmation. "
                        + "Use Start at the selected level to request it again.");
            }
        }
    }

    @Override
    protected void onPause() {
        DoomGame.get().removeSettingListener(gameSettingListener);
        levelStartGeneration++;
        trackingGameSpeed = false;
        DoomGame.get().releaseGameSpeed();
        WeakReference<MainActivity> active = wadActiveActivity;
        if (active != null && active.get() == this) {
            wadActiveActivity = new WeakReference<>(null);
        }
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        activityAlive = false;
        if (campaignLevelDialog != null) campaignLevelDialog.dismiss();
        if (diagnosticsDialog != null) diagnosticsDialog.dismiss();
        DoomGame.get().removeSettingListener(gameSettingListener);
        campaignMapsGeneration++;
        WeakReference<MainActivity> active = wadActiveActivity;
        if (active != null && active.get() == this) {
            wadActiveActivity = new WeakReference<>(null);
        }
        nudgeGeneration++; // stop any delayed progress polls owned by this screen
        levelStartGeneration++;
        ui.removeCallbacks(extractionProgressPoll);
        GameDataPreparation.removeListener(preparationListener);
        super.onDestroy();
    }

    /**
     * The one-line answer to "where is the bot?".
     *
     * Reads the same telemetry the wallpaper overlay does, so the two cannot
     * disagree — which was exactly the failure the health work fixed for engine
     * state, applied here to level state.
     */
    private void refreshLive() {
        if (liveNow == null || liveDetail == null) return;

        DoomGame.Telemetry t = DoomGame.get().readCurrentTelemetry();
        EngineHealth h = currentHealth();
        refreshBotGoalFeedback();
        refreshCampaignSettingFeedback(t);
        refreshDifficultyFeedback(t);

        if (t == null || !t.hasLevel()) {
            liveNow.setText("No live game data.");
            liveDetail.setText(h.describe());
            // The warning is gone, so the remedy beside it must go too: a nudge
            // button left over from the last reading would offer to fix a state
            // the screen is no longer describing.
            if (liveNudge != null) liveNudge.setVisibility(View.GONE);
            return;
        }

        String map = (t.map == null || t.map.isEmpty()) ? "unknown level" : t.map;
        if (t.health <= 0) {
            liveNow.setText(map + " - bot is down, respawning");
        } else {
            liveNow.setText(map + " - HP " + t.health + "  Kills " + t.kills);
        }

        /*
         * Level time is in tics; the engine runs 35 per second. It resets when
         * the level does, so a large number means one of two things: the bot has
         * been on this level a long time, which usually means it is stuck. That
         * is worth saying rather than showing a bare 2147:53 and letting the
         * user work out whether it is broken.
         */
        int seconds = t.levelTime / 35;
        String time = formatDuration(seconds);

        StringBuilder sb = new StringBuilder();
        sb.append("Difficulty ").append(Settings.skillName(t.skill));
        if (t.skill != Settings.getSkill(this)) {
            sb.append("  ·  Selected ").append(Settings.skillName(Settings.getSkill(this)));
        }
        sb.append("\nOn this level ").append(time);
        boolean looksStuck = seconds > 15 * 60;
        if (looksStuck) {
            sb.append("  - probably stuck; use Nudge the bot now");
        }
        /*
         * Show the remedy with the warning, and only then.
         *
         * A button that is always there trains people to ignore it; a button
         * that appears with the problem is the answer to it. It also gives the
         * warning somewhere to point that is on the same screen.
         */
        if (liveNudge != null) {
            liveNudge.setVisibility(looksStuck ? View.VISIBLE : View.GONE);
        }
        if (t.armor > 0) sb.append("  Armour ").append(t.armor);
        if (t.botThreatCount > 0) sb.append("  ").append(t.botThreatCount).append(" hunting");
        if (t.botStance >= 0 && t.botStance <= 2) {
            String[] stances = {"scavenging", "soldiering", "berserk"};
            sb.append("  ").append(stances[t.botStance]);
        }

        // Age it honestly: a stale value must not read as a live one.
        String stale = h.stalenessNote();
        if (stale != null) sb.append("  (").append(stale).append(")");

        liveDetail.setText(sb.toString());
    }

    private void refreshEngineStatus() {
        if (status == null) return;
        refreshFpsSetting();
        String summary = engineSummary();
        String rates = rateLine();
        if (!summary.contentEquals(status.getText())) status.setText(summary);
        engineRates.setText(rates);
        engineRates.setVisibility(rates.isEmpty() ? View.GONE : View.VISIBLE);

        // Make a stalled engine visually distinct rather than just differently
        // worded — a status line nobody reads is not a status line.
        EngineHealth h = currentHealth();
        status.setTextColor(h.needsAttention() ? 0xFFFF8A80
                : (h.isRunning() ? TEXT : MUTED));

        /*
         * Offer the reset when there is a fault record to reset.
         *
         * The breaker trips on the fourth fault inside an hour, but the count is
         * worth clearing from the first: a user who has seen one fault and wants
         * the app to keep trying should not have to wait for it to give up
         * first. The button appears when the count is non-zero, which is exactly
         * when clearing it changes anything.
         */
        if (resetFaults != null) {
            boolean any = EngineHealth.faultsThisWindow(this) > 0
                    || EngineHealth.faultCount(this) > 0;
            resetFaults.setVisibility(any ? View.VISIBLE : View.GONE);
            if (any) {
                resetFaults.setText(EngineHealth.breakerTripped(this)
                        ? "Reset the fault counter (restarts are paused)"
                        : "Reset the fault counter");
            }
        }
    }

    private void showRecentAttempts() {
        List<Stats.Attempt> attempts = Stats.getRecentAttempts(this);
        StringBuilder report = new StringBuilder();
        for (Stats.Attempt attempt : attempts) {
            if (report.length() > 0) report.append("\n\n");
            report.append(attempt.map).append(" · ").append(attempt.outcome.label).append('\n');
            if (!attempt.completionDetail.isEmpty()) {
                report.append(attempt.completionDetail);
            } else {
                report.append("Kills ").append(attempt.kills)
                      .append("   Secrets ").append(attempt.secrets);
            }
            report.append("\nDeaths ").append(attempt.deaths)
                  .append("\nActive time ").append(Stats.formatDuration(attempt.activeSeconds))
                  .append("   Game time ").append(Stats.formatDuration(attempt.simulationSeconds));
        }
        new AlertDialog.Builder(this)
                .setTitle("Recent map attempts")
                .setMessage(attempts.isEmpty()
                        ? "Attempts appear here after the bot finishes or leaves a map."
                        : report.toString())
                .setPositiveButton("Done", null)
                .show();
    }

    /** Lifetime totals, formatted for the stats card. */
    private String statsSummary() {
        long kills = Stats.getTotalKills(this);
        long deaths = Stats.getTotalDeaths(this);
        long levels = Stats.getLevelsCompleted(this);
        long secrets = Stats.getSecretsFound(this);
        long best = Stats.getBestKills(this);
        String bestMap = Stats.getBestKillsMap(this);

        StringBuilder sb = new StringBuilder();
        sb.append("Kills ").append(kills)
          .append("   Deaths ").append(deaths)
          .append("\nLevels completed ").append(levels)
          .append("   Secrets ").append(secrets)
          .append("\nActive time ").append(Stats.formatDuration(Stats.getPlaySeconds(this)))
          .append("   Game time ").append(Stats.formatDuration(Stats.getGameSeconds(this)));
        if (best > 0) {
            sb.append("\nBest level ").append(best).append(" kills")
              .append(bestMap.isEmpty() ? "" : " on " + bestMap);
        }
        if (kills == 0 && levels == 0) {
            /*
             * A zero should explain itself. This card once showed zero while the
             * engine was demonstrably running, and there was no way to tell an
             * empty history from a broken counter — which is why the bug had to
             * be reported through a build log rather than noticed on screen.
             */
            DoomGame g = DoomGame.get();
            EngineHealth h = currentHealth();
            if (g.isEngineStarted() && h.isRunning()) {
                sb.append("\nThe engine is running but nothing has been counted yet.")
                  .append(" Counters update as the bot plays.");
            } else {
                sb.append("\nNothing recorded yet. Apply the wallpaper and let the bot play.")
                  .append(" Current state: ").append(h.describe());
            }
        }
        return sb.toString();
    }

    /** The real engine state, as opposed to the extraction state. */
    /**
     * The engine's real state, from the one predicate every surface shares.
     *
     * This used to return "Engine running." whenever hasFrame() was true, and
     * hasFrame() never decays — so a wallpaper with a forty-minute-old frame
     * still reported itself as running. The state now comes from EngineHealth,
     * which asks whether the writer is actually beating.
     */
    private String engineSummary() {
        if (!selectedWadIsAvailable()) {
            return "Import a game IWAD to start.";
        }
        if (!engineResourcesReady()) {
            return "Tap Prepare engine resources to continue.";
        }

        DoomGame g = DoomGame.get();

        /*
         * An engine that has ENDED outranks every other description.
         *
         * The engine thread returning is unambiguous — it is not a stall, not a
         * pause, and it will not recover on its own, because the app cannot
         * start a second engine in-process (nativeStartEngine returns early once
         * g_engine_started is set). Reporting it as "stalled" and leaving the
         * user to guess was the state this release exists to end.
         */
        if (EngineFaults.hasExited()) {
            String why = EngineFaults.lastError();
            return "The game engine has stopped"
                    + (why == null ? "." : " (" + why + ").")
                    + " DoomScape cannot restart it without starting over.";
        }

        // A startup that failed outright is more specific than the state alone.
        EngineHealth h = currentHealth();
        if (h.state == EngineHealth.NO_HEADER) {
            String err = g.getLastFrameError();
            if (err != null) {
                long age = g.getLastFrameErrorAgeMs();
                return "No frames yet: " + err
                        + (age > 0 ? " (" + age / 1000 + "s ago)" : "") + ".";
            }
        }

        if (EngineHealth.breakerTripped(this)) {
            return h.describe() + " Restarts paused after "
                    + EngineHealth.faultsThisWindow(this)
                    + " faults this hour. Use Reset the fault counter below to "
                    + "let it try again.";
        }
        return h.describe();
    }

    /** Observe the engine through the shared predicate. */
    private EngineHealth currentHealth() {
        DoomGame g = DoomGame.get();
        return EngineHealth.observe(this, g.isEngineStarted(),
                g.getStartRequestedAtMs(), g.getLastFrameError());
    }

    /** Measured rates, with separate counts from each visible view. */
    private String rateLine() {
        DoomGame g = DoomGame.get();
        int engineFps = g.getEngineFps();
        int wallpaper = DoomWallpaperService.getWallpaperFps();
        int picker = DoomWallpaperService.getPickerFps();
        int preview = WallpaperEditorActivity.getPreviewFps();
        int lastWallpaper = wallpaper < 0 ? DoomWallpaperService.getLastWallpaperFps() : -1;
        int lastPreview = preview < 0 ? WallpaperEditorActivity.getLastPreviewFps() : -1;
        boolean measured = engineFps > 0 || wallpaper >= 0 || picker >= 0 || preview >= 0;

        EngineHealth h = currentHealth();
        StringBuilder rates = new StringBuilder();
        if (measured) {
            if (h.state == EngineHealth.SUSPENDED) {
                rates.append("Last measured");
            } else if (h.state == EngineHealth.STALLED || (engineFps > 0 && g.isRateStale())) {
                rates.append("Game rate stale");
            } else {
                rates.append("Measured");
            }
            if (engineFps > 0) rates.append(" · game ").append(engineFps).append(" FPS");
            if (wallpaper >= 0) rates.append(" · wallpaper ").append(wallpaper).append(" FPS");
            if (picker >= 0) rates.append(" · picker ").append(picker).append(" FPS");
            if (preview >= 0) rates.append(" · editor preview ").append(preview).append(" FPS");
        }
        if (lastWallpaper >= 0 || lastPreview >= 0) {
            if (measured) rates.append('\n');
            rates.append("Last seen");
            if (lastWallpaper >= 0) rates.append(" · wallpaper ").append(lastWallpaper).append(" FPS");
            if (lastPreview >= 0) rates.append(" · editor preview ").append(lastPreview).append(" FPS");
        }
        return rates.toString();
    }

    /** Canonical map labels for the selected game data. */
    private List<String> allMapLabels = Collections.emptyList();

    private ArrayAdapter<String> choiceSpinnerAdapter(java.util.List<String> labels) {
        ArrayAdapter<String> adapter = new ArrayAdapter<String>(this,
                android.R.layout.simple_spinner_item, labels) {
            private TextView styleItem(View view, boolean dropdown) {
                TextView item = (TextView) view;
                item.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
                item.setTextColor(dropdown ? Color.BLACK : TEXT);
                item.setPadding(dp(12), dp(10), dp(12), dp(10));
                if (dropdown) item.setBackgroundColor(Color.WHITE);
                return item;
            }

            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                return styleItem(super.getView(position, convertView, parent), false);
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return styleItem(super.getDropDownView(position, convertView, parent), true);
            }
        };
        adapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        return adapter;
    }

    /** Use the validated worker snapshot for display and query live maps separately. */
    private void refreshCampaignMaps() {
        if (campaignPicker == null || campaignMapNote == null || retryMaps == null) return;
        final int generation = ++campaignMapsGeneration;
        WadUiSnapshot snapshot = currentWadUiSnapshot();
        if (snapshot != null && !Objects.equals(restoreLevelPickerForWad, snapshot.selectedId)) {
            restoreLevelPickerForWad = null;
        }
        WadLibrary.Selection selected = snapshot == null ? null : snapshot.selection;
        if (selected == null) {
            setCampaignMaps(null, Collections.emptyList(), null,
                    snapshot == null ? "Checking local game data…" :
                        "Choose an available game file to see its levels.",
                    snapshot != null && snapshot.selectedError != null);
            return;
        }

        String wadId = selected.id;
        restoreLevelAction(selected);
        List<String> installedMaps = selected.maps;
        DoomGame game = DoomGame.get();
        if (!game.isEngineStarted() || !wadId.equals(game.getActiveWadId())) {
            showCampaignMaps(wadId, installedMaps, installedMaps, false);
            return;
        }

        if (!wadId.equals(campaignMapsWadId) || allMapLabels.isEmpty()) {
            setCampaignMaps(wadId, Collections.emptyList(), null,
                    "Loading levels from the active game…", false);
        }
        new Thread(() -> {
            List<String> liveMaps = game.queryMaps();
            liveMaps.retainAll(installedMaps);
            runOnUiThread(() -> {
                if (!activityAlive || generation != campaignMapsGeneration
                        || !wadId.equals(WadLibrary.selectedId(this))) return;
                boolean live = wadId.equals(game.getActiveWadId()) && !liveMaps.isEmpty();
                showCampaignMaps(wadId, installedMaps, live ? liveMaps : installedMaps, !live);
            });
        }, "doom-campaign-maps").start();
    }

    private void showCampaignMaps(String wadId, List<String> installedMaps,
                                  List<String> maps, boolean retry) {
        String saved = Settings.getCampaignStart(this, wadId, installedMaps);
        String message = maps.isEmpty() ? "This game has no supported levels."
                : retry ? "The game engine did not respond. Showing levels from the saved file."
                : maps.size() + " levels available.";
        if (!maps.isEmpty() && saved != null && !maps.contains(saved)) {
            message = "Your saved start (" + saved + ") is unavailable. Choose another level.";
        }
        setCampaignMaps(wadId, maps, maps.contains(saved) ? saved : null, message, retry);
        if (!maps.isEmpty() && wadId.equals(restoreLevelPickerForWad)
                && wadActiveActivity.get() == this) {
            restoreLevelPickerForWad = null;
            showCampaignLevelPicker();
        }
    }

    private void setCampaignMaps(String wadId, List<String> maps, String selected,
                                 String message, boolean retry) {
        if (!Objects.equals(campaignMapsWadId, wadId) && campaignLevelDialog != null) {
            campaignLevelDialog.dismiss();
        }
        campaignMapsWadId = wadId;
        allMapLabels = maps;
        selectedCampaignLabel = selected;
        campaignPicker.setEnabled(!maps.isEmpty());
        updateCampaignPickerLabel();
        campaignMapNote.setText(message);
        retryMaps.setVisibility(retry ? View.VISIBLE : View.GONE);
        refreshCampaignSettingFeedback();
    }

    private void updateCampaignPickerLabel() {
        campaignPicker.setText(selectedCampaignLabel == null ? "Choose a level"
                : "Choose a level (" + selectedCampaignLabel + ")");
    }

    private void showCampaignLevelPicker() {
        if (campaignLevelDialog != null || allMapLabels.isEmpty()
                || !Objects.equals(campaignMapsWadId, WadLibrary.selectedId(this))) return;

        String wadId = campaignMapsWadId;
        List<String> maps = allMapLabels;
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(20), 0, dp(20), 0);

        EditText search = new EditText(this);
        search.setSingleLine(true);
        search.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        search.setFilters(new InputFilter[] {new InputFilter.LengthFilter(32)});
        search.setHint("Filter levels, for example E4");
        search.setText(campaignFilter);
        search.setSelection(search.length());
        body.addView(search);

        TextView count = new TextView(this);
        count.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        body.addView(count);
        ListView results = new ListView(this);
        body.addView(results);
        ArrayAdapter<String> adapter = new ArrayAdapter<>(this, android.R.layout.simple_list_item_1);
        results.setAdapter(adapter);

        Runnable filter = () -> {
            String query = campaignFilter.trim().toUpperCase(Locale.ROOT);
            List<String> matches = new ArrayList<>();
            for (String map : maps) {
                if (map.toUpperCase(Locale.ROOT).contains(query)) matches.add(map);
            }
            adapter.setNotifyOnChange(false);
            adapter.clear();
            adapter.addAll(matches);
            adapter.notifyDataSetChanged();
            count.setText(matches.isEmpty() ? "No matching levels."
                    : matches.size() + " of " + maps.size() + " levels");
        };
        filter.run();
        search.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int start, int count, int after) {}
            @Override public void onTextChanged(CharSequence s, int start, int before, int count) {
                campaignFilter = s.toString();
                filter.run();
            }
            @Override public void afterTextChanged(Editable editable) {}
        });

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Choose a campaign start level")
                .setView(body)
                .setNegativeButton("Cancel", null)
                .create();
        campaignLevelDialog = dialog;
        dialog.setOnDismissListener(d -> campaignLevelDialog = null);
        results.setOnItemClickListener((parent, row, position, id) -> {
            String label = adapter.getItem(position);
            dialog.dismiss();
            if (label == null || label.equals(selectedCampaignLabel)
                    || !wadId.equals(campaignMapsWadId) || !allMapLabels.contains(label)) return;
            withValidatedLevel(wadId, label, selected -> {
                DoomGame.get().changeCampaignStart(wadId, label, selected.maps);
                WAD_UI.post(() -> {
                    MainActivity activity = wadActiveActivity.get();
                    if (activity == null || !activity.activityAlive
                            || !wadId.equals(activity.campaignMapsWadId)) return;
                    activity.selectedCampaignLabel = Settings.getCampaignStart(
                            activity, wadId, selected.maps);
                    activity.updateCampaignPickerLabel();
                    activity.refreshCampaignSettingFeedback();
                });
            });
        });
        dialog.show();
        if (dialog.getWindow() != null) {
            dialog.getWindow().setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
                    | WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_HIDDEN);
        }
        search.requestFocus();
    }

    private interface ValidatedLevelAction {
        void run(WadLibrary.Selection selected);
    }

    /** Revalidate the selected file off the UI thread before an explicit change. */
    private void withValidatedLevel(String wadId, String label, ValidatedLevelAction action) {
        android.content.Context app = getApplicationContext();
        WAD_IMPORT_EXECUTOR.execute(() -> {
            WadLibrary.Selection selected = null;
            try {
                selected = WadLibrary.getSelected(app);
            } catch (IOException | RuntimeException e) {
                DiagLog.w(TAG, "could not validate game data for level selection", e);
            }
            if (selected != null && wadId.equals(selected.id) && selected.maps.contains(label)
                    && wadId.equals(WadLibrary.selectedId(app)) && !wadOperationInProgress) {
                action.run(selected);
                return;
            }
            WAD_UI.post(() -> {
                MainActivity activity = wadActiveActivity.get();
                if (activity == null || !activity.activityAlive) return;
                activity.showLevelActionFeedback("Game data changed or is unavailable. Choose a level again.");
                activity.requestWadUiSnapshotRefresh(true);
            });
        });
    }

    /**
     * Show or hide the optional cards.
     *
     * The index is captured when the divider is added, so this hides exactly the
     * cards below it and never the setup card, a crash notice or the live state.
     * Hiding the divider itself would leave the button with nothing to explain
     * it, so the divider stays and only its wording changes.
     */
    private void setAdvancedVisible(boolean show) {
        advancedVisible = show;
        if (scroll == null) return;
        LinearLayout root = (LinearLayout) scroll.getChildAt(0);
        if (root == null) return;
        int changed = 0;
        for (int i = 0; i < root.getChildCount(); i++) {
            View child = root.getChildAt(i);
            if (!TAG_OPTIONAL.equals(child.getTag())) continue;
            child.setVisibility(show ? View.VISIBLE : View.GONE);
            changed++;
        }
        DiagLog.i(TAG, "advanced settings " + (show ? "shown" : "hidden")
                + " (" + changed + " cards)");
        if (advancedToggle != null) {
            advancedToggle.setText(show ? "Hide advanced settings"
                    : "Show advanced settings");
        }
        if (advancedDivider != null) {
            advancedDivider.setText(show
                    ? "These change how DoomScape looks or behaves. The defaults "
                      + "are fine."
                    : "The defaults are fine. Nothing here needs changing for "
                      + "DoomScape to work.");
        }
    }

    /** Bring the existing campaign picker into view from the always-visible card. */
    private void revealCampaignPicker() {
        if (campaignCard == null || scroll == null) {
            feedback("The level picker is not ready yet.");
            return;
        }
        setAdvancedVisible(true);
        scroll.post(() -> {
            if (campaignCard != null) {
                scroll.smoothScrollTo(0, campaignCard.getTop());
            }
        });
        feedback("Choose a level under Campaign start, then tap Start at the selected level.");
    }

    private boolean engineResourcesReady() {
        return !preparationFailed && new File(getFilesDir(), "base/root.edf").isFile();
    }

    private boolean selectedWadIsAvailable() {
        if (!WadLibrary.hasSelectedFile(this)) return false;
        WadUiSnapshot snapshot = currentWadUiSnapshot();
        return snapshot == null || snapshot.selection != null;
    }

    private WadUiSnapshot currentWadUiSnapshot() {
        WadUiSnapshot snapshot = wadUiSnapshot;
        return snapshot != null && Objects.equals(snapshot.selectedId, WadLibrary.selectedId(this))
                ? snapshot : null;
    }

    private boolean hasSavedGames() {
        WadUiSnapshot snapshot = wadUiSnapshot;
        return snapshot != null && !snapshot.games.isEmpty();
    }

    /** Send the manual replan and observe progress independently of its acknowledgement. */
    private void nudgeBot() {
        final int generation = ++nudgeGeneration;
        DoomGame game = DoomGame.get();
        String wadId = game.getActiveWadId();
        DoomGame.Telemetry before = game.readCurrentTelemetry();
        if (wadId == null || before == null || !before.hasLevel() || before.bot == 0) {
            showNudgeFeedback("Nudge unavailable. The bot needs a loaded level.");
            return;
        }
        showNudgeFeedback("Requesting a new route…");
        new Thread(() -> {
            String reply = game.sendCommandRaw("replan\n");
            long acceptedAt = android.os.SystemClock.elapsedRealtime();
            DoomGame.Telemetry accepted = game.readCurrentTelemetry();
            runOnUiThread(() -> {
                if (!activityAlive || generation != nudgeGeneration) return;
                if (reply == null) {
                    showNudgeFeedback("The engine did not confirm the nudge.");
                } else if (!"OK".equals(reply)) {
                    showNudgeFeedback("The engine refused the nudge: "
                            + (reply.startsWith("ERR ") ? reply.substring(4) : reply) + ".");
                } else if (accepted != null && accepted.epoch != before.epoch) {
                    showNudgeFeedback("Nudge accepted. The game session changed before the progress check.");
                } else {
                    pollNudge(generation, game, wadId, accepted == null ? before : accepted, acceptedAt);
                }
            });
        }, "doomscape-nudge").start();
    }

    private void showNudgeFeedback(String message) {
        showLifecycleFeedback(liveNudgeFeedback, message);
        showLifecycleFeedback(campaignNudgeFeedback, message);
    }

    /** Measure the bot only while it can run, against the same engine session. */
    private void pollNudge(int generation, DoomGame game, String wadId,
                           DoomGame.Telemetry before, long acceptedAt) {
        if (!activityAlive || generation != nudgeGeneration) return;
        DoomGame.Telemetry now = game.readCurrentTelemetry();
        if (!wadId.equals(game.getActiveWadId()) || (now != null && now.epoch != before.epoch)) {
            showNudgeFeedback("The game session changed before progress could be checked.");
            return;
        }

        boolean paused = game.isAppSuspended()
                || (now != null && (now.paused != 0 || now.suspended != 0));
        if (paused) {
            showNudgeFeedback("Nudge accepted. Waiting for gameplay to resume.");
        } else if (now != null && now.tic > before.tic) {
            if (now.deaths > before.deaths || now.restarts != before.restarts) {
                showNudgeFeedback("Nudge accepted. The bot respawned or the level restarted during the check.");
                return;
            }
            String progress = describeNudgeProgress(before, now);
            if (progress != null) {
                showNudgeFeedback("Nudge accepted. " + progress);
                return;
            }
            if (now.tic - before.tic >= NUDGE_PROGRESS_TICS) {
                showNudgeFeedback("Nudge accepted. No progress observed in four seconds of gameplay.");
                return;
            }
            showNudgeFeedback("Nudge accepted. Checking the bot's progress.");
        } else {
            showNudgeFeedback("Nudge accepted. Waiting for the bot simulation to advance.");
        }

        if (android.os.SystemClock.elapsedRealtime() - acceptedAt >= NUDGE_RESUME_TIMEOUT_MS) {
            showNudgeFeedback(paused ? "Nudge accepted. Gameplay stayed paused during the check."
                    : "Nudge accepted. The progress check did not see enough gameplay.");
            return;
        }
        scroll.postDelayed(() -> pollNudge(generation, game, wadId, before, acceptedAt),
                NUDGE_POLL_INTERVAL_MS);
    }

    static String describeNudgeProgress(DoomGame.Telemetry before, DoomGame.Telemetry now) {
        if (!now.hasLevel()) return null;
        if (!now.map.equals(before.map)) return "The game moved to " + now.map + ".";
        if (now.secrets > before.secrets) return "The bot found a secret.";
        if (now.kills > before.kills) return "The bot made a kill.";
        if (now.items > before.items) return "The bot picked up an item.";
        // Position is signed 16.16 fixed point. A 24-unit displacement filters small jitter.
        long dx = ((long) now.posX - before.posX) / 65536;
        long dy = ((long) now.posY - before.posY) / 65536;
        return dx * dx + dy * dy >= 24 * 24 ? "The bot moved." : null;
    }

    private void confirmLevelStart(String wadId, String label) {
        int skill = Settings.getSkill(this);
        DoomGame game = DoomGame.get();
        new AlertDialog.Builder(this)
                .setTitle("Start at " + label + "?")
                .setMessage("Starting " + label + " at " + Settings.skillName(skill)
                        + " replaces the current run and checkpoint."
                        + (game.isAppSuspended() ? " The level starts when gameplay resumes." : ""))
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Start level", (dialog, which) ->
                        withValidatedLevel(wadId, label, selected -> {
                            String saved = Settings.getCampaignStart(
                                    getApplicationContext(), wadId, selected.maps);
                            Settings.LevelRequest request = label.equals(saved)
                                    ? game.requestLevelAction(wadId, selected.maps,
                                            Settings.LevelAction.START, label, skill)
                                    : null;
                            WAD_UI.post(() -> {
                                MainActivity activity = wadActiveActivity.get();
                                if (activity != null && activity.activityAlive) {
                                    activity.showLevelRequestResult(request);
                                }
                            });
                        }))
                .show();
    }

    private void confirmLevelRestart() {
        DoomGame game = DoomGame.get();
        DoomGame.Telemetry level = game.readCurrentTelemetry();
        String wadId = game.getActiveWadId();
        if (wadId == null || level == null || !level.hasLevel()) {
            showLevelActionFeedback("Restart needs a loaded level.");
            return;
        }
        confirmLevelRestart(wadId, level, Settings.getSkill(this));
    }

    private void confirmLevelRestart(String wadId, DoomGame.Telemetry level, int skill) {
        new AlertDialog.Builder(this)
                .setTitle("Restart " + level.map + "?")
                .setMessage("Restarting at " + Settings.skillName(skill)
                        + " replaces this level's progress and checkpoint.")
                .setNegativeButton("Cancel", null)
                .setPositiveButton("Restart level", (dialog, which) -> restartLevel(wadId, level, skill))
                .show();
    }

    private void restartLevel(String wadId, DoomGame.Telemetry level, int skill) {
        DoomGame game = DoomGame.get();
        DoomGame.Telemetry now = game.readCurrentTelemetry();
        if (!wadId.equals(game.getActiveWadId()) || !sameLoadedLevel(level, now)) {
            showLevelActionFeedback("The current level changed. Review it before restarting.");
        } else {
            requestLevelAction(wadId, game.getActiveWadMaps(), Settings.LevelAction.RESTART, level.map, skill);
        }
    }

    private void chooseCheckpointDifficulty() {
        DoomGame game = DoomGame.get();
        DoomGame.Telemetry level = game.readCurrentTelemetry();
        String wadId = game.getActiveWadId();
        int selected = Settings.getSkill(this);
        if (wadId == null || !game.hasCheckpointDifficultyChoice(level, selected)) {
            refreshLive();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Checkpoint difficulty")
                .setMessage(level.map + " is loaded at " + Settings.skillName(level.skill)
                        + ". Your selected difficulty is " + Settings.skillName(selected)
                        + ". Restarting at the selected difficulty replaces this level's progress and checkpoint.")
                .setNegativeButton("Continue checkpoint", (dialog, which) -> {
                    DoomGame.Telemetry now = game.readCurrentTelemetry();
                    if (wadId.equals(game.getActiveWadId()) && sameLoadedLevel(level, now)) {
                        game.continueCheckpoint(now, selected);
                        feedback("Continuing " + level.map + " at " + Settings.skillName(level.skill) + ".");
                    }
                    refreshLive();
                })
                .setPositiveButton("Restart at selected difficulty", (dialog, which) ->
                        restartLevel(wadId, level, selected))
                .show();
    }

    private static boolean sameLoadedLevel(DoomGame.Telemetry before, DoomGame.Telemetry now) {
        return now != null && now.hasLevel() && before.epoch == now.epoch
                && before.map.equals(now.map) && before.restarts == now.restarts
                && before.skill == now.skill;
    }

    private void requestLevelAction(String wadId, List<String> maps,
                                    Settings.LevelAction action, String map, int skill) {
        Settings.LevelRequest request = DoomGame.get().requestLevelAction(wadId, maps, action, map, skill);
        showLevelRequestResult(request);
    }

    private void showLevelRequestResult(Settings.LevelRequest request) {
        if (request == null) {
            showLevelActionFeedback("The level request could not be saved. Check the available maps.");
            return;
        }
        observeLevelAction(request);
        refreshDifficultyFeedback(DoomGame.get().readCurrentTelemetry());
    }

    private void observeLevelAction(Settings.LevelRequest request) {
        observedLevelRequest = request;
        pollLevelAction(++levelStartGeneration, request, android.os.SystemClock.elapsedRealtime());
    }

    private void pollLevelAction(int generation, Settings.LevelRequest request, long requestedAt) {
        if (!activityAlive || generation != levelStartGeneration) return;
        DoomGame game = DoomGame.get();
        DoomGame.LevelStatus status = game.getLevelStatus(request);
        String target = request.map + " at " + Settings.skillName(request.skill);
        switch (status) {
            case LOADED:
                showLevelActionFeedback(request.action == Settings.LevelAction.RESTART
                        ? "Restarted " + target + "." : "Loaded " + target + ".");
                refreshLive();
                return;
            case CHECKPOINTED:
                showLevelActionFeedback("Completed and checkpointed the request for " + target + ".");
                refreshLive();
                return;
            case REFUSED:
                showLevelActionFeedback("The engine refused the request for " + target + ": "
                        + game.getLevelRefusal(request) + ".");
                return;
            case SUPERSEDED:
                showLevelActionFeedback("A newer level request replaced the request for " + target + ".");
                return;
            case ACCEPTED:
                showLevelActionFeedback(game.isAppSuspended()
                        ? "Accepted. " + target + " is queued until gameplay resumes."
                        : "Accepted. Waiting for the engine to load " + target + ".");
                break;
            case QUEUED:
                showLevelActionFeedback(request.wadId.equals(game.getActiveWadId())
                        ? "Queued. Waiting for the engine to accept the request for " + target + "."
                        : "Queued. " + target + " will start when that game data runs.");
                break;
        }
        if (android.os.SystemClock.elapsedRealtime() - requestedAt < LEVEL_START_CONFIRM_TIMEOUT_MS) {
            scroll.postDelayed(() -> pollLevelAction(generation, request, requestedAt),
                    LEVEL_START_POLL_INTERVAL_MS);
        }
    }

    private void showLevelActionFeedback(String message) {
        showLifecycleFeedback(levelActionFeedback, message);
        if (actionFeedback == null || !message.contentEquals(actionFeedback.getText())) {
            feedback(message);
        }
    }

    /**
     * Make the setup card say what to do next, and offer to do it.
     *
     * Three states, and each one names the single next action rather than
     * listing everything the app can do. A first run that has to work out which
     * of a hundred controls matters is a first run that stalls.
     */
    private void refreshSetupCard() {
        if (setupStatus == null || setupButton == null) return;

        boolean needsGame = !extracting && !selectedWadIsAvailable();
        boolean saved = needsGame && hasSavedGames();
        boolean replaced = wallpaperBinding == WallpaperBinding.NOT_BOUND
                && WallpaperBinding.wasEverApplied(this);
        setupStatus.setTextColor(replaced && !needsGame && !extracting ? HEADING : TEXT);
        setupHelp.setMovementMethod(needsGame && !saved ? LinkMovementMethod.getInstance() : null);

        if (extracting) {
            setSetupStatus("Preparing engine resources…");
            setupHelp.setText("DoomScape copies the engine resources to app storage once.");
            setupButton.setVisibility(View.GONE);
            if (setupProgress != null) setupProgress.setVisibility(View.VISIBLE);
            if (setupProgressText != null) {
                setupProgressText.setVisibility(View.VISIBLE);
            }
            return;
        }

        // Not extracting: the bar has done its job.
        setupButton.setVisibility(View.VISIBLE);
        if (setupProgress != null) setupProgress.setVisibility(View.GONE);
        if (setupProgressText != null) setupProgressText.setVisibility(View.GONE);

        setupButton.setEnabled(!wadOperationInProgress);
        int binding = wallpaperBinding;
        boolean bound = binding == WallpaperBinding.BOUND;

        if (needsGame) {
            // On first run the Game data card may be below the fold, especially
            // with large text. Show import feedback next to the action that ran.
            String notice = wadOperationMessage;
            setSetupStatus(saved ? "Choose a game to continue."
                    : notice != null && !notice.isEmpty() ? notice : "Add a game to get started.");
            setupHelp.setText(saved ? "Each game keeps its own progress."
                    : firstRunGameHelp());
            setupButton.setText(wadOperationInProgress ? "Checking game…"
                    : saved ? "Choose game" : "Import IWAD");
        } else if (!engineResourcesReady()) {
            setSetupStatus("Engine resources need to be prepared.");
            setupHelp.setText("DoomScape copies the engine resources to app storage once.");
            setupButton.setText("Prepare engine resources");
        } else if (!wallpaperPickerAvailable) {
            setSetupStatus(bound ? "DoomScape is set as your wallpaper."
                    : replaced ? "Wallpaper was replaced." : "Game data is ready.");
            setupHelp.setText("Android's live wallpaper picker is unavailable.");
            setupButton.setText("Set as wallpaper");
            setupButton.setEnabled(false);
        } else if (replaced) {
            setSetupStatus("Wallpaper was replaced.");
            setupHelp.setText("Choose DoomScape in the system wallpaper picker to restore it. "
                    + "Your games and settings are still here.");
            setupButton.setText("Set as wallpaper again");
        } else if (!bound) {
            setSetupStatus("Game data is ready.");
            setupHelp.setText(binding == WallpaperBinding.UNKNOWN
                    ? "Android cannot report the current wallpaper on this "
                      + "version, so this may already be set. Setting it again is "
                      + "harmless."
                    : "The last step is to choose DoomScape in the system "
                      + "wallpaper picker.");
            setupButton.setText("Set as wallpaper");
        } else {
            setSetupStatus("DoomScape is set as your wallpaper.");
            setupHelp.setText("Nothing to do. Everything below is optional.");
            setupButton.setText("Set as wallpaper again");
        }
    }

    private void setSetupStatus(String message) {
        if (!message.contentEquals(setupStatus.getText())) setupStatus.setText(message);
    }

    private static CharSequence firstRunGameHelp() {
        String intro = "Download freedoom-0.13.0.zip from the ";
        String release = "Freedoom release";
        SpannableString help = new SpannableString(intro + release
                + " and extract freedoom1.wad (Phase 1). Or copy DOOM.WAD from your own "
                + "Doom or Ultimate Doom installation.\n"
                + "Put the .wad file in Downloads, then tap Import IWAD and select it.");
        int start = intro.length();
        help.setSpan(new URLSpan("https://github.com/freedoom/freedoom/releases/tag/v0.13.0"),
                start, start + release.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
        return help;
    }

    /** Recheck on every resume. Android can replace a wallpaper without notifying us. */
    private void refreshWallpaperBinding() {
        wallpaperPickerAvailable = hasLiveWallpaperPicker();
        wallpaperBinding = WallpaperBinding.state(this);
        boolean everApplied = WallpaperBinding.wasEverApplied(this);
        if (wallpaperBinding == WallpaperBinding.BOUND && !everApplied) {
            WallpaperBinding.markApplied(this);
            DiagLog.i(TAG, "wallpaper binding confirmed");
        }
        refreshApplyState();
        refreshSetupCard();
        if (everApplied && wallpaperBinding == WallpaperBinding.NOT_BOUND) {
            DiagLog.i(TAG, "wallpaper binding lost; offering repair");
        }
    }

    /**
     * Make the primary action reflect whether the wallpaper is already set.
     *
     * WallpaperBinding returns three states rather than two on purpose: below
     * API 34 a static wallpaper reports no info, so "not ours" and "cannot tell"
     * are genuinely different answers. Saying "not applied" when the app cannot
     * know would be a false alarm, so the unknown case keeps the button and only
     * changes the explanation.
     */
    private void refreshApplyState() {
        if (setButton == null) return;

        int state = wallpaperBinding;

        if (!wallpaperPickerAvailable) {
            // No picker at all: the product's one job cannot be done here.
            setButton.setEnabled(false);
            setButton.setText("No live wallpaper picker on this device");
            setStatusLine.setText("This device has no way to set a live wallpaper, "
                    + "so DoomScape cannot be applied here.");
            setStatusLine.setTextColor(0xFFFF8A80);
            return;
        }

        setButton.setEnabled(true);
        switch (state) {
            case WallpaperBinding.BOUND:
                setButton.setText("Set as wallpaper again");
                setStatusLine.setText("DoomScape is set as your wallpaper.");
                setStatusLine.setTextColor(0xFF81C784);
                break;
            case WallpaperBinding.NOT_BOUND:
                setButton.setText("Set as wallpaper");
                setStatusLine.setText("Not currently your wallpaper.");
                setStatusLine.setTextColor(MUTED);
                break;
            default:
                setButton.setText("Set as wallpaper");
                setStatusLine.setText(
                        "Cannot confirm the current wallpaper on this Android version.");
                setStatusLine.setTextColor(MUTED);
                break;
        }
    }

    /**
     * Whether the system can respond to the apply intent at all.
     *
     * ACTION_CHANGE_LIVE_WALLPAPER can be absent or hijacked on some OEM
     * launchers and inside work profiles. The old code called startActivity and
     * only handled the exception, so on such a device the app's single action
     * failed and the product looked broken with a message as the only clue.
     */
    private boolean hasLiveWallpaperPicker() {
        try {
            android.content.pm.PackageManager pm = getPackageManager();
            return !pm.queryIntentActivities(WallpaperBinding.applyIntent(this),
                    android.content.pm.PackageManager.MATCH_DEFAULT_ONLY).isEmpty();
        } catch (Exception e) {
            DiagLog.w(TAG, "could not query the wallpaper picker", e);
            return true;   // assume yes; the exception path still reports
        }
    }

    /**
     * Write the current engine frame to a PNG in the app's external Pictures
     * directory. Runs off the UI thread: the frame copy is up to a few
     * megabytes and the encode is tens of milliseconds.
     */
    private void saveScreenshot() {
        feedback("Capturing frame...");
        new Thread(() -> {
            android.graphics.Bitmap bmp = DoomGame.get().captureFrame();
            if (bmp == null) {
                runOnUiThread(() -> feedback(
                        "No frame available yet. Apply the wallpaper and let the "
                        + "game start, then try again."));
                return;
            }
            DoomGame.Telemetry t = DoomGame.get().readTelemetry();

            String map = (t != null && t.map != null && !t.map.isEmpty()) ? t.map : "unknown";
            int levelSeconds = t != null ? t.levelTime / 35 : 0;
            int health = t != null ? t.health : 0;

            File dir = getExternalFilesDir(android.os.Environment.DIRECTORY_PICTURES);
            if (dir == null) {
                // External storage is not mounted. Fall back to internal so the
                // capture is not simply lost.
                dir = new File(getFilesDir(), "Pictures");
            }
            if (!dir.exists() && !dir.mkdirs()) {
                final File badDir = dir;
                bmp.recycle();
                runOnUiThread(() -> feedback(
                        "Could not create " + badDir.getAbsolutePath()));
                return;
            }

            // Name carries everything needed to identify the shot later:
            // map, wall-clock timestamp, level time and health.
            String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss",
                    java.util.Locale.US).format(new java.util.Date());
            String name = "doomscape_" + map + "_" + stamp
                    + "_t" + levelSeconds + "s_hp" + health + ".png";
            File out = new File(dir, name);

            boolean ok = false;
            try (FileOutputStream fos = new FileOutputStream(out)) {
                ok = bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, fos);
                fos.flush();
            } catch (IOException e) {
                DiagLog.e(TAG, "screenshot write failed", e);
            } finally {
                bmp.recycle();
            }

            final boolean wrote = ok;
            final File shot = out;
            runOnUiThread(() -> {
                if (!wrote) {
                    feedback("Could not write the screenshot.");
                    return;
                }
                /*
                 * Report that it worked AND offer to send it.
                 *
                 * The previous version printed the absolute path, which on
                 * Android 11+ points into Android/data — a location most apps and
                 * every file manager are blocked from opening. The message read
                 * as success while leaving the user with nothing they could use.
                 * A capture is only useful if it can leave the app.
                 */
                feedback("Screenshot saved.");
                shareScreenshot(shot);
            });
        }).start();
    }

    /**
     * Show the bundled third-party notices.
     *
     * Read from assets/legal rather than hardcoded, so the notices the user sees
     * are byte-for-byte the ones the build packaged and the proof script checks.
     */
    private void showLicences() {
        StringBuilder sb = new StringBuilder();
        String[] files = {"NOTICE.txt", "AUTHORS-AutoDoom", "AUTHORS", "COPYING-EE",
                          "COPYING-eternity.txt", "COPYING-freedoom.txt", "LICENSE-SDL2.txt",
                          "LICENSE-SDL_mixer.txt", "LICENSE-SDL_net.txt",
                          "LICENSE-Live-Doom.txt", "LICENSE.LGPL-2.1.txt",
                          "LICENSE-libpng.txt", "LICENSE-zlib.txt"};
        for (String name : files) {
            try (InputStream in = getAssets().open("legal/" + name)) {
                byte[] buf = new byte[16384];
                int n;
                sb.append("\n\n===== ").append(name).append(" =====\n\n");
                while ((n = in.read(buf)) > 0) sb.append(new String(buf, 0, n, "UTF-8"));
            } catch (IOException e) {
                sb.append("\n\n[").append(name).append(": not readable]\n");
            }
        }

        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle("Licences and notices");
        b.setMessage(sb.toString());
        b.setPositiveButton("Close", null);
        b.show();
    }

    /**
     * Show the live frame header, decoded.
     *
     * Every row is "field | raw | meaning". The point is that a field the app
     * never reads still appears, because the questions worth asking are usually
     * about a field nobody has looked at yet — the red/blue investigation turned
     * on exactly that.
     *
     * The state and header blocks come from {@link DiagSnapshot} rather than
     * being assembled here, so this dialog, a crash report and a shared bundle
     * cannot describe the same engine differently. Only the offset listings —
     * which are specific to this diagnostic — are built locally.
     */
    private void showHeaderInspector() {
        StringBuilder sb = new StringBuilder();

        sb.append(DiagSnapshot.engineStateText(this));

        sb.append("\nGenerated offsets (from src/bridge.h)\n");
        sb.append("  DD_VERSION ").append(HeaderOffsets.VERSION_VALUE)
          .append(", header ").append(HeaderOffsets.HEADER_SIZE)
          .append(" B, struct ").append(HeaderOffsets.STRUCT_SIZE).append(" B\n");

        sb.append(DiagSnapshot.frameHeaderText());

        sb.append("\nOffsets in use\n");
        sb.append("  WRITER_BEAT_MS ").append(HeaderOffsets.WRITER_BEAT_MS)
          .append("  EPOCH ").append(HeaderOffsets.EPOCH)
          .append("  SUSPENDED ").append(HeaderOffsets.SUSPENDED).append('\n');

        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle("Frame header inspector");
        b.setMessage(sb.toString());
        b.setPositiveButton("Close", null);
        b.setNeutralButton("Reset faults", (d, w) -> {
            EngineHealth.clearFaults(MainActivity.this);
            feedback("Fault breaker cleared.");
        });
        /*
         * A deliberate crash, so the recorder can be verified end to end.
         *
         * It lives in this dialog because the dialog is already the developer
         * surface (five taps on the subtitle), and because a report path nobody
         * has ever exercised is not known to work — the whole reason this
         * release exists is that failures here were invisible. Labelled as a
         * test so it cannot be mistaken for a feature.
         */
        b.setNegativeButton("Test crash", (d, w) -> {
            DiagLog.w(TAG, "crash-recorder test requested from the inspector");
            throw new RuntimeException("DoomScape crash-recorder test (deliberate)");
        });
        b.show();
    }

    // ---- diagnostics ------------------------------------------------------

    /**
     * Refresh the diagnostics summary line and the crash notice.
     *
     * Reports the logger's own health as well as its contents: a log that is
     * silently not being written looks exactly like a log with nothing in it,
     * and those two mean opposite things.
     */
    private void refreshDiagSummary() {
        if (diagSummary != null) {
            DIAGNOSTICS_WORKER.execute(() -> {
                int entries = DiagLog.all().size();
                StringBuilder sb = new StringBuilder();
                sb.append(entries).append(" entries, ")
                  .append(DiagLog.allFiles().size()).append(" file(s)\n")
                  .append(DiagLog.stats()).append('\n');
                if (DiagLog.failedWrites() > 0) {
                    sb.append("WARNING: ").append(DiagLog.failedWrites())
                      .append(" write(s) failed — the log may be incomplete\n");
                }
                int secs = Settings.getDiagSampleSeconds(getApplicationContext());
                sb.append("sampling: ").append(secs <= 0 ? "off" : "every " + secs + "s");
                if (!EngineFaults.isAvailable()) sb.append("  (engine capture unavailable)");
                String trace = DoomWallpaperService.LastFrameTrace.get();
                if (trace != null && !trace.startsWith("not traced")) {
                    sb.append("\nlast frame trace: ").append(trace);
                }
                runOnUiThread(() -> {
                    if (!isFinishing() && !isDestroyed() && diagSummary != null) {
                        diagSummary.setText(sb.toString());
                    }
                });
            });
        }

        if (engineExitRow != null && engineExitText != null) {
            boolean dead = EngineFaults.hasExited();
            engineExitRow.setVisibility(dead ? View.VISIBLE : View.GONE);
            if (dead) {
                engineExitText.setText("The game engine has stopped and will not "
                        + "recover on its own. Restarting DoomScape brings it back.");
            }
        }

        if (crashCard != null && crashText != null) {
            String pending = CrashRecorder.describePending(this);
            boolean show = pending != null;
            crashCard.setVisibility(show ? View.VISIBLE : View.GONE);
            if (show) crashText.setText(pending);
        }
    }

    /** Show the most recent crash report, or say there is none. */
    private void showCrashReport() {
        File f = CrashRecorder.pendingReport(this);
        if (f == null) {
            List<File> all = CrashRecorder.list(this);
            f = all.isEmpty() ? null : all.get(0);
        }
        String text = f == null ? null : CrashRecorder.read(f);
        if (text == null) {
            feedback("No crash report on file.");
            return;
        }
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle("Crash report" + (f != null ? " — " + f.getName() : ""));
        b.setMessage(text);
        b.setPositiveButton("Close", null);
        b.setNeutralButton("Preview diagnostics", (d, w) -> showDiagnosticsPreview());
        b.show();
    }

    /**
     * Show the log, newest last, with a severity filter.
     *
     * The filter matters more than it looks: the interesting line in a report is
     * usually the only WARN in a page of INFO samples, and scrolling for it by
     * eye is how a report gets misread.
     */
    private void showLogViewer() {
        final java.util.List<DiagLog.Entry> all = DiagLog.tail(300);
        if (all.isEmpty()) {
            android.app.AlertDialog.Builder empty =
                    new android.app.AlertDialog.Builder(this);
            empty.setTitle("Diagnostic log");
            empty.setMessage("No entries yet.\n\n" + DiagLog.stats());
            empty.setPositiveButton("Close", null);
            empty.show();
            return;
        }

        final CharSequence[] filters = {"All", "Warnings and errors", "Errors only"};
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle("Diagnostic log (" + all.size() + " entries)");
        b.setItems(filters, (d, which) -> {
            int minLevel = which == 2 ? DiagLogCore.ERROR
                         : which == 1 ? DiagLogCore.WARN
                                      : DiagLogCore.DEBUG;
            StringBuilder sb = new StringBuilder();
            int shown = 0;
            for (DiagLog.Entry e : all) {
                if (!DiagLogCore.passes(e.level, minLevel)) continue;
                shown++;
                sb.append(clockTime(e.wallMs)).append(' ')
                  .append(e.levelName()).append(' ')
                  .append(e.tag).append(": ").append(e.message).append('\n');
            }
            if (shown == 0) sb.append("(nothing at this level)\n");
            android.app.AlertDialog.Builder v = new android.app.AlertDialog.Builder(this);
            v.setTitle(filters[which] + " — " + shown + " of " + all.size());
            v.setMessage(sb.toString());
            v.setPositiveButton("Close", null);
            v.show();
        });
        b.show();
    }

    /** Copy the current snapshot to the clipboard. */
    private void copyDiagnostics() {
        DIAGNOSTICS_WORKER.execute(() -> {
            try {
                DiagSnapshot.refreshDamageHistory(true);
                String text = DiagSnapshot.build(getApplicationContext());
                runOnUiThread(() -> copyDiagnostics(text));
            } catch (RuntimeException e) {
                DiagLog.e(TAG, "copy diagnostics failed", e);
                runOnUiThread(() -> feedback("Could not copy diagnostics."));
            }
        });
    }

    private void copyDiagnostics(String text) {
        if (isFinishing() || isDestroyed()) return;
        try {
            android.content.ClipboardManager clipboard = (android.content.ClipboardManager)
                    getSystemService(CLIPBOARD_SERVICE);
            if (clipboard == null) {
                feedback("No clipboard available.");
                return;
            }
            android.content.ClipData clip =
                    android.content.ClipData.newPlainText("DoomScape diagnostics", text);
            if (Build.VERSION.SDK_INT >= 33) {
                android.os.PersistableBundle extras = new android.os.PersistableBundle();
                extras.putBoolean(android.content.ClipDescription.EXTRA_IS_SENSITIVE, true);
                clip.getDescription().setExtras(extras);
            }
            clipboard.setPrimaryClip(clip);
            feedback("Diagnostics copied (" + text.length() + " characters).");
            DiagLog.i(TAG, "diagnostics copied to the clipboard");
        } catch (RuntimeException e) {
            DiagLog.e(TAG, "copy diagnostics failed", e);
            feedback("Could not copy diagnostics.");
        }
    }

    /** Build the export on a worker and show the exact text that can be shared. */
    private void showDiagnosticsPreview() {
        if (diagnosticsPending || diagnosticsDialog != null) return;
        diagnosticsPending = true;
        DIAGNOSTICS_WORKER.execute(() -> {
            try {
                DiagSnapshot.refreshDamageHistory(true);
                String text = DiagSnapshot.buildExport(getApplicationContext());
                runOnUiThread(() -> {
                    diagnosticsPending = false;
                    showDiagnosticsPreview(text, -1);
                });
            } catch (RuntimeException e) {
                DiagLog.e(TAG, "diagnostics preview failed", e);
                runOnUiThread(() -> {
                    diagnosticsPending = false;
                    if (!isDestroyed() && !isFinishing()) {
                        feedback("Could not build the diagnostics bundle.");
                    }
                });
            }
        });
    }

    // Retain only the reviewed text and its reading position during a resize.
    // A diagnostics report is private and may exceed the saved-state size limit.
    private static final class DiagnosticsReview {
        final String text;
        final int offset;
        DiagnosticsReview(String text, int offset) {
            this.text = text;
            this.offset = offset;
        }
    }

    private boolean diagnosticsPending;
    private AlertDialog diagnosticsDialog;
    private ScrollView diagnosticsScroll;
    private TextView diagnosticsBody;

    @Override
    public Object onRetainNonConfigurationInstance() {
        // Until a report has actually been displayed the new activity can rebuild it.
        if (diagnosticsPending) return new DiagnosticsReview(null, -1);
        if (diagnosticsDialog == null || !diagnosticsDialog.isShowing()) return null;
        android.text.Layout layout = diagnosticsBody.getLayout();
        int y = diagnosticsScroll.getScrollY() - diagnosticsBody.getTop();
        int offset = layout == null || y < 0 ? -1
                : layout.getLineStart(layout.getLineForVertical(y));
        return new DiagnosticsReview(diagnosticsBody.getText().toString(), offset);
    }

    private void showDiagnosticsPreview(String text, int offset) {
        if (isFinishing() || isDestroyed() || diagnosticsDialog != null) return;
        if (text == null || text.isEmpty()) {
            feedback("The diagnostics bundle is empty.");
            return;
        }

        LinearLayout contents = new LinearLayout(this);
        contents.setOrientation(LinearLayout.VERTICAL);
        contents.setPadding(dp(12), dp(8), dp(12), dp(8));

        TextView notice = new TextView(this);
        notice.setText(DIAGNOSTICS_CONTENT);
        notice.setTextColor(TEXT);
        notice.setPadding(0, 0, 0, dp(8));
        contents.addView(notice);

        TextView body = new TextView(this);
        body.setText(text);
        body.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        body.setTextColor(TEXT);
        body.setTextIsSelectable(true);
        contents.addView(body);

        ScrollView scroller = new ScrollView(this);
        scroller.setBackgroundColor(CARD);
        scroller.addView(contents);

        diagnosticsBody = body;
        diagnosticsScroll = scroller;
        diagnosticsDialog = new AlertDialog.Builder(this)
                .setTitle("Diagnostics preview — " + text.length() + " characters")
                .setView(scroller)
                .setPositiveButton("Close", null)
                .setNeutralButton("Share this", (d, w) -> shareDiagnostics(text))
                .create();
        diagnosticsDialog.setOnDismissListener(d -> {
            diagnosticsDialog = null;
            diagnosticsScroll = null;
            diagnosticsBody = null;
        });
        if (offset >= 0) {
            scroller.getViewTreeObserver().addOnGlobalLayoutListener(
                    new ViewTreeObserver.OnGlobalLayoutListener() {
                        @Override public void onGlobalLayout() {
                            android.text.Layout layout = body.getLayout();
                            if (layout == null) return;
                            scroller.getViewTreeObserver().removeOnGlobalLayoutListener(this);
                            scroller.scrollTo(0, body.getTop()
                                    + layout.getLineTop(layout.getLineForOffset(offset)));
                        }
                    });
        }
        diagnosticsDialog.show();
    }

    private void shareDiagnostics(String previewText) {
        DIAGNOSTICS_WORKER.execute(() -> {
            try {
                File dir = DiagProvider.exportDir(getApplicationContext());
                if (!dir.isDirectory() && !dir.mkdirs()) {
                    throw new IOException("Could not create the export directory.");
                }
                String stamp = new java.text.SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                        .format(new java.util.Date());
                File out = File.createTempFile("doomscape-diagnostics-" + stamp + "-", ".txt", dir);
                try (OutputStream stream = new FileOutputStream(out)) {
                    stream.write(previewText.getBytes(StandardCharsets.UTF_8));
                }
                pruneExports(dir, out);
                runOnUiThread(() -> openDiagnosticsShare(out));
            } catch (Exception e) {
                DiagLog.e(TAG, "share diagnostics failed", e);
                runOnUiThread(() -> feedback("Could not prepare diagnostics for sharing."));
            }
        });
    }

    private void openDiagnosticsShare(File out) {
        if (isFinishing() || isDestroyed()) return;
        try {
            Uri uri = DiagProvider.uriFor(out);
            Intent send = new Intent(Intent.ACTION_SEND);
            send.setType("text/plain");
            send.putExtra(Intent.EXTRA_STREAM, uri);
            send.putExtra(Intent.EXTRA_SUBJECT, "DoomScape diagnostics");
            send.setClipData(android.content.ClipData.newRawUri("DoomScape diagnostics", uri));
            send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(Intent.createChooser(send, "Share diagnostics"));
            DiagLog.i(TAG, "diagnostic share chooser opened");
        } catch (RuntimeException e) {
            DiagLog.e(TAG, "share diagnostics failed", e);
            feedback("Could not open the share chooser.");
        }
    }

    /** Retain the new export and the four most recent previous exports. */
    private static void pruneExports(File dir, File current) {
        try {
            File[] others = dir.listFiles(file -> !current.equals(file));
            if (others == null || others.length <= 4) return;
            java.util.Arrays.sort(others, (a, b) -> Long.compare(a.lastModified(), b.lastModified()));
            for (int i = 0; i < others.length - 4; i++) others[i].delete();
        } catch (RuntimeException ignored) {
            // An export remains usable if retention cleanup fails.
        }
    }

    /** Confirm, then delete the log and the crash reports. */
    private void confirmClearLog() {
        android.app.AlertDialog.Builder b = new android.app.AlertDialog.Builder(this);
        b.setTitle("Clear diagnostics?");
        b.setMessage("Deletes the stored log and any crash reports. "
                + "This cannot be undone, and a report you have not shared yet "
                + "will be lost.");
        b.setPositiveButton("Clear", (d, w) -> {
            // Through DiagLog, not by deleting the files here: it owns the open
            // descriptor, and deleting a file that is still open would leave the
            // writer appending to an unlinked inode — the log would look empty
            // while still growing.
            int removed = DiagLog.deleteAll();
            for (File f : CrashRecorder.list(this)) {
                if (f.delete()) removed++;
            }
            CrashRecorder.acknowledge(this);
            DiagLog.write(DiagLogCore.INFO, TAG, "diagnostics cleared by the user");
            refreshDiagSummary();
            feedback("Diagnostics cleared (" + removed + " file(s)).");
        });
        b.setNegativeButton("Cancel", null);
        b.show();
    }

    /** Wall-clock time of an entry, for the log viewer. */
    private static String clockTime(long wallMs) {
        return new java.text.SimpleDateFormat("HH:mm:ss", java.util.Locale.US)
                .format(new java.util.Date(wallMs));
    }

    /** A duration a human can read at a glance, from seconds. */
    private static String formatDuration(int seconds) {
        if (seconds < 60) return seconds + "s";
        int m = seconds / 60;
        if (m < 60) return m + "m " + (seconds % 60) + "s";
        int hrs = m / 60;
        return hrs + "h " + (m % 60) + "m";
    }

    private static void row(StringBuilder sb, String name, Object value) {
        sb.append("  ").append(name).append(" = ").append(value).append('\n');
    }

    /**
     * Offer the captured PNG to another app.
     *
     * Uses the app's own provider so the URI is a {@code content://} one that the
     * receiving app can actually open, with a temporary read grant rather than a
     * permission. Entirely offline: the chooser is the system's.
     */
    private void shareScreenshot(File shot) {
        try {
            android.net.Uri uri = ScreenshotProvider.uriFor(shot);
            android.content.Intent send = new android.content.Intent(
                    android.content.Intent.ACTION_SEND);
            send.setType("image/png");
            send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
            send.setClipData(android.content.ClipData.newRawUri("DoomScape screenshot", uri));
            send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
            startActivity(android.content.Intent.createChooser(send, "Share screenshot"));
        } catch (Throwable t) {
            // A missing chooser must not undo a successful capture.
            DiagLog.w(TAG, "could not open the share sheet", t);
            feedback("Screenshot saved to the app's Pictures folder.");
        }
    }

    /** Open the system picker. Binding history comes from Android on resume. */
    private void applyWallpaper() {
        if (wadOperationInProgress || extracting) return;
        if (!selectedWadIsAvailable()) {
            if (hasSavedGames()) {
                showImportedWadChoices();
            } else {
                openIwadDocumentPicker();
            }
            return;
        }
        if (!engineResourcesReady()) {
            requestPreparation(true);
            return;
        }
        if (!wallpaperPickerAvailable) return;
        try {
            startActivity(WallpaperBinding.applyIntent(this));
        } catch (Exception e) {
            DiagLog.e(TAG, "apply failed", e);
            refreshWallpaperBinding();
            feedback("Could not open the live wallpaper picker.");
        }
    }

    /** Add the compact, offline game-data selector near first-run setup. */
    private void addGameDataCard(LinearLayout root) {
        LinearLayout dataCard = card(root);
        dataCard.addView(sectionLabel("Game data"));

        gameDataSummary = new TextView(this);
        gameDataSummary.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        gameDataSummary.setTextColor(TEXT);
        dataCard.addView(gameDataSummary);

        gameDataNotice = new TextView(this);
        gameDataNotice.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
        gameDataNotice.setTextColor(MUTED);
        gameDataNotice.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        gameDataNotice.setPadding(0, dp(4), 0, 0);
        gameDataNotice.setVisibility(View.GONE);
        dataCard.addView(gameDataNotice);

        LinearLayout choices = new LinearLayout(this);
        choices.setOrientation(LinearLayout.HORIZONTAL);
        importIwadButton = actionButton("Import IWAD");
        importIwadButton.setOnClickListener(v -> openIwadDocumentPicker());
        LinearLayout.LayoutParams importLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        importLp.rightMargin = dp(4);
        choices.addView(importIwadButton, importLp);

        selectImportedIwadButton = actionButton("Choose game");
        selectImportedIwadButton.setOnClickListener(v -> showImportedWadChoices());
        LinearLayout.LayoutParams selectLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        selectLp.leftMargin = dp(4);
        choices.addView(selectImportedIwadButton, selectLp);
        dataCard.addView(choices);

        gameDataSummary.setText("Checking local game data…");
        selectImportedIwadButton.setEnabled(false);
        refreshGameDataCard();
    }

    /** Render the cached IWAD metadata and refresh the first-run action. */
    private void refreshGameDataCard() {
        if (gameDataSummary == null) return;
        refreshSetupCard();

        DoomGame game = DoomGame.get();
        updateGameDataNotice();
        WadUiSnapshot snapshot = currentWadUiSnapshot();
        if (snapshot == null) {
            gameDataSummary.setText("Checking local game data…");
            setGameDataButtonsEnabled(!wadOperationInProgress, false);
            return;
        }

        String selectedId = snapshot.selectedId;
        String selectedName = snapshot.selectedName;
        boolean selectedMissing = snapshot.selectedError != null;

        boolean running = game.isEngineStarted();
        String runningId = game.getActiveWadId();
        String runningName = game.getRunningWadName();
        boolean engineExited = false;
        try {
            engineExited = DoomEngine.nativeEngineHasExited();
        } catch (RuntimeException ignored) {
            // Keep the last available running-state signal if native status is unavailable.
        }
        StringBuilder state = new StringBuilder();
        if (selectedId == null && !selectedMissing) {
            state.append("Choose one game to start. Freedoom Phase 1, Doom and Ultimate Doom "
                    + "are supported. Extract ZIP files before importing.");
        } else {
            state.append("Selected: ").append(selectedName);
        }
        if (running && engineExited) {
            state.append("\nEngine exited. The selected data will be used after restart.");
        } else if (!running) {
            if (selectedId != null && !selectedMissing) state.append("\nReady to play.");
        } else if (runningId != null && runningId.equals(selectedId)) {
            state.append("\nRunning: ")
                    .append(wadLabel(runningId, runningName));
        } else {
            String activeName = runningName;
            if (activeName == null || activeName.trim().isEmpty()) {
                activeName = runningId == null ? "current IWAD" : runningId;
            }
            state.append("\nRunning: ").append(activeName)
                    .append(". Switching requires a confirmed checkpoint and restart.");
        }
        if (selectedMissing) {
            state.append("\nRe-import the file or select another IWAD.\n")
                    .append(snapshot.selectedError);
        }
        gameDataSummary.setText(state.toString());

        // On first run the primary setup button already opens the picker.
        boolean firstRun = snapshot.games.isEmpty() && !selectedMissing && selectedId == null;
        importIwadButton.setVisibility(firstRun ? View.GONE : View.VISIBLE);
        selectImportedIwadButton.setVisibility(firstRun ? View.GONE : View.VISIBLE);
        setGameDataButtonsEnabled(!wadOperationInProgress, !snapshot.games.isEmpty());
    }

    private void updateGameDataNotice() {
        String message = wadOperationMessage;
        if (message == null || message.isEmpty()
                || (setupStatus != null && message.contentEquals(setupStatus.getText()))) {
            gameDataNotice.setVisibility(View.GONE);
            return;
        }
        if (!message.contentEquals(gameDataNotice.getText())) gameDataNotice.setText(message);
        gameDataNotice.setVisibility(View.VISIBLE);
    }

    private void setGameDataButtonsEnabled(boolean enabled, boolean hasImported) {
        if (importIwadButton != null) importIwadButton.setEnabled(enabled);
        if (selectImportedIwadButton != null) {
            selectImportedIwadButton.setEnabled(enabled && hasImported);
        }
    }

    /** Read and validate WAD metadata on the worker executor, then render on main. */
    private void requestWadUiSnapshotRefresh(boolean refreshMaps) {
        synchronized (WAD_STATE_LOCK) {
            if (refreshMaps) wadSnapshotRefreshMaps = true;
            if (wadSnapshotLoading) {
                wadSnapshotRefreshAgain = true;
                return;
            }
            wadSnapshotLoading = true;
        }
        final android.content.Context app = getApplicationContext();
        WAD_IMPORT_EXECUTOR.execute(() -> {
            WadUiSnapshot snapshot = readWadUiSnapshot(app);
            boolean refreshCampaign;
            boolean repeat;
            synchronized (WAD_STATE_LOCK) {
                wadUiSnapshot = snapshot;
                wadSnapshotLoading = false;
                refreshCampaign = wadSnapshotRefreshMaps;
                wadSnapshotRefreshMaps = false;
                repeat = wadSnapshotRefreshAgain;
                wadSnapshotRefreshAgain = false;
            }
            WAD_UI.post(() -> {
                MainActivity activity = wadActiveActivity.get();
                if (activity == null || !activity.activityAlive) return;
                activity.refreshGameDataCard();
                if (refreshCampaign) activity.refreshCampaignMaps();
                activity.showPendingWadSelectionIfReady();
                if (wadListDialogPending) activity.showImportedWadChoices();
            });
            if (repeat) {
                WAD_UI.post(() -> {
                    MainActivity activity = wadActiveActivity.get();
                    if (activity != null && activity.activityAlive) {
                        activity.requestWadUiSnapshotRefresh(false);
                    }
                });
            }
        });
    }

    private static WadUiSnapshot readWadUiSnapshot(android.content.Context context) {
        String selectedId = null;
        String selectedName = "None";
        String selectedError = null;
        WadLibrary.Selection selected = null;
        try {
            selectedId = WadLibrary.selectedId(context);
            if (selectedId != null) selected = WadLibrary.resolve(context, selectedId);
            if (selected != null) selectedName = wadLabel(selected.id, selected.displayName);
        } catch (IOException | RuntimeException e) {
            selectedError = conciseError(e);
            selectedName = "Unavailable IWAD";
        }
        List<WadLibrary.Entry> games = java.util.Collections.emptyList();
        try {
            games = WadLibrary.listGames(context);
        } catch (RuntimeException e) {
            DiagLog.w(TAG, "could not read game list", e);
        }
        return new WadUiSnapshot(selectedId, selectedName, selectedError, selected, games);
    }

    private static String wadLabel(String id, String name) {
        if (name != null && !name.trim().isEmpty()) return name;
        if (id == null || id.isEmpty()) return "imported IWAD";
        return "Imported IWAD " + id.substring(0, Math.min(8, id.length()));
    }

    /** Open Android's local-only document picker; no broad storage permission is used. */
    private void openIwadDocumentPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("*/*");
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_IWAD_DOCUMENT);
        } catch (Exception e) {
            wadOperationMessage = "Could not open the local document picker: " + conciseError(e);
            refreshGameDataCard();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_IWAD_DOCUMENT || resultCode != RESULT_OK) return;
        Uri uri = data == null ? null : data.getData();
        if (uri == null) {
            wadOperationMessage = "The picker returned no file. Nothing was changed.";
            refreshGameDataCard();
            return;
        }
        importSelectedDocument(uri);
    }

    /** Copy, validate and hash a picked IWAD off the UI thread. */
    private void importSelectedDocument(Uri uri) {
        if (wadOperationInProgress) return;
        wadOperationInProgress = true;
        wadOperationStatus = "IMPORTING";
        wadOperationMessage = "Importing and checking the local IWAD…";
        refreshGameDataCard();
        final android.content.Context app = getApplicationContext();
        WAD_IMPORT_EXECUTOR.execute(() -> {
            String message;
            try {
                WadLibrary.Entry entry = WadLibrary.importDocument(app, uri);
                // Select the first game through the same path as an explicit
                // choice. Never switch away from an existing game on import.
                String selected = WadLibrary.selectedId(app);
                if (selected == null) {
                    synchronized (WAD_STATE_LOCK) {
                        wadPendingSelectionId = entry.id;
                        wadPendingSelectionName = entry.displayName;
                    }
                }
                if (entry.repaired) {
                    message = "Repaired " + entry.displayName + ". Progress is unchanged.";
                } else if (entry.id.equals(selected)) {
                    message = "Already selected. Progress is unchanged.";
                } else if (selected == null) {
                    message = "Selecting " + entry.displayName + "…";
                } else {
                    message = entry.displayName + " is available. Tap Choose game to switch.";
                }
            } catch (Exception e) {
                message = "Import failed. " + conciseError(e) + "\nYour games are unchanged.";
            }
            wadOperationInProgress = false;
            wadOperationStatus = "";
            wadOperationMessage = message;
            refreshActiveWadActivity(true);
        });
    }

    private static String conciseError(Exception e) {
        String message = e.getMessage();
        if (message == null || message.trim().isEmpty()) return e.getClass().getSimpleName();
        message = message.replace('\n', ' ').trim();
        return message.length() > 140 ? message.substring(0, 137) + "…" : message;
    }

    private static void refreshActiveWadActivity(boolean refreshMaps) {
        WAD_UI.post(() -> {
            MainActivity activity = wadActiveActivity.get();
            if (activity == null || !activity.activityAlive) return;
            activity.refreshGameDataCard();
            activity.requestWadUiSnapshotRefresh(refreshMaps);
            activity.showPendingWadSelectionIfReady();
        });
    }

    private void showImportedWadChoices() {
        if (wadOperationInProgress) return;
        WadUiSnapshot snapshot = wadUiSnapshot;
        if (snapshot == null || wadSnapshotLoading) {
            wadListDialogPending = true;
            wadOperationMessage = "Loading games…";
            refreshGameDataCard();
            requestWadUiSnapshotRefresh(false);
            return;
        }
        List<WadLibrary.Entry> entries = snapshot.games;
        wadListDialogPending = false;
        if (entries.isEmpty()) {
            wadOperationMessage = "Import a local IWAD first.";
            refreshGameDataCard();
            return;
        }

        String selectedId = snapshot.selectedId;
        String[] labels = new String[entries.size()];
        int checked = -1;
        for (int i = 0; i < entries.size(); i++) {
            WadLibrary.Entry entry = entries.get(i);
            labels[i] = wadLabel(entry.id, entry.displayName)
                    + (entry.id.equals(selectedId) ? "  (selected)" : "");
            if (entry.id.equals(selectedId)) checked = i;
        }
        new AlertDialog.Builder(this)
                .setTitle("Choose game")
                .setSingleChoiceItems(labels, checked, (dialog, which) -> {
                    WadLibrary.Entry entry = entries.get(which);
                    requestWadSelection(entry.id,
                            wadLabel(entry.id, entry.displayName));
                    dialog.dismiss();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    /** Store the requested choice so rotation can recreate a pending confirmation. */
    private void requestWadSelection(String id, String name) {
        synchronized (WAD_STATE_LOCK) {
            wadPendingSelectionId = id;
            wadPendingSelectionName = name;
        }
        showPendingWadSelectionIfReady();
    }

    private void showPendingWadSelectionIfReady() {
        if (!activityAlive || wadConfirmDialogShowing || wadOperationInProgress) return;
        final String id;
        final String name;
        synchronized (WAD_STATE_LOCK) {
            id = wadPendingSelectionId;
            name = wadPendingSelectionName;
        }
        if (id == null) return;

        DoomGame game = DoomGame.get();
        String runningId = game.getActiveWadId();
        boolean nativeExited = false;
        try {
            nativeExited = DoomEngine.nativeEngineHasExited();
        } catch (Throwable ignored) {
            // DoomEngine is initialized by this Activity; keep the safer dialog
            // path if the native status cannot be read here.
            nativeExited = true;
        }
        boolean endsCurrentProcess = (game.isEngineStarted() || nativeExited)
                && (runningId == null || !runningId.equals(id));
        if (!endsCurrentProcess) {
            clearPendingWadSelection(id);
            beginWadSwitch(id, name);
            return;
        }

        AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle("Switch game data?")
                .setMessage("DoomScape checkpoints the current run before restarting "
                        + "when the engine is live. If a live engine cannot acknowledge "
                        + "the checkpoint, the switch is canceled. If it has already "
                        + "exited, saved files are left untouched. Existing save data "
                        + "is kept.")
                .setNegativeButton("Cancel", (d, which) ->
                        clearPendingWadSelection(id))
                .setPositiveButton("Checkpoint and switch", null)
                .create();
        dialog.setOnShowListener(d -> dialog.getButton(AlertDialog.BUTTON_POSITIVE)
                .setOnClickListener(v -> {
                    clearPendingWadSelection(id);
                    dialog.dismiss();
                    beginWadSwitch(id, name);
                }));
        dialog.setOnCancelListener(d -> {
            if (!isChangingConfigurations()) clearPendingWadSelection(id);
        });
        dialog.setOnDismissListener(d -> wadConfirmDialogShowing = false);
        wadConfirmDialogShowing = true;
        dialog.show();
    }

    private static void clearPendingWadSelection(String id) {
        synchronized (WAD_STATE_LOCK) {
            if (id.equals(wadPendingSelectionId)) {
                wadPendingSelectionId = null;
                wadPendingSelectionName = null;
            }
        }
    }

    private void beginWadSwitch(String id, String name) {
        if (wadOperationInProgress) return;
        wadOperationInProgress = true;
        wadOperationStatus = "SWITCHING";
        wadOperationMessage = "Checking the checkpoint before selecting " + name + "…";
        refreshGameDataCard();
        try {
            DoomGame.get().requestWadSwitch(id, (result, message) -> {
                wadOperationStatus = result;
                wadOperationMessage = DoomGame.WAD_SWITCH_SELECTED_FOR_NEXT_START.equals(result)
                        ? "" : message == null ? result : message;
                if (DoomGame.WAD_SWITCH_RESTARTING.equals(result)) {
                    wadRestartAuthorized = true;
                    refreshActiveWadActivity(true);
                    WAD_UI.postDelayed(() -> {
                        if (!wadRestartAuthorized) return;
                        wadRestartAuthorized = false;
                        wadOperationInProgress = false;
                        DoomGame.get().restartProcessForWadSwitch();
                    }, 400L);
                    return;
                }

                wadOperationInProgress = false;
                boolean accepted = DoomGame.WAD_SWITCH_SELECTED_FOR_NEXT_START.equals(result)
                        || DoomGame.WAD_SWITCH_ALREADY_ACTIVE.equals(result);
                refreshActiveWadActivity(accepted);
            });
        } catch (RuntimeException e) {
            wadOperationInProgress = false;
            wadOperationStatus = DoomGame.WAD_SWITCH_ERROR;
            wadOperationMessage = "Could not switch game data: " + conciseError(e)
                    + ". The current run is unchanged.";
            refreshActiveWadActivity(false);
        }
    }

    // ---- small UI helpers -------------------------------------------------

    private int dp(int v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    // Keep optional cards independent of the order of the other sections.
    private static final String TAG_OPTIONAL = "doomscape.optional";

    /** A card that belongs to the optional group. */
    private LinearLayout optionalCard(LinearLayout parent) {
        LinearLayout c = card(parent);
        c.setTag(TAG_OPTIONAL);
        return c;
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(16), dp(16), dp(16));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(CARD);
        bg.setCornerRadius(dp(12));
        card.setBackground(bg);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        parent.addView(card, lp);
        return card;
    }

    private TextView sectionLabel(String text) {
        TextView tv = new TextView(this);
        tv.setText(text);
        tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        tv.setTextColor(HEADING);
        tv.setTypeface(Typeface.DEFAULT_BOLD);
        tv.setAllCaps(true);
        tv.setPadding(0, 0, 0, dp(6));
        markHeading(tv);
        return tv;
    }

    private RadioButton radio(String text) {
        RadioButton rb = new RadioButton(this);
        rb.setText(text);
        rb.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        rb.setTextColor(TEXT);
        rb.setPadding(0, dp(4), 0, dp(4));
        return rb;
    }

    /**
     * A button that looks pressed when it is, and focused when it is.
     *
     * It used to be a plain rounded rectangle: no state list, so nothing changed
     * on touch and nothing changed when a keyboard or D-pad moved focus onto it.
     * On a screen with a hundred controls, "which one am I about to activate" is
     * not decoration — and for anyone driving this with a keyboard or a remote it
     * is the only feedback there is.
     *
     * Three states, each a distinct fill: pressed is darker, focused is lighter,
     * and focused-and-pressed is darker still. Colour alone is not the signal —
     * a keyboard focus ring is drawn as well, because a red-on-red difference is
     * invisible to a good fraction of readers.
     */
    private Button actionButton(String text) {
        Button b = new Button(this);
        b.setText(text);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        b.setAllCaps(false);
        b.setTextColor(Color.WHITE);

        android.graphics.drawable.StateListDrawable states =
                new android.graphics.drawable.StateListDrawable();
        // Order matters: the first matching state wins, so the most specific
        // combinations come first.
        states.addState(new int[] { android.R.attr.state_pressed,
                                    android.R.attr.state_focused }, fill(0xFF7F1010));
        states.addState(new int[] { android.R.attr.state_pressed }, fill(0xFF8E1515));
        states.addState(new int[] { android.R.attr.state_focused }, fill(0xFFD32F2F));
        states.addState(new int[] { android.R.attr.state_enabled }, fill(ACCENT));
        states.addState(new int[] {}, fill(0xFF5A5A5A));   // disabled
        b.setBackground(states);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(4);
        lp.bottomMargin = dp(4);
        b.setLayoutParams(lp);
        b.setGravity(Gravity.CENTER);
        b.setFocusable(true);
        return b;
    }

    /** A rounded fill, for the state list above. */
    private GradientDrawable fill(int colour) {
        GradientDrawable d = new GradientDrawable();
        d.setColor(colour);
        d.setCornerRadius(dp(10));
        return d;
    }

    private void refreshFpsSetting() {
        if (fpsValue == null) return;
        Settings.FramePacing pacing = DoomWallpaperService.getWallpaperPacing(this, fps);
        fpsValue.setText("Requested cap " + fps + " FPS\n" + pacing.effectiveLabel("wallpaper"));
    }

    private String speedLabel(int speed) {
        if (speed >= 100) return "Normal (100%)";
        if (speed <= 25) return "Slowest (25%)";
        return speed + "%";
    }

    // ---- asset extraction -------------------------------------------------

    /** True while this Activity is subscribed to a shared preparation. */
    private volatile boolean extracting = false;
    private volatile boolean activityAlive = true;
    private volatile boolean preparationFailed = false;
    private final android.os.Handler ui = new android.os.Handler(android.os.Looper.getMainLooper());
    private final Runnable extractionProgressPoll = this::pollExtractionProgress;
    private final GameDataPreparation.Listener preparationListener = result -> {
        if (!activityAlive) return;
        extracting = false;
        preparationFailed = !result.ok();
        ui.removeCallbacks(extractionProgressPoll);
        refreshSetupCard();
        if (result.ok()) {
            if (selectedWadIsAvailable()) feedback("Game data ready.");
        } else {
            feedback(result.message);
        }
    };

    private final Runnable observePreparation = () -> requestPreparation(false);

    /** Join the shared operation, or retry only when the user asks. */
    private void requestPreparation(boolean retryFailure) {
        if (extracting) {
            feedback("Preparation is already running.");
            return;
        }
        extracting = true;
        preparationFailed = false;
        refreshSetupCard();
        pollExtractionProgress();
        GameDataPreparation.prepare(this, preparationListener, retryFailure);
    }

    /**
     * Keep the progress bar and its line in step with the copy.
     *
     * Polled rather than pushed: the copy is a plain loop in another thread and
     * giving it a callback would mean touching the extraction code to serve the
     * UI. Four updates a second is enough to read and costs nothing next to a
     * 30 MB copy.
     */
    private void pollExtractionProgress() {
        if (!extracting) return;
        GameDataPreparation.Progress p = GameDataPreparation.getProgress();
        long done = p.done, total = p.total;
        int filesDone = p.filesDone, filesTotal = p.filesTotal;
        if (setupProgress != null) {
            setupProgress.setVisibility(View.VISIBLE);
            setupProgress.setProgress(total > 0 ? (int) (done * 1000L / total) : 0);
        }
        if (setupProgressText != null) {
            setupProgressText.setVisibility(View.VISIBLE);
            if (total > 0) {
                setupProgressText.setText(filesDone + " of " + filesTotal
                        + " files, " + (done / 1_000_000L) + " of "
                        + (total / 1_000_000L) + " MB");
            } else {
                setupProgressText.setText("Checking the game data...");
            }
        }
        ui.postDelayed(extractionProgressPoll, 250);
    }
}
