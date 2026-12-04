package ai.onezion.phoneclip;

import android.Manifest;
import android.content.ClipData;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.Settings;
import android.text.InputType;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.Switch;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.bottomnavigation.BottomNavigationView;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;
import com.google.android.material.navigation.NavigationBarView;
import com.google.android.material.navigationrail.NavigationRailView;
import com.google.android.material.snackbar.Snackbar;
import com.google.android.material.textfield.TextInputLayout;

import java.util.ArrayList;

import rikka.shizuku.Shizuku;

public class MainActivity extends AppCompatActivity {
    // Theme attributes, not raw colors: Material You supplies the actual values.
    private static final int CARD =
            com.google.android.material.R.attr.colorSurfaceContainer;
    private static final int BORDER =
            com.google.android.material.R.attr.colorOutlineVariant;
    private static final int CORAL =
            com.google.android.material.R.attr.colorSecondary;
    private static final int GOLD =
            androidx.appcompat.R.attr.colorPrimary;
    private static final int TEXT =
            com.google.android.material.R.attr.colorOnSurface;
    private static final int MUTED =
            com.google.android.material.R.attr.colorOnSurfaceVariant;

    private static final int REQ_FILES = 21;
    private static final int REQ_PHOTOS = 22;
    private static final int REQ_SHIZUKU = 23;
    private static final int REQ_TRANSCRIBE = 24;

    private static final int TAB_DEVICES = 0;
    private static final int TAB_SEND = 1;
    private static final int TAB_PLUGINS = 2;
    private static final int TAB_COUNT = 3;
    private static final String STATE_TAB = "current_tab";

    // Navigation shape: a bottom bar on narrow portrait windows, a rail
    // everywhere else (landscape, tablets, unfolded).
    private static final int NAV_BOTTOM = 0;
    private static final int NAV_RAIL = 1;

    private MaterialToolbar toolbar;
    private NavigationBarView nav;
    private View toolbarDivider;
    private TextView toolbarStatusView;
    private int layoutMode;
    private int hpadDp;
    private EditText serverField;
    private EditText tokenField;
    private TextView filesAccessView;
    private boolean photoWarning;

    // device panel
    private LinearLayout devicesContainer;
    private TextView devicesNote;
    private TextView selfNameView;
    private TextView selfStateView;
    private TextView selfAttentionView;
    private View selfDot;
    private final java.util.List<Devices.Device> deviceList = new ArrayList<>();
    private boolean devicesLoading;
    private boolean devicesRefreshPending;
    private long devicesFetchedAt;
    private String devicesError;
    private boolean showOldDevices;
    private int pendingTab = -1;
    private String pendingExpand;
    private final java.util.Map<String, View> groupHeads = new java.util.HashMap<>();
    private final java.util.Map<String, LinearLayout> groupBodies = new java.util.HashMap<>();
    private int currentTab;
    private boolean resumed;
    private androidx.activity.OnBackPressedCallback backCallback;

    private static final int DOT_ON = 0xFF34A853;
    private static final int DOT_WARN = 0xFFF9AB00;
    private static final int DOT_OFF = 0xFF9AA0A6;

    private static final int REQ_MODEL = 23;

    private android.widget.Switch inferSwitch;
    private TextView inferStatus;
    private TextView inferModel;
    private TextView inferRowStatus;
    private MaterialButton inferDownload;
    private TextInputLayout inferTokenBox;
    private TextView mcpRowStatus;
    private android.widget.Switch mcpSwitch;
    private volatile boolean downloadPaused;
    private Thread downloadThread;
    private int inferTicks;
    private android.widget.Switch remoteExecSwitch;
    private final android.os.Handler ui =
            new android.os.Handler(android.os.Looper.getMainLooper());

