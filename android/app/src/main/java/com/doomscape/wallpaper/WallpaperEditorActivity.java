package com.doomscape.wallpaper;

import android.app.Activity;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.view.accessibility.AccessibilityManager;
import android.view.accessibility.AccessibilityNodeInfo;
import android.widget.AdapterView;
import android.widget.ArrayAdapter;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.Spinner;
import android.widget.TextView;
import android.widget.Toast;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Draft-only wallpaper composition editor. The selected scene and layout are
 * committed together only after the user taps Apply.
 */
public final class WallpaperEditorActivity extends Activity {
    private static final String TAG = "DoomScapeEditor";
    private static final int REQUEST_IMPORT_PHOTO = 0x5750;

    // Stable IDs for restoring focus and the visible part of the editor.
    private static final int ID_TITLE = 1;
    private static final int ID_BACKGROUND = 2;
    private static final int ID_SCENE = 3;
    private static final int ID_IMPORT = 4;
    private static final int ID_IMPORT_STATUS = 5;
    private static final int ID_PREVIEW = 6;
    private static final int ID_PREVIEW_STATUS = 7;
    private static final int ID_GUIDE = 8;
    private static final int ID_PLACEMENT = 9;
    private static final int ID_HORIZONTAL = 10;
    private static final int ID_VERTICAL = 11;
    private static final int ID_ZOOM = 12;
    private static final int ID_BRIGHTNESS = 13;
    private static final int ID_GLOW = 14;
    private static final int ID_RESET = 15;
    private static final int ID_CANCEL = 16;
    private static final int ID_APPLY = 17;
    private static final int ID_PREVIEW_FRAME = 18;

    private static final int BG = 0xFF121212;
    private static final int CARD = 0xFF1E1E1E;
    private static final int ACCENT = 0xFFB71C1C;
    private static final int HEADING = 0xFFEF9A9A;
    private static final int TEXT = 0xFFEDEDED;
    private static final int MUTED = 0xFF9E9E9E;

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService PHOTO_IMPORT_EXECUTOR =
            Executors.newSingleThreadExecutor(r -> {
                Thread thread = new Thread(r, "doom-wallpaper-photo-import");
                thread.setDaemon(true);
                return thread;
            });
    private static volatile WeakReference<WallpaperEditorActivity> activeEditor =
            new WeakReference<>(null);
    private static volatile String completedPhotoId;
    private static volatile boolean photoImportRunning;
    private static volatile int lastPreviewFps = -1;

    static int getPreviewFps() {
        WallpaperEditorActivity editor = activeEditor.get();
        return editor == null ? -1 : editor.previewFps.get();
    }

    static int getLastPreviewFps() {
        return lastPreviewFps;
    }

    private final GameDataPreparation.Listener preparationListener = this::onGameDataPrepared;
    private final TelemetryWatcher watcher = new TelemetryWatcher();
    private final BroadcastReceiver powerSaveReceiver = new BroadcastReceiver() {
        @Override
        public void onReceive(Context context, Intent intent) {
            refreshPowerSaveMode();
        }
    };

    private final List<WallpaperScenes.Scene> scenes = new ArrayList<>();
    private final List<SceneChoice> sceneChoices = new ArrayList<>();
    /** Uncommitted layouts survive scene switching and Activity recreation. */
    private final Map<String, WallpaperScenes.Layout> draftLayouts = new HashMap<>();
    private final List<View> readingAnchors = new ArrayList<>();

    private EditorScrollView scroll;
    private LinearLayout content;
    private Spinner sceneSpinner;
    private ArrayAdapter<SceneChoice> sceneAdapter;
    private Button importPhotoButton;
    private TextView importStatus;
    private Button resetButton;
    private Button applyButton;
    private AspectPreviewFrame previewFrame;
    private PreviewView previewView;
    private TextView previewStatus;
    private HomeGuideView guideView;
    private CheckBox guideToggle;
    private TextView controlHelp;
    private SeekBar horizontalBar;
    private SeekBar verticalBar;
    private SeekBar zoomBar;
    private SeekBar brightnessBar;
    private SeekBar glowBar;
    private TextView horizontalValue;
    private TextView verticalValue;
    private TextView zoomValue;
    private TextView brightnessValue;
    private TextView glowValue;

    private String selectedSceneId = WallpaperScenes.FULL_SCREEN;
    private WallpaperScenes.Layout draftLayout =
            WallpaperScenes.defaultLayout(WallpaperScenes.FULL_SCREEN);
    private WallpaperScenes.Scene selectedScene;
    private WallpaperSceneRenderer renderer;

