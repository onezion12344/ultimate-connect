package ai.onezion.phoneclip;

import android.content.res.ColorStateList;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.os.Bundle;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;

import java.text.SimpleDateFormat;
import java.util.Calendar;
import java.util.Date;
import java.util.Locale;

/**
 * The screen-time plugin's own screen. Everything it shows comes from the local
 * database: Android usage totals plus the accessibility/frame timeline.
 */
public class ScreenTimeActivity extends AppCompatActivity {
    private static final int CARD =
            com.google.android.material.R.attr.colorSurfaceContainer;
    private static final int BORDER =
            com.google.android.material.R.attr.colorOutlineVariant;
    private static final int GOLD = androidx.appcompat.R.attr.colorPrimary;
    private static final int TEXT =
            com.google.android.material.R.attr.colorOnSurface;
    private static final int MUTED =
            com.google.android.material.R.attr.colorOnSurfaceVariant;

    private String date = ScreenTimeLogic.today();
    private int generation;
    private TextView dateView;
    private TextView big;
    private TextView sub;
    private TextView tracked;
    private LinearLayout body;
    private HourBars hours;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(android.R.attr.colorBackground));

        root.addView(topBar());
        root.addView(dateBar());

        ScrollView scroll = new ScrollView(this);
        body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), dp(4), dp(16), dp(28));
        scroll.addView(body, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        setContentView(root);
        load();
    }

    private View topBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(12), dp(12), dp(16), dp(4));

        TextView back = text("‹", 30, TEXT);
        back.setGravity(Gravity.CENTER);
        back.setPadding(dp(8), 0, dp(12), dp(2));
        back.setOnClickListener(v -> finish());
        bar.addView(back);

        TextView title = text("屏幕时间", 20, TEXT);
        title.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        bar.addView(title, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        android.widget.Switch sw = new android.widget.Switch(this);
        sw.setChecked(Config.stOn(this));
        sw.setOnCheckedChangeListener((b, on) -> {
            Config.setStOn(this, on);
            load();
        });
        bar.addView(sw);
        return bar;
    }

    private View dateBar() {
        LinearLayout bar = new LinearLayout(this);
        bar.setOrientation(LinearLayout.HORIZONTAL);
        bar.setGravity(Gravity.CENTER_VERTICAL);
        bar.setPadding(dp(16), dp(2), dp(16), dp(8));

        TextView prev = text("‹", 24, MUTED);
        prev.setPadding(dp(6), 0, dp(14), 0);
        prev.setOnClickListener(v -> shift(-1));
        bar.addView(prev);

        dateView = text("", 14, TEXT);
        dateView.setGravity(Gravity.CENTER);
        bar.addView(dateView, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        TextView next = text("›", 24, MUTED);
        next.setPadding(dp(14), 0, dp(6), 0);
        next.setOnClickListener(v -> shift(1));
        bar.addView(next);

        TextView today = text("今天", 13, GOLD);
        today.setPadding(dp(12), dp(8), 0, dp(8));
        today.setOnClickListener(v -> {
            date = ScreenTimeLogic.today();
            load();
        });
        bar.addView(today);
        return bar;
    }

    private void shift(int days) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Calendar c = Calendar.getInstance();
            c.setTime(f.parse(date));
            c.add(Calendar.DAY_OF_YEAR, days);
            date = f.format(c.getTime());
            load();
        } catch (Exception ignored) {}
    }

    private void load() {
        int gen = ++generation;
        if (dateView != null) {
            dateView.setText(dateLabel(date));
        }
        body.removeAllViews();
        body.addView(text("读取中…", 13, MUTED));
        new Thread(() -> {
            ScreenTimePlugin.Report r;
            try {
                r = ScreenTimePlugin.load(this, date);
            } catch (Throwable e) {
                runOnUiThread(() -> {
                    if (gen != generation) return;
                    body.removeAllViews();
                    body.addView(text("读取失败：" + e.getClass().getSimpleName(), 13, MUTED));
                });
                return;
            }
            runOnUiThread(() -> {
                if (gen == generation) render(r);
            });
        }, "st-screen").start();
    }

    private void render(ScreenTimePlugin.Report r) {
        body.removeAllViews();
        body.addView(summaryCard(r));
        body.addView(dataCard(r));
        if (!r.usageAccess || (r.content && !r.accessibility)) {
            body.addView(permissionCard(r));
        }
        body.addView(hourCard(r));
        body.addView(appsCard(r));
        body.addView(timelineCard(r));

        TextView note = text(
                "数据只在本机。内容追踪是整屏截屏 PoC，可能包含通知、叠加层、"
                        + "密码或验证码；关闭开关立即停止，清除按钮删除本机数据。",
                11, MUTED);
        note.setPadding(dp(4), dp(16), dp(4), 0);
        body.addView(note);
    }

    private View summaryCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        LinearLayout top = new LinearLayout(this);
        top.setOrientation(LinearLayout.HORIZONTAL);
        top.setGravity(Gravity.CENTER_VERTICAL);
        big = text(ScreenTimeLogic.fmtDuration(r.day.screenOnMs), 40, TEXT);
        big.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
        top.addView(big, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);
        right.setGravity(Gravity.END);
        TextView unlocks = text("解锁 " + r.day.unlocks + " 次", 13, TEXT);
        right.addView(unlocks);
        right.addView(text(r.usageAccess ? "Android 使用统计" : "Android 统计未授权",
                11, MUTED));
        top.addView(right);
        c.addView(top);

        sub = text((r.content ? "内容追踪 " : "仅元数据 ")
                + ScreenTimeLogic.fmtDuration(r.day.trackedMs)
                + " · " + r.day.segments.size() + " 段", 13, MUTED);
        sub.setPadding(0, dp(8), 0, 0);
        c.addView(sub);

        if (r.day.usage.screenOnMs > 0) {
            long pct = Math.min(100, r.day.trackedMs * 100 / r.day.usage.screenOnMs);
            tracked = text("覆盖 " + pct + "% 的屏幕时间"
                    + (r.day.focus != null
                        ? " · 最长专注 " + ScreenTimeLogic.fmtDuration(r.day.focusMs) : ""),
                    12, MUTED);
            tracked.setPadding(0, dp(3), 0, 0);
            c.addView(tracked);
        }

        if (!r.tracking) {
            TextView off = text("追踪已关闭 · 右上角开关开启后开始记录", 12, GOLD);
            off.setPadding(0, dp(10), 0, 0);
            c.addView(off);
        }

        StringBuilder cats = new StringBuilder();
        java.util.List<java.util.Map.Entry<String, Long>> ranked =
                new java.util.ArrayList<>(r.day.categoryMs.entrySet());
        ranked.sort((a, b) -> Long.compare(b.getValue(), a.getValue()));
        for (java.util.Map.Entry<String, Long> e : ranked) {
            if (cats.length() > 0) cats.append(" · ");
            cats.append(categoryLabel(e.getKey())).append(' ')
                    .append(ScreenTimeLogic.fmtDuration(e.getValue()));
            if (cats.length() > 60) break;
        }
        if (cats.length() > 0) {
            TextView cat = text(cats.toString(), 12, MUTED);
            cat.setPadding(0, dp(8), 0, 0);
            c.addView(cat);
        }
        return wrap(c);
    }

    private View dataCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        c.addView(text("采集（个人 PoC）", 14, TEXT));

        boolean armed = Config.stShotConsent(this) >= ScreenTimeConsent.SHOT_VERSION;
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setPadding(0, dp(10), 0, 0);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        labels.addView(text("内容追踪（整屏截屏）", 13, TEXT));
        TextView sub = text(armed
                ? "已开启 · 可能包含通知/密码/验证码，仅自用"
                : "默认关闭 · 整屏截图，不承诺排除敏感内容", 11, MUTED);
        sub.setPadding(0, dp(2), 0, 0);
        labels.addView(sub);
        android.widget.Switch content = new android.widget.Switch(this);
        content.setChecked(armed);
        content.setOnCheckedChangeListener((b, on) -> {
            if (on && Config.stShotConsent(this) < ScreenTimeConsent.SHOT_VERSION) {
                content.setChecked(false);
                confirmContent(content);
            } else if (!on) {
                Config.setStShotConsent(this, 0);
                Config.setStContent(this, false);
                ScreenTimePlugin.invalidateCache();
                load();
            }
        });
        row.addView(content);
        c.addView(row);

        LinearLayout orow = new LinearLayout(this);
        orow.setOrientation(LinearLayout.HORIZONTAL);
        orow.setGravity(Gravity.CENTER_VERTICAL);
        orow.setPadding(0, dp(12), 0, 0);
        LinearLayout olabels = new LinearLayout(this);
        olabels.setOrientation(LinearLayout.VERTICAL);
        orow.addView(olabels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        olabels.addView(text("本地 OCR", 13, TEXT));
        TextView osub = text("默认关闭 · 模型随 App 安装，不联网", 11, MUTED);
        osub.setPadding(0, dp(2), 0, 0);
        olabels.addView(osub);
        android.widget.Switch ocr = new android.widget.Switch(this);
        ocr.setEnabled(armed);
        ocr.setChecked(armed && r.ocr);
        ocr.setOnCheckedChangeListener((b, on) -> {
            Config.setStOcr(this, on);
            ScreenTimePlugin.invalidateCache();
            load();
        });
        orow.addView(ocr);
        c.addView(orow);

        LinearLayout srow = new LinearLayout(this);
        srow.setOrientation(LinearLayout.HORIZONTAL);
        srow.setGravity(Gravity.CENTER_VERTICAL);
        srow.setPadding(0, dp(12), 0, 0);
        LinearLayout slabels = new LinearLayout(this);
        slabels.setOrientation(LinearLayout.VERTICAL);
        srow.addView(slabels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        slabels.addView(text("受保护窗口文字回退", 13, TEXT));
        TextView ssub = text("默认关闭 · 截屏失败时只读文字，不是图片", 11, MUTED);
        ssub.setPadding(0, dp(2), 0, 0);
        slabels.addView(ssub);
        android.widget.Switch secure = new android.widget.Switch(this);
        secure.setEnabled(armed);
        secure.setChecked(armed && Config.stSecureText(this));
        secure.setOnCheckedChangeListener((b, on) -> {
            Config.setStSecureText(this, on);
            ScreenTimePlugin.invalidateCache();
            load();
        });
        srow.addView(secure);
        c.addView(srow);

        TextView note = text("整屏截图可能包含通知、叠加层、密码或验证码；"
                + "文字回退只读受保护窗口的无障碍文字，也不是图片，可能包含密码/验证码。"
                + "数据只存本机，可随时关闭/清除。",
                11, MUTED);
        note.setPadding(0, dp(12), 0, 0);
        c.addView(note);

        MaterialButton clear = button("清除本机数据", false, v -> confirmClear());
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        clp.topMargin = dp(10);
        c.addView(clear, clp);
        return wrap(c);
    }

    private void confirmContent(android.widget.Switch sw) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("开启内容追踪 PoC？")
                .setMessage("这是本人设备的试验功能：按间隔截取整屏并保存在本机，"
                        + "可能包含通知、叠加层、密码或验证码；不承诺排除敏感内容。"
                        + "可随时关闭并清除。仅自用。")
                .setNegativeButton("取消", null)
                .setPositiveButton("开启 PoC", (d, w) -> {
                    Config.setStShotConsent(this, ScreenTimeConsent.SHOT_VERSION);
                    Config.setStContent(this, true);
                    Config.setStFrames(this, true);
                    sw.setChecked(true);
                    ScreenTimePlugin.invalidateCache();
                    if (!Devices.accessibilityEnabled(this)) {
                        toast("还需在无障碍设置中启用 ZionConnect");
                        try {
                            startActivity(new android.content.Intent(
                                    android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                        } catch (Exception ignored) {}
                    }
                    load();
                })
                .show();
    }

    private void confirmClear() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("清除屏幕时间数据？")
                .setMessage("会删除本机保存的屏幕时间记录，包括旧版本可能留下的实验记录。"
                        + "Android 使用统计不受影响，仍可在系统设置里查看。"
                        + "这是尽力删除，不承诺取证级擦除。")
                .setNegativeButton("取消", null)
                .setPositiveButton("清除", (d, w) -> {
                    long before = ScreenTimePlugin.generation();
                    ScreenTimePlugin.clear(this, (ok, gen) -> {
                        if (ok && gen > before) {
                            toast("已清除本机数据");
                            load();
                        } else {
                            toast("清除未完成，请重试");
                        }
                    });
                })
                .show();
    }

    private View permissionCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        c.addView(text(r.usageAccess ? "需要无障碍" : "需要「使用情况访问」", 14, TEXT));
        if (!r.usageAccess) {
            TextView line = text("用于读取各 App 的前台时长、解锁次数与屏幕点亮时间。"
                    + "这是 Android 的特殊访问授权，不是普通运行时权限。", 12, MUTED);
            line.setPadding(0, dp(6), 0, dp(8));
            c.addView(line);
            c.addView(button("打开使用情况访问设置", true,
                    v -> ScreenTimeUsage.openSettings(this)));
        }
        if (r.content && !r.accessibility) {
            TextView line = text("内容追踪 PoC 已开启，但无障碍未开启：截屏需要它。"
                    + "没有它就只有 Android 统计的 App 段。", 12, MUTED);
            line.setPadding(0, dp(10), 0, dp(8));
            c.addView(line);
            c.addView(button("打开无障碍设置", true, v -> {
                try {
                    startActivity(new android.content.Intent(
                            android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS));
                } catch (Exception e) {
                    toast("无法打开无障碍设置");
                }
            }));
        }
        return wrap(c);
    }

    private View hourCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        c.addView(text("每小时屏幕时间", 14, TEXT));
        hours = new HourBars();
        hours.data = r.day.hourMs;
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(118));
        lp.topMargin = dp(10);
        c.addView(hours, lp);
        return wrap(c);
    }

    private View appsCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        c.addView(text("应用", 14, TEXT));
        if (r.apps.isEmpty()) {
            TextView empty = text("今天还没有应用记录", 12, MUTED);
            empty.setPadding(0, dp(10), 0, 0);
            c.addView(empty);
            return wrap(c);
        }
        long max = 1;
        for (ScreenTimeLogic.AppTotal a : r.apps) {
            max = Math.max(max, Math.max(a.ms, a.trackedMs));
        }
        for (int i = 0; i < r.apps.size(); i++) {
            ScreenTimeLogic.AppTotal a = r.apps.get(i);
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setGravity(Gravity.CENTER_VERTICAL);
            row.setPadding(0, dp(i == 0 ? 10 : 7), 0, 0);

            TextView name = text(a.label, 13, TEXT);
            name.setSingleLine(true);
            row.addView(name, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            row.addView(text(ScreenTimeLogic.fmtDuration(
                    Math.max(a.ms, a.trackedMs)), 12, MUTED));
            c.addView(row);

            ProgressBar bar = new ProgressBar(this, null,
                    android.R.attr.progressBarStyleHorizontal);
            bar.setMax(1000);
            bar.setProgress((int) (1000L * Math.max(a.ms, a.trackedMs) / max));
            bar.setProgressTintList(ColorStateList.valueOf(color(GOLD)));
            LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(5));
            blp.topMargin = dp(4);
            c.addView(bar, blp);
        }
        return wrap(c);
    }

    private View timelineCard(ScreenTimePlugin.Report r) {
        LinearLayout c = cardContent();
        c.addView(text("时间线", 14, TEXT));
        if (r.day.segments.isEmpty()) {
            String msg;
            if (!r.content) {
                msg = "内容追踪关闭：这里只显示 Android 统计的 App 段。";
            } else if (!r.accessibility) {
                msg = "内容追踪已开启，但无障碍未开启，暂时没有窗口时间线。";
            } else {
                msg = "今天还没有时间线。使用手机后会按 App 与窗口内容分段。";
            }
            TextView empty = text(msg, 12, MUTED);
            empty.setPadding(0, dp(10), 0, 0);
            c.addView(empty);
            return wrap(c);
        }
        SimpleDateFormat hm = new SimpleDateFormat("HH:mm", Locale.US);
        int shown = 0;
        for (ScreenTimeLogic.Seg s : r.day.segments) {
            if (shown++ >= 120) break;
            LinearLayout row = new LinearLayout(this);
            row.setOrientation(LinearLayout.HORIZONTAL);
            row.setPadding(0, dp(12), 0, 0);

            TextView time = text(hm.format(new Date(s.start)) + "\n"
                    + hm.format(new Date(s.end)), 11, MUTED);
            time.setTypeface(android.graphics.Typeface.MONOSPACE);
            time.setPadding(0, dp(2), dp(12), 0);
            row.addView(time);

            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            LinearLayout head = new LinearLayout(this);
            head.setOrientation(LinearLayout.HORIZONTAL);
            head.setGravity(Gravity.CENTER_VERTICAL);

            TextView app = text(s.app, 14, TEXT);
            app.setTypeface(android.graphics.Typeface.DEFAULT_BOLD);
            head.addView(app);
            TextView chip = text(categoryLabel(s.category), 10, GOLD);
            chip.setPadding(dp(8), dp(2), dp(8), dp(2));
            android.graphics.drawable.GradientDrawable bg =
                    new android.graphics.drawable.GradientDrawable();
            bg.setColor(color(CARD));
            bg.setCornerRadius(dp(8));
            bg.setStroke(dp(1), color(BORDER));
            chip.setBackground(bg);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            clp.leftMargin = dp(8);
            head.addView(chip, clp);
            col.addView(head);

            if (!s.title.isEmpty() && !s.title.equalsIgnoreCase(s.app)) {
                TextView title = text(s.title, 12, TEXT);
                title.setPadding(0, dp(2), 0, 0);
                title.setSingleLine(true);
                col.addView(title);
            }
            if (!s.summary.isEmpty()) {
                TextView sum = text(s.summary, 11, MUTED);
                sum.setPadding(0, dp(3), 0, 0);
                sum.setMaxLines(3);
                col.addView(sum);
            }
            TextView meta = text(ScreenTimeLogic.fmtDuration(s.ms())
                    + (s.frames > 0 ? " · " + s.frames + " 帧" : ""), 10, MUTED);
            meta.setPadding(0, dp(3), 0, 0);
            col.addView(meta);

            row.addView(col, new LinearLayout.LayoutParams(0,
                    ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
            c.addView(row);

            View divider = new View(this);
            divider.setBackgroundColor(color(BORDER));
            LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
            dlp.topMargin = dp(10);
            c.addView(divider, dlp);
        }
        return wrap(c);
    }

    // ---- pieces -------------------------------------------------------------

    private LinearLayout cardContent() {
        LinearLayout c = new LinearLayout(this);
        c.setOrientation(LinearLayout.VERTICAL);
        c.setPadding(dp(16), dp(16), dp(16), dp(16));
        return c;
    }

    private View wrap(LinearLayout content) {
        MaterialCardView card = new MaterialCardView(this, null,
                com.google.android.material.R.attr.materialCardViewFilledStyle);
        card.setRadius(dp(16));
        card.setCardBackgroundColor(color(CARD));
        card.setStrokeWidth(dp(1));
        card.setStrokeColor(color(BORDER));
        card.addView(content);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        card.setLayoutParams(lp);
        return card;
    }

    private MaterialButton button(String label, boolean primary, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null,
                primary ? com.google.android.material.R.attr.materialButtonStyle
                        : com.google.android.material.R.attr.materialButtonTonalStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(dp(44));
        b.setOnClickListener(l);
        return b;
    }

    private TextView text(String value, float size, int colorAttr) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color(colorAttr));
        return t;
    }

    private int color(int attr) {
        return com.google.android.material.color.MaterialColors.getColor(
                this, attr, 0xFF000000);
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private void toast(String msg) {
        android.widget.Toast.makeText(this, msg, android.widget.Toast.LENGTH_SHORT).show();
    }

    private String dateLabel(String key) {
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd", Locale.US);
            Date d = f.parse(key);
            Calendar c = Calendar.getInstance();
            c.setTime(d);
            String md = new SimpleDateFormat("M月d日", Locale.CHINA).format(d);
            if (key.equals(ScreenTimeLogic.today())) return "今天 · " + md;
            String[] week = {"日", "一", "二", "三", "四", "五", "六"};
            return md + " · 周" + week[c.get(Calendar.DAY_OF_WEEK) - 1];
        } catch (Exception e) {
            return key;
        }
    }

    private static String categoryLabel(String key) {
        switch (key) {
            case "communication": return "沟通";
            case "social": return "社交";
            case "video": return "视频";
            case "music": return "音乐";
            case "work": return "工作";
            case "reading": return "阅读";
            case "browsing": return "浏览";
            case "games": return "游戏";
            case "system": return "系统";
            default: return "其他";
        }
    }

    /** 24 bars, no dependencies. Draws the Android usage buckets when present. */
    private final class HourBars extends View {
        long[] data = new long[24];
        private final Paint bar = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);

        HourBars() {
            super(ScreenTimeActivity.this);
            bar.setColor(color(GOLD));
            label.setColor(color(MUTED));
            label.setTextSize(dp(9));
        }

        @Override protected void onDraw(Canvas canvas) {
            int w = getWidth();
            int h = getHeight();
            if (w <= 0 || h <= 0) return;
            int labelH = dp(16);
            int chartH = h - labelH;
            long max = 1;
            for (long v : data) max = Math.max(max, v);
            float slot = w / 24f;
            float bw = Math.max(dp(2), slot * 0.56f);
            float base = chartH;
            for (int i = 0; i < 24; i++) {
                float bh = chartH * (data[i] / (float) max);
                if (data[i] > 0 && bh < dp(2)) bh = dp(2);
                float left = i * slot + (slot - bw) / 2f;
                RectF r = new RectF(left, base - bh, left + bw, base);
                canvas.drawRoundRect(r, bw / 2f, bw / 2f, bar);
            }
            int[] marks = {0, 6, 12, 18, 23};
            for (int m : marks) {
                String s = String.valueOf(m);
                float tw = label.measureText(s);
                float x = m * slot + slot / 2f - tw / 2f;
                if (m == 23) x = w - tw;
                canvas.drawText(s, Math.max(0, x), h - dp(3), label);
            }
        }
    }
}
