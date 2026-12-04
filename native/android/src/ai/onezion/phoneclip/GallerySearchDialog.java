package ai.onezion.phoneclip;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ActivityNotFoundException;
import android.content.Context;
import android.content.DialogInterface;
import android.content.Intent;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.provider.MediaStore;
import android.text.InputType;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.LayoutInflater;
import android.view.View;
import android.view.ViewGroup;
import android.view.inputmethod.EditorInfo;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Collapsed-entry, tap-to-open offline photo search dialog.
 *
 * <p>This is the device UI for the {@link GallerySearch} slice: it queries
 * only the phone's own MediaStore through {@link GallerySearch#search(Context,
 * String, long, long, int)}, with no date bounds and at most
 * {@link GallerySearch#DEFAULT_LIMIT} results. It has no network, service or
 * Mac coupling, never reads media before the user submits a keyword, and
 * never logs a keyword, media name or URI. It is shown from the collapsed
 * {@code 搜索本机照片} entry in the photo tab (see {@code MainActivity.photosCard()}).
 *
 * <p>All UI is platform framework widgets so the file type-checks against
 * {@code android.jar} alone, matching the app's existing use of platform
 * dialogs. One single-thread executor with a one-slot queue runs at most one
 * query; repeated taps are ignored rather than queued. A per-dialog session
 * id, a closed flag and a dismiss hook drop stale callbacks after the dialog
 * is dismissed or reopened.
 */
final class GallerySearchDialog {

    private static final String IMAGE_MIME = "image/*";
    private static final String EMPTY_NAME = "未命名照片";

    private GallerySearchDialog() {}

    /**
     * Opens the modal search dialog. Call only from a tap on the photo tab's
     * collapsed entry; the caller owns that entry point.
     */
    static void show(Activity activity) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        new Session(activity).open();
    }

    private static final class Session implements DialogInterface.OnDismissListener,
            AdapterView.OnItemClickListener, TextView.OnEditorActionListener {

        private final Activity activity;
        private final Context appContext;
        private final Handler main = new Handler(Looper.getMainLooper());
        private final AtomicBoolean inFlight = new AtomicBoolean(false);
        private final AtomicBoolean closed = new AtomicBoolean(false);
        private final AtomicInteger generation = new AtomicInteger();
        private final ResultAdapter adapter = new ResultAdapter();
        private final ThreadPoolExecutor executor;

        private AlertDialog dialog;
        private EditText input;
        private TextView status;
        private ListView list;
        private View decor;

        /**
         * The window detaches both on a normal dismiss and when the Activity is
         * destroyed without one; the latter never delivers {@code onDismiss},
         * so the detach is the only signal that the executor can be released.
         */
        private final View.OnAttachStateChangeListener detachWatch =
                new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) {}
                    @Override public void onViewDetachedFromWindow(View v) {
                        release();
                    }
                };

        Session(Activity activity) {
            this.activity = activity;
            this.appContext = activity.getApplicationContext();
            this.executor = new ThreadPoolExecutor(1, 1, 0L, TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<Runnable>(1),
                    r -> {
                        Thread t = new Thread(r, "gallery-search");
                        t.setDaemon(true);
                        return t;
                    });
        }

        void open() {
            dialog = new AlertDialog.Builder(activity)
                    .setTitle("搜索本机照片")
                    .setView(buildViews())
                    .setNegativeButton("关闭", null)
                    .setPositiveButton("搜索", null)
                    .create();
            dialog.setOnShowListener(d -> {
                Button search = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                if (search != null) search.setOnClickListener(v -> submit());
                if (dialog.getWindow() != null) {
                    decor = dialog.getWindow().getDecorView();
                    decor.addOnAttachStateChangeListener(detachWatch);
                }
                input.requestFocus();
            });
            dialog.setOnDismissListener(this);
            dialog.show();
        }

        private View buildViews() {
            LinearLayout root = new LinearLayout(activity);
            root.setOrientation(LinearLayout.VERTICAL);
            int side = dp(20);
            root.setPadding(side, dp(4), side, 0);

            TextView label = new TextView(activity);
            label.setText("照片名称关键词");
            label.setTextSize(13);
            label.setPadding(0, 0, 0, dp(6));

            input = new EditText(activity);
            input.setId(View.generateViewId());
            label.setLabelFor(input.getId());
            input.setSingleLine(true);
            input.setHint("例如：海边、IMG_0001");
            input.setContentDescription("照片搜索关键词");
            input.setInputType(InputType.TYPE_CLASS_TEXT);
            input.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
            input.setOnEditorActionListener(this);

            status = new TextView(activity);
            status.setTextSize(13);
            status.setPadding(dp(4), dp(10), dp(4), dp(10));
            status.setAccessibilityLiveRegion(View.ACCESSIBILITY_LIVE_REGION_POLITE);
            status.setText("输入关键词后点「搜索」。");

            list = new ListView(activity);
            list.setVisibility(View.GONE);
            list.setAdapter(adapter);
            list.setOnItemClickListener(this);
            list.setLayoutParams(new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, dp(240)));

            root.addView(label);
            root.addView(input, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT));
            root.addView(status);
            root.addView(list);
            return root;
        }

        private void submit() {
            if (closed.get() || dialog == null || !dialog.isShowing()) return;
            String keyword = input.getText().toString().trim();
            if (keyword.isEmpty()) {
                status.setText("请输入照片名称关键词。");
                return;
            }
            if (!inFlight.compareAndSet(false, true)) {
                status.setText("正在搜索，请稍候…");
                return;
            }
            int token = generation.incrementAndGet();
            adapter.clear();
            list.setVisibility(View.GONE);
            status.setText("正在搜索…");
            String query = keyword;
            try {
                executor.execute(() -> {
                    Snapshot snapshot = runSearch(query);
                    main.post(() -> apply(token, snapshot));
                });
            } catch (RejectedExecutionException e) {
                inFlight.set(false);
                status.setText("搜索暂不可用，请重新打开。");
            }
        }

        /** Runs off the UI thread; touches no View and no Activity state. */
        private Snapshot runSearch(String query) {
            Snapshot snapshot = new Snapshot();
            try {
                JSONObject result = GallerySearch.search(
                        appContext, query, 0L, 0L, GallerySearch.DEFAULT_LIMIT);
                if (result == null) {
                    snapshot.reason = "error";
                    return snapshot;
                }
                snapshot.ok = result.optBoolean("ok", false);
                snapshot.available = result.optBoolean("available", false);
                snapshot.reason = result.optString("reason", "");
                JSONArray hits = result.optJSONArray("hits");
                if (hits != null) {
                    for (int i = 0; i < hits.length(); i++) {
                        if (snapshot.results.size() >= GallerySearch.DEFAULT_LIMIT) break;
                        JSONObject hit = hits.optJSONObject(i);
                        if (hit == null) continue;
                        String uri = hit.optString("uri", "");
                        if (uri.isEmpty()) continue;
                        String name = hit.optString("name", "");
                        snapshot.results.add(new Result(
                                name.isEmpty() ? EMPTY_NAME : name, uri));
                    }
                }
                return snapshot;
            } catch (Throwable t) {
                snapshot.ok = false;
                snapshot.available = false;
                snapshot.reason = "error";
                snapshot.results.clear();
                return snapshot;
            }
        }

        private void apply(int token, Snapshot snapshot) {
            if (closed.get() || token != generation.get()) return;
            if (activity.isFinishing() || activity.isDestroyed()) {
                release();
                return;
            }
            inFlight.set(false);
            if (snapshot == null) {
                adapter.clear();
                list.setVisibility(View.GONE);
                status.setText("搜索失败，请稍后再试。");
                return;
            }
            if (snapshot.ok && snapshot.available) {
                adapter.setItems(snapshot.results);
                if (snapshot.results.isEmpty()) {
                    list.setVisibility(View.GONE);
                    status.setText("没有找到匹配的照片。");
                } else {
                    list.setVisibility(View.VISIBLE);
                    status.setText("找到 " + snapshot.results.size() + " 张照片，点按打开。");
                }
                return;
            }
            adapter.clear();
            list.setVisibility(View.GONE);
            if ("permission".equals(snapshot.reason)) {
                status.setText("没有读取照片的权限。请在系统设置中允许 OneZion Connect 访问照片。");
            } else {
                status.setText("搜索失败，请稍后再试。");
            }
        }

        @Override
        public boolean onEditorAction(TextView v, int actionId, KeyEvent event) {
            if (actionId == EditorInfo.IME_ACTION_SEARCH
                    || actionId == EditorInfo.IME_ACTION_DONE
                    || (event != null
                        && event.getAction() == KeyEvent.ACTION_DOWN
                        && event.getKeyCode() == KeyEvent.KEYCODE_ENTER)) {
                submit();
                return true;
            }
            return false;
        }

        @Override
        public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
            if (closed.get()) return;
            Result result = adapter.getItem(position);
            if (result == null) return;
            Uri uri;
            try {
                uri = Uri.parse(result.uri);
            } catch (Exception e) {
                status.setText("无法打开这张照片。");
                return;
            }
            if (uri == null
                    || !"content".equals(uri.getScheme())
                    || !MediaStore.AUTHORITY.equals(uri.getAuthority())) {
                status.setText("无法打开：这张照片不是系统相册提供的。");
                return;
            }
            Intent open = new Intent(Intent.ACTION_VIEW);
            open.setDataAndType(uri, IMAGE_MIME);
            open.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            try {
                activity.startActivity(open);
            } catch (ActivityNotFoundException e) {
                status.setText("没有可以打开照片的应用。");
            } catch (SecurityException e) {
                status.setText("没有权限打开这张照片。");
            }
        }

        @Override
        public void onDismiss(DialogInterface d) {
            release();
        }

        /** Drops pending deliveries and shuts the executor exactly once. Idempotent. */
        private void release() {
            if (!closed.compareAndSet(false, true)) return;
            generation.incrementAndGet();
            inFlight.set(false);
            main.removeCallbacksAndMessages(null);
            if (decor != null) {
                decor.removeOnAttachStateChangeListener(detachWatch);
                decor = null;
            }
            if (list != null) list.setAdapter(null);
            adapter.clear();
            executor.shutdownNow();
        }

        private int dp(float value) {
            return Math.round(value * activity.getResources().getDisplayMetrics().density);
        }

        private final class ResultAdapter extends BaseAdapter {
            private final List<Result> items = new ArrayList<>();

            void clear() {
                items.clear();
                notifyDataSetChanged();
            }

            void setItems(List<Result> next) {
                items.clear();
                if (next != null) items.addAll(next);
                notifyDataSetChanged();
            }

            @Override public int getCount() {
                return items.size();
            }

            @Override public Result getItem(int position) {
                return items.get(position);
            }

            @Override public long getItemId(int position) {
                return position;
            }

            @Override public View getView(int position, View convertView, ViewGroup parent) {
                TextView row;
                if (convertView instanceof TextView) {
                    row = (TextView) convertView;
                } else {
                    row = (TextView) LayoutInflater.from(activity)
                            .inflate(android.R.layout.simple_list_item_1, parent, false);
                    row.setTextSize(15);
                    row.setGravity(Gravity.CENTER_VERTICAL);
                    row.setMinHeight(dp(48));
                    row.setPadding(dp(8), dp(8), dp(8), dp(8));
                }
                Result result = getItem(position);
                row.setText(result.name);
                row.setContentDescription("打开照片 " + result.name);
                return row;
            }
        }
    }

    private static final class Result {
        final String name;
        final String uri;

        Result(String name, String uri) {
            this.name = name;
            this.uri = uri;
        }
    }

    private static final class Snapshot {
        boolean ok;
        boolean available;
        String reason = "";
        final List<Result> results = new ArrayList<>();
    }
}
