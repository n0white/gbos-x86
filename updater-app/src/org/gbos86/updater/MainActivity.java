package org.gbos86.updater;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.graphics.Typeface;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.provider.DocumentsContract;
import android.text.format.DateUtils;
import android.view.Gravity;
import android.view.Menu;
import android.view.View;
import android.view.ViewGroup;
import android.view.Window;
import android.widget.Button;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.PopupMenu;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;

import org.gbos86.updater.core.Feed;
import org.gbos86.updater.core.Util;
import org.gbos86.updater.ui.M3;
import org.gbos86.updater.ui.M3Theme;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.util.List;

/**
 * Stock-style System Update screen backed by gbOS86 signed GitHub updates.
 * Secondary maintenance actions (Preferences, System integrity, Install local update,
 * Discard pending update, Feedback) sit cleanly in the top-right overflow menu.
 */
public class MainActivity extends Activity {
    private static final int PICK_FOLDER = 1;

    private final Handler ui = new Handler(Looper.getMainLooper());
    private M3.StatusIconView statusIcon;
    private TextView headlineView;
    private TextView metaView;
    private TextView detailView;
    private TextView progressText;
    private TextView warningView;
    private LinearLayout notesBox;
    private TextView notesView;
    private ProgressBar progressBar;
    private Button secondaryButton;
    private Button primaryButton;

    private volatile boolean busy;
    private static volatile Updater.Info info;
    private static volatile Updater.Audit audit;
    private static volatile Updater.Decision decision;
    private static volatile Feed lastFeed;
    private boolean visible;
    private boolean wasRunning;
    private long finishingSince;

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        requestWindowFeature(Window.FEATURE_NO_TITLE);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setBackgroundColor(M3Theme.surface(this));
        page.setLayoutParams(new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        // ---------------------------------------------------------------- Centered Stock Column (max 640dp)
        FrameLayout centerWrap = new FrameLayout(this);
        centerWrap.setLayoutParams(new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));

        int maxW = M3.contentWidthDp(this, 640);
        LinearLayout column = new LinearLayout(this);
        column.setOrientation(LinearLayout.VERTICAL);
        FrameLayout.LayoutParams clp = new FrameLayout.LayoutParams(
                M3.dp(this, maxW), ViewGroup.LayoutParams.MATCH_PARENT, Gravity.CENTER_HORIZONTAL);
        centerWrap.addView(column, clp);
        page.addView(centerWrap);

        // ---------------------------------------------------------------- Top App Bar (<- Back ... Overflow)
        LinearLayout topBar = new LinearLayout(this);
        topBar.setOrientation(LinearLayout.HORIZONTAL);
        topBar.setGravity(Gravity.CENTER_VERTICAL);
        topBar.setPadding(M3.dp(this, 8), M3.dp(this, 10), M3.dp(this, 8), M3.dp(this, 6));

        View backBtn = M3.iconNavButton(this, true, "Navigate up", v -> finish());
        topBar.addView(backBtn);

        View topSpacer = new View(this);
        topBar.addView(topSpacer, new LinearLayout.LayoutParams(0, 1, 1.0f));

        final View menuBtn = M3.iconNavButton(this, false, "More options", this::showOverflowMenu);
        topBar.addView(menuBtn);
        column.addView(topBar);

        // ---------------------------------------------------------------- Scrollable Main Stock Body
        ScrollView scroll = new ScrollView(this);
        scroll.setFillViewport(true);
        LinearLayout body = new LinearLayout(this);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setPadding(M3.dp(this, 24), M3.dp(this, 16), M3.dp(this, 24), M3.dp(this, 24));

        statusIcon = M3.systemUpdateIcon(this, 40);
        statusIcon.setMode(M3.ICON_SYNC);
        body.addView(statusIcon);

