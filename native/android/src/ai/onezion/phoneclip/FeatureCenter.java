package ai.onezion.phoneclip;

import android.app.Dialog;
import android.os.Bundle;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;
import androidx.fragment.app.DialogFragment;

import com.google.android.material.button.MaterialButton;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.textview.MaterialTextView;

import java.text.DateFormat;
import java.util.Date;

/** In-app catalog for bundled features and their user controls. */
public final class FeatureCenter extends DialogFragment {
    private static final String TAG = "feature-center";
    private static final String DETAIL = "shortcuts-detail";

    private boolean showingDetail;
    private ShortcutPlugin shortcuts;
    private AlertDialog dialog;
    private AlertDialog clearConfirmation;
    private LinearLayout content;

    static void show(AppCompatActivity activity) {
        var fragments = activity.getSupportFragmentManager();
        if (!fragments.isStateSaved() && fragments.findFragmentByTag(TAG) == null) {
            new FeatureCenter().showNow(fragments, TAG);
        }
    }

    @Override public Dialog onCreateDialog(Bundle savedState) {
        showingDetail = savedState != null && savedState.getBoolean(DETAIL);
        shortcuts = new ShortcutPlugin(requireContext().getApplicationContext());
        content = new LinearLayout(requireContext());
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(24), dp(8), dp(24), dp(8));
        ScrollView scroll = new ScrollView(requireContext());
        scroll.addView(content, new ScrollView.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        dialog = new MaterialAlertDialogBuilder(requireContext())
                .setView(scroll)
                .setNegativeButton("关闭", null)
                .create();
        if (showingDetail) {
            showDetail();
        } else {
            showCatalog();
        }
        return dialog;
    }

    @Override public void onSaveInstanceState(Bundle outState) {
        super.onSaveInstanceState(outState);
        outState.putBoolean(DETAIL, showingDetail);
    }

    @Override public void onDestroyView() {
        if (clearConfirmation != null) {
            clearConfirmation.dismiss();
            clearConfirmation = null;
        }
        dialog = null;
        content = null;
        shortcuts = null;
        super.onDestroyView();
    }

    private void showCatalog() {
        showingDetail = false;
        dialog.setTitle("插件");
        content.removeAllViews();
        addButton("Screen Activity · 活动时间线", true).setOnClickListener(v -> {
            if (!(getActivity() instanceof AppCompatActivity)) return;
            ScreenActivityPluginDialog.show((AppCompatActivity) requireActivity());
        });
        addButton("ShortCuts · " + (shortcuts.needsStorageUpdate()
                ? "需要更新" : statusLabel(shortcuts.state())), true)
                .setOnClickListener(v -> showDetail());
    }

    private void showDetail() {
        showingDetail = true;
        dialog.setTitle("ShortCuts");
        content.removeAllViews();
        addText().setText("在此页面手动触发事件。回执保存在本机，只记录事件编号、触发时间和累计次数，无需系统权限。");
        TextView status = addText();
        status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView latest = addText();
        latest.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        TextView error = addText();
        error.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
        error.setVisibility(View.GONE);
        MaterialButton record = addButton("记录一次触发", true);
        MaterialButton lifecycle = addButton("", false);
        MaterialButton clear = addButton("清除回执", false);
        addButton("返回插件列表", false).setOnClickListener(v -> showCatalog());

        Runnable refresh = () -> {
            FeatureState state = shortcuts.state();
            ShortcutPlugin.Receipt receipt = shortcuts.latestReceipt();
            boolean needsUpdate = shortcuts.needsStorageUpdate()
                    || state.status() == FeatureState.Status.UPDATE_REQUIRED;
            status.setText(needsUpdate ? "请更新 OneZion Connect 以使用此插件。现有数据已保留。"
                    : statusLabel(state));
            latest.setText(receipt == null ? "暂无回执" : "累计 " + receipt.count() + " 次\n最近触发 "
                    + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
                            .format(new Date(receipt.atMs())));
            latest.setVisibility(needsUpdate ? View.GONE : View.VISIBLE);
            record.setVisibility(state.enabled() && !needsUpdate ? View.VISIBLE : View.GONE);
            lifecycle.setText(state.enabled() ? "停用" : state.installed() ? "启用" : "安装并启用");
            lifecycle.setVisibility(!needsUpdate || state.enabled() ? View.VISIBLE : View.GONE);
            clear.setVisibility(!needsUpdate && !state.enabled() && receipt != null
                    ? View.VISIBLE : View.GONE);
        };
        record.setOnClickListener(v -> {
            boolean saved = shortcuts.recordButtonTap();
            showError(error, saved, "回执保存失败，请重试。");
            refresh.run();
        });
        lifecycle.setOnClickListener(v -> {
            boolean saved = shortcuts.state().enabled() ? shortcuts.disable() : shortcuts.enable();
            showError(error, saved, "插件状态保存失败，请重试。");
            refresh.run();
        });
        clear.setOnClickListener(v -> {
            clearConfirmation = new MaterialAlertDialogBuilder(requireContext())
                    .setTitle("清除 ShortCuts 回执？")
                    .setMessage("最近一次回执和累计次数将从本机删除。")
                    .setNegativeButton("取消", null)
                    .setPositiveButton("清除", (d, which) -> {
                        if (!isResumed() || shortcuts == null) return;
                        boolean saved = shortcuts.clearReceipts();
                        showError(error, saved, "回执清除失败，请重试。");
                        refresh.run();
                    })
                    .create();
            clearConfirmation.show();
        });
        refresh.run();
    }

    private static String statusLabel(FeatureState state) {
        if (state.status() == FeatureState.Status.UPDATE_REQUIRED) return "需要更新";
        if (state.enabled()) return "已启用";
        return state.installed() ? "已停用" : "可安装";
    }

    private static void showError(TextView view, boolean success, String message) {
        view.setText(success ? "" : message);
        view.setVisibility(success ? View.GONE : View.VISIBLE);
    }

    private TextView addText() {
        TextView text = new MaterialTextView(requireContext());
        text.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium);
        addRow(text);
        return text;
    }

    private MaterialButton addButton(String label, boolean primary) {
        MaterialButton button = primary ? new MaterialButton(requireContext())
                : new MaterialButton(requireContext(), null,
                        com.google.android.material.R.attr.materialButtonOutlinedStyle);
        button.setText(label);
        addRow(button);
        return button;
    }

    private void addRow(View view) {
        LinearLayout.LayoutParams params = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        params.topMargin = dp(8);
        content.addView(view, params);
    }

    private int dp(int value) {
        return Math.round(value * getResources().getDisplayMetrics().density);
    }
}