    private boolean suppressSceneSelection;
    private boolean suppressSliderChanges;
    private boolean resumed;
    private boolean gameDataReady;
    private boolean gameDataFailed;
    private boolean viewerAttached;
    private boolean powerSaveMode;
    private boolean receiverRegistered;
    private PowerManager powerManager;
    private PowerManager.OnThermalStatusChangedListener thermalListener;
    private int thermalCap;
    private int pendingThermalCap;
    private Settings.FramePacing pacing;
    private final PerformanceOverlay.FrameRate previewFps = new PerformanceOverlay.FrameRate();
    private boolean showGuide;
    private String gameDataMessage = "Preparing engine resources…";
    private String pendingPreviewStatus;
    private final Runnable updatePreviewStatus = () -> {
        if (pendingPreviewStatus == null) {
            if (previewStatus.getVisibility() == View.VISIBLE) {
                scroll.keepReadingPosition();
                previewStatus.setVisibility(View.GONE);
            }
        } else {
            if (previewStatus.getVisibility() != View.VISIBLE
                    || !pendingPreviewStatus.contentEquals(previewStatus.getText())) {
                scroll.keepReadingPosition();
                previewStatus.setText(pendingPreviewStatus);
            }
            previewStatus.setVisibility(View.VISIBLE);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        DoomEngine.init(this);

        if (savedInstanceState != null) {
            showGuide = savedInstanceState.getBoolean("show_guide", false);
            restoreDraftLayouts(savedInstanceState);
            selectedSceneId = savedInstanceState.getString("scene_id",
                    WallpaperScenes.activeId(this));
            draftLayout = draftLayouts.get(selectedSceneId);
            if (draftLayout == null) {
                float x = savedInstanceState.getFloat("layout_x", 0f);
                float y = savedInstanceState.getFloat("layout_y", 0f);
                float zoom = savedInstanceState.getFloat("layout_zoom", 1f);
                float brightness = savedInstanceState.getFloat("layout_brightness", 1f);
                float glow = savedInstanceState.getFloat("layout_glow", 0f);
                draftLayout = new WallpaperScenes.Layout(x, y, zoom, brightness, glow);
            }
        } else {
            selectedSceneId = WallpaperScenes.activeId(this);
            draftLayout = WallpaperScenes.layout(this, selectedSceneId);
        }
        draftLayouts.put(selectedSceneId, draftLayout);
        refreshCatalog(false);

        scroll = new EditorScrollView(this);
        scroll.setBackgroundColor(BG);
        scroll.setClipToPadding(false);
        scroll.setFillViewport(false);

        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        int pad = dp(18);
        content.setPadding(pad, dp(26), pad, dp(28));
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        scroll.setOnApplyWindowInsetsListener((v, insets) -> {
            int bottom = Math.max(insets.getSystemWindowInsetBottom(), dp(72));
            int top = Math.max(0, insets.getSystemWindowInsetTop());
            v.setPadding(0, 0, 0, bottom);
            content.setPadding(pad + insets.getSystemWindowInsetLeft(), dp(26) + top,
                    pad + insets.getSystemWindowInsetRight(), dp(28));
            return insets;
        });

        buildUi();
        if (savedInstanceState != null && !photoImportRunning) {
            importStatus.setText(savedInstanceState.getCharSequence("import_status", ""));
        }
        setContentView(scroll);
        scroll.requestApplyInsets();
        consumeCompletedPhoto();
    }

    private void buildUi() {
        TextView title = new TextView(this);
        title.setText("Edit wallpaper");
        title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 26);
        title.setTextColor(TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        markHeading(title);
        registerAnchor(title, ID_TITLE);
        content.addView(title);

        TextView subtitle = new TextView(this);
        subtitle.setText("Arrange a live DOOM view, then apply when it looks right.");
        subtitle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        subtitle.setTextColor(MUTED);
        subtitle.setPadding(0, dp(4), 0, dp(16));
        content.addView(subtitle);

        LinearLayout choiceCard = card(content);
        TextView backgroundTitle = sectionLabel("Background");
        registerAnchor(backgroundTitle, ID_BACKGROUND);
        choiceCard.addView(backgroundTitle);
        TextView choiceHelp = bodyText("Choose full screen, one of six CRT rooms, or a saved photo.");
        choiceHelp.setPadding(0, 0, 0, dp(8));
        choiceCard.addView(choiceHelp);

        sceneSpinner = new Spinner(this);
        registerAnchor(sceneSpinner, ID_SCENE);
        sceneSpinner.setMinimumHeight(dp(48));
        sceneAdapter = new ArrayAdapter<SceneChoice>(this,
                android.R.layout.simple_spinner_item, sceneChoices) {
            @Override
            public View getView(int position, View convertView, ViewGroup parent) {
                return wrapSceneName(super.getView(position, convertView, parent));
            }

            @Override
            public View getDropDownView(int position, View convertView, ViewGroup parent) {
                return wrapSceneName(super.getDropDownView(position, convertView, parent));
            }
        };
        sceneAdapter.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item);
        sceneSpinner.setAdapter(sceneAdapter);
        sceneSpinner.setContentDescription("Wallpaper background");
        sceneSpinner.setOnItemSelectedListener(new AdapterView.OnItemSelectedListener() {
            @Override
            public void onItemSelected(AdapterView<?> parent, View view, int position, long id) {
                if (suppressSceneSelection || position < 0 || position >= sceneChoices.size()) return;
                SceneChoice choice = sceneChoices.get(position);
                if (!choice.scene.id.equals(selectedSceneId)) changeScene(choice.scene.id);
            }

            @Override public void onNothingSelected(AdapterView<?> parent) { }
        });
        choiceCard.addView(sceneSpinner, matchWrapTop(0));

        LinearLayout importRow = new LinearLayout(this);
        importRow.setOrientation(LinearLayout.HORIZONTAL);
        importRow.setGravity(Gravity.CENTER_VERTICAL);
        importPhotoButton = actionButton("Import photo");
        registerAnchor(importPhotoButton, ID_IMPORT);
        importPhotoButton.setOnClickListener(v -> openPhotoPicker());
        LinearLayout.LayoutParams importButtonParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        importButtonParams.topMargin = dp(8);
        importRow.addView(importPhotoButton, importButtonParams);
        choiceCard.addView(importRow);

        importStatus = bodyText(photoImportRunning ? "Importing photo…" : "");
        registerAnchor(importStatus, ID_IMPORT_STATUS);
        importStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        importStatus.setTextColor(MUTED);
        importStatus.setPadding(0, dp(6), 0, 0);
        choiceCard.addView(importStatus);
        importPhotoButton.setEnabled(!photoImportRunning);

        LinearLayout previewCard = card(content);
        previewCard.setGravity(Gravity.CENTER_HORIZONTAL);
        TextView previewTitle = sectionLabel("Live preview");
        registerAnchor(previewTitle, ID_PREVIEW);
        previewCard.addView(previewTitle,
                new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT));

        previewStatus = bodyText(gameDataMessage);
        registerAnchor(previewStatus, ID_PREVIEW_STATUS);
        previewStatus.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        previewCard.addView(previewStatus, matchWrapTop(dp(4)));
        pendingPreviewStatus = gameDataMessage;