        headlineView = new TextView(this);
        headlineView.setText("Checking for update...");
        headlineView.setTextSize(32);
        headlineView.setTypeface(Typeface.create("sans-serif", Typeface.NORMAL));
        headlineView.setTextColor(M3Theme.onSurface(this));
        headlineView.setLineSpacing(M3.dp(this, 4), 1.05f);
        LinearLayout.LayoutParams hlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        hlp.topMargin = M3.dp(this, 20);
        body.addView(headlineView, hlp);

        metaView = new TextView(this);
        metaView.setTextSize(14);
        metaView.setTextColor(M3Theme.onSurfaceVariant(this));
        metaView.setLineSpacing(M3.dp(this, 4), 1.25f);
        metaView.setTextIsSelectable(true);
        LinearLayout.LayoutParams mlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        mlp.topMargin = M3.dp(this, 12);
        body.addView(metaView, mlp);

        progressBar = M3.progressBar(this);
        LinearLayout.LayoutParams blp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, M3.dp(this, 4));
        blp.topMargin = M3.dp(this, 28);
        progressBar.setLayoutParams(blp);
        progressBar.setVisibility(View.GONE);
        body.addView(progressBar);

        progressText = M3.bodySmall(this, "");
        progressText.setTextSize(13);
        progressText.setTextColor(M3Theme.onSurfaceVariant(this));
        progressText.setPadding(0, M3.dp(this, 10), 0, 0);
        progressText.setVisibility(View.GONE);
        body.addView(progressText);

        detailView = M3.body(this, "");
        detailView.setTextSize(15);
        detailView.setTextColor(M3Theme.onSurfaceVariant(this));
        detailView.setLineSpacing(M3.dp(this, 3), 1.25f);
        detailView.setTextIsSelectable(true);
        LinearLayout.LayoutParams dlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        dlp.topMargin = M3.dp(this, 20);
        body.addView(detailView, dlp);

        notesBox = new LinearLayout(this);
        notesBox.setOrientation(LinearLayout.VERTICAL);
        notesBox.setPadding(M3.dp(this, 16), M3.dp(this, 14), M3.dp(this, 16), M3.dp(this, 14));
        notesBox.setBackground(M3.roundRect(M3Theme.surfaceContainer(this), M3.dp(this, 16)));
        LinearLayout.LayoutParams nlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        nlp.topMargin = M3.dp(this, 20);
        notesBox.setLayoutParams(nlp);

        TextView notesHdr = M3.titleMedium(this, "What's in this update");
        notesHdr.setTextSize(14);
        notesHdr.setPadding(0, 0, 0, M3.dp(this, 6));
        notesBox.addView(notesHdr);

        notesView = M3.body(this, "");
        notesView.setTextSize(14);
        notesView.setTextColor(M3Theme.onSurfaceVariant(this));
        notesView.setTextIsSelectable(true);
        notesBox.addView(notesView);
        notesBox.setVisibility(View.GONE);
        body.addView(notesBox);

        warningView = M3.bodySmall(this, "");
        warningView.setTextSize(13);
        warningView.setTextColor(M3Theme.onWarningContainer(this));
        warningView.setBackground(M3.roundRect(M3Theme.warningContainer(this), M3.dp(this, 12)));
        warningView.setPadding(M3.dp(this, 14), M3.dp(this, 10), M3.dp(this, 14), M3.dp(this, 10));
        LinearLayout.LayoutParams wlp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        wlp.topMargin = M3.dp(this, 20);
        warningView.setLayoutParams(wlp);
        warningView.setVisibility(View.GONE);
        body.addView(warningView);

        scroll.addView(body);
        column.addView(scroll, new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1.0f));

        // ---------------------------------------------------------------- Bottom Pinned Action Bar
        LinearLayout bottomBar = new LinearLayout(this);
        bottomBar.setOrientation(LinearLayout.HORIZONTAL);
        bottomBar.setGravity(Gravity.CENTER_VERTICAL);
        bottomBar.setPadding(M3.dp(this, 24), M3.dp(this, 12), M3.dp(this, 24), M3.dp(this, 24));

        secondaryButton = M3.textButton(this, "Cancel", v -> UpdateService.stop());
        secondaryButton.setVisibility(View.GONE);
        bottomBar.addView(secondaryButton);

        View botSpacer = new View(this);
        bottomBar.addView(botSpacer, new LinearLayout.LayoutParams(0, 1, 1.0f));

        primaryButton = M3.filledButton(this, "Check for update", v -> onPrimaryAction());
        bottomBar.addView(primaryButton);
        column.addView(bottomBar);

        setContentView(page);

        Notifier.channels(this);
        if (checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
            requestPermissions(new String[] {Manifest.permission.POST_NOTIFICATIONS}, 2);
        CheckJob.schedule(this, false);
        Notifier.cancelAvailable(this);
        refresh(false);
    }

    private void showOverflowMenu(View anchor) {
        PopupMenu menu = new PopupMenu(this, anchor);
        menu.getMenu().add(Menu.NONE, 1, 1, "Update preferences");
        menu.getMenu().add(Menu.NONE, 2, 2, "System integrity");
        menu.getMenu().add(Menu.NONE, 3, 3, "Install local update");
        boolean hasPending = (info != null && !info.pending.isEmpty() && !"none".equals(info.pending))
                || (decision != null && decision.kind == Updater.Kind.WAITING);
        if (hasPending) {
            menu.getMenu().add(Menu.NONE, 4, 4, "Discard pending update");
        }
        menu.getMenu().add(Menu.NONE, 5, 5, "Send feedback");
        menu.setOnMenuItemClickListener(item -> {
            switch (item.getItemId()) {
                case 1:
                    startActivity(new Intent(this, SettingsActivity.class));
                    return true;
                case 2:
                    showIntegrityDialog();
                    return true;
                case 3:
                    startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), PICK_FOLDER);
                    return true;
                case 4:
                    simple("cancel");
                    return true;
                case 5:
                    showReportDialog();
                    return true;
                default:
                    return false;
            }
        });
        menu.show();
    }

    private void onPrimaryAction() {
        if (UpdateService.State.running) return;
        boolean waiting = UpdateService.State.done || (decision != null && decision.kind == Updater.Kind.WAITING);
        if (waiting) {
            confirmReboot();
        } else if (decision != null && decision.kind == Updater.Kind.AVAILABLE) {
            confirmInstall();
        } else {
            refresh(true);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        tick();
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
    }

    private void tick() {
        if (!visible) return;
        boolean run = UpdateService.State.running;
        boolean waiting = UpdateService.State.done || (decision != null && decision.kind == Updater.Kind.WAITING);

        if (run) {
            statusIcon.setMode(M3.ICON_SYNC);
            headlineView.setText("Installing system update...");
            long t = UpdateService.State.total, d = UpdateService.State.progress;
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(t <= 0);
            progressBar.setProgress(t > 0 ? (int) (d * 1000 / t) : 0);
            String s = UpdateService.State.phase + (t > 0 ? " (" + Util.size(d) + " of " + Util.size(t) + ")" : "");
            progressText.setVisibility(View.VISIBLE);
            if (!s.equals(progressText.getText().toString())) progressText.setText(s);
            secondaryButton.setVisibility(View.VISIBLE);
            primaryButton.setVisibility(View.GONE);
        } else if (busy) {
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(true);
            secondaryButton.setVisibility(View.GONE);
            primaryButton.setVisibility(View.VISIBLE);
            primaryButton.setEnabled(false);
        } else {
            if (UpdateService.State.failed) {
                progressBar.setVisibility(View.GONE);
                progressText.setVisibility(View.VISIBLE);
                progressText.setText(UpdateService.State.message);
            } else {
                progressBar.setVisibility(View.GONE);
                if (progressText.getVisibility() == View.VISIBLE && !UpdateService.State.done) {
                    progressText.setVisibility(View.GONE);
                }
            }
            secondaryButton.setVisibility(View.GONE);
            primaryButton.setVisibility(View.VISIBLE);
            primaryButton.setEnabled(true);
            if (waiting) {
                statusIcon.setMode(M3.ICON_UPDATE);
                primaryButton.setText("Restart now");
            } else if (decision != null && decision.kind == Updater.Kind.AVAILABLE) {
                statusIcon.setMode(M3.ICON_UPDATE);
                primaryButton.setText("Download and install");
            } else {
                primaryButton.setText("Check for update");
            }
        }

        if (decision != null && decision.kind == Updater.Kind.FINISHING && !busy && System.currentTimeMillis() - finishingSince > 15000) {
            finishingSince = System.currentTimeMillis();
            refresh(false);
        }
        if (UpdateService.State.done && run != wasRunning) refresh(false);
        wasRunning = run;
        ui.postDelayed(this::tick, 500);
    }

    private void refresh(boolean userAsked) {
        if (busy) return;
        busy = true;
        if (userAsked) {
            statusIcon.setMode(M3.ICON_SYNC);
            headlineView.setText("Checking for update...");
            detailView.setText("");
            notesBox.setVisibility(View.GONE);
            progressBar.setVisibility(View.VISIBLE);
            progressBar.setIndeterminate(true);
        }
        new Thread(() -> {
            try {
                Updater.Info i = Updater.info(this);
                info = i;
                ui.post(this::renderDeviceMeta);
                try {
                    Feed f = Updater.fetchFeed(this, i);
                    lastFeed = f;
                    Updater.Decision d = Updater.decide(this, i, audit, f);
                    decision = d;
                    Prefs.get(this).edit()
                            .putString("last_check", d.message)
                            .putLong("last_check_time", System.currentTimeMillis())
                            .apply();
                    ui.post(() -> renderDecision(i, f, d));
                } catch (Exception e) {
                    decision = null;
                    ui.post(() -> {
                        statusIcon.setMode(M3.ICON_ERROR);
                        headlineView.setText("Couldn't check for updates");
                        detailView.setText(e.getMessage());
                        notesBox.setVisibility(View.GONE);
                        renderDeviceMeta();
                    });
                }
            } catch (Root.NoService e) {
                ui.post(() -> {
                    statusIcon.setMode(M3.ICON_ERROR);
                    headlineView.setText("Update service unavailable");
                    metaView.setText(e.getMessage());
                    detailView.setText("");
                });
            } catch (Exception e) {
                ui.post(() -> {
                    statusIcon.setMode(M3.ICON_ERROR);
                    headlineView.setText("Couldn't check for updates");
                    detailView.setText(e.getMessage());
                });
            } finally {
                busy = false;
                ui.post(this::tick);
            }
        }).start();
    }

    private void renderDeviceMeta() {
        Updater.Info i = info;
        if (i == null) return;
        String gVer = Updater.installedGoogleVersion(i);
        String gName = Feed.googleName(gVer, i.googleBuild);
        String gbosName = i.seq > 0 ? Feed.name(i.seq, Prefs.numberOf(this, i.seq)) : "USB image install";
        long checkedAt = Prefs.get(this).getLong("last_check_time", 0L);
        String checkedStr = checkedAt > 0
                ? DateUtils.getRelativeTimeSpanString(checkedAt, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()
                : "Never";

        StringBuilder meta = new StringBuilder();
        meta.append("Googlebook OS: ").append(gName);
        if (i.googleBuild > 0) meta.append(" (build ").append(i.googleBuild).append(")");
        meta.append("\nSystem version: ").append(gbosName);
        meta.append("\nLast checked for update: ").append(checkedStr);
        metaView.setText(meta.toString());

        StringBuilder warn = new StringBuilder();
        if (!i.hasKey()) warn.append("No update signing key installed. Update once with the USB stick.\n");
        if (!"ok".equals(i.hook)) warn.append("Boot hook missing. Update once from USB (option 1).\n");
        if (warn.length() > 0) {
            warningView.setText(warn.toString().trim());
            warningView.setVisibility(View.VISIBLE);
        } else {
            warningView.setVisibility(View.GONE);
        }
    }

    private void renderDecision(Updater.Info i, Feed f, Updater.Decision d) {
        renderDeviceMeta();
        if (d.kind == Updater.Kind.UP_TO_DATE) {
            statusIcon.setMode(M3.ICON_CHECKED);
            headlineView.setText("Your system is up to date");
            detailView.setText(d.message);
            notesBox.setVisibility(View.GONE);
        } else if (d.kind == Updater.Kind.AVAILABLE) {
            statusIcon.setMode(M3.ICON_UPDATE);
            headlineView.setText(d.needsSuper ? "System & OS update available" : "System update available");
            StringBuilder msg = new StringBuilder(d.message);
            if (d.needsSuper) {
                String gName = Feed.googleName(f.googleVersion, f.googleBuild);
                msg.append("\n\nIncludes Googlebook OS ").append(gName)
                   .append(" (~").append(Util.size(f.googleSuper.bytes * 2)).append(" from Google).");
            }
            detailView.setText(msg.toString());
            if (!f.notes().isEmpty()) {
                notesView.setText("• " + String.join("\n• ", f.notes()));
                notesBox.setVisibility(View.VISIBLE);
            } else {
                notesBox.setVisibility(View.GONE);
            }
        } else if (d.kind == Updater.Kind.WAITING) {
            statusIcon.setMode(M3.ICON_UPDATE);
            headlineView.setText("Restart to finish updating");
            detailView.setText("Your update is ready. Restart your laptop to finish installing; apps and data are kept.");
            notesBox.setVisibility(View.GONE);
        } else if (d.kind == Updater.Kind.FINISHING) {
            statusIcon.setMode(M3.ICON_SYNC);
            headlineView.setText("Finishing update...");
            detailView.setText(d.message);
            notesBox.setVisibility(View.GONE);
        } else {
            statusIcon.setMode(M3.ICON_SYNC);
            headlineView.setText("System status");
            detailView.setText(d.message);
            notesBox.setVisibility(View.GONE);
        }
    }

    // -------------------------------------------------------------------------------- Integrity Dialog
    private boolean auditFresh(Updater.Info i) {
        Updater.Audit a = audit;
        return a != null && i != null && a.set.equals(i.set) && System.currentTimeMillis() - a.time <= 6 * 3600 * 1000L;
    }

    private void showIntegrityDialog() {
        Updater.Info i = info;
        StringBuilder sb = new StringBuilder();
        if (i != null) {
            sb.append(i.seq > 0 ? Feed.name(i.seq, Prefs.numberOf(this, i.seq)) : "USB install");
            sb.append(" • Build ").append(i.googleBuild > 0 ? i.googleBuild : "unknown");
            if (i.freeKb >= 0) sb.append("\nSystem free space: ").append(Util.size(i.freeKb * 1024));
            if (!i.last.isEmpty()) sb.append("\nLast result: ").append(i.last);
            sb.append("\n\n");
        }
        if (audit != null) {
            String w = Updater.warning(audit);
            sb.append(Updater.describe(audit, i));
            if (w != null) sb.append("\n\n⚠ ").append(w);
        } else {
            sb.append("System files have not been audited yet. Quick check verifies scripts and modules; Full check also verifies super.img.");
        }
        new AlertDialog.Builder(this)
                .setTitle("System integrity")
                .setMessage(sb.toString())
                .setPositiveButton("Check for changes", (d, w) -> runAuditWithDialog(false))
                .setNeutralButton("Full check", (d, w) -> runAuditWithDialog(true))
                .setNegativeButton("Close", null)
                .show();
    }

    private void runAuditWithDialog(boolean deep) {
        if (busy) return;
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText(deep ? "Verifying all files including super.img..." : "Checking system files...");
        new Thread(() -> {
            String err = null;
            try {
                audit = Updater.audit(this, deep);
            } catch (Exception e) {
                err = e.getMessage();
            } finally {
                busy = false;
            }
            final String ferr = err;
            ui.post(() -> {
                progressText.setVisibility(View.GONE);
                tick();
                if (ferr != null) {
                    new AlertDialog.Builder(this).setTitle("Check failed").setMessage(ferr).setPositiveButton("OK", null).show();
                } else {
                    showIntegrityDialog();
                }
            });
        }).start();
    }

    /** Runs quick audit silently before install confirm when none is cached. */
    private void afterAudit(Runnable next) {
        if (auditFresh(info)) { next.run(); return; }
        if (busy) return;
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("Verifying system state before updating...");
        new Thread(() -> {
            try {
                audit = Updater.audit(this, false);
            } catch (Exception e) {
                audit = null;
            } finally {
                busy = false;
            }
            ui.post(() -> {
                progressText.setVisibility(View.GONE);
                tick();
                next.run();
            });
        }).start();
    }

    // -------------------------------------------------------------------------------- Feedback / Bug Report Dialog
    private void showReportDialog() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        int p = M3.dp(this, 20);
        box.setPadding(p, M3.dp(this, 10), p, 0);

        TextView desc = M3.bodySmall(this, "Includes laptop specs and recent boot logs (serial numbers, Wi-Fi names, and accounts stripped).");
        box.addView(desc);

        final EditText input = new EditText(this);
        input.setHint("Describe what went wrong and when");
        input.setMinLines(4);
        input.setMaxLines(8);
        input.setGravity(Gravity.TOP | Gravity.START);
        input.setFilters(new android.text.InputFilter[] {new android.text.InputFilter.LengthFilter(4000)});
        LinearLayout.LayoutParams ilp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        ilp.topMargin = M3.dp(this, 12);
        box.addView(input, ilp);

        new AlertDialog.Builder(this)
                .setTitle("Send feedback")
                .setView(box)
                .setPositiveButton("Generate report", (d, w) -> {
                    String txt = input.getText().toString().trim();
                    if (txt.length() < 10) {
                        new AlertDialog.Builder(this).setMessage("Please enter at least a sentence or two.").setPositiveButton("OK", null).show();
                        return;
                    }
                    generateReportAsync(txt);
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void generateReportAsync(final String text) {
        if (busy) return;
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("Collecting encrypted report...");
        new Thread(() -> {
            String msg;
            Report.Made made = null;
            try {
                Updater.Info i = Updater.info(this);
                info = i;
                made = Report.make(this, i, text, body -> ui.post(() -> progressText.setText(body)));
                msg = "Saved Download/gbOS86/" + made.fileName + " (" + Util.size(made.size) + ").";
            } catch (Exception e) {
                msg = "Report failed: " + e.getMessage();
            } finally {
                busy = false;
            }
            final String fmsg = msg;
            final Report.Made fmade = made;
            ui.post(() -> {
                progressText.setVisibility(View.GONE);
                tick();
                AlertDialog.Builder b = new AlertDialog.Builder(this).setTitle("Bug report").setMessage(fmsg);
                if (fmade != null && fmade.uri != null) {
                    b.setPositiveButton("Share", (x, y) -> startActivity(Report.shareIntent(fmade)));
                }
                if (fmade != null && fmade.issueUrl != null) {
                    b.setNeutralButton("Open GitHub issue", (x, y) -> startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(fmade.issueUrl))));
                }
                b.setNegativeButton("Close", null).show();
            });
        }).start();
    }

    // -------------------------------------------------------------------------------- Install & Reboot Actions
    private void confirmInstall() {
        final Updater.Decision d = decision;
        if (d == null || d.kind != Updater.Kind.AVAILABLE) return;
        afterAudit(() -> confirmInstallChecked(d));
    }

    private void confirmInstallChecked(final Updater.Decision d) {
        final Updater.Audit a = audit;
        String w = Updater.warning(a);
        if (w != null) {
            new AlertDialog.Builder(this)
                    .setTitle("Modified system")
                    .setMessage(w + "\n\nInstall the update anyway?")
                    .setPositiveButton("Install anyway", (x, y) -> { Prefs.setAcceptedWarning(this, Updater.warningCodes(a)); confirmDownload(d); })
                    .setNegativeButton("Cancel", null)
                    .show();
        } else {
            Prefs.setAcceptedWarning(this, null);
            confirmDownload(d);
        }
    }

    private void confirmDownload(Updater.Decision d) {
        if (d.needsSuper) { confirmGoogleDownload(d); return; }
        confirmDownloadNow(d);
    }

    private void confirmGoogleDownload(Updater.Decision d) {
        Feed f = d.feed;
        long sup = f.googleSuper.bytes, git = d.asset == null ? 0 : d.asset.size;
        android.net.ConnectivityManager cm = getSystemService(android.net.ConnectivityManager.class);
        boolean metered = cm != null && cm.isActiveNetworkMetered();
        String msg = f.title() + " brings a new Google build (" + f.googleBuild + "). It downloads Google's recovery image "
                + "from dl.google.com and rebuilds super.img locally.\n\n"
                + "• Download: " + Util.size(git) + " from GitHub + ~" + Util.size(sup * 2) + " from Google.\n"
                + "• Free space: ~" + Util.size(sup + git * 2 + (64L << 20)) + " on /data and " + Util.size(sup + (128L << 20)) + " on GBOSSYS.\n"
                + "• Keep the laptop plugged in and awake.\n"
                + (metered ? "\nWarning: this network is metered.\n" : "")
                + "\nEvery partition is verified against the signed manifest before installation.";
        new AlertDialog.Builder(this)
                .setTitle("Large download (~" + Util.size(sup * 2 + git) + ")")
                .setMessage(msg)
                .setPositiveButton(metered ? "Download anyway" : "Continue", (x, y) -> confirmDownloadNow(d))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmDownloadNow(Updater.Decision d) {
        String msg = d.message + "\n\nDownloaded now and applied at the next restart. Signature and file hashes are verified automatically, "
                + "your apps and data are kept, and failed boots roll back automatically.";
        new AlertDialog.Builder(this)
                .setTitle("Download " + d.feed.label() + "?")
                .setMessage(msg)
                .setPositiveButton("Download", (x, y) -> {
                    UpdateService.start(this, d);
                    tick();
                })
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void confirmReboot() {
        new AlertDialog.Builder(this)
                .setTitle("Restart to update?")
                .setMessage("Your laptop will restart to apply the update. Apps and data are preserved.")
                .setPositiveButton("Restart now", (x, y) -> simple("reboot"))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private void simple(String action) {
        if (busy) return;
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("Applying action...");
        new Thread(() -> {
            String r;
            try {
                Root.Result res = Root.call(this, action, null, null);
                r = (res.ok ? "" : "Failed: ") + res.body;
            } catch (Exception e) {
                r = "Failed: " + e.getMessage();
            }
            final String s = r;
            busy = false;
            ui.post(() -> {
                progressText.setText(s);
                if (!"reboot".equals(action)) refresh(false);
            });
        }).start();
    }

    // -------------------------------------------------------------------------------- Local Folder Update
    @Override
    protected void onActivityResult(int code, int result, Intent data) {
        super.onActivityResult(code, result, data);
        if (code != PICK_FOLDER || result != RESULT_OK || data == null || data.getData() == null) return;
        Uri tree = data.getData();
        String docId;
        try {
            docId = DocumentsContract.getTreeDocumentId(tree);
        } catch (Exception e) {
            showSimpleError("Cannot read folder", e.getMessage());
            return;
        }
        if (!"com.android.externalstorage.documents".equals(tree.getAuthority()) || !docId.startsWith("primary:")) {
            showSimpleError("Invalid location", "Choose a folder on internal storage (for example in Downloads).");
            return;
        }
        String rel = docId.substring("primary:".length());
        if (rel.isEmpty() || !rel.matches(Root.ALLOWED) || ("/" + rel + "/").contains("/../") || ("/" + rel + "/").contains("/./")) {
            showSimpleError("Invalid path", "Path contains unsupported characters: " + rel);
            return;
        }
        String summary;
        try {
            summary = readManifestSummary(DocumentsContract.buildDocumentUriUsingTree(tree, docId + "/manifest"));
        } catch (Exception e) {
            showSimpleError("Invalid update folder", "No manifest found in \"" + rel + "\". Choose the gbos86-update-... folder itself.");
            return;
        }
        afterAudit(() -> confirmStageLocalFolder(rel, summary));
    }

    private void showSimpleError(String title, String msg) {
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg).setPositiveButton("OK", null).show();
    }

    private void confirmStageLocalFolder(final String rel, final String summary) {
        final List<String> codes = Updater.warningCodes(audit);
        String w = Updater.warning(audit);
        new AlertDialog.Builder(this)
                .setTitle(w != null ? "Modified system" : "Install local update?")
                .setMessage((w != null ? w + "\n\n" : "") + rel + "\n" + summary
                        + "\n\nSignature and files will be verified and applied at the next restart.")
                .setPositiveButton(w != null ? "Install anyway" : "Install",
                        (x, y) -> stageFolder(rel, codes.isEmpty() ? null : String.join(",", codes)))
                .setNegativeButton("Cancel", null)
                .show();
    }

    private String readManifestSummary(Uri manifest) throws Exception {
        StringBuilder sb = new StringBuilder();
        try (InputStream in = getContentResolver().openInputStream(manifest);
             BufferedReader r = new BufferedReader(new InputStreamReader(in, StandardCharsets.US_ASCII))) {
            if (!"gbos86-system-set 1".equals(r.readLine())) throw new Exception("not a gbOS86 system set");
            for (int i = 0; i < 5; i++) {
                String l = r.readLine();
                if (l == null) break;
                if (l.startsWith("seq ")) sb.append("Update ").append(l.substring(4)).append(" • ");
                else if (l.startsWith("google_build ")) sb.append("Google build ").append(l.substring(13)).append(" • ");
                else if (l.startsWith("commit ")) sb.append("Commit ").append(l.substring(7, Math.min(l.length(), 19))).append(" • ");
                else if (l.startsWith("created ")) sb.append("Made ").append(l.substring(8));
            }
        }
        return sb.toString();
    }

    private void stageFolder(final String rel, final String accepted) {
        if (busy) return;
        busy = true;
        progressBar.setVisibility(View.VISIBLE);
        progressBar.setIndeterminate(true);
        progressText.setVisibility(View.VISIBLE);
        progressText.setText("Staging local update...");
        new Thread(() -> {
            String r;
            try {
                Root.Result res = Root.call(this, "stage", Root.extra("path", rel, "where", "shared",
                        "prune_logs", Prefs.pruneLogs(this) ? "1" : null, "accepted_warning", accepted),
                        body -> ui.post(() -> progressText.setText(body)));
                r = (res.ok ? "" : "Failed: ") + res.body;
                if (res.ok) {
                    java.util.regex.Matcher m = java.util.regex.Pattern.compile("gbos86-update-([0-9]{1,14})-[0-9a-f]+$").matcher(rel);
                    if (m.find()) Prefs.get(this).edit().putLong("staged_seq", Long.parseLong(m.group(1))).apply();
                }
            } catch (Exception e) {
                r = "Failed: " + e.getMessage();
            }
            final String s = r;
            busy = false;
            ui.post(() -> {
                progressText.setText(s);
                refresh(false);
            });
        }).start();
    }
}
