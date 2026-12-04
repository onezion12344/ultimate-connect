package ai.onezion.phoneclip;

import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.database.Cursor;
import android.graphics.Color;
import android.graphics.Typeface;
import android.media.MediaMetadataRetriever;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.provider.OpenableColumns;
import android.text.format.Formatter;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.button.MaterialButton;
import com.google.android.material.card.MaterialCardView;

import java.io.IOException;
import java.util.List;
import java.util.Locale;

/**
 * Fast transcription of one external audio/video file.
 *
 * Started from the plugin tab (picker or recent results) or from any share
 * sheet via the exported ACTION_SEND filter. The job itself lives in the app
 * process; this Activity only renders job snapshots and forwards explicit
 * actions (copy, share, send to Mac, cancel, retry).
 */
public class TranscribeActivity extends AppCompatActivity {
    static final String EXTRA_JOB_ID = "jobId";
    private static final String STATE_JOB_ID = "jobId";
    private static final int REQ_PICK = 41;

    private static final int CARD =
            com.google.android.material.R.attr.colorSurfaceContainer;
    private static final int BORDER =
            com.google.android.material.R.attr.colorOutlineVariant;
    private static final int CORAL =
            com.google.android.material.R.attr.colorSecondary;
    private static final int GOLD = androidx.appcompat.R.attr.colorPrimary;
    private static final int TEXT =
            com.google.android.material.R.attr.colorOnSurface;
    private static final int MUTED =
            com.google.android.material.R.attr.colorOnSurfaceVariant;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private final TranscribeJob.Listener listener = new TranscribeJob.Listener() {
        @Override public void onProgress(TranscribeJob j) {
            if (j == job) render();
        }

        @Override public void onFinished(TranscribeJob j) {
            if (j == job) render();
        }
    };

    private LinearLayout content;
    private View infoCard;
    private View textCard;
    private View actionsRow;
    private View controlRow;
    private View recentCard;
    private View notConfiguredCard;
    private MaterialButton pickBtn;
    private TextView titleView;
    private TextView statusView;
    private TextView progressView;
    private TextView errorView;
    private TextView textView;
    private LinearLayout recentList;
    private MaterialButton copyBtn;
    private MaterialButton shareBtn;
    private MaterialButton macBtn;
    private MaterialButton cancelBtn;
    private MaterialButton retryBtn;

    /** A start worker survives this Activity: a recreated instance attaches to it. */
    private static final StartLedger STARTS = new StartLedger();
    private static final long START_POLL_MS = 100;
    /** 10 s: generous for a provider open, bounded so probing cannot stick. */
    private static final int START_POLL_TRIES = 100;

    private TranscribeJob job;
    private TranscriptStore.Record record;
    private String recordId;
    private boolean notConfigured;
    /** A source probe or job start is running on a worker; keep its UI state. */
    private boolean probing;
    private int probeSeq;

    @Override protected void onCreate(Bundle state) {
        super.onCreate(state);
        buildUi();
        String id = state != null ? state.getString(STATE_JOB_ID) : null;
        if (id == null) id = getIntent().getStringExtra(EXTRA_JOB_ID);

        if (!Config.transcribeConfigured(this)) {
            showNotConfigured();
            return;
        }
        if (id != null) {
            attach(id);
            return;
        }
        Uri uri = extractUri(getIntent());
        if (uri != null) {
            handleIncoming(getIntent(), uri);
        } else {
            showRecent();
        }
    }