        previewFrame = new AspectPreviewFrame(this);
        registerAnchor(previewFrame, ID_PREVIEW_FRAME);
        previewFrame.setBackground(rounded(0xFF080808, dp(14), 0xFF373737, dp(1)));
        previewFrame.setClipToOutline(true);
        previewView = new PreviewView(this);
        guideView = new HomeGuideView(this);
        guideView.setVisibility(View.GONE);
        previewFrame.addView(previewView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        previewFrame.addView(guideView, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        LinearLayout.LayoutParams previewParams = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        previewParams.gravity = Gravity.CENTER_HORIZONTAL;
        previewParams.topMargin = dp(8);
        previewCard.addView(previewFrame, previewParams);

        guideToggle = new CheckBox(this);
        registerAnchor(guideToggle, ID_GUIDE);
        guideToggle.setText("Show clock and app icon guide");
        guideToggle.setTextColor(TEXT);
        guideToggle.setTextSize(TypedValue.COMPLEX_UNIT_SP, 14);
        guideToggle.setButtonTintList(android.content.res.ColorStateList.valueOf(0xFFEF9A9A));
        guideToggle.setOnCheckedChangeListener((button, checked) -> {
            showGuide = checked;
            guideView.setVisibility(checked ? View.VISIBLE : View.GONE);
            guideView.invalidate();
        });
        guideToggle.setChecked(showGuide);
        LinearLayout.LayoutParams guideParams = matchWrapTop(dp(4));
        previewCard.addView(guideToggle, guideParams);

        LinearLayout controlsCard = card(content);
        TextView placementTitle = sectionLabel("Placement and light");
        registerAnchor(placementTitle, ID_PLACEMENT);
        controlsCard.addView(placementTitle);
        controlHelp = bodyText("");
        controlHelp.setPadding(0, 0, 0, dp(4));
        controlsCard.addView(controlHelp);
        horizontalBar = addSlider(controlsCard, ID_HORIZONTAL, "Horizontal position", 100,
                "Center", v -> setDraftValue(v, 0));
        verticalBar = addSlider(controlsCard, ID_VERTICAL, "Vertical position", 100,
                "Center", v -> setDraftValue(v, 1));
        zoomBar = addSlider(controlsCard, ID_ZOOM, "Zoom", 175,
                "100%", v -> setDraftValue(v, 2));
        brightnessBar = addSlider(controlsCard, ID_BRIGHTNESS, "Room brightness", 125,
                "100%", v -> setDraftValue(v, 3));
        glowBar = addSlider(controlsCard, ID_GLOW, "Screen glow", 100,
                "0%", v -> setDraftValue(v, 4));

        resetButton = secondaryButton("Reset layout");
        registerAnchor(resetButton, ID_RESET);
        resetButton.setOnClickListener(v -> resetCurrentScene());
        LinearLayout.LayoutParams resetParams = matchWrapTop(dp(10));
        controlsCard.addView(resetButton, resetParams);

        TextView applyHint = bodyText("Apply saves only the selected scene and layout. Cancel saves none of the drafts.");
        applyHint.setTextColor(MUTED);
        applyHint.setPadding(0, dp(4), 0, dp(12));
        content.addView(applyHint);

        LinearLayout actionRow = new LinearLayout(this);
        boolean stacked = getResources().getConfiguration().fontScale >= 1.5f;
        actionRow.setOrientation(stacked ? LinearLayout.VERTICAL : LinearLayout.HORIZONTAL);
        actionRow.setGravity(Gravity.CENTER_VERTICAL);
        Button cancel = secondaryButton("Cancel");
        registerAnchor(cancel, ID_CANCEL);
        cancel.setOnClickListener(v -> finish());
        LinearLayout.LayoutParams actionParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        actionParams.rightMargin = dp(6);
        actionRow.addView(cancel, stacked ? matchWrapTop(0) : actionParams);
        applyButton = actionButton("Apply");
        registerAnchor(applyButton, ID_APPLY);
        applyButton.setOnClickListener(v -> applyDraft());
        LinearLayout.LayoutParams applyParams = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        applyParams.leftMargin = dp(6);
        actionRow.addView(applyButton, stacked ? matchWrapTop(dp(8)) : applyParams);
        content.addView(actionRow);

        applySelectedSceneToUi();
        populateSceneSpinner();
    }

    private View wrapSceneName(View view) {
        if (view instanceof TextView) {
            TextView name = (TextView) view;
            name.setSingleLine(false);
            name.setEllipsize(null);
        }
        return view;
    }

    private SeekBar addSlider(LinearLayout parent, int id, String title, int max,
                              String initialValue, SliderAction action) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.VERTICAL);
        row.setPadding(0, dp(4), 0, dp(2));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.HORIZONTAL);
        labels.setGravity(Gravity.CENTER_VERTICAL);
        TextView name = bodyText(title);
        name.setTextColor(TEXT);
        name.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        labels.addView(name, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView value = bodyText(initialValue);
        value.setTextColor(MUTED);
        value.setGravity(Gravity.RIGHT);
        if (android.os.Build.VERSION.SDK_INT >= 30) {
            value.setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }
        labels.addView(value, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        row.addView(labels);

        SeekBar seek = new SeekBar(this);
        registerAnchor(seek, id);
        seek.setMinimumHeight(dp(48));
        seek.setMax(max);
        seek.setProgress(max / 2);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar bar, int progress, boolean fromUser) {
                if (suppressSliderChanges) return;
                action.onChanged(progress);
                showSliderValue(bar, value);
            }

            @Override public void onStartTrackingTouch(SeekBar bar) { }
            @Override public void onStopTrackingTouch(SeekBar bar) { }
        });
        seek.setContentDescription(title);
        row.addView(seek, matchWrapTop(0));
        parent.addView(row, matchWrapTop(0));

        if (title.equals("Horizontal position")) horizontalValue = value;
        else if (title.equals("Vertical position")) verticalValue = value;
        else if (title.equals("Zoom")) zoomValue = value;
        else if (title.equals("Room brightness")) brightnessValue = value;
        else if (title.equals("Screen glow")) glowValue = value;
        return seek;
    }

    private String sliderLabel(SeekBar bar, int progress) {
        if (bar == horizontalBar) {
            int offset = Math.round((progress - 50) * 2f);
            return offset == 0 ? "Center" : (offset > 0 ? "+" : "") + offset + "%";
        }
        if (bar == verticalBar) {
            int offset = Math.round((progress - 50) * 2f);
            return offset == 0 ? "Center" : (offset > 0 ? "+" : "") + offset + "%";
        }
        if (bar == zoomBar) return Math.round(25 + progress) + "%";
        if (bar == brightnessBar) return Math.round(25 + progress) + "%";
        return progress + "%";
    }

    private void showSliderValue(SeekBar bar, TextView label) {
        String value = sliderLabel(bar, bar.getProgress());
        label.setText(value);
        if (android.os.Build.VERSION.SDK_INT >= 30) bar.setStateDescription(value);
    }

    private void setDraftValue(int progress, int which) {
        float x = draftLayout.x;
        float y = draftLayout.y;
        float zoom = draftLayout.zoom;
        float brightness = draftLayout.brightness;
        float glow = draftLayout.glow;
        switch (which) {
            case 0: x = (progress - 50) / 100f; break;
            case 1: y = (progress - 50) / 100f; break;
            case 2: zoom = (25 + progress) / 100f; break;
            case 3: brightness = (25 + progress) / 100f; break;
            case 4: glow = progress / 100f; break;
            default: return;
        }
        draftLayout = new WallpaperScenes.Layout(x, y, zoom, brightness, glow);
        draftLayouts.put(selectedSceneId, draftLayout);
        updateRendererScene();
    }

    private void applySelectedSceneToUi() {
        selectedScene = WallpaperScenes.find(this, selectedSceneId);
        if (selectedScene == null) {
            selectedSceneId = WallpaperScenes.FULL_SCREEN;
            selectedScene = WallpaperScenes.find(this, selectedSceneId);
            draftLayout = draftLayouts.get(selectedSceneId);
            if (draftLayout == null) {
                draftLayout = WallpaperScenes.layout(this, selectedSceneId);
                draftLayouts.put(selectedSceneId, draftLayout);
            }
        }

        boolean fullScreen = WallpaperScenes.FULL_SCREEN.equals(selectedSceneId);
        if (!WallpaperScenes.isValid(draftLayout)) {
            draftLayout = WallpaperScenes.defaultLayout(selectedSceneId);
            draftLayouts.put(selectedSceneId, draftLayout);
        }
        if (sceneSpinner != null && selectedScene != null && android.os.Build.VERSION.SDK_INT >= 30) {
            sceneSpinner.setStateDescription(new SceneChoice(selectedScene).toString());
        }
        setSliderProgress(horizontalBar, Math.round(draftLayout.x * 100f + 50f));
        setSliderProgress(verticalBar, Math.round(draftLayout.y * 100f + 50f));
        setSliderProgress(zoomBar, Math.round(draftLayout.zoom * 100f - 25f));
        setSliderProgress(brightnessBar,
                Math.round(draftLayout.brightness * 100f - 25f));
        setSliderProgress(glowBar, Math.round(draftLayout.glow * 100f));

        setControlVisible(horizontalBar, !fullScreen);
        setControlVisible(verticalBar, !fullScreen);
        setControlVisible(zoomBar, !fullScreen);
        setControlVisible(brightnessBar, !fullScreen);
        setControlVisible(glowBar, true);
        if (controlHelp != null) {
            controlHelp.setText(fullScreen
                    ? "The Display setting controls Fit and Fill for Full Screen."
                    : "Move and scale the game inside the screen opening.");
        }
        if (importStatus != null && photoImportRunning) importStatus.setText("Importing photo…");
        updateRendererScene();
        updatePreviewDisplaySettings();
        if (previewView != null) previewView.invalidate();
    }

    private void setControlVisible(SeekBar bar, boolean visible) {
        if (bar == null) return;
        View row = (View) bar.getParent();
        if (row != null) row.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    private void setSliderProgress(SeekBar bar, int progress) {
        if (bar == null) return;
        suppressSliderChanges = true;
        bar.setProgress(Math.max(0, Math.min(bar.getMax(), progress)));
        TextView value;
        if (bar == horizontalBar) value = horizontalValue;
        else if (bar == verticalBar) value = verticalValue;
        else if (bar == zoomBar) value = zoomValue;
        else if (bar == brightnessBar) value = brightnessValue;
        else value = glowValue;
        if (value != null) showSliderValue(bar, value);
        suppressSliderChanges = false;
    }

    private void changeScene(String id) {
        if (selectedSceneId != null && draftLayout != null) {
            draftLayouts.put(selectedSceneId, draftLayout);
        }
        selectedSceneId = id;
        draftLayout = draftLayouts.get(id);
        if (draftLayout == null) {
            draftLayout = WallpaperScenes.layout(this, id);
            draftLayouts.put(id, draftLayout);
        }
        applySelectedSceneToUi();
    }

    private void resetCurrentScene() {
        draftLayout = WallpaperScenes.defaultLayout(selectedSceneId);
        draftLayouts.put(selectedSceneId, draftLayout);
        applySelectedSceneToUi();
        Toast.makeText(this, "Draft layout reset for this scene.", Toast.LENGTH_SHORT).show();
    }

    private void applyDraft() {
        if (selectedScene == null || WallpaperScenes.find(this, selectedSceneId) == null) {
            Toast.makeText(this, "That background is no longer available.", Toast.LENGTH_LONG).show();
            refreshCatalog(false);
            return;
        }
        try {
            WallpaperScenes.apply(getApplicationContext(), selectedSceneId, draftLayout);
            setResult(RESULT_OK);
            finish();
        } catch (IllegalArgumentException e) {
            Toast.makeText(this, "Could not apply this wallpaper layout.", Toast.LENGTH_LONG).show();
            DiagLog.w(TAG, "wallpaper editor rejected draft layout", e);
        }
    }

    private void populateSceneSpinner() {
        if (sceneAdapter == null || sceneSpinner == null) return;
        sceneChoices.clear();
        for (WallpaperScenes.Scene scene : scenes) sceneChoices.add(new SceneChoice(scene));
        sceneAdapter.notifyDataSetChanged();
        int selected = 0;
        for (int i = 0; i < sceneChoices.size(); i++) {
            if (sceneChoices.get(i).scene.id.equals(selectedSceneId)) {
                selected = i;
                break;
            }
        }
        suppressSceneSelection = true;
        sceneSpinner.setSelection(selected, false);
        suppressSceneSelection = false;
    }

    private void refreshCatalog(boolean selectNewPhoto) {
        scenes.clear();
        scenes.addAll(WallpaperScenes.list(this));
        if (scenes.isEmpty()) {
            scenes.add(new WallpaperScenes.Scene(WallpaperScenes.FULL_SCREEN,
                    "Full Screen", "", null, null));
        }
        if (selectedSceneId == null || findScene(selectedSceneId) == null) {
            selectedSceneId = WallpaperScenes.FULL_SCREEN;
            draftLayout = draftLayouts.get(selectedSceneId);
            if (draftLayout == null) {
                draftLayout = WallpaperScenes.layout(this, selectedSceneId);
                draftLayouts.put(selectedSceneId, draftLayout);
            }
        }
        String newPhotoId = selectNewPhoto ? completedPhotoId : null;
        if (selectNewPhoto) completedPhotoId = null;
        if (newPhotoId != null && findScene(newPhotoId) != null) {
            selectedSceneId = newPhotoId;
            draftLayout = draftLayouts.get(newPhotoId);
            if (draftLayout == null) {
                draftLayout = WallpaperScenes.layout(this, newPhotoId);
                draftLayouts.put(newPhotoId, draftLayout);
            }
        }
        selectedScene = findScene(selectedSceneId);
        populateSceneSpinner();
        applySelectedSceneToUi();
    }

    private WallpaperScenes.Scene findScene(String id) {
        if (id == null) return null;
        for (WallpaperScenes.Scene scene : scenes) {
            if (id.equals(scene.id)) return scene;
        }
        return null;
    }

    private void updateRendererScene() {
        if (renderer != null && selectedScene != null && draftLayout != null) {
            renderer.setScene(selectedScene, draftLayout);
        }
        if (previewView != null) previewView.invalidate();
    }

    private void openPhotoPicker() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        intent.addCategory(Intent.CATEGORY_OPENABLE);
        intent.setType("image/*");
        intent.putExtra(Intent.EXTRA_LOCAL_ONLY, true);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
        try {
            startActivityForResult(intent, REQUEST_IMPORT_PHOTO);
        } catch (Exception e) {
            Toast.makeText(this, "No local photo picker is available.", Toast.LENGTH_LONG).show();
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_IMPORT_PHOTO || resultCode != RESULT_OK
                || data == null || data.getData() == null) return;
        Uri uri = data.getData();
        synchronized (WallpaperEditorActivity.class) {
            if (photoImportRunning) {
                Toast.makeText(this, "A photo import is already in progress.", Toast.LENGTH_SHORT).show();
                return;
            }
            photoImportRunning = true;
        }
        if (importStatus != null) importStatus.setText("Importing photo…");
        if (importPhotoButton != null) importPhotoButton.setEnabled(false);
        Context appContext = getApplicationContext();
        PHOTO_IMPORT_EXECUTOR.execute(() -> {
            WallpaperPhotoImport.Photo photo = null;
            Throwable failure = null;
            try {
                photo = WallpaperPhotoImport.importSelected(appContext, uri);
            } catch (Throwable t) {
                failure = t;
            }
            final WallpaperPhotoImport.Photo imported = photo;
            final Throwable error = failure;
            synchronized (WallpaperEditorActivity.class) {
                photoImportRunning = false;
            }
            MAIN.post(() -> {
                WallpaperEditorActivity editor = activeEditor.get();
                if (editor == null || editor.isFinishing()) {
                    if (imported != null) completedPhotoId = imported.id;
                    return;
                }
                editor.onPhotoImported(imported, error);
            });
        });
    }

    private void onPhotoImported(WallpaperPhotoImport.Photo photo, Throwable failure) {
        if (importPhotoButton != null) importPhotoButton.setEnabled(true);
        if (photo == null) {
            String message = failure == null ? "Could not import that photo." : importFailureMessage(failure);
            importStatus.setText(message);
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
            return;
        }
        importStatus.setText("Saved locally: " + photo.displayName);
        completedPhotoId = photo.id;
        refreshCatalog(true);
        Toast.makeText(this, "Photo added to saved backgrounds.", Toast.LENGTH_SHORT).show();
    }

    private String importFailureMessage(Throwable failure) {
        String message = failure.getMessage();
        if (message == null || message.trim().isEmpty()) return "Could not read that photo.";
        return "Could not import photo: " + message;
    }

    private void consumeCompletedPhoto() {
        if (completedPhotoId == null) return;
        refreshCatalog(true);
    }

    private void onGameDataPrepared(ExtractResult result) {
        if (!resumed) return;
        if (result == null || !result.ok()) {
            gameDataFailed = true;
            gameDataReady = false;
            gameDataMessage = result == null || result.message == null || result.message.trim().isEmpty()
                    ? "Return to DoomScape setup to prepare engine resources." : result.message;
            setPreviewStatus(waitingStatus());
            return;
        }
        gameDataFailed = false;
        gameDataReady = true;
        gameDataMessage = "Starting the live game…";
        attachPreviewViewer();
    }

    private void attachPreviewViewer() {
        if (!resumed || !gameDataReady || viewerAttached) return;
        DoomGame.get().attach(this);
        viewerAttached = true;
        watcher.start();
        setPreviewStatus(waitingStatus());
        updatePreviewDisplaySettings();
        ViewerDisplaySettings.reapply();
        if (previewView != null) previewView.setLive(true);
    }

    private void detachPreviewViewer() {
        if (!viewerAttached) return;
        watcher.stop();
        viewerAttached = false;
        int measured = previewFps.get();
        if (measured >= 0) lastPreviewFps = measured;
        ViewerDisplaySettings.remove(this);
        if (previewView != null) previewView.setLive(false);
        DoomGame.get().detach(this);
    }

    @Override
    protected void onResume() {
        super.onResume();
        resumed = true;
        previewView.performanceOverlay.setEnabled(Settings.isPerformanceOverlayEnabled(this));
        activeEditor = new WeakReference<>(this);
        registerPowerSaveReceiver();
        registerThermalListener();
        createRenderer();
        gameDataReady = false;
        gameDataFailed = false;
        gameDataMessage = "Preparing engine resources…";
        setPreviewStatus(gameDataMessage);
        GameDataPreparation.prepare(this, preparationListener, false);
        consumeCompletedPhoto();
    }

    @Override
    protected void onPause() {
        resumed = false;
        if (activeEditor.get() == this) activeEditor = new WeakReference<>(null);
        GameDataPreparation.removeListener(preparationListener);
        detachPreviewViewer();
        unregisterThermalListener();
        if (receiverRegistered) {
            try { unregisterReceiver(powerSaveReceiver); }
            catch (IllegalArgumentException ignored) { }
            receiverRegistered = false;
        }
        closeRenderer();
        super.onPause();
    }

    @Override
    protected void onDestroy() {
        GameDataPreparation.removeListener(preparationListener);
        detachPreviewViewer();
        unregisterThermalListener();
        closeRenderer();
        previewStatus.removeCallbacks(updatePreviewStatus);
        if (activeEditor.get() == this) activeEditor = new WeakReference<>(null);
        super.onDestroy();
    }

    @Override
    protected void onSaveInstanceState(Bundle outState) {
        outState.putString("scene_id", selectedSceneId);
        draftLayouts.put(selectedSceneId, draftLayout);
        ArrayList<String> draftIds = new ArrayList<>(draftLayouts.keySet());
        float[] draftValues = new float[draftIds.size() * 5];
        for (int i = 0; i < draftIds.size(); i++) {
            WallpaperScenes.Layout layout = draftLayouts.get(draftIds.get(i));
            int offset = i * 5;
            draftValues[offset] = layout.x;
            draftValues[offset + 1] = layout.y;
            draftValues[offset + 2] = layout.zoom;
            draftValues[offset + 3] = layout.brightness;
            draftValues[offset + 4] = layout.glow;
        }
        outState.putStringArrayList("draft_ids", draftIds);
        outState.putFloatArray("draft_values", draftValues);
        outState.putBoolean("show_guide", showGuide);
        outState.putFloat("layout_x", draftLayout.x);
        outState.putFloat("layout_y", draftLayout.y);
        outState.putFloat("layout_zoom", draftLayout.zoom);
        outState.putFloat("layout_brightness", draftLayout.brightness);
        outState.putFloat("layout_glow", draftLayout.glow);
        if (!photoImportRunning) outState.putCharSequence("import_status", importStatus.getText());
        ScrollPosition position = scroll.savedPosition();
        outState.putInt("scroll_anchor", position.anchor);
        outState.putInt("scroll_offset", position.offset);
        outState.putInt("scroll_y", position.scrollY);
        outState.putInt("accessibility_focus", accessibilityFocus());
        super.onSaveInstanceState(outState);
    }

    @Override
    protected void onRestoreInstanceState(Bundle state) {
        super.onRestoreInstanceState(state);
        scroll.pendingPosition = new ScrollPosition(state.getInt("scroll_anchor", View.NO_ID),
                state.getInt("scroll_offset"), state.getInt("scroll_y"));
        scroll.pendingAccessibilityFocus = state.getInt("accessibility_focus", View.NO_ID);
        scroll.requestLayout();
    }

    private void restoreDraftLayouts(Bundle state) {
        ArrayList<String> ids = state.getStringArrayList("draft_ids");
        float[] values = state.getFloatArray("draft_values");
        if (ids == null || values == null || values.length != ids.size() * 5) return;
        for (int i = 0; i < ids.size(); i++) {
            int offset = i * 5;
            draftLayouts.put(ids.get(i), new WallpaperScenes.Layout(
                    values[offset], values[offset + 1], values[offset + 2],
                    values[offset + 3], values[offset + 4]));
        }
    }

    private void createRenderer() {
        closeRenderer();
        renderer = new WallpaperSceneRenderer(getApplicationContext());
        renderer.setInvalidationListener(() -> {
            if (previewView != null) previewView.postInvalidate();
        });
        updateRendererScene();
        if (previewView != null) previewView.invalidate();
    }

    private void closeRenderer() {
        if (renderer == null) return;
        renderer.setInvalidationListener(null);
        renderer.close();
        renderer = null;
    }

    private void setPreviewStatus(String status) {
        if (Objects.equals(status, pendingPreviewStatus)) return;
        pendingPreviewStatus = status;
        // Updating the status may reflow the card. Post it outside drawing.
        previewStatus.removeCallbacks(updatePreviewStatus);
        previewStatus.post(updatePreviewStatus);
    }

    private String waitingStatus() {
        DoomGame game = DoomGame.get();
        if (gameDataFailed) return "Engine resources need attention. " + gameDataMessage;
        if (!gameDataReady) return "Preparing engine resources…";
        if (game.isEngineStarted()) return "Waiting for a live game frame…";
        if (!WadLibrary.hasSelectedFile(this)) {
            return "Select a game to preview. Import or select an IWAD in DoomScape setup.";
        }
        String error = game.getWadStartError();
        return error == null ? "Starting live gameplay…" : "Check the selected game. " + error;
    }

    private void registerPowerSaveReceiver() {
        refreshPowerSaveMode();
        if (receiverRegistered) return;
        IntentFilter filter = new IntentFilter(PowerManager.ACTION_POWER_SAVE_MODE_CHANGED);
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            registerReceiver(powerSaveReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
        } else {
            registerReceiver(powerSaveReceiver, filter);
        }
        receiverRegistered = true;
    }

    private void refreshPowerSaveMode() {
        PowerManager manager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        powerSaveMode = manager != null && manager.isPowerSaveMode();
        updatePreviewDisplaySettings();
        if (previewView != null) previewView.invalidate();
    }

    private void registerThermalListener() {
        if (android.os.Build.VERSION.SDK_INT < 29) return;
        powerManager = (PowerManager) getSystemService(Context.POWER_SERVICE);
        if (powerManager == null) return;
        thermalCap = Settings.thermalCapForStatus(powerManager.getCurrentThermalStatus());
        thermalListener = this::onThermalStatus;
        powerManager.addThermalStatusListener(getMainExecutor(), thermalListener);
        updatePreviewDisplaySettings();
    }

    private void unregisterThermalListener() {
        MAIN.removeCallbacks(thermalRecovery);
        if (android.os.Build.VERSION.SDK_INT >= 29 && thermalListener != null) {
            powerManager.removeThermalStatusListener(thermalListener);
            thermalListener = null;
            powerManager = null;
        }
    }

    private final Runnable thermalRecovery = () -> {
        if (android.os.Build.VERSION.SDK_INT < 29 || powerManager == null) return;
        int current = Settings.thermalCapForStatus(powerManager.getCurrentThermalStatus());
        if (current != pendingThermalCap) return;
        thermalCap = current;
        updatePreviewDisplaySettings();
        if (previewView != null) previewView.invalidate();
    };

    private void onThermalStatus(int status) {
        if (!resumed) return;
        int wanted = Settings.thermalCapForStatus(status);
        MAIN.removeCallbacks(thermalRecovery);
        if (thermalCap > 0 && (wanted == 0 || wanted > thermalCap)) {
            pendingThermalCap = wanted;
            MAIN.postDelayed(thermalRecovery, Settings.THERMAL_RECOVERY_MS);
            return;
        }
        thermalCap = wanted;
        updatePreviewDisplaySettings();
        if (previewView != null) previewView.invalidate();
    }

    private void updatePreviewDisplaySettings() {
        pacing = Settings.framePacing(Settings.getTargetFps(this), Settings.displayRefreshRate(this),
                powerSaveMode, thermalCap, true);
        if (!viewerAttached || previewView == null) return;
        int mode = Settings.getDisplayMode(this);
        int resolution = Settings.getResolutionIndex(this);
        int fov = Settings.fieldOfView(previewView.getWidth(), previewView.getHeight(),
                WallpaperScenes.FULL_SCREEN.equals(selectedSceneId), mode, resolution);
        ViewerDisplaySettings.update(this, ViewerDisplaySettings.EDITOR, pacing.nativeCap, fov);
    }

    private LinearLayout card(LinearLayout parent) {
        LinearLayout card = new LinearLayout(this);
        card.setOrientation(LinearLayout.VERTICAL);
        card.setPadding(dp(16), dp(14), dp(16), dp(14));
        card.setBackground(rounded(CARD, dp(14), 0xFF303030, dp(1)));
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.bottomMargin = dp(12);
        parent.addView(card, params);
        return card;
    }

    private TextView sectionLabel(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        label.setTextColor(HEADING);
        label.setTypeface(Typeface.DEFAULT_BOLD);
        label.setPadding(0, 0, 0, dp(7));
        markHeading(label);
        return label;
    }

    private void markHeading(TextView label) {
        if (android.os.Build.VERSION.SDK_INT >= 28) label.setAccessibilityHeading(true);
    }

    private TextView bodyText(String text) {
        TextView label = new TextView(this);
        label.setText(text);
        label.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
        label.setTextColor(TEXT);
        return label;
    }

    private Button actionButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(Color.WHITE);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setBackground(buttonBackground(ACCENT, ACCENT, 0));
        button.setMinHeight(dp(48));
        return button;
    }

    private Button secondaryButton(String text) {
        Button button = new Button(this);
        button.setText(text);
        button.setAllCaps(false);
        button.setTextColor(TEXT);
        button.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
        button.setBackground(buttonBackground(0xFF303030, 0xFF515151, dp(1)));
        button.setMinHeight(dp(48));
        return button;
    }

    private RippleDrawable buttonBackground(int color, int strokeColor, int strokeWidth) {
        StateListDrawable states = new StateListDrawable();
        states.addState(new int[]{android.R.attr.state_focused},
                rounded(color, dp(10), HEADING, dp(2)));
        states.addState(new int[0], rounded(color, dp(10), strokeColor, strokeWidth));
        return new RippleDrawable(ColorStateList.valueOf(0x35FFFFFF), states, null);
    }

    private GradientDrawable rounded(int color, int radius, int strokeColor, int strokeWidth) {
        GradientDrawable drawable = new GradientDrawable();
        drawable.setColor(color);
        drawable.setCornerRadius(radius);
        if (strokeWidth > 0) drawable.setStroke(strokeWidth, strokeColor);
        return drawable;
    }

    private LinearLayout.LayoutParams matchWrapTop(int margin) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        if (margin > 0) params.topMargin = margin;
        return params;
    }

    private int dp(float value) {
        return Math.round(TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP,
                value, getResources().getDisplayMetrics()));
    }

    private void registerAnchor(View view, int id) {
        view.setId(id);
        // Window restores keyboard focus by ID. The selected scene and its
        // draft already own the widget values.
        view.setSaveEnabled(false);
        readingAnchors.add(view);
    }

    private boolean touchExplorationEnabled() {
        AccessibilityManager manager = (AccessibilityManager) getSystemService(ACCESSIBILITY_SERVICE);
        return manager != null && manager.isTouchExplorationEnabled();
    }

    private int accessibilityFocus() {
        if (!touchExplorationEnabled()) return View.NO_ID;
        for (View view : readingAnchors) {
            if (!view.isShown()) continue;
            AccessibilityNodeInfo info = view.createAccessibilityNodeInfo();
            if (info == null) continue;
            boolean focused = info.isAccessibilityFocused();
            info.recycle();
            if (focused) return view.getId();
        }
        return View.NO_ID;
    }

    private static final class ScrollPosition {
        final int anchor;
        final int offset;
        final int scrollY;

        ScrollPosition(int anchor, int offset, int scrollY) {
            this.anchor = anchor;
            this.offset = offset;
            this.scrollY = scrollY;
        }
    }

    private final class EditorScrollView extends ScrollView {
        private final Rect anchorBounds = new Rect();
        private ScrollPosition pendingPosition;
        private int pendingAccessibilityFocus = View.NO_ID;

        EditorScrollView(Context context) { super(context); }

        private int anchorTop(View view) {
            anchorBounds.set(0, 0, view.getWidth(), view.getHeight());
            content.offsetDescendantRectToMyCoords(view, anchorBounds);
            return content.getTop() + anchorBounds.top;
        }

        ScrollPosition savedPosition() {
            if (pendingPosition != null) return pendingPosition;
            int y = getScrollY();
            int closestTop = Integer.MIN_VALUE;
            int id = View.NO_ID;
            for (View view : readingAnchors) {
                if (!view.isShown() || view.getHeight() == 0) continue;
                int top = anchorTop(view);
                if (top <= y && top >= closestTop) {
                    closestTop = top;
                    id = view.getId();
                }
            }
            return new ScrollPosition(id, id == View.NO_ID ? 0 : y - closestTop, y);
        }

        void keepReadingPosition() {
            if (isLaidOut() && pendingPosition == null) pendingPosition = savedPosition();
        }

        @Override
        protected void onLayout(boolean changed, int left, int top, int right, int bottom) {
            if (changed) keepReadingPosition();
            super.onLayout(changed, left, top, right, bottom);
            if (pendingPosition != null) {
                ScrollPosition position = pendingPosition;
                pendingPosition = null;
                View anchor = findViewById(position.anchor);
                int y = position.scrollY;
                if (anchor != null && anchor.isShown() && anchor.getHeight() > 0) {
                    int offset = position.offset;
                    if (anchor == previewFrame) offset = Math.min(offset, anchor.getHeight() - 1);
                    y = anchorTop(anchor) + offset;
                }
                scrollTo(0, y);
            }
            if (pendingAccessibilityFocus != View.NO_ID) {
                int id = pendingAccessibilityFocus;
                pendingAccessibilityFocus = View.NO_ID;
                post(() -> {
                    View view = findViewById(id);
                    if (view != null && view.isShown() && touchExplorationEnabled()) {
                        view.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS,
                                null);
                    }
                });
            }
        }
    }

    private int screenAspectWidth() {
        WindowManager manager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        Point size = new Point();
        try {
            manager.getDefaultDisplay().getRealSize(size);
        } catch (Exception ignored) {
            manager.getDefaultDisplay().getSize(size);
        }
        return Math.max(1, size.x);
    }

    private int screenAspectHeight() {
        WindowManager manager = (WindowManager) getSystemService(Context.WINDOW_SERVICE);
        Point size = new Point();
        try {
            manager.getDefaultDisplay().getRealSize(size);
        } catch (Exception ignored) {
            manager.getDefaultDisplay().getSize(size);
        }
        return Math.max(1, size.y);
    }

    private final class AspectPreviewFrame extends FrameLayout {
        AspectPreviewFrame(Context context) { super(context); }

        @Override
        protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int availableWidth = MeasureSpec.getSize(widthMeasureSpec);
            int maxHeight = dp(520);
            float aspect = screenAspectWidth() / (float) screenAspectHeight();
            if (aspect <= 0f) aspect = 9f / 16f;
            int width = Math.min(availableWidth, Math.round(maxHeight * aspect));
            int height = Math.max(1, Math.round(width / aspect));
            width = Math.max(1, width);
            int childWidthSpec = MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY);
            int childHeightSpec = MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY);
            for (int i = 0; i < getChildCount(); i++) {
                getChildAt(i).measure(childWidthSpec, childHeightSpec);
            }
            setMeasuredDimension(width, height);
        }
    }

    private final class PreviewView extends View {
        private final PerformanceOverlay performanceOverlay = new PerformanceOverlay("Preview");
        private final Rect destination = new Rect();
        private boolean live;
        private long lastLiveFrameAt;

        PreviewView(Context context) {
            super(context);
            setLayerType(View.LAYER_TYPE_SOFTWARE, null);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        void setLive(boolean value) {
            live = value;
            previewFps.reset();
            if (!value) {
                lastLiveFrameAt = 0;
                performanceOverlay.reset();
            }
            removeCallbacks(nextFrame);
            invalidate();
        }

        private final Runnable nextFrame = this::invalidate;

        @Override
        protected void onSizeChanged(int w, int h, int oldw, int oldh) {
            super.onSizeChanged(w, h, oldw, oldh);
            updatePreviewDisplaySettings();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            long drawStarted = SystemClock.uptimeMillis();
            if (live) previewFps.sample(drawStarted);
            boolean renderScene = renderer != null && viewerAttached;
            if (!renderScene || WallpaperScenes.FULL_SCREEN.equals(selectedSceneId)) {
                canvas.drawColor(Color.BLACK);
            }
            DoomGame.DrawOutcome outcome = DoomGame.DrawOutcome.FAILED;
            if (renderScene) {
                float glowMultiplier = powerSaveMode ? 0f : 1f;
                Settings.displayDestination(destination, getWidth(), getHeight(),
                        WallpaperScenes.FULL_SCREEN.equals(selectedSceneId),
                        Settings.getDisplayMode(WallpaperEditorActivity.this));
                outcome = renderer.draw(canvas, destination, null, glowMultiplier);
            }
            boolean hasLiveFrame = outcome != DoomGame.DrawOutcome.FAILED;
            if (guideView != null && guideToggle != null) {
                guideView.setVisibility(hasLiveFrame && guideToggle.isChecked()
                        ? View.VISIBLE : View.GONE);
            }
            if (hasLiveFrame) lastLiveFrameAt = drawStarted;
            // A brief unstable frame read should not make the warning flash or
            // move the editor controls while a live scene is playing.
            String status = lastLiveFrameAt != 0 && drawStarted - lastLiveFrameAt < 750L
                    ? null : waitingStatus();
            setPreviewStatus(status);
            if (live && hasLiveFrame) previewFps.record();
            if (live && viewerAttached && performanceOverlay.isEnabled()) {
                performanceOverlay.draw(canvas, previewFps, pacing,
                        ViewerDisplaySettings.controlsEngine(WallpaperEditorActivity.this));
            }
            removeCallbacks(nextFrame);
            if (live && viewerAttached) {
                long interval = (1000L + pacing.viewCap - 1) / pacing.viewCap;
                postDelayed(nextFrame, Math.max(0L, interval - (SystemClock.uptimeMillis() - drawStarted)));
            }
        }

    }

    /** Static composition guide; this never receives clicks or changes state. */
    private final class HomeGuideView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);

        HomeGuideView(Context context) {
            super(context);
            setClickable(false);
            setFocusable(false);
            setImportantForAccessibility(View.IMPORTANT_FOR_ACCESSIBILITY_NO);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (previewView == null || previewView.getWidth() <= 0) return;
            float w = getWidth();
            float h = getHeight();
            float scale = Math.max(1f, w / 300f);

            paint.setColor(0xDDF5F5F5);
            paint.setTypeface(Typeface.create("sans-serif-light", Typeface.NORMAL));
            paint.setTextSize(42f * scale);
            canvas.drawText("9:41", 18f * scale, 58f * scale, paint);
            paint.setTextSize(11f * scale);
            canvas.drawText("Clock & app icon guide", 20f * scale, 77f * scale, paint);

            float iconSize = 25f * scale;
            float gap = 13f * scale;
            float total = iconSize * 4 + gap * 3;
            float start = (w - total) / 2f;
            float cy = h - 66f * scale;
            int[] colors = {0xDD4CAF50, 0xDD42A5F5, 0xDDE0B44B, 0xDDE57373};
            String[] letters = {"A", "B", "C", "D"};
            for (int i = 0; i < letters.length; i++) {
                float cx = start + i * (iconSize + gap) + iconSize / 2f;
                paint.setColor(colors[i]);
                canvas.drawCircle(cx, cy, iconSize / 2f, paint);
                paint.setColor(Color.WHITE);
                paint.setTypeface(Typeface.DEFAULT_BOLD);
                paint.setTextAlign(Paint.Align.CENTER);
                paint.setTextSize(14f * scale);
                canvas.drawText(letters[i], cx, cy + 5f * scale, paint);
            }
            paint.setTextAlign(Paint.Align.LEFT);
        }
    }

    private interface SliderAction { void onChanged(int progress); }

    private static final class SceneChoice {
        final WallpaperScenes.Scene scene;
        SceneChoice(WallpaperScenes.Scene scene) { this.scene = scene; }
        @Override public String toString() {
            if (WallpaperScenes.FULL_SCREEN.equals(scene.id)) return "Full screen";
            if (scene.id.startsWith("photo-")) return "Saved photo · " + scene.name;
            return scene.name;
        }
    }
}
