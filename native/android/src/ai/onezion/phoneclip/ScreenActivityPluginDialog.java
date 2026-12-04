package ai.onezion.phoneclip;

import android.app.Dialog;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textview.MaterialTextView;

import java.util.ArrayList;
import java.util.Date;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Metadata-only Screen Activity detail opened from the feature catalog.
 *
 * <p>The dialog keeps its own opt-in flag in app-private preferences and is
 * off by default. Only while that flag is on, and the system Usage Access
 * special access is currently granted, it reads today's foreground intervals
 * through {@link ScreenTimeUsage#collect} and renders a bounded,
 * reverse-chronological timeline of app name, time of day and duration using
 * {@link ScreenTimeLogic}. Nothing is persisted, uploaded, logged or analysed,
 * and no screen pixels or focused-window text are touched.
 *
 * <p>The query runs on one background executor. A generation counter drops
 * results after disable, pause, permission loss, dismissal or fragment
 * teardown; the main-thread callback re-checks the enable flag and the current
 * Usage Access grant before publishing a snapshot, and
 * {@link #onDestroyView()} shuts the executor down. Pausing also clears the
 * visible rows so Settings or recents overlays never sit behind stale data.
 * Returning from the system settings screen re-runs {@link #onResume()}, so a
 * revoked grant immediately clears the visible data.
 */
final class ScreenActivityPluginDialog extends DialogFragment {

    private static final String TAG = "screen-activity-plugin";
    private static final String PREFS = "screen_activity_plugin";
    private static final String KEY_ENABLED = "enabled";
    private static final int MAX_TIMELINE_ROWS = 10;

    private final AtomicInteger generation = new AtomicInteger();
    private final Handler main = new Handler(Looper.getMainLooper());

    private SharedPreferences prefs;
    private ExecutorService executor;

    private TextView status;
    private TextView summary;
    private LinearLayout timeline;
    private MaterialButton enableButton;
    private MaterialButton accessButton;

    /** Call only from the catalog entry; the caller owns that entry point. */
    static void show(AppCompatActivity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        var fragments = activity.getSupportFragmentManager();
        if (!fragments.isStateSaved() && fragments.findFragmentByTag(TAG) == null) {
            new ScreenActivityPluginDialog().showNow(fragments, TAG);
        }
    }

    @Override public Dialog onCreateDialog(Bundle savedState) {
        Context context = requireContext();
        prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        executor = Executors.newSingleThreadExecutor(runnable -> {
            Thread thread = new Thread(runnable, "screen-activity");
            thread.setDaemon(true);
            return thread;
        });

        LinearLayout content = new LinearLayout(context);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(context, 24), dp(context, 8), dp(context, 24), dp(context, 8));

        addText(content, "只读取 Android 使用情况访问权限提供的本机应用使用时长、"
                + "亮屏时间与解锁次数。数据只在本机显示，不保存、不上传，"
                + "也不读取屏幕画面或文字。", false);

        status = addText(content, "", true);
        summary = addText(content, "", true);
        summary.setVisibility(View.GONE);

        timeline = new LinearLayout(context);
        timeline.setOrientation(LinearLayout.VERTICAL);
        content.addView(timeline, matchWrap());

        enableButton = addButton(content, "", true);
        accessButton = addButton(content, "打开使用情况访问设置", false);
        accessButton.setVisibility(View.GONE);

        addHeading(content, "屏幕内容");
        addText(content, "屏幕内容会话：暂不可用", false);
        addText(content, "此设备无法限定为单个 App，暂不提供采集。", false);
        addText(content, "Root 实验工具不在普通版提供", false);

        ScrollView scroll = new ScrollView(context);
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        enableButton.setOnClickListener(view -> toggleEnabled());
        accessButton.setOnClickListener(view -> ScreenTimeUsage.openSettings(context));

        return new MaterialAlertDialogBuilder(context)
                .setTitle("屏幕使用")
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
    }

    @Override public void onResume() {
        super.onResume();
        refresh();
    }

    @Override public void onPause() {
        super.onPause();
        generation.incrementAndGet();
        clearUsage();
        if (prefs != null && prefs.getBoolean(KEY_ENABLED, false) && status != null) {
            status.setText("已暂停读取。返回后会自动重新检查。");
        }
    }

    @Override public void onDestroyView() {
        generation.incrementAndGet();
        if (executor != null) {
            executor.shutdownNow();
            executor = null;
        }
        prefs = null;
        status = null;
        summary = null;
        timeline = null;
        enableButton = null;
        accessButton = null;
        super.onDestroyView();
    }

    private void toggleEnabled() {
        if (prefs == null) return;
        boolean next = !prefs.getBoolean(KEY_ENABLED, false);
        prefs.edit().putBoolean(KEY_ENABLED, next).apply();
        if (!next) {
            generation.incrementAndGet();
        }
        refresh();
    }

    /**
     * Renders the current gate state. When disabled this returns before the
     * access check, and when access is missing it clears any visible rows, so
     * opening or returning to the detail never reads usage history without an
     * explicit enable plus a current grant.
     */
    private void refresh() {
        if (!isAdded() || prefs == null || status == null) return;
        int gen = generation.incrementAndGet();
        Context context = requireContext().getApplicationContext();
        boolean enabled = prefs.getBoolean(KEY_ENABLED, false);
        if (!enabled) {
            clearUsage();
            enableButton.setText("启用屏幕使用概览");
            accessButton.setVisibility(View.GONE);
            status.setText("默认关闭。启用后才会在本机读取今天的使用情况；"
                    + "不启用就不读取任何使用记录。");
            return;
        }
        enableButton.setText("停用");
        boolean hasAccess = ScreenTimeUsage.hasAccess(context);
        if (!hasAccess) {
            clearUsage();
            accessButton.setVisibility(View.VISIBLE);
            status.setText("尚未授予「使用情况访问权限」。点下方按钮前往系统设置；"
                    + "返回后会自动重新检查。");
            return;
        }
        accessButton.setVisibility(View.GONE);
        summary.setVisibility(View.VISIBLE);
        summary.setText("正在读取今天的本机使用情况…");
        status.setText("只统计应用使用时长、亮屏与解锁次数，不读取屏幕内容。");
        if (executor == null) return;
        try {
            executor.execute(() -> {
                Snapshot snapshot;
                try {
                    snapshot = load(context, MAX_TIMELINE_ROWS);
                } catch (Throwable error) {
                    post(gen, () -> {
                        clearUsage();
                        status.setText("读取失败：" + error.getClass().getSimpleName()
                                + "。数据只在本机，可关闭后重试。");
                    });
                    return;
                }
                post(gen, () -> render(snapshot));
            });
        } catch (RejectedExecutionException ignored) {
            // The dialog is closing; teardown already invalidated this generation.
        }
    }

    private void post(int gen, Runnable action) {
        main.post(() -> {
            if (gen != generation.get() || !isAdded() || !isResumed() || status == null) return;
            Context context = getContext();
            if (context == null || prefs == null) return;
            boolean enabled = prefs.getBoolean(KEY_ENABLED, false);
            if (!enabled || !ScreenTimeUsage.hasAccess(context.getApplicationContext())) {
                clearUsage();
                enableButton.setText(enabled ? "停用" : "启用屏幕使用概览");
                accessButton.setVisibility(enabled ? View.VISIBLE : View.GONE);
                status.setText(enabled
                        ? "使用情况访问权限已失效。点下方按钮前往系统设置；返回后会自动重新检查。"
                        : "已停用，不读取任何使用记录。");
                return;
            }
            action.run();
        });
    }

    private void render(Snapshot snapshot) {
        if (snapshot.timeline.isEmpty() && snapshot.screenOnMs <= 0 && snapshot.unlocks <= 0) {
            clearUsage();
            status.setText("已启用，但今天还没有可统计的使用记录。"
                    + "系统可能刚开启访问权限，或本机今天没有记录。");
            return;
        }
        summary.setVisibility(View.VISIBLE);
        summary.setText("今天 · 亮屏 " + ScreenTimeLogic.fmtDuration(snapshot.screenOnMs)
                + " · 解锁 " + snapshot.unlocks + " 次");
        status.setText(snapshot.timeline.isEmpty()
                ? "今天没有可列出的应用活动。"
                : "今天最近的应用活动，最多 " + MAX_TIMELINE_ROWS + " 条。");
        timeline.removeAllViews();
        for (Row row : snapshot.timeline) {
            MaterialTextView view = new MaterialTextView(requireContext());
            view.setTextAppearance(
                    com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
            StringBuilder text = new StringBuilder(row.app);
            text.append('\n').append(row.timeOfDay);
            if (row.ms > 0) text.append(" · ").append(ScreenTimeLogic.fmtDuration(row.ms));
            view.setText(text);
            timeline.addView(view, matchWrap());
        }
    }

    private void clearUsage() {
        if (summary != null) {
            summary.setText("");
            summary.setVisibility(View.GONE);
        }
        if (timeline != null) timeline.removeAllViews();
    }

    /**
     * Reads only the day window the UI labels as today; never a wider range.
     * The query end is clamped to now because collect() closes a still-open
     * screen-on or foreground interval at its {@code to} argument, and
     * tomorrow's midnight would credit the future hours as if they had passed.
     */
    private static Snapshot load(Context context, int limit) {
        long dayStart = ScreenTimeLogic.startOf(ScreenTimeLogic.today());
        long dayEnd = ScreenTimeLogic.nextDayStart(dayStart);
        long usageEnd = Math.min(dayEnd, System.currentTimeMillis());
        ScreenTimeLogic.Usage usage = ScreenTimeUsage.collect(context, dayStart, usageEnd);
        Map<String, String> labels = labels(context, usage);
        ScreenTimeLogic.Day day = ScreenTimeLogic.build(
                new ArrayList<>(), usage, dayStart, usageEnd, labels);

        Snapshot out = new Snapshot();
        out.screenOnMs = day.screenOnMs;
        out.unlocks = day.unlocks;
        java.text.DateFormat clock = android.text.format.DateFormat.getTimeFormat(context);
        List<ScreenTimeLogic.Seg> segments = day.segments;
        int from = Math.max(0, segments.size() - limit);
        for (int i = segments.size() - 1; i >= from; i--) {
            ScreenTimeLogic.Seg segment = segments.get(i);
            Row row = new Row();
            row.app = segment.app;
            row.timeOfDay = clock.format(new Date(segment.start));
            row.ms = segment.ms();
            out.timeline.add(row);
        }
        return out;
    }

    private static Map<String, String> labels(Context context, ScreenTimeLogic.Usage usage) {
        Map<String, String> out = new HashMap<>();
        PackageManager manager = context.getPackageManager();
        for (String pkg : usage.appMs.keySet()) {
            try {
                ApplicationInfo info = manager.getApplicationInfo(pkg, 0);
                out.put(pkg, manager.getApplicationLabel(info).toString());
            } catch (Exception ignored) {
                // Uninstalled or hidden packages fall back to a package-derived name.
            }
        }
        return out;
    }

    private static final class Snapshot {
        long screenOnMs;
        int unlocks;
        final List<Row> timeline = new ArrayList<>();
    }

    private static final class Row {
        String app;
        String timeOfDay;
        long ms;
    }

    private static TextView addText(LinearLayout parent, String text, boolean live) {
        MaterialTextView view = new MaterialTextView(parent.getContext());
        view.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        view.setText(text);
        if (live) view.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        parent.addView(view, matchWrap());
        return view;
    }

    private static void addHeading(LinearLayout parent, String text) {
        MaterialTextView view = new MaterialTextView(parent.getContext());
        view.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        view.setTypeface(view.getTypeface(), android.graphics.Typeface.BOLD);
        view.setText(text);
        LinearLayout.LayoutParams params = matchWrap();
        params.topMargin = dp(parent.getContext(), 16);
        parent.addView(view, params);
    }

    private static MaterialButton addButton(LinearLayout parent, String label, boolean primary) {
        MaterialButton button = primary ? new MaterialButton(parent.getContext())
                : new MaterialButton(parent.getContext(), null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        parent.addView(button, matchWrap());
        return button;
    }

    private static LinearLayout.LayoutParams matchWrap() {
        return new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
    }

    private static int dp(Context context, int value) {
        return Math.round(value * context.getResources().getDisplayMetrics().density);
    }
}