    @Override protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        if (notConfigured) return;
        String id = intent.getStringExtra(EXTRA_JOB_ID);
        if (id != null) {
            attach(id);
            return;
        }
        Uri uri = extractUri(intent);
        if (uri != null) handleIncoming(intent, uri);
    }

    @Override protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        if (job != null) out.putString(STATE_JOB_ID, job.id);
        else if (recordId != null) out.putString(STATE_JOB_ID, recordId);
    }

    @Override protected void onResume() {
        super.onResume();
        if (notConfigured) {
            if (!Config.transcribeConfigured(this)) return;
            notConfigured = false;
            Uri uri = extractUri(getIntent());
            if (uri != null) handleIncoming(getIntent(), uri);
            else showRecent();
            return;
        }
        if (probing) return;
        if (job != null) {
            job.addListener(listener);
            render();
        } else if (record != null) {
            renderRecord();
        } else {
            showRecent();
        }
    }

    @Override protected void onDestroy() {
        if (job != null) job.removeListener(listener);
        super.onDestroy();
    }

    // ---- job wiring --------------------------------------------------------

    /**
     * External ACTION_SEND/VIEW launches never upload on their own: they must
     * pass the content-URI/MIME check and then a confirmation sheet. Only the
     * in-app picker (marked with a process-local token) starts directly.
     *
     * The calling app chooses the provider, so every provider call (type,
     * name, size, open) runs on a worker: a hanging provider can stall that
     * worker, never this Activity's main thread.
     */
    private void handleIncoming(Intent intent, Uri uri) {
        if (uri == null || !SourcePolicy.allowed(uri.getScheme(), uri.getAuthority(),
                ClipProvider.AUTHORITY)) {
            toast(getString(R.string.transcribe_source_unsupported));
            showRecent();
            return;
        }
        final boolean trusted = TranscribeLaunch.isTrusted(intent);
        // The launch token is per process, so a rotation re-enters this method
        // with the same Uri + token. StartLedger makes that identity claimable.
        final String startKey = StartLedger.keyOf(uri.toString(),
                intent.getStringExtra(TranscribeLaunch.EXTRA_TRUST));
        probeSource(uri, true, p -> {
            if (!p.media) {
                toast(getString(R.string.transcribe_source_unsupported));
                showRecent();
            } else if (trusted) {
                startJob(p, startKey);
            } else {
                confirmAndStart(p, startKey);
            }
        });
    }

    /** What the sheet and the job need from the provider, read off the main thread. */
    private static final class Source {
        final Uri uri;
        final String name;
        final String mime;
        final long size;
        final boolean media;

        Source(Uri uri, String name, String mime, long size, boolean media) {
            this.uri = uri;
            this.name = name;
            this.mime = mime;
            this.size = size;
            this.media = media;
        }
    }

    private interface SourceCallback {
        void onSource(Source source);
    }

    /**
     * Reads type, display name and size on the "transcribe-source" worker and
     * delivers the result on the main thread, unless the Activity is gone or a
     * newer probe started.
     */
    private void probeSource(Uri uri, boolean requireMedia, SourceCallback done) {
        showProbing();
        final int seq = ++probeSeq;
        new Thread(() -> {
            String mime;
            try {
                mime = ClipService.mimeOf(this, uri);
            } catch (Exception e) {
                mime = "";
            }
            boolean media = !requireMedia
                    || mime.startsWith("audio/") || mime.startsWith("video/");
            String name = media ? ClipService.displayName(this, uri) : "";
            long size = media ? sizeOf(uri) : -1;
            final Source source = new Source(uri, name, mime, size, media);
            ui.post(() -> {
                if (seq != probeSeq || isFinishing() || isDestroyed()) return;
                probing = false;
                done.onSource(source);
            });
        }, "transcribe-source").start();
    }

    private void showProbing() {
        probing = true;
        if (job != null) job.removeListener(listener);
        job = null;
        record = null;
        recordId = null;
        showDetail();
        titleView.setText(getString(R.string.transcribe_title));
        statusView.setText(getString(R.string.transcribe_probing));
        progressView.setText("");
        errorView.setText("");
        textView.setText("");
        cancelBtn.setVisibility(View.GONE);
        retryBtn.setVisibility(View.GONE);
        copyBtn.setEnabled(false);
        shareBtn.setEnabled(false);
        macBtn.setEnabled(false);
    }

    private void confirmAndStart(Source source, String startKey) {
        final Uri uri = source.uri;
        String sizeText = source.size > 0
                ? Formatter.formatShortFileSize(this, source.size)
                : getString(R.string.transcribe_confirm_unknown);
        final String base = getString(R.string.transcribe_confirm_file, source.name)
                + "\n" + getString(R.string.transcribe_confirm_size, sizeText)
                + "\n" + getString(R.string.transcribe_confirm_dest, destination());
        final AlertDialog dialog = new AlertDialog.Builder(this)
                .setTitle(R.string.transcribe_confirm_title)
                .setMessage(base)
                .setPositiveButton(R.string.transcribe_confirm_start,
                        (d, w) -> startJob(source, startKey))
                .setNegativeButton(R.string.transcribe_cancel,
                        (d, w) -> showRecent())
                .setOnCancelListener(d -> showRecent())
                .create();
        dialog.show();
        new Thread(() -> {
            final String duration = durationLabel(uri);
            if (duration == null) return;
            ui.post(() -> {
                if (dialog.isShowing()) {
                    dialog.setMessage(base + "\n" + getString(
                            R.string.transcribe_confirm_duration, duration));
                }
            });
        }, "transcribe-probe").start();
    }

    private String destination() {
        String mode = Config.tMode(this);
        if (TranscribeRequest.MODE_MAC_RELAY.equals(mode)) {
            return getString(R.string.transcribe_dest_relay);
        }
        String host = TranscribeRequest.hostOf(Config.tBase(this));
        if (host.isEmpty()) host = Config.tBase(this);
        return getString(TranscribeRequest.MODE_CHAT_AUDIO.equals(mode)
                ? R.string.transcribe_dest_chat
                : R.string.transcribe_dest_direct, host);
    }

    private long sizeOf(Uri uri) {
        try (Cursor c = getContentResolver().query(uri,
                new String[] { OpenableColumns.SIZE }, null, null, null)) {
            if (c != null && c.moveToFirst() && !c.isNull(0)) return c.getLong(0);
        } catch (Exception ignored) {
        }
        return -1;
    }

    private String durationLabel(Uri uri) {
        MediaMetadataRetriever retriever = new MediaMetadataRetriever();
        try {
            retriever.setDataSource(this, uri);
            String ms = retriever.extractMetadata(
                    MediaMetadataRetriever.METADATA_KEY_DURATION);
            if (ms == null) return null;
            return TranscriptFormat.stamp(Long.parseLong(ms));
        } catch (Exception e) {
            return null;
        } finally {
            try {
                retriever.release();
            } catch (Exception ignored) {
            }
        }
    }

    /**
     * Opens the descriptor and starts the job on the "transcribe-start"
     * worker. The descriptor is opened while the share grant is valid and
     * handed to the job, so the decode keeps reading after Back.
     *
     * The start ledger makes the transition idempotent across configuration
     * changes: the key is claimed before the worker exists, so a recreated
     * Activity that reaches this point again attaches to the pending start
     * (or to the job it created) instead of opening the same source twice.
     */
    private void startJob(Source src, String startKey) {
        StartLedger.Claim claim = STARTS.claim(startKey);
        if (claim.kind != StartLedger.Claim.OWNER) {
            attachStart(startKey, claim);
            return;
        }
        showProbing();
        final int seq = ++probeSeq;
        final Context app = getApplicationContext();
        new Thread(() -> {
            ParcelFileDescriptor source = null;
            TranscribeJob started = null;
            Exception failure = null;
            try {
                source = getContentResolver().openFileDescriptor(src.uri, "r");
                if (source == null) throw new IOException("无法读取文件");
                started = TranscribeJob.start(app, src.uri, src.name, src.mime, source);
                source = null; // the job owns and closes it
            } catch (Exception e) {
                failure = e;
            } finally {
                if (source != null) {
                    try {
                        source.close();
                    } catch (IOException ignored) {
                    }
                }
            }
            final TranscribeJob startedJob = started;
            final Exception error = failure;
            if (startedJob != null) {
                STARTS.started(startKey, startedJob.id);
                // If no Activity ever binds the job (Back during the start),
                // the entry must not outlive it, or a later share would attach
                // to a finished transcript instead of starting a new one.
                startedJob.addListener(new TranscribeJob.Listener() {
                    @Override public void onProgress(TranscribeJob j) {
                    }

                    @Override public void onFinished(TranscribeJob j) {
                        STARTS.clearIf(startKey, j.id);
                    }
                });
                // A source that fails to decode can finish before the listener
                // above exists; then no callback will ever clear the entry.
                if (startedJob.isFinished()) STARTS.clearIf(startKey, startedJob.id);
            } else {
                STARTS.failed(startKey, error == null ? "" : msg(error));
            }
            ui.post(() -> {
                // The job (if any) runs on in the app process either way; a
                // recreated Activity finds it in the ledger and recent list.
                if (seq != probeSeq || isFinishing() || isDestroyed()) return;
                probing = false;
                STARTS.clear(startKey);
                if (startedJob != null) {
                    bindJob(startedJob);
                } else {
                    showStartError(error);
                }
            });
        }, "transcribe-start").start();
    }

    /**
     * A start for this key already exists — a recreated Activity, or a second
     * launch of the same share. Attach to its job, surface its failure, or
     * wait for the worker that is still creating the job. Never start again.
     */
    private void attachStart(String key, StartLedger.Claim claim) {
        switch (claim.kind) {
            case StartLedger.Claim.JOB:
                probing = false;
                STARTS.clear(key);
                attach(claim.jobId);
                break;
            case StartLedger.Claim.FAILED:
                probing = false;
                STARTS.clear(key);
                showStartError(new IllegalStateException(claim.error));
                break;
            case StartLedger.Claim.PENDING:
                showProbing();
                awaitStart(key, 0);
                break;
            default: // NONE: the entry vanished without a job or an error
                probing = false;
                showRecent();
                break;
        }
    }

    /**
     * Wait for the earlier instance's start worker to record its job id.
     * Bounded: a provider open can hang, and this Activity must not stay in
     * the probing state forever. Giving up starts nothing second.
     */
    private void awaitStart(String key, int attempt) {
        if (attempt >= START_POLL_TRIES) {
            // Leave the worker where it is; a later share can still attach.
            probing = false;
            showRecent();
            return;
        }
        ui.postDelayed(() -> {
            if (isFinishing() || isDestroyed()) return;
            StartLedger.Claim claim = STARTS.lookup(key);
            if (claim.kind == StartLedger.Claim.PENDING) {
                awaitStart(key, attempt + 1);
            } else {
                attachStart(key, claim);
            }
        }, START_POLL_MS);
    }

    private void showStartError(Exception e) {
        record = null;
        recordId = null;
        showDetail();
        titleView.setText(getString(R.string.transcribe_title));
        statusView.setText(getString(R.string.transcribe_failed));
        errorView.setText(getString(R.string.transcribe_error,
                e == null ? "" : msg(e)));
        progressView.setText("");
        textView.setText("");
        cancelBtn.setVisibility(View.GONE);
        retryBtn.setVisibility(View.GONE);
        updateTextActions();
    }

    private void bindJob(TranscribeJob j) {
        if (job != null) job.removeListener(listener);
        job = j;
        record = null;
        recordId = null;
        job.addListener(listener);
        showDetail();
        render();
    }

    private void attach(String id) {
        TranscribeJob active = TranscribeJob.find(id);
        if (active != null) {
            bindJob(active);
            return;
        }
        TranscriptStore.Record stored = TranscriptStore.load(this, id);
        if (stored == null) {
            showRecent();
            return;
        }
        if (job != null) job.removeListener(listener);
        job = null;
        record = stored;
        recordId = stored.id;
        showDetail();
        renderRecord();
    }

    // ---- rendering ---------------------------------------------------------

    private void render() {
        if (job != null) renderJob();
        else if (record != null) renderRecord();
        else showRecent();
    }

    private void renderJob() {
        List<TranscriptFormat.Segment> segments = job.snapshot();
        titleView.setText(job.displayName);
        String progress = getString(R.string.transcribe_progress_decoded,
                TranscriptFormat.stamp(job.decodedMs()),
                TranscriptFormat.stamp(job.durationMs()),
                job.doneCount(), Math.max(1, job.segmentCount()));
        long waitMs = job.rateLimitRemainingMs();
        if (waitMs > 0) {
            progress += " · " + getString(R.string.transcribe_rate_limited,
                    (waitMs + 999) / 1000);
        }
        progressView.setText(progress);
        statusView.setText(statusLabel(job.status(), segments));
        errorView.setText(job.error() == null ? ""
                : getString(R.string.transcribe_error, job.error()));
        setText(TranscriptFormat.annotatedText(segments));
        boolean finished = job.isFinished();
        cancelBtn.setVisibility(finished ? View.GONE : View.VISIBLE);
        retryBtn.setVisibility(finished && job.failedCount() > 0
                ? View.VISIBLE : View.GONE);
        updateTextActions();
    }

    private void renderRecord() {
        titleView.setText(record.displayName);
        String status = record.status;
        if ("running".equals(status)) status = "interrupted";
        int done = 0;
        for (TranscriptFormat.Segment s : record.segments) {
            if ("done".equals(s.status)) done++;
        }
        progressView.setText(getString(R.string.transcribe_progress_record,
                done, Math.max(1, record.segments.size()),
                TranscriptFormat.stamp(record.durationMs)));
        statusView.setText(statusLabel(status, record.segments));
        errorView.setText("");
        setText(TranscriptFormat.annotatedText(record.segments));
        cancelBtn.setVisibility(View.GONE);
        boolean hasFailed = false;
        for (TranscriptFormat.Segment s : record.segments) {
            if ("failed".equals(s.status)) hasFailed = true;
        }
        retryBtn.setVisibility(hasFailed ? View.VISIBLE : View.GONE);
        updateTextActions();
    }

    private String statusLabel(String status, List<TranscriptFormat.Segment> segments) {
        switch (status) {
            case "done":
                return getString(R.string.transcribe_done);
            case "partial":
                return getString(R.string.transcribe_partial,
                        TranscriptFormat.failedRanges(segments));
            case "failed":
                return getString(R.string.transcribe_failed);
            case "cancelled":
                return getString(R.string.transcribe_cancelled);
            case "interrupted":
                return getString(R.string.transcribe_interrupted);
            default:
                return getString(R.string.transcribe_running);
        }
    }

    private void setText(String value) {
        textView.setText(value == null || value.isEmpty()
                ? getString(R.string.transcribe_empty_text) : value);
    }

    private void updateTextActions() {
        boolean hasText = !currentPlainText().isEmpty();
        copyBtn.setEnabled(hasText);
        shareBtn.setEnabled(hasText);
        macBtn.setEnabled(hasText);
    }

    private void showDetail() {
        notConfigured = false;
        infoCard.setVisibility(View.VISIBLE);
        textCard.setVisibility(View.VISIBLE);
        actionsRow.setVisibility(View.VISIBLE);
        controlRow.setVisibility(View.VISIBLE);
        recentCard.setVisibility(View.GONE);
        notConfiguredCard.setVisibility(View.GONE);
        pickBtn.setVisibility(View.VISIBLE);
    }

    private void showRecent() {
        notConfigured = false;
        infoCard.setVisibility(View.GONE);
        textCard.setVisibility(View.GONE);
        actionsRow.setVisibility(View.GONE);
        controlRow.setVisibility(View.GONE);
        recentCard.setVisibility(View.VISIBLE);
        notConfiguredCard.setVisibility(View.GONE);
        pickBtn.setVisibility(View.VISIBLE);
        fillRecent();
    }

    private void showNotConfigured() {
        notConfigured = true;
        infoCard.setVisibility(View.GONE);
        textCard.setVisibility(View.GONE);
        actionsRow.setVisibility(View.GONE);
        controlRow.setVisibility(View.GONE);
        recentCard.setVisibility(View.GONE);
        notConfiguredCard.setVisibility(View.VISIBLE);
        pickBtn.setVisibility(View.GONE);
    }

    private int recentSeq;

    /** Parses stored records off the main thread; only the newest 20 are read. */
    private void fillRecent() {
        recentList.removeAllViews();
        final int seq = ++recentSeq;
        final Context app = getApplicationContext();
        new Thread(() -> {
            final List<TranscriptStore.Record> records = TranscriptStore.recent(app, 20);
            ui.post(() -> {
                if (seq != recentSeq || isFinishing() || isDestroyed()) return;
                renderRecent(records);
            });
        }, "transcribe-recent").start();
    }

    private void renderRecent(List<TranscriptStore.Record> records) {
        recentList.removeAllViews();
        if (records.isEmpty()) {
            recentList.addView(text(getString(R.string.transcribe_none), 13, MUTED));
            return;
        }
        java.text.SimpleDateFormat fmt =
                new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.getDefault());
        for (TranscriptStore.Record r : records) {
            TranscribeJob active = TranscribeJob.find(r.id);
            String status = active != null ? active.status()
                    : ("running".equals(r.status) ? "interrupted" : r.status);
            String label = r.displayName + "  ·  " + statusLabel(status, r.segments)
                    + "  ·  " + fmt.format(new java.util.Date(r.createdAt));
            TextView row = text(label, 14, TEXT);
            row.setPadding(dp(2), dp(12), dp(2), dp(12));
            row.setBackgroundResource(selectableItemBackground());
            row.setOnClickListener(v -> attach(r.id));
            row.setContentDescription(label);
            recentList.addView(row);
        }
    }

    // ---- actions -----------------------------------------------------------

    private String currentPlainText() {
        if (job != null) return TranscriptFormat.plainText(job.snapshot());
        if (record != null) return TranscriptFormat.plainText(record.segments);
        return "";
    }

    private String currentName() {
        String name = job != null ? job.displayName
                : record != null ? record.displayName : "";
        if (name.isEmpty()) return getString(R.string.transcribe_audio);
        int dot = name.lastIndexOf('.');
        return dot > 0 ? name.substring(0, dot) : name;
    }

    private void copyAll() {
        String text = currentPlainText();
        if (text.isEmpty()) {
            toast(getString(R.string.transcribe_empty_text));
            return;
        }
        ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
        cm.setPrimaryClip(ClipData.newPlainText(currentName(), text));
        toast(getString(R.string.transcribe_copied));
    }

    private void shareText() {
        String text = currentPlainText();
        if (text.isEmpty()) {
            toast(getString(R.string.transcribe_empty_text));
            return;
        }
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_SUBJECT, currentName());
        send.putExtra(Intent.EXTRA_TEXT, text);
        startActivity(Intent.createChooser(send,
                getString(R.string.transcribe_share)));
    }

    private void sendToMac() {
        final String text = currentPlainText();
        if (text.isEmpty()) {
            toast(getString(R.string.transcribe_empty_text));
            return;
        }
        if (Config.server(this).isEmpty()) {
            toast(getString(R.string.transcribe_mac_failed, "未配置 Mac"));
            return;
        }
        final String name = currentName() + ".txt";
        new Thread(() -> {
            String message;
            try {
                Transcription.syncToMac(this, name, text);
                message = getString(R.string.transcribe_mac_sent);
            } catch (Exception e) {
                message = getString(R.string.transcribe_mac_failed, msg(e));
            }
            final String out = message;
            ui.post(() -> toast(out));
        }, "transcribe-mac").start();
    }

    private void cancelJob() {
        if (job != null) {
            job.cancel();
            render();
        }
    }

    private void retryFailed() {
        if (job != null) {
            job.retryFailed();
            render();
            return;
        }
        if (record == null) return;
        try {
            bindJob(TranscribeJob.retryStored(this, record));
        } catch (Exception e) {
            toast(getString(R.string.transcribe_error, msg(e)));
        }
    }

    private void pickFile() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("*/*");
        i.putExtra(Intent.EXTRA_MIME_TYPES, new String[] { "audio/*", "video/*" });
        startActivityForResult(i, REQ_PICK);
    }

    @Override protected void onActivityResult(int request, int result, Intent data) {
        super.onActivityResult(request, result, data);
        if (request != REQ_PICK || result != RESULT_OK || data == null) return;
        Uri uri = data.getData();
        if (uri == null) return;
        int flags = data.getFlags() & Intent.FLAG_GRANT_READ_URI_PERMISSION;
        if (flags != 0) {
            try {
                getContentResolver().takePersistableUriPermission(uri, flags);
            } catch (Exception ignored) {
            }
        }
        // The picker already filtered audio/* + video/*; name/type still come
        // from the provider, so they are read off the main thread too. There
        // is no launch token on this path, so the token part of the key is "".
        probeSource(uri, false,
                p -> startJob(p, StartLedger.keyOf(uri.toString(), null)));
    }

    private void openSettings() {
        startActivity(new Intent(this, MainActivity.class)
                .putExtra("tab", "send")
                .putExtra("expand", "录音"));
    }

    private static Uri extractUri(Intent intent) {
        if (intent == null) return null;
        try {
            android.os.Parcelable extra = intent.getParcelableExtra(Intent.EXTRA_STREAM);
            if (extra instanceof Uri) return (Uri) extra;
        } catch (Exception ignored) {
            // A hostile extra of the wrong type must not crash the activity.
        }
        try {
            return intent.getData();
        } catch (Exception ignored) {
            return null;
        }
    }

    // ---- view construction -------------------------------------------------

    private void buildUi() {
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(getWindow(), false);
        getWindow().setStatusBarColor(Color.TRANSPARENT);
        getWindow().setNavigationBarColor(Color.TRANSPARENT);
        boolean night = (getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        androidx.core.view.WindowInsetsControllerCompat wic =
                androidx.core.view.WindowCompat.getInsetsController(getWindow(),
                        getWindow().getDecorView());
        wic.setAppearanceLightStatusBars(!night);
        wic.setAppearanceLightNavigationBars(!night);

        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        root.setBackgroundColor(color(com.google.android.material.R.attr.colorSurface));
        root.setImportantForAutofill(View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS);

        MaterialToolbar toolbar = new MaterialToolbar(this);
        toolbar.setTitle(getString(R.string.transcribe_title));
        toolbar.setNavigationIcon(androidx.appcompat.R.drawable.abc_ic_ab_back_material);
        toolbar.setNavigationContentDescription(getString(R.string.transcribe_back));
        toolbar.setNavigationOnClickListener(v -> finish());
        root.addView(toolbar, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        content = new LinearLayout(this);
        content.setOrientation(LinearLayout.VERTICAL);
        content.setPadding(dp(16), dp(8), dp(16), dp(24));
        scroll.addView(content, new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        root.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));

        root.setOnApplyWindowInsetsListener((v, insets) -> {
            androidx.core.graphics.Insets bars = androidx.core.view.WindowInsetsCompat
                    .toWindowInsetsCompat(insets).getInsets(
                            androidx.core.view.WindowInsetsCompat.Type.systemBars());
            toolbar.setPadding(0, bars.top, 0, 0);
            content.setPadding(dp(16), dp(8), dp(16), dp(24) + bars.bottom);
            return insets;
        });
        setContentView(root);

        buildInfoCard();
        buildTextCard();
        buildActions();
        buildRecentCard();
        buildNotConfiguredCard();

        pickBtn = button(getString(R.string.transcribe_pick), false, v -> pickFile());
        LinearLayout.LayoutParams pickLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        pickLp.topMargin = dp(12);
        content.addView(pickBtn, pickLp);
    }

    private void buildInfoCard() {
        Card card = card(GOLD);
        titleView = text("", 20, TEXT);
        titleView.setTypeface(Typeface.DEFAULT_BOLD);
        card.content.addView(titleView);
        statusView = text("", 15, TEXT);
        statusView.setPadding(0, dp(8), 0, 0);
        card.content.addView(statusView);
        progressView = text("", 13, MUTED);
        progressView.setPadding(0, dp(6), 0, 0);
        card.content.addView(progressView);
        errorView = text("", 13, CORAL);
        errorView.setPadding(0, dp(6), 0, 0);
        card.content.addView(errorView);
        infoCard = card.box;
        content.addView(infoCard);
    }

    private void buildTextCard() {
        Card card = card(TEXT);
        card.content.addView(sectionTitle(getString(R.string.transcribe_text_section)));
        textView = text(getString(R.string.transcribe_empty_text), 15, TEXT);
        textView.setTextIsSelectable(true);
        textView.setLineSpacing(dp(4), 1f);
        card.content.addView(textView);
        textCard = card.box;
        content.addView(textCard);
    }

    private void buildActions() {
        LinearLayout row = new LinearLayout(this);
        row.setOrientation(LinearLayout.HORIZONTAL);
        copyBtn = button(getString(R.string.transcribe_copy), true, v -> copyAll());
        shareBtn = button(getString(R.string.transcribe_share), false, v -> shareText());
        macBtn = button(getString(R.string.transcribe_mac), false, v -> sendToMac());
        row.addView(copyBtn);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.leftMargin = dp(8);
        row.addView(shareBtn, lp);
        LinearLayout.LayoutParams lp2 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp2.leftMargin = dp(8);
        row.addView(macBtn, lp2);
        actionsRow = row;
        content.addView(actionsRow);

        LinearLayout controls = new LinearLayout(this);
        controls.setOrientation(LinearLayout.HORIZONTAL);
        cancelBtn = button(getString(R.string.transcribe_cancel), false, v -> cancelJob());
        retryBtn = button(getString(R.string.transcribe_retry), false,
                v -> retryFailed());
        controls.addView(cancelBtn);
        LinearLayout.LayoutParams lp3 = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp3.leftMargin = dp(8);
        controls.addView(retryBtn, lp3);
        controlRow = controls;
        content.addView(controlRow);
    }

    private void buildRecentCard() {
        Card card = card(TEAL);
        card.content.addView(sectionTitle(getString(R.string.transcribe_recent_section)));
        recentList = new LinearLayout(this);
        recentList.setOrientation(LinearLayout.VERTICAL);
        card.content.addView(recentList);
        recentCard = card.box;
        content.addView(recentCard);
    }

    private void buildNotConfiguredCard() {
        Card card = card(CORAL);
        TextView message = text(getString(R.string.transcribe_not_configured), 17, TEXT);
        message.setTypeface(Typeface.DEFAULT_BOLD);
        card.content.addView(message);
        MaterialButton settings = button(getString(R.string.transcribe_open_settings),
                true, v -> openSettings());
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.topMargin = dp(12);
        card.content.addView(settings, lp);
        notConfiguredCard = card.box;
        content.addView(notConfiguredCard);
    }

    private static final int TEAL =
            com.google.android.material.R.attr.colorTertiary;

    private final class Card {
        MaterialCardView box;
        LinearLayout content;
    }

    private Card card(int accentAttr) {
        Card c = new Card();
        c.box = new MaterialCardView(this, null,
                com.google.android.material.R.attr.materialCardViewFilledStyle);
        c.box.setRadius(dp(16));
        c.box.setStrokeWidth(dp(1));
        c.box.setStrokeColor(color(accentAttr));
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
        TextView t = text(label, 14, GOLD);
        t.setTypeface(Typeface.DEFAULT_BOLD);
        t.setPadding(0, 0, 0, dp(8));
        return t;
    }

    private MaterialButton button(String label, boolean primary,
                                  View.OnClickListener click) {
        MaterialButton b = new MaterialButton(this, null,
                primary ? com.google.android.material.R.attr.materialButtonStyle
                        : com.google.android.material.R.attr.materialButtonTonalStyle);
        b.setText(label);
        b.setAllCaps(false);
        b.setMinHeight(dp(48));
        b.setOnClickListener(click);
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

    private int selectableItemBackground() {
        android.util.TypedValue out = new android.util.TypedValue();
        getTheme().resolveAttribute(android.R.attr.selectableItemBackground, out, true);
        return out.resourceId;
    }

    private void toast(String message) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show();
    }

    private static String msg(Exception e) {
        String m = e.getMessage();
        return m == null || m.isEmpty() ? e.getClass().getSimpleName() : m;
    }
}