    private final Shizuku.OnRequestPermissionResultListener shizukuPermission =
            (requestCode, grantResult) -> {
                if (requestCode != REQ_SHIZUKU) return;
                boolean granted = grantResult == PackageManager.PERMISSION_GRANTED;
                if (granted) {
                    Config.setRemoteExec(this, true);
                    toast("Shizuku 已授权，远程执行已开启");
                } else {
                    toast("Shizuku 授权被拒绝");
                }
                if (remoteExecSwitch != null) remoteExecSwitch.setChecked(granted);
            };

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        androidx.core.view.WindowInsetsControllerCompat wic =
                androidx.core.view.WindowCompat.getInsetsController(getWindow(), getWindow().getDecorView());
        wic.setAppearanceLightStatusBars(!night);
        wic.setAppearanceLightNavigationBars(!night);
        int initialTab = normalizeTab(state != null
                ? state.getInt(STATE_TAB, TAB_DEVICES)
                : TAB_DEVICES);
        setContentView(buildUi());
        // The connection fields and the status line live on the devices tab.
        // Build that view even when another tab is restored, so intents and
        // status updates never touch null fields.
        viewFor(TAB_DEVICES);
        Shizuku.addRequestPermissionResultListener(shizukuPermission);
        installBackHandler();
        applyIntent(getIntent());
        if (pendingTab >= 0) initialTab = normalizeTab(pendingTab);
        selectTab(initialTab);
        expandPendingGroup();
        if (Config.enabled(this) && !ClipService.isRunning(this)) ClipService.start(this);
        refresh();
        // inferTick starts in onResume: it polls binder state once a second and
        // has no business running while the activity is paused or on another tab.
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        applyIntent(intent);
        if (pendingTab >= 0) selectTab(normalizeTab(pendingTab));
        expandPendingGroup();
        refresh();
    }

    /** Jump to a tab / expand a send subgroup, used by the transcription settings button. */
    private void expandPendingGroup() {
        pendingTab = -1;
        String title = pendingExpand;
        pendingExpand = null;
        if (title == null) return;
        View head = groupHeads.get(title);
        LinearLayout body = groupBodies.get(title);
        if (head != null && body != null && body.getVisibility() != View.VISIBLE) {
            head.performClick();
        }
    }

    private void applyIntent(Intent intent) {
        String server = intent.getStringExtra("server");
        String token = intent.getStringExtra("token");
        if (server != null) {
            Config.save(this, server, token);
            serverField.setText(Config.server(this));
            tokenField.setText(Config.token(this));
        }
        String tBase = intent.getStringExtra("tbase");
        if (tBase != null) {
            // a shell-dropped empty argument can leave "--es" here; treat anything that
            // is neither empty nor an http(s) URL as invalid instead of storing it
            String v = tBase.trim();
            if (v.startsWith("--")) v = "";
            if (v.isEmpty() || v.startsWith("http://") || v.startsWith("https://")) {
                Config.saveTranscribe(this, v, intent.getStringExtra("tkey"),
                        intent.getStringExtra("tmodel"), intent.getBooleanExtra("tsync", false));
            }
        }
        String vlmBase = intent.getStringExtra("vlmbase");
        if (vlmBase != null) {
            String v = vlmBase.trim();
            if (v.startsWith("--")) v = "";
            if (v.isEmpty() || v.startsWith("http")) {
                Config.saveVlm(this, intent.getBooleanExtra("vlmon", true), v,
                        intent.getStringExtra("vlmkey"),
                        intent.getStringExtra("vlmmodel"), Config.vlmHour(this));
            }
        }
        if (intent.getBooleanExtra("start", false)) startBridge();
        if (intent.getBooleanExtra("stop", false)) stopBridge();
        if (intent.getBooleanExtra("newest", false)) serviceAction("newest");
        if (intent.getBooleanExtra("test", false)) serviceAction("test");
        if (intent.getBooleanExtra("push", false)) serviceAction("push");
        String copy = intent.getStringExtra("copy");
        if (copy != null) {
            Intent i = new Intent(this, ClipService.class);
            i.putExtra("action", "copy").putExtra("text", copy);
            ShareActivity.startServiceSafely(this, i);
        }
        String tab = intent.getStringExtra("tab");
        if ("send".equals(tab)) pendingTab = TAB_SEND;
        else if ("plugins".equals(tab)) pendingTab = TAB_PLUGINS;
        else if ("devices".equals(tab)) pendingTab = TAB_DEVICES;
        String expand = intent.getStringExtra("expand");
        if (expand != null) pendingExpand = expand;
    }

    // ---- UI ----------------------------------------------------------------

    private View buildUi() {
        android.content.res.Configuration cfg = getResources().getConfiguration();
        layoutMode = navMode(cfg.screenWidthDp, cfg.screenHeightDp);
        hpadDp = cfg.screenWidthDp < 600 ? 16 : 24;

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(layoutMode == NAV_RAIL
                ? LinearLayout.HORIZONTAL : LinearLayout.VERTICAL);
        root.setBackgroundColor(color(com.google.android.material.R.attr.colorSurface));
        // API keys are not logins: keep password managers from offering to save them
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        if (layoutMode == NAV_RAIL) {
            NavigationRailView rail = new NavigationRailView(this, null,
                    com.google.android.material.R.attr.navigationRailStyle,
                    com.google.android.material.R.style
                            .Widget_Material3Expressive_NavigationRailView);
            rail.setFitsSystemWindows(false);
            installNav(rail);
            nav = rail;
            root.addView(rail, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.MATCH_PARENT));

            LinearLayout column = new LinearLayout(this);
            column.setOrientation(LinearLayout.VERTICAL);

            toolbar = new MaterialToolbar(this);
            toolbar.setTitle("OneZion Connect");
            toolbar.setMinimumHeight(dp(48));
            toolbar.inflateMenu(R.menu.toolbar_main);
            toolbar.setOnMenuItemClickListener(this::onToolbarMenu);
            // END-gravity custom children are laid out before the action menu,
            // so the status reads title … 运行中 ⋮.
            toolbarStatusView = text("已停止", 12, MUTED);
            toolbarStatusView.setGravity(Gravity.CENTER_VERTICAL);
            toolbarStatusView.setPadding(dp(8), 0, dp(8), 0);
            toolbar.addView(toolbarStatusView,
                    new androidx.appcompat.widget.Toolbar.LayoutParams(
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            ViewGroup.LayoutParams.WRAP_CONTENT,
                            Gravity.END | Gravity.CENTER_VERTICAL));
            alignTitleToColumn(toolbar);
            column.addView(toolbar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            toolbarDivider = new View(this);
            toolbarDivider.setBackgroundColor(color(BORDER));
            toolbarDivider.setVisibility(View.GONE);
            column.addView(toolbarDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

            tabContent = new FrameLayout(this);
            column.addView(tabContent, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            root.addView(column, new LinearLayout.LayoutParams(
                    0, ViewGroup.LayoutParams.MATCH_PARENT, 1f));

            root.setOnApplyWindowInsetsListener((v, insets) -> {
                androidx.core.view.WindowInsetsCompat compat =
                        androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(insets);
                androidx.core.graphics.Insets bars = compat.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.systemBars());
                androidx.core.graphics.Insets cut = compat.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.displayCutout());
                int startInset = Math.max(bars.left, cut.left);
                int endInset = Math.max(bars.right, cut.right);
                int topInset = Math.max(bars.top, cut.top);
                int bottomInset = Math.max(bars.bottom, cut.bottom);
                rail.setPadding(startInset, topInset, 0, bottomInset);
                // Toolbar uses minimumHeight as the menu's alignment height;
                // keep that at the content height and set the total explicitly.
                ViewGroup.LayoutParams barLp = toolbar.getLayoutParams();
                barLp.height = dp(48) + topInset;
                toolbar.setLayoutParams(barLp);
                toolbar.setPadding(0, topInset, 0, 0);
                column.setPadding(0, 0, endInset, bottomInset);
                return insets;
            });
        } else {
            toolbar = new MaterialToolbar(this);
            toolbar.setTitle("OneZion Connect");
            toolbar.setSubtitle("已停止");
            toolbar.setMinimumHeight(dp(64));
            toolbar.inflateMenu(R.menu.toolbar_main);
            toolbar.setOnMenuItemClickListener(this::onToolbarMenu);
            alignTitleToColumn(toolbar);
            root.addView(toolbar, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            toolbarDivider = new View(this);
            toolbarDivider.setBackgroundColor(color(BORDER));
            toolbarDivider.setVisibility(View.GONE);
            root.addView(toolbarDivider, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(1)));

            tabContent = new FrameLayout(this);
            root.addView(tabContent, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

            BottomNavigationView bottom = new BottomNavigationView(this);
            installNav(bottom);
            nav = bottom;
            root.addView(bottom, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));

            root.setOnApplyWindowInsetsListener((v, insets) -> {
                androidx.core.view.WindowInsetsCompat compat =
                        androidx.core.view.WindowInsetsCompat.toWindowInsetsCompat(insets);
                androidx.core.graphics.Insets bars = compat.getInsets(
                        androidx.core.view.WindowInsetsCompat.Type.systemBars());
                // Toolbar uses minimumHeight as the menu's alignment height;
                // keep that at 64 dp and set the total height explicitly so the
                // title block and the overflow share one vertical centre.
                ViewGroup.LayoutParams barLp = toolbar.getLayoutParams();
                barLp.height = dp(64) + bars.top;
                toolbar.setLayoutParams(barLp);
                toolbar.setPadding(0, bars.top, 0, 0);
                bottom.setPadding(0, 0, 0, bars.bottom);
                return insets;
            });
        }
        return root;
    }

    /** Both navigation widgets drive the same tab state. */
    private void installNav(NavigationBarView bar) {
        bar.inflateMenu(R.menu.nav_main);
        bar.setLabelVisibilityMode(NavigationBarView.LABEL_VISIBILITY_LABELED);
        bar.setOnItemSelectedListener(item -> {
            showTab(item.getItemId());
            return true;
        });
    }

    /**
     * Bottom navigation on narrow portrait windows; a rail otherwise. Pure and
     * host-tested: the Ace in landscape (794x361 dp) gets the rail, while a
     * normal portrait phone (411x914 dp) keeps the bottom bar.
     */
    static int navMode(int widthDp, int heightDp) {
        return (widthDp < 600 && heightDp >= 480) ? NAV_BOTTOM : NAV_RAIL;
    }

    /** Two content columns once the content area is wide enough. */
    static boolean twoPane(int contentWidthDp) {
        return contentWidthDp >= 720;
    }

    /** Content column width in px: available minus both side paddings, capped. */
    static int columnWidthPx(int availPx, int hpadPx, int maxPx) {
        int width = availPx - 2 * hpadPx;
        if (width <= 0) return 0;
        return Math.min(width, maxPx);
    }

    /**
     * Keeps the title on the same start edge as the measured content column.
     * The column width depends on the real window, rail and insets, so it is
     * computed after layout instead of from an assumed rail width.
     */
    private void alignTitleToColumn(final MaterialToolbar bar) {
        bar.setTitleMarginStart(0);
        bar.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
            int avail = r - l;
            int column = columnWidthPx(avail, dp(hpadDp), dp(840));
            if (column <= 0) column = avail;
            int margin = Math.max(0, (avail - column) / 2);
            if (bar.getContentInsetStart() != margin) {
                bar.setContentInsetsRelative(margin, bar.getContentInsetEnd());
            }
        });
    }

    private FrameLayout tabContent;
    private final java.util.Map<Integer, View> tabViews = new java.util.HashMap<>();

    private void showTab(int id) {
        int index;
        if (id == R.id.tab_send) index = TAB_SEND;
        else if (id == R.id.tab_plugins) index = TAB_PLUGINS;
        else index = TAB_DEVICES;
        currentTab = index;

        for (View v : tabViews.values()) {
            v.animate().cancel();
            v.setTranslationX(0f);
            v.setScaleX(1f);
            v.setScaleY(1f);
            v.setAlpha(1f);
        }
        for (java.util.Map.Entry<Integer, View> e : tabViews.entrySet()) {
            e.getValue().setVisibility(e.getKey() == index ? View.VISIBLE : View.GONE);
        }
        View v = viewFor(index);
        v.setVisibility(View.VISIBLE);
        updateDivider();
        if (backCallback != null) backCallback.setEnabled(index != TAB_DEVICES);
        refresh();
        if (index == TAB_DEVICES) {
            fetchDevices(false);
            ui.removeCallbacks(deviceTick);
            ui.postDelayed(deviceTick, 30000);
        }
        updateInferTicker();
    }

    private View viewFor(int index) {
        View v = tabViews.get(index);
        if (v == null) {
            v = tabView(index);
            v.setVisibility(View.GONE);
            tabViews.put(index, v);
            tabContent.addView(v, new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
        }
        return v;
    }

    private int tabId(int index) {
        if (index == TAB_SEND) return R.id.tab_send;
        if (index == TAB_PLUGINS) return R.id.tab_plugins;
        return R.id.tab_connect;
    }

    private void selectTab(int index) {
        int id = tabId(normalizeTab(index));
        if (nav == null) return;
        if (nav.getSelectedItemId() == id) {
            // setSelectedItemId is a no-op when the id is already selected,
            // so a restored devices tab still has to build its content.
            showTab(id);
        } else {
            nav.setSelectedItemId(id);
        }
    }

    /** Pure mapping used by saved-state restore; invalid values fall back to devices. */
    static int normalizeTab(int tab) {
        return tab >= TAB_DEVICES && tab < TAB_COUNT ? tab : TAB_DEVICES;
    }

    /** The 1 Hz inference poll runs only while resumed and looking at the plugins tab. */
    private void updateInferTicker() {
        ui.removeCallbacks(inferTick);
        if (resumed && currentTab == TAB_PLUGINS && Config.inferOn(this)) {
            ui.postDelayed(inferTick, 1000);
        }
    }

    private boolean onToolbarMenu(android.view.MenuItem item) {
        if (item.getItemId() == R.id.action_plugins) {
            FeatureCenter.show(this);
            return true;
        }
        if (item.getItemId() == R.id.action_about) {
            toast("关于与自检将在下一步接入");
            return true;
        }
        if (item.getItemId() == R.id.action_update) {
            checkUpdates();
            return true;
        }
        if (item.getItemId() == R.id.action_settings) {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    Uri.parse("package:" + getPackageName())));
            return true;
        }
        return false;
    }

    private View tabView(int i) {
        PaneLayout col = new PaneLayout(dp(hpadDp));
        col.setPadding(0, dp(8), 0, dp(24));

        switch (i) {
            case TAB_DEVICES:
                col.addView(selfDeviceCard());
                col.addView(otherDevicesCard());
                col.addView(connectionSettingsCard());
                col.setSideIndex(1);
                break;
            case TAB_SEND:
                col.addView(sendCard());
                Card more = rowCard();
                more.content.addView(rowSectionTitle("更多"));
                more.content.addView(collapsibleGroup("照片", syncCard(), photosCard()));
                more.content.addView(rowDivider());
                more.content.addView(collapsibleGroup("录音", recorderCard()));
                more.content.addView(rowDivider());
                more.content.addView(collapsibleGroup("文件", () -> filesCard()));
                col.addView(more.box);
                col.setSideIndex(1);
                break;
            default:
                col.addView(pluginsCard(inferenceCard(), remoteControlCard()));
        }

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        scroll.setOnScrollChangeListener((v, sx, sy, osx, osy) -> {
            if (tabViews.get(currentTab) == v) updateDivider();
        });
        scroll.addView(col, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));
        return scroll;
    }

    /**
     * Lays a tab's cards in a centred, max-width column. The column width comes
     * from the measured width, never from an assumed rail width or inset, so it
     * stays correct across devices, insets and rotation. When the column is at
     * least 720 dp the side child moves to a second column with a 16 dp gutter.
     */
    private final class PaneLayout extends ViewGroup {
        private final int hpadPx;
        private final int maxPx;
        private final int gutterPx;
        private int sideIndex = -1;

        PaneLayout(int hpadPx) {
            super(MainActivity.this);
            this.hpadPx = hpadPx;
            this.maxPx = dp(840);
            this.gutterPx = dp(16);
        }

        void setSideIndex(int index) {
            sideIndex = index;
        }

        private int columnFor(int avail) {
            int width = columnWidthPx(avail, hpadPx, maxPx);
            return width > 0 ? width : avail;
        }

        private boolean panes(int columnPx) {
            return sideIndex >= 0 && getChildCount() > 1
                    && twoPane(Math.round(columnPx
                            / getResources().getDisplayMetrics().density));
        }

        @Override protected void onMeasure(int widthMeasureSpec, int heightMeasureSpec) {
            int avail = MeasureSpec.getSize(widthMeasureSpec);
            int column = columnFor(avail);
            boolean two = panes(column);
            int contentHeight = 0;
            if (two) {
                int paneWidth = Math.max(0, (column - gutterPx) / 2);
                int leftHeight = 0;
                int rightHeight = 0;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    measureChildWidth(child, paneWidth);
                    int h = child.getMeasuredHeight() + bottomMargin(child);
                    if (i == sideIndex) rightHeight += h;
                    else leftHeight += h;
                }
                contentHeight = Math.max(leftHeight, rightHeight);
            } else {
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    measureChildWidth(child, column);
                    contentHeight += child.getMeasuredHeight() + bottomMargin(child);
                }
            }
            setMeasuredDimension(avail,
                    getPaddingTop() + contentHeight + getPaddingBottom());
        }

        private void measureChildWidth(View child, int width) {
            child.measure(
                    MeasureSpec.makeMeasureSpec(
                            Math.max(0, width), MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
        }

        private int bottomMargin(View child) {
            ViewGroup.LayoutParams lp = child.getLayoutParams();
            return lp instanceof MarginLayoutParams
                    ? ((MarginLayoutParams) lp).bottomMargin : 0;
        }

        @Override protected void onLayout(boolean changed, int l, int t, int r, int b) {
            int avail = getWidth();
            int column = columnFor(avail);
            int left = Math.max(0, (avail - column) / 2);
            int top = getPaddingTop();
            if (panes(column)) {
                int paneWidth = Math.max(0, (column - gutterPx) / 2);
                int yLeft = top;
                int yRight = top;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    int h = child.getMeasuredHeight();
                    if (i == sideIndex) {
                        int x = left + paneWidth + gutterPx;
                        child.layout(x, yRight, x + paneWidth, yRight + h);
                        yRight += h + bottomMargin(child);
                    } else {
                        child.layout(left, yLeft, left + paneWidth, yLeft + h);
                        yLeft += h + bottomMargin(child);
                    }
                }
            } else {
                int y = top;
                for (int i = 0; i < getChildCount(); i++) {
                    View child = getChildAt(i);
                    if (child.getVisibility() == GONE) continue;
                    int h = child.getMeasuredHeight();
                    child.layout(left, y, left + column, y + h);
                    y += h + bottomMargin(child);
                }
            }
        }

        @Override protected ViewGroup.LayoutParams generateDefaultLayoutParams() {
            return new MarginLayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT);
        }

        @Override public ViewGroup.LayoutParams generateLayoutParams(
                android.util.AttributeSet attrs) {
            return new MarginLayoutParams(getContext(), attrs);
        }

        @Override protected ViewGroup.LayoutParams generateLayoutParams(
                ViewGroup.LayoutParams p) {
            return p instanceof MarginLayoutParams ? p : new MarginLayoutParams(p);
        }

        @Override protected boolean checkLayoutParams(ViewGroup.LayoutParams p) {
            return p instanceof MarginLayoutParams;
        }
    }

    /** The toolbar divider is visible only when the current tab can scroll up. */
    private void updateDivider() {
        if (toolbarDivider == null) return;
        View current = tabViews.get(currentTab);
        boolean scrolled = current instanceof ScrollView
                && ((ScrollView) current).getScrollY() > 0;
        toolbarDivider.setVisibility(scrolled ? View.VISIBLE : View.GONE);
    }

    /**
     * Keeps the old per-purpose cards reachable under 发送 without adding a
     * workflow of its own. Collapsed by default so the send actions stay first.
     */
    private View collapsibleGroup(String title, View... children) {
        return collapsibleGroup(title, null, children);
    }

    /**
     * @param lazyChild built on the first expand; the collapsed body must not
     *                  touch the filesystem. The instance is kept for this
     *                  Activity, so collapse/expand and tab switches reuse it.
     */
    private View collapsibleGroup(String title,
            java.util.function.Supplier<View> lazyChild, View... children) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);

        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setVisibility(View.GONE);
        for (View child : children) body.addView(child);

        LinearLayout head = rowBase();
        head.addView(text(title, 16, TEXT), new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chevron = chevron();
        head.addView(chevron);
        head.setContentDescription(title + " 分组，已收起");

        head.setOnClickListener(v -> {
            boolean open = body.getVisibility() != View.VISIBLE;
            if (open && lazyChild != null && body.getChildCount() == 0) {
                body.addView(lazyChild.get());
            }
            body.setVisibility(open ? View.VISIBLE : View.GONE);
            rotateChevron(chevron, open);
            head.setContentDescription(title + (open ? " 分组，已展开" : " 分组，已收起"));
        });
        group.addView(head);
        group.addView(body);
        groupHeads.put(title, head);
        groupBodies.put(title, body);
        return group;
    }

    private View pluginsCard(View inferenceBody, View remoteBody) {
        Card card = rowCard();
        card.content.addView(rowSectionTitle("插件"));
        card.content.addView(pluginRow("插件中心",
                "管理已安装的插件和权限",
                v -> FeatureCenter.show(this)));
        card.content.addView(rowDivider());
        card.content.addView(pluginRow("Screen Activity · 活动时间线",
                "只显示本机使用统计，默认关闭",
                v -> ScreenActivityPluginDialog.show(this)));
        card.content.addView(rowDivider());
        card.content.addView(pluginRow("音视频转文字",
                "选一个音频或视频，分段转成文字",
                v -> showTranscribeMenu()));
        card.content.addView(rowDivider());
        inferRowStatus = text(inferRowSummary(), 13, MUTED);
        card.content.addView(expandableRow("推理服务", inferRowStatus, inferenceBody, false));
        card.content.addView(rowDivider());
        mcpRowStatus = text(mcpRowSummary(), 13, MUTED);
        card.content.addView(expandableRow("MCP / API（只读）", mcpRowStatus, mcpCard(), false));
        card.content.addView(rowDivider());
        card.content.addView(expandableRow("远程控制",
                text(remoteControlSummary(), 13, MUTED), remoteBody, false));
        return card.box;
    }

    private void showTranscribeMenu() {
        new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("音视频转文字")
                .setItems(new String[] { "选择文件", "最近结果" }, (d, which) -> {
                    if (which == 0) pickTranscribeMedia();
                    else openTranscribe(null);
                })
                .show();
    }

    private void pickTranscribeMedia() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "audio/*", "video/*" });
        startActivityForResult(i, REQ_TRANSCRIBE);
    }

    private void openTranscribe(Uri uri) {
        Intent i = new Intent(this, TranscribeActivity.class);
        if (uri != null) {
            i.setAction(Intent.ACTION_SEND);
            i.setType(getContentResolver().getType(uri));
            i.putExtra(Intent.EXTRA_STREAM, uri);
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            // An in-app picker choice may start directly; anything from another
            // app lacks this process-local token and gets the confirmation sheet.
            i.putExtra(TranscribeLaunch.EXTRA_TRUST, TranscribeLaunch.token());
        }
        startActivity(i);
    }

    private View pluginRow(String title, String subtitle, View.OnClickListener click) {
        LinearLayout row = rowBase();
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title, 16, TEXT));
        TextView sub = text(subtitle, 13, MUTED);
        sub.setPadding(0, dp(2), 0, 0);
        labels.addView(sub);
        row.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(chevron());
        row.setContentDescription(title + "，" + subtitle);
        row.setOnClickListener(click);
        return row;
    }

    private View photosCard() {
        Card card = card();
        card.content.addView(sectionTitle("照片 · 每日 observation"));

        TextView gallerySearch = pill("搜索本机照片", false,
                v -> GallerySearchDialog.show(this));
        LinearLayout.LayoutParams gallerySearchLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        gallerySearchLp.topMargin = dp(10);
        card.content.addView(gallerySearch, gallerySearchLp);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text("用 VLM 识别当天照片", 15, TEXT));
        TextView hint = text("生成纯文本 observation，发送到 Mac", 12, MUTED);
        hint.setPadding(0, dp(4), dp(12), 0);
        labels.addView(hint);
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch on = new Switch(this);
        on.setChecked(Config.vlmOn(this));
        on.setThumbTintList(ColorStateList.valueOf(color(CORAL)));
        on.setTrackTintList(ColorStateList.valueOf(color(CARD)));
        row.addView(on);
        card.content.addView(row);

        card.content.addView(fieldLabel("VLM Base URL（OpenAI 兼容）"));
        final EditText base = field("https://api.openai.com/v1", Config.vlmBase(this),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        card.content.addView(base);

        card.content.addView(fieldLabel("API Key"));
        final EditText key = secretField("sk-…", Config.vlmKey(this));
        card.content.addView(key);

        card.content.addView(fieldLabel("Model"));
        final EditText model = field("gpt-4o-mini", Config.vlmModel(this),
                InputType.TYPE_CLASS_TEXT);
        card.content.addView(model);

        card.content.addView(fieldLabel("每天几点运行（0-23）"));
        final EditText hour = field("22", String.valueOf(Config.vlmHour(this)),
                InputType.TYPE_CLASS_NUMBER);
        card.content.addView(hour);

        TextView run = pill("立即识别一张", false, v -> runJob("vlm"));
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        runLp.topMargin = dp(12);
        card.content.addView(run, runLp);

        TextView save = pill("保存照片设置", false, v -> {
            Config.saveVlm(this, on.isChecked(), base.getText().toString(),
                    key.getText().toString(), model.getText().toString(),
                    parseInt(hour.getText().toString(), 22));
            toast("照片设置已保存");
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.content.addView(save, lp);
        return card.box;
    }

    private View recorderCard() {
        Card card = card();
        card.content.addView(sectionTitle("录音 · 每日同步"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text("每天自动同步新录音", 15, TEXT));
        TextView hint = text("按下面的模式处理当天新增的录音", 12, MUTED);
        hint.setPadding(0, dp(4), 0, 0);
        labels.addView(hint);
        row.addView(labels, new LinearLayout.LayoutParams(0,
                ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        Switch on = new Switch(this);
        on.setChecked(Config.recOn(this));
        on.setThumbTintList(ColorStateList.valueOf(color(CORAL)));
        on.setTrackTintList(ColorStateList.valueOf(color(CARD)));
        row.addView(on);
        card.content.addView(row);

        card.content.addView(fieldLabel("模式"));
        final String[] mode = { Config.recMode(this) };
        LinearLayout modes = new LinearLayout(this);
        modes.setOrientation(LinearLayout.HORIZONTAL);
        TextView media = pill("压缩后发送", "media".equals(mode[0]), v -> {
            mode[0] = "media";
            refreshPills();
        });
        TextView textOnly = pill("只发转写文本", "transcript".equals(mode[0]), v -> {
            mode[0] = "transcript";
            refreshPills();
        });
        modes.addView(media);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.leftMargin = dp(10);
        modes.addView(textOnly, mlp);
        pillReset = () -> {
            stylePill(media, "media".equals(mode[0]));
            stylePill(textOnly, "transcript".equals(mode[0]));
        };
        card.content.addView(modes);

        card.content.addView(fieldLabel("每天几点运行（0-23）"));
        final EditText hour = field("23", String.valueOf(Config.recHour(this)),
                InputType.TYPE_CLASS_NUMBER);
        card.content.addView(hour);

        card.content.addView(fieldLabel("转写 Base URL（OpenAI 兼容）"));
        final EditText base = field("https://api.openai.com/v1", Config.tBase(this),
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        card.content.addView(base);
        card.content.addView(fieldLabel("转写 API Key"));
        final EditText key = secretField("sk-…", Config.tKey(this));
        card.content.addView(key);
        card.content.addView(fieldLabel("转写 Model"));
        final String[] directModel = { Config.tModelStored(this) };
        final String[] relayModel = { Config.tRelayModelStored(this) };
        final String[] tMode = { Config.tMode(this) };
        final String[] editedMode = { tMode[0] };
        final String[] modelHint = { TranscribeRequest.MODE_MAC_RELAY.equals(tMode[0])
                ? TranscribeRequest.DEFAULT_MAC_MODEL : "whisper-1" };
        final EditText model = field(modelHint[0],
                TranscribeRequest.MODE_MAC_RELAY.equals(tMode[0])
                        ? relayModel[0] : directModel[0],
                InputType.TYPE_CLASS_TEXT);
        card.content.addView(model);
        final Runnable stashModel = () -> {
            String text = model.getText().toString();
            if (TranscribeRequest.MODE_MAC_RELAY.equals(editedMode[0])) {
                relayModel[0] = text;
            } else {
                directModel[0] = text;
            }
        };
        final Runnable showModel = () -> model.setText(
                TranscribeRequest.MODE_MAC_RELAY.equals(editedMode[0])
                        ? relayModel[0] : directModel[0]);

        card.content.addView(fieldLabel("转写接口"));
        LinearLayout tModeRow = new LinearLayout(this);
        tModeRow.setOrientation(LinearLayout.HORIZONTAL);
        final TextView[] modes2 = new TextView[3];
        modes2[0] = pill("mac-relay", TranscribeRequest.MODE_MAC_RELAY.equals(tMode[0]), v -> {
            stashModel.run();
            tMode[0] = TranscribeRequest.MODE_MAC_RELAY;
            editedMode[0] = TranscribeRequest.MODE_MAC_RELAY;
            for (int i = 0; i < modes2.length; i++) {
                stylePill(modes2[i], i == 0);
            }
            modelHint[0] = TranscribeRequest.DEFAULT_MAC_MODEL;
            model.setHint(modelHint[0]);
            showModel.run();
        });
        modes2[1] = pill("transcriptions", TranscribeRequest.MODE_TRANSCRIPTIONS.equals(tMode[0]), v -> {
            stashModel.run();
            tMode[0] = TranscribeRequest.MODE_TRANSCRIPTIONS;
            editedMode[0] = TranscribeRequest.MODE_TRANSCRIPTIONS;
            for (int i = 0; i < modes2.length; i++) {
                stylePill(modes2[i], i == 1);
            }
            modelHint[0] = "whisper-1";
            model.setHint(modelHint[0]);
            showModel.run();
        });
        modes2[2] = pill("chat-audio", TranscribeRequest.MODE_CHAT_AUDIO.equals(tMode[0]), v -> {
            stashModel.run();
            tMode[0] = TranscribeRequest.MODE_CHAT_AUDIO;
            editedMode[0] = TranscribeRequest.MODE_CHAT_AUDIO;
            for (int i = 0; i < modes2.length; i++) {
                stylePill(modes2[i], i == 2);
            }
            modelHint[0] = "whisper-1";
            model.setHint(modelHint[0]);
            showModel.run();
        });
        tModeRow.addView(modes2[0]);
        for (int i = 1; i < modes2.length; i++) {
            LinearLayout.LayoutParams tlp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            tlp.leftMargin = dp(10);
            tModeRow.addView(modes2[i], tlp);
        }
        card.content.addView(tModeRow);

        card.content.addView(fieldLabel("转写语言（可选，如 zh / en）"));
        final EditText lang = field("留空则自动", Config.tLang(this),
                InputType.TYPE_CLASS_TEXT);
        card.content.addView(lang);

        card.content.addView(fieldLabel("词汇提示（可选，如品牌名）"));
        final EditText prompt = field("OneZion Connect", Config.tPrompt(this),
                InputType.TYPE_CLASS_TEXT);
        card.content.addView(prompt);

        TextView run = pill("立即同步一次", false, v -> runJob("rec"));
        LinearLayout.LayoutParams runLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        runLp.topMargin = dp(12);
        card.content.addView(run, runLp);

        TextView save = pill("保存录音设置", false, v -> {
            stashModel.run();
            Config.saveRecorder(this, on.isChecked(), mode[0],
                    parseInt(hour.getText().toString(), 23));
            Config.saveTranscribe(this, base.getText().toString(), key.getText().toString(),
                    directModel[0], true);
            Config.saveRelayModel(this, relayModel[0]);
            Config.saveTranscribeOptions(this, tMode[0], lang.getText().toString(),
                    prompt.getText().toString());
            toast("录音设置已保存");
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.content.addView(save, lp);
        return card.box;
    }

    private Runnable pillReset;
    private void refreshPills() { if (pillReset != null) pillReset.run(); }
    private void stylePill(TextView p, boolean on) {
        GradientDrawable g = new GradientDrawable();
        g.setCornerRadius(dp(22));
        g.setColor(on ? color(CORAL) : color(CARD));
        g.setStroke(dp(1), on ? color(CORAL) : color(BORDER));
        p.setBackground(g);
        p.setTextColor(on ? color(com.google.android.material.R.attr.colorOnSecondary) : color(TEXT));
    }

    private static int parseInt(String s, int fallback) {
        try { return Integer.parseInt(s.trim()); } catch (Exception e) { return fallback; }
    }

    private java.io.File fileDir = new java.io.File("/sdcard");
    private LinearLayout fileList;
    private TextView filePath;

    private View filesCard() {
        Card card = card();
        card.content.addView(sectionTitle("文件"));
        filePath = text(fileDir.getAbsolutePath(), 12, MUTED);
        card.content.addView(filePath);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.addView(pill("上一级", false, v -> {
            java.io.File up = fileDir.getParentFile();
            if (up != null) { fileDir = up; listFiles(); }
        }));
        LinearLayout.LayoutParams rlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        rlp.leftMargin = dp(10);
        row.addView(pill("刷新", false, v -> listFiles()), rlp);
        card.content.addView(row);

        fileList = new LinearLayout(this);
        fileList.setOrientation(LinearLayout.VERTICAL);
        card.content.addView(fileList);

        listFiles();
        return card.box;
    }

    private void listFiles() {
        if (fileList == null) return;
        fileList.removeAllViews();
        filePath.setText(fileDir.getAbsolutePath());
        java.io.File[] items = fileDir.listFiles();
        if (items == null) {
            fileList.addView(text("无法读取该目录", 13, MUTED));
            return;
        }
        java.util.Arrays.sort(items, (a, b) -> {
            if (a.isDirectory() != b.isDirectory()) return a.isDirectory() ? -1 : 1;
            return a.getName().compareToIgnoreCase(b.getName());
        });
        int shown = 0;
        for (java.io.File f : items) {
            String name = f.getName();
            if (name.startsWith(".")) continue;
            if (fileDir.getName().equals("Android")
                    && (name.equals("data") || name.equals("obb"))) continue;
            if (++shown > 200) break;
            TextView t = text((f.isDirectory() ? "› " : "· ") + name
                    + (f.isDirectory() ? "" : "  " + (f.length() / 1024) + " KB"), 14,
                    f.isDirectory() ? GOLD : TEXT);
            t.setPadding(dp(2), dp(12), dp(2), dp(12));
            t.setOnClickListener(v -> {
                if (f.isDirectory()) { fileDir = f; listFiles(); }
                else confirmSendFile(f);
            });
            t.setOnLongClickListener(v -> { fileActions(f); return true; });
            fileList.addView(t);
        }
    }

    private void runJob(String kind) {
        Intent i = new Intent(this, ClipService.class);
        i.putExtra("action", "vlm".equals(kind) ? "vlmtest" : "rectest");
        boolean ok = ShareActivity.startServiceSafely(this, i);
        toast(ok ? "已开始，结果会写入 Mac" : "服务未启动，请先启动");
    }

    private void sendFileToMac(java.io.File f) {
        Intent i = new Intent(this, ClipService.class);
        i.putExtra("action", "offer");
        i.putStringArrayListExtra("paths", new java.util.ArrayList<>(
                java.util.Collections.singletonList(f.getAbsolutePath())));
        i.putStringArrayListExtra("mimes", new java.util.ArrayList<>(
                java.util.Collections.singletonList("*/*")));
        boolean ok = ShareActivity.startServiceSafely(this, i);
        toast(ok ? "已提交发送：" + f.getName() : "Mac 同步未启动，请先启动");
    }

    /** A normal file tap needs an explicit send; browsing alone must stay side-effect free. */
    private void confirmSendFile(java.io.File f) {
        String server = Config.server(this).trim();
        String destination = server.isEmpty()
                ? "Mac（尚未配置服务器地址）" : "Mac · " + server;
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("发送文件？")
                .setMessage(f.getName() + "\n" + Math.max(1, f.length() / 1024) + " KB"
                        + "\n\n目标：" + destination)
                .setNegativeButton("取消", null)
                .setPositiveButton("发送", (d, w) -> {
                    // The dialog named one Mac. If the endpoint moved while it
                    // was open, refuse and ask again instead of sending elsewhere.
                    if (!Config.server(this).trim().equals(server)) {
                        toast("目标已更改，未发送；请重新确认");
                        confirmSendFile(f);
                        return;
                    }
                    sendFileToMac(f);
                })
                .show();
    }

    private void confirmDelete(java.io.File f) {
        new android.app.AlertDialog.Builder(this)
                .setTitle("删除")
                .setMessage(f.getAbsolutePath())
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    toast(f.delete() ? "已删除" : "删除失败");
                    listFiles();
                }).show();
    }

    private void fileActions(java.io.File f) {
        new android.app.AlertDialog.Builder(this)
                .setTitle(f.getName())
                .setItems(new String[] { "重命名", "删除" }, (d, which) -> {
                    if (which == 0) renameFile(f);
                    else confirmDelete(f);
                }).show();
    }

    private void renameFile(java.io.File f) {
        EditText input = field("新文件名", f.getName(), InputType.TYPE_CLASS_TEXT);
        new android.app.AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("确定", (d, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty() || name.contains("/")) {
                        toast("文件名不合法");
                        return;
                    }
                    java.io.File dst = new java.io.File(f.getParentFile(), name);
                    if (dst.exists()) {
                        toast("同名文件已存在");
                        return;
                    }
                    toast(f.renameTo(dst) ? "已重命名" : "重命名失败");
                    listFiles();
                }).show();
    }

    // ---- device panel -------------------------------------------------------

    private View selfDeviceCard() {
        Card card = rowCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), 0, dp(16), 0);

        selfDot = dot(DOT_ON);
        head.addView(selfDot);

        selfNameView = text(Config.deviceName(this), 16, TEXT);
        selfNameView.setTypeface(
                Typeface.create("sans-serif-medium", Typeface.NORMAL));
        selfNameView.setSingleLine(true);
        selfNameView.setEllipsize(android.text.TextUtils.TruncateAt.END);
        LinearLayout.LayoutParams nameLp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        nameLp.leftMargin = dp(8);
        head.addView(selfNameView, nameLp);

        selfStateView = text("在线", 13, MUTED);
        head.addView(selfStateView);
        card.content.addView(head);

        selfAttentionView = text("", 13, MUTED);
        // card+16 header inset, then the 9 dp dot + 8 dp gap: align with the name.
        selfAttentionView.setPadding(dp(33), dp(4), dp(16), 0);
        card.content.addView(selfAttentionView);

        card.box.setOnClickListener(v -> openDeviceDetail(selfDevice()));
        updateSelfCard();
        return card.box;
    }

    private Devices.Device selfDevice() {
        Devices.Device d = new Devices.Device();
        d.id = Devices.selfId(this);
        d.kind = Devices.KIND_PHONE;
        d.name = Config.deviceName(this);
        d.addr = Devices.address(this);
        d.online = Config.enabled(this) && ClipService.isRunning(this);
        d.lastSeen = System.currentTimeMillis() / 1000;
        d.self = true;
        for (String cap : Devices.caps()) d.caps.add(cap);
        d.runtime = Devices.runtime(this);
        return d;
    }

    private void updateSelfCard() {
        if (selfNameView == null) return;
        selfNameView.setText(Config.deviceName(this));
        boolean running = Config.enabled(this) && ClipService.isRunning(this);
        String attention = Devices.attentionLine(Devices.runtime(this), running);
        setDot(selfDot, !running ? DOT_OFF : attention.isEmpty() ? DOT_ON : DOT_WARN);
        if (selfStateView != null) selfStateView.setText(running ? "在线" : "未启动");
        if (selfAttentionView != null) {
            selfAttentionView.setText(attention);
            selfAttentionView.setVisibility(
                    attention.isEmpty() ? View.GONE : View.VISIBLE);
        }
    }

    private View dot(int fill) {
        View v = new View(this);
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.OVAL);
        g.setColor(fill);
        v.setBackground(g);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(9), dp(9)));
        return v;
    }

    private void setDot(View view, int fill) {
        if (view == null) return;
        android.graphics.drawable.Drawable bg = view.getBackground();
        if (bg instanceof GradientDrawable) ((GradientDrawable) bg).setColor(fill);
    }

    private View otherDevicesCard() {
        Card card = rowCard();
        LinearLayout head = new LinearLayout(this);
        head.setOrientation(LinearLayout.HORIZONTAL);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(dp(16), 0, dp(16), 0);
        TextView title = sectionTitle("其他设备");
        title.setPadding(0, 0, 0, 0);
        head.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        head.addView(textLink("刷新", v -> fetchDevices(true)));
        card.content.addView(head);

        devicesNote = text("", 13, MUTED);
        devicesNote.setPadding(dp(16), 0, dp(16), 0);
        devicesNote.setBackgroundResource(selectableItemBackground());
        devicesNote.setOnClickListener(v -> fetchDevices(true));
        card.content.addView(devicesNote, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        devicesContainer = new LinearLayout(this);
        devicesContainer.setOrientation(LinearLayout.VERTICAL);
        card.content.addView(devicesContainer);
        renderDevices();
        return card.box;
    }

    private void renderDevices() {
        if (devicesContainer == null || devicesNote == null) return;
        devicesContainer.removeAllViews();
        devicesNote.setVisibility(View.VISIBLE);
        if (Config.server(this).isEmpty()) {
            devicesNote.setText("先填写服务器地址与 Token（下方「连接设置」）");
            return;
        }
        if (devicesLoading && deviceList.isEmpty()) {
            devicesNote.setText("正在获取…");
            return;
        }
        if (devicesError != null) {
            devicesNote.setText(devicesError + " · 点此重试");
            if (deviceList.isEmpty()) return;
        }
        long now = Devices.now();
        int shown = 0;
        int old = 0;
        for (Devices.Device d : deviceList) {
            if (d.self || !Devices.isDisplayableId(d.id)) continue;
            boolean veryOld = !d.online && d.lastSeen > 0
                    && now - d.lastSeen > 7 * 86400;
            if (veryOld && !showOldDevices) {
                old++;
                continue;
            }
            if (shown > 0) devicesContainer.addView(rowDivider());
            devicesContainer.addView(deviceRow(d, now));
            shown++;
        }
        if (shown == 0) {
            devicesNote.setText(old > 0 ? "其他设备都已离线超过 7 天" : "暂无其他设备");
        } else if (devicesError == null) {
            devicesNote.setText("");
            devicesNote.setVisibility(View.GONE);
        }
        if (old > 0) {
            if (shown > 0) devicesContainer.addView(rowDivider());
            TextView more = textLink("显示更早的 " + old + " 台离线设备", v -> {
                showOldDevices = true;
                renderDevices();
            });
            more.setPadding(dp(16), 0, dp(16), 0);
            devicesContainer.addView(more, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
        }
    }

    private View deviceRow(Devices.Device d, long now) {
        LinearLayout row = rowBase();
        row.addView(dot(d.online ? DOT_ON : DOT_OFF));

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(8);
        row.addView(labels, lp);

        String suffix = "mac".equals(d.kind) ? " · Mac" : "";
        labels.addView(text(d.name + suffix, 16, TEXT));
        TextView subView = text(d.online
                ? "在线" : "最后在线 " + Devices.ago(d.lastSeen, now), 13, MUTED);
        subView.setPadding(0, dp(2), 0, 0);
        labels.addView(subView);

        row.addView(chevron());
        row.setOnClickListener(v -> openDeviceDetail(d));
        return row;
    }

    private void fetchDevices(boolean force) {
        if (devicesLoading) {
            // A rename or a manual refresh must not be lost to an in-flight tick.
            if (force) devicesRefreshPending = true;
            return;
        }
        long now = android.os.SystemClock.elapsedRealtime();
        if (!force && now - devicesFetchedAt < 5000) return;
        if (Config.server(this).isEmpty()) {
            devicesError = null;
            renderDevices();
            return;
        }
        devicesLoading = true;
        devicesFetchedAt = now;
        if (devicesNote != null && deviceList.isEmpty()) devicesNote.setText("正在获取…");
        new Thread(() -> {
            try {
                final java.util.List<Devices.Device> list = Devices.fetch(this);
                ui.post(() -> {
                    devicesLoading = false;
                    devicesError = null;
                    deviceList.clear();
                    deviceList.addAll(list);
                    renderDevices();
                    updateSelfCard();
                    if (devicesRefreshPending) {
                        devicesRefreshPending = false;
                        fetchDevices(true);
                    }
                });
            } catch (Exception e) {
                ui.post(() -> {
                    devicesLoading = false;
                    devicesError = "无法获取设备列表（" + friendly(e) + "）";
                    renderDevices();
                    if (devicesRefreshPending) {
                        devicesRefreshPending = false;
                        fetchDevices(true);
                    }
                });
            }
        }, "devices-fetch").start();
    }

    private final Runnable deviceTick = new Runnable() {
        @Override public void run() {
            if (currentTab == TAB_DEVICES && !isFinishing()) {
                fetchDevices(true);
                ui.postDelayed(this, 30000);
            }
        }
    };

    private String friendly(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }

    private void openDeviceDetail(Devices.Device d) {
        // Ages come from the Mac's clock; the local entry is the phone's own.
        long now = d.self ? System.currentTimeMillis() / 1000 : Devices.now();
        com.google.android.material.bottomsheet.BottomSheetDialog sheet =
                new com.google.android.material.bottomsheet.BottomSheetDialog(this);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(24), dp(10), dp(24), dp(28));

        View handle = new View(this);
        GradientDrawable hg = new GradientDrawable();
        hg.setCornerRadius(dp(2));
        hg.setColor(color(BORDER));
        handle.setBackground(hg);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(dp(36), dp(4));
        hlp.gravity = Gravity.CENTER_HORIZONTAL;
        hlp.bottomMargin = dp(18);
        body.addView(handle, hlp);

        LinearLayout titleRow = new LinearLayout(this);
        titleRow.setOrientation(LinearLayout.HORIZONTAL);
        titleRow.setGravity(Gravity.CENTER_VERTICAL);
        TextView title = text(d.name, 20, TEXT);
        title.setTypeface(Typeface.DEFAULT_BOLD);
        titleRow.addView(title, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        titleRow.addView(dot(d.online ? DOT_ON : DOT_OFF));
        TextView state = text(d.online ? "在线" : "离线", 12, MUTED);
        state.setPadding(dp(6), 0, 0, 0);
        titleRow.addView(state);
        body.addView(titleRow);

        String kind = "mac".equals(d.kind) ? "Mac" : "手机";
        if (d.self) kind += " · 本机";
        body.addView(text(kind, 12, MUTED));

        detailRow(body, "地址", d.addr.isEmpty() ? "—" : d.addr, !d.addr.isEmpty());
        detailRow(body, "最后在线", Devices.ago(d.lastSeen, now) + " · " + dateTime(d.lastSeen));
        if (d.self) detailRow(body, "型号", Devices.modelSummary());
        String version = d.runtime == null ? "" : d.runtime.optString("version", "");
        detailRow(body, "版本", version.isEmpty() ? "—" : version);
        String caps = Devices.capsLine(d.caps);
        detailRow(body, "能力", caps.isEmpty() ? "—" : caps);
        // The sheet has its own 版本 row; keep the version out of 运行状态.
        String runtime = Devices.runtimeState(d.runtime);
        detailRow(body, "运行状态", runtime.isEmpty() ? "—" : runtime);

        if ("mac".equals(d.kind) && d.online) {
            MaterialButton send = button("发送文件到 Mac…", true, v -> {
                sheet.dismiss();
                nav.setSelectedItemId(R.id.tab_send);
                toast("在「发送」里选择文件或照片");
            });
            body.addView(send, topMargin(16));
        }
        if (!d.addr.isEmpty()) {
            MaterialButton copy = button("复制地址", false, v -> {
                copyText(d.addr);
                toast("地址已复制");
            });
            body.addView(copy, topMargin(10));
        }
        MaterialButton rename = button("重命名", false, v -> {
            sheet.dismiss();
            renameDevice(d);
        });
        body.addView(rename, topMargin(10));
        if (!d.self) {
            MaterialButton remove = button("从设备列表移除", false, v -> {
                sheet.dismiss();
                removeDevice(d);
            });
            remove.setTextColor(0xFFB3261E);
            body.addView(remove, topMargin(10));
        }

        sheet.setContentView(body);
        sheet.show();
    }

    private void detailRow(LinearLayout parent, String label, String value) {
        detailRow(parent, label, value, false);
    }

    private void detailRow(LinearLayout parent, String label, String value, boolean copyable) {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setPadding(0, dp(10), 0, dp(10));
        TextView l = text(label, 12, MUTED);
        l.setMinWidth(dp(72));
        row.addView(l);
        TextView v = text(value, 13, TEXT);
        if (copyable) {
            v.setTypeface(Typeface.MONOSPACE);
            v.setBackgroundResource(selectableItemBackground());
            v.setOnClickListener(x -> {
                copyText(value);
                toast("已复制");
            });
        }
        row.addView(v, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        parent.addView(row);
    }

    private LinearLayout.LayoutParams topMargin(int dp) {
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(dp);
        return lp;
    }

    private String dateTime(long epoch) {
        if (epoch <= 0) return "—";
        return new java.text.SimpleDateFormat("M月d日 HH:mm",
                java.util.Locale.getDefault()).format(new java.util.Date(epoch * 1000L));
    }

    private void renameDevice(Devices.Device d) {
        EditText input = field("设备名称", d.name, InputType.TYPE_CLASS_TEXT);
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("重命名")
                .setView(input)
                .setNegativeButton("取消", null)
                .setPositiveButton("保存", (dlg, w) -> {
                    String name = input.getText().toString().trim();
                    if (name.isEmpty()) {
                        toast("名称不能为空");
                        return;
                    }
                    if (d.self) {
                        Config.setDeviceName(this, name);
                        updateSelfCard();
                        fetchDevices(true);
                        toast("已更新本机名称");
                        return;
                    }
                    new Thread(() -> {
                        try {
                            boolean ok = Devices.rename(this, d.id, name);
                            ui.post(() -> {
                                toast(ok ? "已重命名" : "重命名失败（Mac 端拒绝）");
                                fetchDevices(true);
                            });
                        } catch (Exception e) {
                            ui.post(() -> toast("重命名失败：" + friendly(e)));
                        }
                    }, "device-rename").start();
                }).show();
    }

    private void removeDevice(Devices.Device d) {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("移除设备？")
                .setMessage(d.name + " 会从 Mac 的设备列表里删除；它下次心跳时会重新出现。")
                .setNegativeButton("取消", null)
                .setPositiveButton("移除", (dlg, w) -> new Thread(() -> {
                    try {
                        boolean ok = Devices.remove(this, d.id);
                        ui.post(() -> {
                            toast(ok ? "已移除" : "移除失败");
                            fetchDevices(true);
                        });
                    } catch (Exception e) {
                        ui.post(() -> toast("移除失败：" + friendly(e)));
                    }
                }, "device-remove").start()).show();
    }

    /** Body of the collapsible 远程控制 row; the card itself is the plugins card. */
    private View remoteControlCard() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(8));
        boolean adb = false;
        try {
            adb = Settings.Global.getInt(getContentResolver(),
                    Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (Exception ignored) {}

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.addView(dot(adb ? DOT_ON : DOT_WARN));
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        lp.leftMargin = dp(10);
        row.addView(labels, lp);
        labels.addView(text("ADB over Tailscale", 15, TEXT));
        TextView sub = text(adb
                ? "ADB 已开启 · 端口 5555，Mac 可连接"
                : "ADB 未开启 · 点击打开开发者选项", 12, MUTED);
        sub.setPadding(0, dp(3), 0, 0);
        labels.addView(sub);
        row.addView(chevron());
        row.setOnClickListener(v -> openDevelopmentSettings());
        content.addView(row);

        // Shizuku is the only non-root path to a shell identity. Off by
        // default; enabling it authorizes this Mac to run the ExecPolicy
        // allowlist through the existing phoneclip command channel.
        boolean shizukuInstalled = ShizukuBridge.installed(this);
        boolean shizukuRunning = shizukuInstalled && ShizukuBridge.running();
        boolean shizukuGranted = shizukuRunning && ShizukuBridge.permitted();

        LinearLayout srow = new LinearLayout(this);
        srow.setOrientation(LinearLayout.HORIZONTAL);
        srow.setGravity(Gravity.CENTER_VERTICAL);
        srow.setPadding(0, dp(10), 0, 0);
        srow.addView(dot(shizukuGranted ? DOT_ON : DOT_WARN));
        LinearLayout slabels = new LinearLayout(this);
        slabels.setOrientation(LinearLayout.VERTICAL);
        LinearLayout.LayoutParams slp = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        slp.leftMargin = dp(10);
        srow.addView(slabels, slp);
        slabels.addView(text("受控执行（Shizuku）", 15, TEXT));
        TextView ssub = text(!shizukuInstalled ? "未安装 Shizuku"
                : !shizukuRunning ? "Shizuku 未运行 · 先在 Shizuku 里启动服务"
                : !shizukuGranted ? "等待 Shizuku 授权"
                : "已连上 shell 身份 · 仅白名单命令", 12, MUTED);
        ssub.setPadding(0, dp(3), 0, 0);
        slabels.addView(ssub);

        remoteExecSwitch = new android.widget.Switch(this);
        // Show the stored preference, not the live Shizuku state: after a reboot
        // Shizuku is gone but the choice must survive, and the sub-label above
        // already says what is missing.
        remoteExecSwitch.setChecked(Config.remoteExec(this));
        remoteExecSwitch.setOnCheckedChangeListener((b, on) -> {
            if (!on) {
                Config.setRemoteExec(this, false);
                return;
            }
            if (!ShizukuBridge.installed(this)) {
                toast("先安装 Shizuku");
                b.setChecked(false);
                return;
            }
            if (!ShizukuBridge.running()) {
                toast("Shizuku 服务未运行，先打开 Shizuku");
                b.setChecked(false);
                return;
            }
            if (!ShizukuBridge.permitted()) {
                toast("请在 Shizuku 弹窗里允许本应用");
                b.setChecked(false);
                ShizukuBridge.requestPermission(REQ_SHIZUKU);
                return;
            }
            Config.setRemoteExec(this, true);
            toast("远程执行已开启");
        });
        srow.addView(remoteExecSwitch);
        content.addView(srow);

        TextView note = text("无 root 的设备重启后需要重新打开「无线调试」并配对。", 11, MUTED);
        note.setPadding(0, dp(10), 0, 0);
        content.addView(note);
        return content;
    }

    private void openDevelopmentSettings() {
        try {
            startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
        } catch (Exception e) {
            try {
                startActivity(new Intent(Settings.ACTION_SETTINGS));
            } catch (Exception ignored) {}
        }
    }

    /** One-line state for the 远程控制 plugin row. */
    private String remoteControlSummary() {
        boolean adb = false;
        try {
            adb = Settings.Global.getInt(getContentResolver(),
                    Settings.Global.ADB_ENABLED, 0) == 1;
        } catch (Exception ignored) {}
        return adb ? "ADB 已开启 · 端口 5555，Mac 可连接"
                : "ADB 未开启 · 点击打开开发者选项";
    }

    private View connectionSettingsCard() {
        Card card = rowCard();
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(dp(16), 0, dp(16), 0);
        fillConnectionBody(body);
        card.content.addView(expandableRow("连接设置",
                text("服务器地址与 Token", 13, MUTED), body, false));
        return card.box;
    }

    private void fillConnectionBody(LinearLayout content) {
        TextInputLayout serverBox = input("服务器地址", "http://<mac-ip>:47411",
                Config.server(this), InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        serverField = serverBox.getEditText();
        content.addView(serverBox);

        TextInputLayout tokenBox = secretInput("Token", Config.token(this));
        tokenField = tokenBox.getEditText();
        content.addView(tokenBox);

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton start = button("启动", true, v -> startBridge());
        MaterialButton stop = button("停止", false, v -> stopBridge());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half.topMargin = dp(16);
        row.addView(start, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half2.topMargin = dp(16);
        half2.leftMargin = dp(10);
        row.addView(stop, half2);
        content.addView(row);

        MaterialButton adb = button("无线 ADB（需 root）", false, v -> enableTcpip());
        LinearLayout.LayoutParams adbLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        adbLp.topMargin = dp(14);
        content.addView(adb, adbLp);

        content.addView(fieldLabel("接收文件保存到"));
        final String[] dest = { Config.fileDest(this) };
        final String[] destKeys = { "clipboard", "download", "documents" };
        final String[] destLabels = { "剪贴板", "下载", "文档" };
        LinearLayout destRow = new LinearLayout(this);
        destRow.setOrientation(LinearLayout.HORIZONTAL);
        for (int i = 0; i < destKeys.length; i++) {
            final String key = destKeys[i];
            MaterialButton p = pill(destLabels[i], false, v -> {
                Config.setFileDest(this, key);
                dest[0] = key;
                for (int j = 0; j < destRow.getChildCount(); j++) {
                    View child = destRow.getChildAt(j);
                    if (child instanceof TextView) {
                        stylePill((TextView) child, destKeys[j].equals(dest[0]));
                    }
                }
                toast("接收文件保存到：" + ("clipboard".equals(key) ? "剪贴板"
                        : "download".equals(key) ? "下载/ZionConnect" : "文档/ZionConnect"));
            });
            if (i == 0) {
                destRow.addView(p);
            } else {
                LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT,
                        ViewGroup.LayoutParams.WRAP_CONTENT);
                lp.leftMargin = dp(10);
                destRow.addView(p, lp);
            }
        }
        for (int i = 0; i < destKeys.length; i++) {
            stylePill((TextView) destRow.getChildAt(i), destKeys[i].equals(dest[0]));
        }
        content.addView(destRow);

        TextView battery = text("允许后台运行（忽略电池优化）", 13, MUTED);
        battery.setMinHeight(dp(48));
        battery.setGravity(Gravity.CENTER_VERTICAL);
        battery.setBackgroundResource(selectableItemBackground());
        battery.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {}
        });
        content.addView(battery);
    }

    // ---- predictive back ----------------------------------------------------

    private void installBackHandler() {
        backCallback = new androidx.activity.OnBackPressedCallback(currentTab != TAB_DEVICES) {
            @Override public void handleOnBackStarted(androidx.activity.BackEventCompat e) {
                View devices = tabViews.get(0);
                if (devices != null) {
                    devices.animate().cancel();
                    devices.setAlpha(0f);
                    devices.setVisibility(View.VISIBLE);
                }
            }

            @Override public void handleOnBackProgressed(androidx.activity.BackEventCompat e) {
                float p = Math.max(0f, Math.min(1f, e.getProgress()));
                View current = tabViews.get(currentTab);
                View devices = tabViews.get(0);
                if (current != null) {
                    current.setTranslationX(p * tabContent.getWidth() * 0.18f);
                    current.setScaleX(1f - 0.03f * p);
                    current.setScaleY(1f - 0.03f * p);
                    current.setAlpha(1f - 0.15f * p);
                }
                if (devices != null) devices.setAlpha(p);
            }

            @Override public void handleOnBackCancelled() {
                View current = tabViews.get(currentTab);
                View devices = tabViews.get(0);
                if (current != null) {
                    current.animate().translationX(0f).scaleX(1f).scaleY(1f).alpha(1f)
                            .setDuration(160).start();
                }
                if (devices != null) {
                    devices.animate().alpha(0f).setDuration(160)
                            .withEndAction(() -> {
                                if (currentTab != 0) devices.setVisibility(View.GONE);
                            }).start();
                }
            }

            @Override public void handleOnBackPressed() {
                View current = tabViews.get(currentTab);
                if (current != null) {
                    current.animate().cancel();
                    current.setTranslationX(0f);
                    current.setScaleX(1f);
                    current.setScaleY(1f);
                    current.setAlpha(1f);
                }
                View devices = tabViews.get(0);
                if (devices != null) {
                    devices.animate().cancel();
                    devices.setAlpha(1f);
                }
                // Drive the bottom bar, not just the content, so the highlighted
                // tab matches what is on screen (and a later tap still works).
                if (nav != null && nav.getSelectedItemId() != R.id.tab_connect) {
                    nav.setSelectedItemId(R.id.tab_connect);
                } else {
                    showTab(R.id.tab_connect);
                }
            }
        };
        getOnBackPressedDispatcher().addCallback(this, backCallback);
    }

    private int selectableItemBackground() {
        android.util.TypedValue out = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        return out.resourceId;
    }

    // ---- local inference ----------------------------------------------------

    /** Body of the collapsible 推理服务 row; the card itself is the plugins card. */
    private View inferenceCard() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text("启用本地推理", 14, TEXT));
        inferStatus = text("", 12, MUTED);
        labels.addView(inferStatus);
        row.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        inferSwitch = new android.widget.Switch(this);
        inferSwitch.setChecked(Config.inferOn(this));
        inferSwitch.setOnCheckedChangeListener((b, on) -> {
            Config.setInferOn(this, on);
            if (on) {
                Config.inferToken(this);
                inferAction("inferon");
            } else {
                inferAction("inferoff");
            }
            updateInferTicker();
            refreshInference();
        });
        row.addView(inferSwitch);
        content.addView(row);

        inferModel = text("", 12, MUTED);
        inferModel.setPadding(0, dp(10), 0, 0);
        content.addView(inferModel);

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        inferDownload = button("下载", true, v -> toggleDownload());
        MaterialButton delete = button("删除", false, v -> confirmDeleteModel());
        MaterialButton imp = button("从文件导入", false, v -> pickModelFile());
        LinearLayout.LayoutParams a1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        a1.topMargin = dp(12);
        actions.addView(inferDownload, a1);
        LinearLayout.LayoutParams a2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        a2.topMargin = dp(12);
        a2.leftMargin = dp(8);
        actions.addView(delete, a2);
        LinearLayout.LayoutParams a3 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        a3.topMargin = dp(12);
        a3.leftMargin = dp(8);
        actions.addView(imp, a3);
        content.addView(actions);

        content.addView(fieldLabel("端点"));
        endpointRow(content, "http://127.0.0.1:" + LocalApi.PORT + "/v1");
        endpointRow(content, "http://" + bestAddress() + ":" + LocalApi.PORT + "/v1");

        content.addView(fieldLabel("推理 Token"));
        inferTokenBox = secretInput("推理 Token", Config.inferToken(this));
        content.addView(inferTokenBox);
        LinearLayout tokenRow = new LinearLayout(this);
        tokenRow.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton copy = button("复制", false, v -> {
            copyText(Config.inferToken(this));
            toast("Token 已复制");
        });
        MaterialButton regen = button("重新生成", false, v -> confirmRegenerateToken());
        LinearLayout.LayoutParams t1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        t1.topMargin = dp(10);
        tokenRow.addView(copy, t1);
        LinearLayout.LayoutParams t2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        t2.topMargin = dp(10);
        t2.leftMargin = dp(8);
        tokenRow.addView(regen, t2);
        content.addView(tokenRow);

        MaterialButton test = button("测试", false, v -> runInferenceTest());
        LinearLayout.LayoutParams testLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        testLp.topMargin = dp(12);
        content.addView(test, testLp);

        TextView battery = text(
                "允许后台运行（忽略电池优化）。屏幕关闭时 Doze 可能延迟请求。", 12, MUTED);
        battery.setMinHeight(dp(48));
        battery.setGravity(Gravity.CENTER_VERTICAL);
        battery.setBackgroundResource(selectableItemBackground());
        battery.setOnClickListener(v -> {
            try {
                startActivity(new Intent(
                        Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception ignored) {}
        });
        content.addView(battery);

        refreshInference();
        return content;
    }

    // ---- read-only MCP / API -------------------------------------------------

    /** Body of the collapsible MCP / API row. */
    private View mcpCard() {
        LinearLayout content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(4), dp(16), dp(8));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text("启用 MCP / API（只读）", 14, TEXT));
        labels.addView(text("Token 与推理服务分开；本机访问同样需要 Token", 12, MUTED));
        row.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));

        mcpSwitch = new android.widget.Switch(this);
        mcpSwitch.setChecked(Config.mcpOn(this));
        mcpSwitch.setOnCheckedChangeListener((b, on) -> {
            Config.setMcpOn(this, on);
            if (on) Config.apiToken(this);
            mcpAction(on ? "mcpon" : "mcpoff");
            refreshMcp();
        });
        row.addView(mcpSwitch);
        content.addView(row);

        content.addView(fieldLabel("端点"));
        java.util.List<String> ips = Devices.nonLoopbackIpv4();
        if (ips.isEmpty()) {
            TextView none = text("No LAN or Tailscale address", 12, MUTED);
            none.setPadding(dp(4), dp(6), dp(4), dp(6));
            content.addView(none);
        } else {
            for (String ip : ips) {
                endpointRow(content, "http://" + ip + ":" + LocalApi.PORT + "/mcp");
            }
        }

        LinearLayout actions = new LinearLayout(this);
        actions.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton copy = button("复制 MCP 配置", false, v -> copyMcpConfig());
        MaterialButton regen = button("重新生成 Token", false,
                v -> confirmRegenerateApiToken());
        LinearLayout.LayoutParams c1 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        c1.topMargin = dp(12);
        actions.addView(copy, c1);
        LinearLayout.LayoutParams c2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        c2.topMargin = dp(12);
        c2.leftMargin = dp(8);
        actions.addView(regen, c2);
        content.addView(actions);

        TextView note = text("只读。不开放短信、验证码、通讯录、通话记录、通知和屏幕内容；"
                + "Android 13+ 禁止后台读剪贴板，所以没有剪贴板工具。", 12, MUTED);
        note.setPadding(0, dp(10), 0, 0);
        content.addView(note);
        return content;
    }

    /** One-line state for the MCP / API plugin row. */
    private String mcpRowSummary() {
        if (!Config.mcpOn(this)) return "关闭";
        java.util.List<String> ips = Devices.nonLoopbackIpv4();
        if (ips.isEmpty()) return "No LAN or Tailscale address";
        return "http://" + ips.get(0) + ":" + LocalApi.PORT + "/mcp";
    }

    private void refreshMcp() {
        if (mcpRowStatus != null) mcpRowStatus.setText(mcpRowSummary());
        if (mcpSwitch != null && mcpSwitch.isChecked() != Config.mcpOn(this)) {
            mcpSwitch.setChecked(Config.mcpOn(this));
        }
    }

    private void copyMcpConfig() {
        java.util.List<String> ips = Devices.nonLoopbackIpv4();
        if (ips.isEmpty()) {
            toast("No LAN or Tailscale address");
            return;
        }
        String ip = ips.get(0);
        try {
            org.json.JSONObject cfg = new org.json.JSONObject()
                    .put("type", "http")
                    .put("url", "http://" + ip + ":" + LocalApi.PORT + "/mcp")
                    .put("headers", new org.json.JSONObject()
                            .put("Authorization", "Bearer " + Config.apiToken(this)));
            copyText(cfg.toString());
            toast("MCP 配置已复制");
        } catch (Exception e) {
            toast("无法生成 MCP 配置");
        }
    }

    private void confirmRegenerateApiToken() {
        new android.app.AlertDialog.Builder(this,
                android.R.style.Theme_DeviceDefault_Dialog_Alert)
                .setTitle("重新生成 Token")
                .setMessage("旧 Token 会立即失效，已连接的客户端需要更新配置。")
                .setPositiveButton("重新生成", (d, w) -> {
                    if (Config.rotateApiToken(this)) {
                        refreshMcp();
                        toast("MCP Token 已更新");
                    } else {
                        toast("Token 更新失败，旧 Token 仍然有效");
                    }
                })
                .setNegativeButton("取消", null)
                .show();
    }

    private void mcpAction(String action) {
        Intent i = new Intent(this, ClipService.class);
        i.putExtra("action", action);
        ShareActivity.startServiceSafely(this, i);
    }

    private void endpointRow(LinearLayout content, String url) {
        TextView t = text(url, 12, MUTED);
        t.setTypeface(Typeface.MONOSPACE);
        t.setPadding(dp(4), dp(6), dp(4), dp(6));
        t.setBackgroundResource(selectableItemBackground());
        t.setOnClickListener(v -> {
            copyText(url);
            toast("已复制端点");
        });
        content.addView(t);
    }

    /** One-line state for the 推理服务 plugin row. */
    private String inferRowSummary() {
        if (!Config.inferOn(this)) return "关闭";
        InferenceStatus st = Inference.get(this).status();
        boolean installed = modelStore().isInstalled();
        String state = st.loaded() ? "已加载" : installed ? "未加载" : "未下载";
        return ModelCatalog.S1.displayName + " · " + state;
    }

    private String bestAddress() {
        return Devices.bestAddress();
    }

    private ModelStore modelStore() {
        return new ModelStore(getExternalFilesDir("models"), ModelCatalog.S1);
    }

    private void refreshInference() {
        refreshInference(true);
    }

    /** @param self also refresh the 本机 card, which touches binder services */
    private void refreshInference(boolean self) {
        if (inferStatus == null) return;
        InferenceStatus st = Inference.get(this).status();
        boolean installed = modelStore().isInstalled();
        inferStatus.setText(st.label());
        inferModel.setText(ModelCatalog.S1.displayName + " · "
                + ModelCatalog.S1.sizeLabel() + " · " + (installed ? "已安装" : "未安装"));
        if (inferRowStatus != null) {
            inferRowStatus.setText(!Config.inferOn(this) ? "关闭"
                    : ModelCatalog.S1.displayName + " · "
                            + (st.loaded() ? "已加载" : installed ? "未加载" : "未下载"));
        }
        if (inferDownload != null) {
            boolean downloading = downloadThread != null && downloadThread.isAlive();
            inferDownload.setText(downloading ? "暂停" : installed ? "已就绪" : "下载");
            inferDownload.setEnabled(!installed || downloading);
        }
        if (inferSwitch != null && inferSwitch.isChecked() != Config.inferOn(this)) {
            inferSwitch.setChecked(Config.inferOn(this));
        }
        if (inferTokenBox != null && inferTokenBox.getEditText() != null) {
            String t = Config.inferToken(this);
            if (!t.contentEquals(inferTokenBox.getEditText().getText())) {
                inferTokenBox.getEditText().setText(t);
            }
        }
        if (self) updateSelfCard();
    }

    private final Runnable inferTick = new Runnable() {
        @Override public void run() {
            // The 本机 runtime line costs binder calls and an interface scan;
            // refresh it every 10 s rather than on every one-second tick.
            refreshInference(false);
            if (++inferTicks % 10 == 0) updateSelfCard();
            updateInferTicker();
        }
    };

    private void inferAction(String action) {
        Intent i = new Intent(this, ClipService.class);
        i.putExtra("action", action);
        ShareActivity.startServiceSafely(this, i);
    }

    private void toggleDownload() {
        ModelStore store = modelStore();
        if (store.isInstalled()) {
            toast("模型已安装");
            return;
        }
        if (downloadThread != null && downloadThread.isAlive()) {
            downloadPaused = true;
            toast("正在暂停…");
            return;
        }
        downloadPaused = false;
        downloadThread = new Thread(() -> {
            try {
                store.download(false, this::isMetered, (done, total) -> {
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    ui.post(() -> inferStatus.setText("下载中 " + pct + "%"));
                    return !downloadPaused;
                });
                ui.post(() -> {
                    refreshInference();
                    toast("模型下载完成");
                });
            } catch (ModelStore.MeteredException e) {
                ui.post(() -> inferStatus.setText("等待 Wi-Fi"));
            } catch (ModelStore.PausedException e) {
                ui.post(() -> inferStatus.setText("下载已暂停"));
            } catch (Exception e) {
                ui.post(() -> {
                    inferStatus.setText("下载失败");
                    toast("下载失败: " + e.getMessage());
                });
            }
        }, "model-download");
        downloadThread.start();
        refreshInference();
    }

    private boolean isMetered() {
        android.net.ConnectivityManager cm =
                (android.net.ConnectivityManager) getSystemService(CONNECTIVITY_SERVICE);
        return cm != null && cm.isActiveNetworkMetered();
    }

    private void confirmDeleteModel() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("删除本地模型？")
                .setMessage("删除后需要重新下载 " + ModelCatalog.S1.sizeLabel() + "。")
                .setNegativeButton("取消", null)
                .setPositiveButton("删除", (d, w) -> {
                    Inference.get(this).unload();
                    modelStore().delete();
                    refreshInference();
                    toast("模型已删除");
                })
                .show();
    }

    private void pickModelFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        startActivityForResult(i, REQ_MODEL);
    }

    private void importModel(Uri uri) {
        new Thread(() -> {
            try (java.io.InputStream in = getContentResolver().openInputStream(uri)) {
                if (in == null) throw new java.io.IOException("无法读取文件");
                modelStore().importFrom(in, (done, total) -> {
                    int pct = total > 0 ? (int) (done * 100 / total) : 0;
                    ui.post(() -> inferStatus.setText("导入中 " + pct + "%"));
                    return true;
                });
                ui.post(() -> {
                    refreshInference();
                    toast("模型导入完成");
                });
            } catch (Exception e) {
                ui.post(() -> toast("模型导入失败: " + e.getMessage()));
            }
        }, "model-import").start();
    }

    private void confirmRegenerateToken() {
        new androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("重新生成推理 Token？")
                .setMessage("现有客户端会立即失效，需要更新它们的 Token。")
                .setNegativeButton("取消", null)
                .setPositiveButton("重新生成", (d, w) -> {
                    String t = Config.regenerateInferToken(this);
                    if (inferTokenBox != null && inferTokenBox.getEditText() != null) {
                        inferTokenBox.getEditText().setText(t);
                    }
                    inferAction("inferregen");
                    toast("已重新生成");
                })
                .show();
    }

    private void runInferenceTest() {
        toast("测试中…");
        new Thread(() -> {
            try {
                byte[] png = android.util.Base64.decode(TEST_PNG,
                        android.util.Base64.DEFAULT);
                Inference.Result r = Inference.get(this).generate(
                        new Inference.Request.Builder()
                                .text("用中文描述这张图")
                                .image(png, "image/png")
                                .maxTokens(64)
                                .build());
                String s = r.text.length() > 40 ? r.text.substring(0, 40) + "…" : r.text;
                ui.post(() -> toast(r.elapsedMs + "ms · " + r.backend + " · " + s));
            } catch (Exception e) {
                ui.post(() -> toast("测试失败: " + e.getMessage()));
            }
        }, "infer-test").start();
    }

    private void copyText(String s) {
        android.content.ClipboardManager cm =
                (android.content.ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        if (cm != null) {
            cm.setPrimaryClip(android.content.ClipData.newPlainText("phoneclip", s));
        }
    }

    private static final String TEST_PNG =
            "iVBORw0KGgoAAAANSUhEUgAAAEAAAABACAIAAAAlC+aJAAAATklEQVR42u3PQQkAAAgEsAt2/TGWEXwLgxVYpn0tAgICAgIC"
                    + "AgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgICAgKXBTfrAS0KlmeBAAAAAElFTkSuQmCC";

    private View sendCard() {
        Card card = card();
        card.content.addView(sectionTitle("发送"));

        MaterialButton clip = button("发送当前剪贴板", true,
                v -> startActivity(new Intent(this, SendClipActivity.class)));
        card.content.addView(clip, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        MaterialButton files = button("选择文件…", false, v -> pickFiles());
        MaterialButton photos = button("选择照片…", false, v -> pickPhotos());
        LinearLayout.LayoutParams half = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        row.addView(files, half);
        LinearLayout.LayoutParams half2 = new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
        half2.leftMargin = dp(12);
        row.addView(photos, half2);
        LinearLayout.LayoutParams rowLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT);
        rowLp.topMargin = dp(12);
        card.content.addView(row, rowLp);

        TextInputLayout composeBox = input("文字", "粘贴或输入一段文字", "",
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_MULTI_LINE);
        EditText compose = composeBox.getEditText();
        if (compose != null) {
            compose.setMinLines(3);
            compose.setMaxLines(6);
            compose.setGravity(Gravity.TOP | Gravity.START);
        }
        card.content.addView(composeBox);

        MaterialButton send = outlinedButton("发送文字到 Mac",
                v -> sendComposedText(compose));
        LinearLayout.LayoutParams sendLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        sendLp.topMargin = dp(12);
        card.content.addView(send, sendLp);
        return card.box;
    }

    private View syncCard() {
        Card card = card();
        card.content.addView(sectionTitle("同步"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);

        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        row.addView(labels, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        labels.addView(text("全相册自动同步", 15, TEXT));
        TextView hint = text("包含截图、微信保存图；关闭则只同步相机文件夹", 12, MUTED);
        hint.setPadding(0, dp(4), dp(12), 0);
        labels.addView(hint);

        Switch sw = new Switch(this);
        sw.setChecked("all".equals(Config.scope(this)));
        sw.setThumbTintList(ColorStateList.valueOf(color(CORAL)));
        sw.setTrackTintList(ColorStateList.valueOf(color(CARD)));
        sw.setOnCheckedChangeListener((v, checked) -> {
            Config.setScope(this, checked ? "all" : "camera");
            Config.setLastPhotoTime(this, System.currentTimeMillis() / 1000L);
            toast(checked ? "范围：全部照片" : "范围：仅相机文件夹");
        });
        row.addView(sw);
        card.content.addView(row);
        return card.box;
    }

    @Override protected void onResume() {
        super.onResume();
        resumed = true;
        if (filesAccessView != null) filesAccessView.setText(filesAccessLabel());
        refresh();
        if (currentTab == TAB_DEVICES) {
            fetchDevices(false);
            ui.removeCallbacks(deviceTick);
            ui.postDelayed(deviceTick, 30000);
        }
        updateInferTicker();
    }

    @Override protected void onPause() {
        resumed = false;
        ui.removeCallbacks(deviceTick);
        ui.removeCallbacks(inferTick);
        super.onPause();
    }

    private View aboutCard() {
        Card card = card();
        card.content.addView(sectionTitle("关于"));

        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.addView(text("版本 " + versionName(), 14, MUTED),
                new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        row.addView(pill("检查更新", false, v -> checkUpdates()));
        card.content.addView(row);

        filesAccessView = text(filesAccessLabel(), 13, MUTED);
        filesAccessView.setPadding(dp(4), dp(14), dp(4), dp(2));
        filesAccessView.setOnClickListener(v -> openAllFilesAccess());
        card.content.addView(filesAccessView);

        TextView selfTest = pill("运行自检", false, v -> runSelfTest());
        LinearLayout.LayoutParams stLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        stLp.topMargin = dp(14);
        card.content.addView(selfTest, stLp);

        TextView settings = text("打开应用设置（自启动 / 后台权限）", 13, MUTED);
        settings.setPadding(dp(4), dp(14), dp(4), dp(2));
        settings.setOnClickListener(v -> {
            try {
                startActivity(new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception ignored) {}
        });
        card.content.addView(settings);
        return card.box;
    }

    private String filesAccessLabel() {
        boolean ok = Build.VERSION.SDK_INT < 30
                || Environment.isExternalStorageManager();
        return ok ? "所有文件访问：已开启（Sidecar 可用）"
                  : "所有文件访问：未开启（点击开启，供 Mac 浏览手机文件）";
    }

    private void runSelfTest() {
        Config.save(this, serverField.getText().toString(), tokenField.getText().toString());
        toast("自检中…");
        new Thread(() -> {
            StringBuilder out = new StringBuilder();
            boolean allOk = true;

            boolean storage = Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager();
            out.append(storage ? "✓ 全盘访问\n" : "⚠ 全盘访问未开启（Sidecar 不可用）\n");

            boolean service = Config.enabled(this)
                    && ClipService.isRunning(this);
            out.append(service ? "✓ 前台服务\n" : "✗ 前台服务未运行\n");
            allOk &= service;

            String server = Config.server(this);
            try {
                Http.getTextOrNull(server + "/v1/ping", Config.token(this));
                out.append("✓ Mac 可达\n");
            } catch (Exception e) {
                out.append("✗ Mac 不可达（").append(e.getClass().getSimpleName()).append("）\n");
                allOk = false;
            }

            if (storage) {
                try {
                    int n = ClipService.countDir("/sdcard");
                    out.append("✓ 可读 /sdcard（").append(n).append(" 项）\n");
                } catch (Exception e) {
                    out.append("✗ 读 /sdcard 失败\n");
                    allOk = false;
                }
            }

            String tBase = Config.tBase(this);
            if (tBase.isEmpty()) {
                out.append("· 转写端点未配置\n");
            } else {
                try {
                    Http.getTextOrNull(tBase + "/models", Config.tKey(this));
                    out.append("✓ 转写端点可达\n");
                } catch (Exception e) {
                    out.append("· 转写端点无 /models（仍可能可用）\n");
                }
            }

            boolean finalOk = allOk;
            String report = (finalOk ? "自检通过\n" : "自检有问题\n") + out;
            runOnUiThread(() -> {
                if (report.contains("\n")) {
                    new androidx.appcompat.app.AlertDialog.Builder(this)
                            .setTitle("自检")
                            .setMessage(report)
                            .setPositiveButton("关闭", null)
                            .show();
                } else {
                    toast(report);
                }
            });
        }, "selftest").start();
    }

    private void openAllFilesAccess() {
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                startActivity(new Intent(
                        Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                        Uri.parse("package:" + getPackageName())));
            } catch (Exception e) {
                try {
                    startActivity(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION));
                } catch (Exception ignored) {}
            }
        }
    }

    // ---- design helpers ----------------------------------------------------

    private final class Card {
        com.google.android.material.card.MaterialCardView box;
        LinearLayout content;
    }

    /** One surface for every block: no stroke, surface container, 16 dp inset. */
    private Card card() {
        Card c = new Card();
        c.box = new com.google.android.material.card.MaterialCardView(this, null,
                com.google.android.material.R.attr.materialCardViewFilledStyle);
        c.box.setRadius(dp(16));
        c.box.setStrokeWidth(0);
        c.box.setCardBackgroundColor(color(CARD));

        c.content = new LinearLayout(this);
        c.content.setOrientation(LinearLayout.VERTICAL);
        c.content.setPadding(dp(16), dp(16), dp(16), dp(16));
        c.box.addView(c.content, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.bottomMargin = dp(12);
        c.box.setLayoutParams(lp);
        return c;
    }

    private TextView sectionTitle(String label) {
        TextView t = new TextView(this);
        t.setText(label);
        t.setTextAppearance(
                com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
        t.setTextColor(color(TEXT));
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    /**
     * Card that holds rows. Horizontal content padding is zero so row ripples
     * reach the card edges; the title, rows and dividers each carry the 16 dp
     * inset themselves, which puts all of them on the same start edge.
     */
    private Card rowCard() {
        Card c = card();
        c.content.setPadding(0, dp(16), 0, dp(16));
        return c;
    }

    /** Section title for a row card; the card no longer supplies the inset. */
    private TextView rowSectionTitle(String label) {
        TextView t = sectionTitle(label);
        t.setPadding(dp(16), 0, dp(16), dp(8));
        return t;
    }

    /** Shared row look: 56 dp tall, 16 dp start/end padding, selectable. */
    private LinearLayout rowBase() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setMinimumHeight(dp(56));
        row.setPadding(dp(16), dp(8), dp(16), dp(8));
        row.setBackgroundResource(selectableItemBackground());
        return row;
    }

    /** 1 dp outline-variant divider, inset 16 dp to line up with row text. */
    private View rowDivider() {
        View divider = new View(this);
        divider.setBackgroundColor(color(BORDER));
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(1));
        lp.leftMargin = dp(16);
        lp.rightMargin = dp(16);
        divider.setLayoutParams(lp);
        return divider;
    }

    /** The one navigation glyph; expandable rows rotate it instead of swapping it. */
    private TextView chevron() {
        TextView t = text("›", 22, MUTED);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    private void rotateChevron(TextView chevron, boolean open) {
        chevron.animate().rotation(open ? 90f : 0f).setDuration(150).start();
    }

    /** Text button/link: the only place besides filled buttons that uses primary. */
    private TextView textLink(String label, View.OnClickListener click) {
        TextView t = text(label, 14, GOLD);
        t.setMinHeight(dp(48));
        t.setGravity(Gravity.CENTER_VERTICAL);
        t.setBackgroundResource(selectableItemBackground());
        t.setOnClickListener(click);
        return t;
    }

    /**
     * A row that expands a body in place. The body is created eagerly and only
     * hidden, so view references and the inference ticker keep working.
     */
    private View expandableRow(String title, TextView secondary, View body,
            boolean initiallyOpen) {
        LinearLayout group = new LinearLayout(this);
        group.setOrientation(LinearLayout.VERTICAL);

        LinearLayout bodyBox = new LinearLayout(this);
        bodyBox.setOrientation(LinearLayout.VERTICAL);
        bodyBox.addView(body);
        bodyBox.setVisibility(initiallyOpen ? View.VISIBLE : View.GONE);

        LinearLayout head = rowBase();
        LinearLayout labels = new LinearLayout(this);
        labels.setOrientation(LinearLayout.VERTICAL);
        labels.addView(text(title, 16, TEXT));
        if (secondary != null) {
            secondary.setTextSize(13);
            secondary.setTextColor(color(MUTED));
            secondary.setPadding(0, dp(2), 0, 0);
            labels.addView(secondary);
        }
        head.addView(labels, new LinearLayout.LayoutParams(
                0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f));
        TextView chev = chevron();
        head.addView(chev);
        if (initiallyOpen) chev.setRotation(90f);
        head.setContentDescription(title + (initiallyOpen ? "，已展开" : "，已收起"));
        head.setOnClickListener(v -> {
            boolean open = bodyBox.getVisibility() != View.VISIBLE;
            bodyBox.setVisibility(open ? View.VISIBLE : View.GONE);
            rotateChevron(chev, open);
            head.setContentDescription(title + (open ? "，已展开" : "，已收起"));
        });

        group.addView(head);
        group.addView(bodyBox);
        return group;
    }

    private TextView fieldLabel(String label) {
        TextView t = text(label, 11, MUTED);
        t.setLetterSpacing(0.05f);
        t.setPadding(dp(4), dp(12), 0, dp(6));
        return t;
    }

    /** API keys are opaque strings, not logins: plain text keeps password managers away. */
    private EditText secretField(String hint, String value) {
        EditText e = field(hint, value,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        e.setTypeface(Typeface.MONOSPACE);
        e.setTextSize(13);
        // an id/description that looks nothing like a login keeps 1Password quiet
        e.setId(View.generateViewId());
        e.setContentDescription("api key field");
        e.setTag("api-key");
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
        e.setSaveEnabled(false);
        e.setFocusableInTouchMode(true);
        return e;
    }

    private EditText field(String hint, String value, int inputType) {
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setText(value);
        // setSingleLine installs SingleLineTransformationMethod; it must come before
        // setInputType so a password input type's transformation is applied last.
        e.setSingleLine((inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0);
        e.setInputType(inputType);
        e.setTextSize(14);
        e.setTextColor(color(TEXT));
        e.setHintTextColor(color(MUTED));
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        e.setPadding(dp(14), dp(12), dp(14), dp(12));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(color(CARD));
        bg.setCornerRadius(dp(14));
        bg.setStroke(dp(1), color(BORDER));
        e.setBackground(bg);
        return e;
    }

    private TextInputLayout input(String label, String hint, String value, int inputType) {
        com.google.android.material.textfield.TextInputLayout box =
                new com.google.android.material.textfield.TextInputLayout(this);
        box.setHint(label);
        box.setBoxBackgroundMode(
                com.google.android.material.textfield.TextInputLayout.BOX_BACKGROUND_OUTLINE);
        box.setBoxCornerRadii(dp(12), dp(12), dp(12), dp(12));

        com.google.android.material.textfield.TextInputEditText e =
                new com.google.android.material.textfield.TextInputEditText(box.getContext());
        e.setText(value);
        // setSingleLine installs SingleLineTransformationMethod; it must come before
        // setInputType so a password input type's transformation is applied last.
        e.setSingleLine((inputType & InputType.TYPE_TEXT_FLAG_MULTI_LINE) == 0);
        e.setInputType(inputType);
        e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO);
        box.addView(e);
        box.setPlaceholderText(hint);

        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(10);
        box.setLayoutParams(lp);
        return box;
    }

    private TextInputLayout secretInput(String label, String value) {
        TextInputLayout box = input(label, "", value,
                InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        box.setEndIconMode(com.google.android.material.textfield.TextInputLayout.END_ICON_PASSWORD_TOGGLE);
        EditText e = box.getEditText();
        if (e != null) {
            e.setTypeface(Typeface.MONOSPACE);
            e.setTextSize(13);
            e.setId(View.generateViewId());
            e.setContentDescription("api key field");
            e.setTag("api-key");
            e.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);
            e.setSaveEnabled(false);
        }
        return box;
    }

    private MaterialButton button(String label, boolean primary) {
        MaterialButton b = new MaterialButton(this, null,
                primary ? com.google.android.material.R.attr.materialButtonStyle
                        : com.google.android.material.R.attr.materialButtonTonalStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        return b;
    }

    private MaterialButton outlinedButton(String label, View.OnClickListener l) {
        MaterialButton b = new MaterialButton(this, null,
                com.google.android.material.R.attr.materialButtonOutlinedStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setOnClickListener(l);
        return b;
    }

    private MaterialButton button(String label, boolean primary, View.OnClickListener l) {
        MaterialButton b = button(label, primary);
        b.setOnClickListener(l);
        return b;
    }

    private MaterialButton pill(String label, boolean primary, View.OnClickListener l) {
        return button(label, primary, l);
    }

    private int color(int attr) {
        return com.google.android.material.color.MaterialColors.getColor(this, attr, 0xFF000000);
    }

    private TextView text(String value, float size, int colorAttr) {
        TextView t = new TextView(this);
        t.setText(value);
        t.setTextSize(size);
        t.setTextColor(color(colorAttr));
        return t;
    }

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private String versionName() {
        try {
            return getPackageManager().getPackageInfo(getPackageName(), 0).versionName;
        } catch (Exception e) {
            return "?";
        }
    }

    // ---- actions -----------------------------------------------------------

    private void pickFiles() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        startActivityForResult(i, REQ_FILES);
    }

    private void pickPhotos() {
        Intent i;
        if (Build.VERSION.SDK_INT >= 33) {
            i = new Intent("android.provider.action.PICK_IMAGES");
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
            i.putExtra("android.provider.extra.PICK_IMAGES_MAX", 100);
        } else {
            i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
            i.addCategory(Intent.CATEGORY_OPENABLE);
            i.setType("image/*");
            i.putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true);
        }
        startActivityForResult(i, REQ_PHOTOS);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request == REQ_TRANSCRIBE) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                Uri uri = data.getData();
                int flags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
                if (flags != 0) {
                    try {
                        getContentResolver().takePersistableUriPermission(uri, flags);
                    } catch (Exception ignored) {
                    }
                }
                openTranscribe(uri);
            }
            return;
        }
        if (request == REQ_MODEL) {
            if (result == RESULT_OK && data != null && data.getData() != null) {
                importModel(data.getData());
            }
            return;
        }
        if (result != RESULT_OK || data == null) return;
        ArrayList<Uri> uris = new ArrayList<>();
        ClipData clip = data.getClipData();
        if (clip != null) {
            for (int i = 0; i < clip.getItemCount(); i++) {
                if (clip.getItemAt(i).getUri() != null) uris.add(clip.getItemAt(i).getUri());
            }
        } else if (data.getData() != null) {
            uris.add(data.getData());
        }
        if (uris.isEmpty()) return;
        Actions.choose(this, uris, () -> {});
    }

    private void enableTcpip() {
        toast("检查 root 权限…");
        new Thread(() -> {
            if (!Adb.hasRoot()) {
                toast("没有 root：请在开发者选项里打开「无线调试」");
                return;
            }
            toast(Adb.enableTcpip());
        }, "adb-root").start();
    }

    private void startBridge() {
        Config.save(this, serverField.getText().toString(), tokenField.getText().toString());
        if (Config.server(this).isEmpty()) {
            toast("Server URL is empty");
            return;
        }
        Config.setEnabled(this, true);
        requestPermissions();
        ClipService.start(this);
        refresh();
        toast("已启动：照片自动同步；剪贴板用磁贴发送。");
    }

    private void stopBridge() {
        Config.setEnabled(this, false);
        ClipService.stop(this);
        refresh();
        toast("已停止。");
    }

    private void serviceAction(String action) {
        Config.save(this, serverField.getText().toString(), tokenField.getText().toString());
        Intent i = new Intent(this, ClipService.class);
        i.putExtra("action", action);
        ShareActivity.startServiceSafely(this, i);
        toast("Sent: " + action);
    }

    private void requestPermissions() {
        if (Build.VERSION.SDK_INT >= 34) {
            requestPermissions(new String[] {
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED,
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS,
            }, 1);
        } else if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(new String[] {
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_AUDIO,
                    Manifest.permission.POST_NOTIFICATIONS,
            }, 1);
        } else if (Build.VERSION.SDK_INT >= 29) {
            requestPermissions(new String[] {
                    Manifest.permission.READ_EXTERNAL_STORAGE,
            }, 1);
        }
    }

    private boolean canReadPhotos() {
        if (Build.VERSION.SDK_INT >= 34) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)
                    == PackageManager.PERMISSION_GRANTED
                    || checkSelfPermission(Manifest.permission.READ_MEDIA_VISUAL_USER_SELECTED)
                    == PackageManager.PERMISSION_GRANTED;
        }
        if (Build.VERSION.SDK_INT >= 33) {
            return checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES)
                    == PackageManager.PERMISSION_GRANTED;
        }
        return checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED;
    }

    private void refresh() {
        if (inferSwitch != null) refreshInference();
        refreshMcp();
        boolean running = Config.enabled(this) && ClipService.isRunning(this);
        boolean photos = canReadPhotos();
        String status = !running ? "已停止"
                : photos ? "运行中" : "运行中 · 照片权限未授予";
        if (toolbarStatusView != null) {
            toolbarStatusView.setText(status);
        } else if (toolbar != null) {
            toolbar.setSubtitle(status);
        }
        if (running && !photos) {
            if (!photoWarning) {
                photoWarning = true;
                toast("没有照片读取权限，拍照不会自动同步。点「启动」会再次申请。");
            }
        } else if (photoWarning) {
            photoWarning = false;
        }
        updateSelfCard();
    }

    private void sendComposedText(EditText field) {
        String text = field.getText().toString();
        if (text.isEmpty()) {
            toast("Nothing to send");
            return;
        }
        new Thread(() -> {
            try {
                Http.post(Config.server(this) + "/v1/clip?kind=text", Config.token(this),
                        "text/plain; charset=utf-8",
                        text.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                runOnUiThread(() -> {
                    field.setText("");
                    toast("文字已发送（" + text.length() + " 字）");
                });
            } catch (Exception e) {
                String msg = e.getClass().getSimpleName();
                runOnUiThread(() -> toast("发送失败：" + msg));
            }
        }, "send-text").start();
    }

    private void checkUpdates() {
        toast("正在检查更新…");
        new Thread(() -> {
            String msg;
            boolean open = false;
            try {
                Update.Info info = Update.latest(this);
                if (info == null) {
                    msg = "No release found";
                } else if (Update.isNewer(info.version, Update.installed(this))) {
                    msg = "Update " + info.version + " available";
                    open = true;
                } else {
                    msg = "已是最新版本（" + Update.installed(this) + "）";
                }
            } catch (Exception e) {
                msg = "检查失败：" + e.getClass().getSimpleName();
            }
            String finalMsg = msg;
            boolean finalOpen = open;
            runOnUiThread(() -> {
                toast(finalMsg);
                if (finalOpen) startActivity(new Intent(this, UpdateActivity.class));
            });
        }, "update-check").start();
    }

    private void toast(String s) {
        runOnUiThread(() -> {
            View root = findViewById(android.R.id.content);
            if (root != null) {
                Snackbar sb = Snackbar.make(root, s, Snackbar.LENGTH_SHORT);
                // A full-height rail is not a bottom anchor; only the bar is.
                if (nav instanceof BottomNavigationView) sb.setAnchorView(nav);
                sb.show();
            } else {
                android.widget.Toast.makeText(this, s, android.widget.Toast.LENGTH_SHORT).show();
            }
        });
    }

    @Override public void onRequestPermissionsResult(int code, String[] perms, int[] results) {
        super.onRequestPermissionsResult(code, perms, results);
        for (int i = 0; i < results.length; i++) {
            if (results[i] != PackageManager.PERMISSION_GRANTED) {
                toast("权限被拒绝：" + perms[i]);
            }
        }
        refresh();
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        out.putInt(STATE_TAB, currentTab);
    }

    @Override protected void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        Shizuku.removeRequestPermissionResultListener(shizukuPermission);
        super.onDestroy();
    }
}
