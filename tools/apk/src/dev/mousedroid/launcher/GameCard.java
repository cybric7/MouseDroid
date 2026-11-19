package dev.mousedroid.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.view.WindowManager;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.TextView;

import java.io.File;

/**
 * The launcher's "Game files" card: the player's own copy of the game, downloaded from their
 * Steam library or pointed at in a folder they copied from a PC (GameFiles).
 */
final class GameCard
{
    private final Activity activity;
    private final FrameGenCard.Host steam;
    private final int pickRequest, accessRequest;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView state, detail;
    private Button download, choose, delete;
    private ProgressBar bar;
    private volatile boolean downloading, cancel;
    private volatile long sizeCache = -1;
    private File sizeOf;

    /** @param steam the launcher's Steam sign-in; the request codes are the activity's for the folder picker and the permission screen. */
    GameCard(Activity activity, FrameGenCard.Host steam, int pickRequest, int accessRequest)
    {
        this.activity = activity;
        this.steam = steam;
        this.pickRequest = pickRequest;
        this.accessRequest = accessRequest;
    }

    LinearLayout build()
    {
        LinearLayout card = Ui.card(activity);
        card.addView(Ui.text(activity, "Game files", 18, Ui.TEXT, true));
        card.addView(Ui.text(activity, "This app has no game in it: it needs your own copy of MOUSE: P.I. For Hire."
            + " Download it from your Steam library (about " + (GameFiles.ABOUT_BYTES >> 30) + " GB), or copy the"
            + " game's folder from a PC (steamapps/common/MOUSE) onto this phone and choose it.", 14, Ui.DIM, false),
            Ui.matchWrap(activity, 4));
        state = Ui.text(activity, "", 14, Ui.TEXT, false);
        card.addView(state, Ui.matchWrap(activity, 10));
        bar = new ProgressBar(activity, null, android.R.attr.progressBarStyleHorizontal);
        bar.setMax(1000);
        bar.setProgressTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        bar.setVisibility(ProgressBar.GONE);
        card.addView(bar, Ui.matchWrap(activity, 6));
        detail = Ui.text(activity, "", 13, Ui.DIM, false);
        card.addView(detail, Ui.matchWrap(activity, 4));

        LinearLayout row = Ui.row(activity);
        download = Ui.button(activity, "Download from Steam", false);
        download.setOnClickListener(v -> onDownload());
        row.addView(download, Ui.weight(activity, 0));
        choose = Ui.button(activity, "Choose folder…", false);
        choose.setOnClickListener(v -> onChoose());
        row.addView(choose, Ui.weight(activity, 8));
        delete = Ui.button(activity, "Delete", false);
        delete.setOnClickListener(v -> onDelete());
        row.addView(delete, Ui.weight(activity, 8));
        card.addView(row, Ui.matchWrap(activity, 10));
        refresh();
        return card;
    }

    void refresh()
    {
        if (state == null || downloading) return;
        File chosen = GameFiles.chosen(activity);
        String chosenProblem = chosen == null ? null : GameFiles.problemWith(chosen);
        File current = GameFiles.current(activity);
        boolean partial = GameFiles.downloadStarted(activity);
        if (current != null)
        {
            boolean own = current.equals(chosen);
            state.setText("Game files: ready" + size(current));
            detail.setText((own ? "In the folder you chose: " : "Downloaded from Steam: ") + shown(current));
        }
        else if (chosen != null)
        {
            state.setText("Game files: the chosen folder cannot be used");
            detail.setText(shown(chosen) + "\n" + chosenProblem);
        }
        else if (partial)
        {
            state.setText("Game files: the download is not finished");
            detail.setText("Download from Steam carries on where it stopped.");
        }
        else
        {
            state.setText("Game files: not on this phone yet");
            detail.setText("");
        }
        detail.setVisibility(detail.getText().length() == 0 ? TextView.GONE : TextView.VISIBLE);
        bar.setVisibility(ProgressBar.GONE);
        download.setText(partial ? "Resume download" : GameFiles.downloaded(activity) ? "Check for update" : "Download from Steam");
        choose.setText(chosen != null ? "Choose another…" : "Choose folder…");
        delete.setText(chosen != null ? "Forget folder" : "Delete");
        Ui.enable(download, true);
        Ui.enable(choose, true);
        Ui.enable(delete, chosen != null || partial || GameFiles.downloaded(activity));
    }

    private static String shown(File f)
    {
        String p = f.getAbsolutePath(), root = Environment.getExternalStorageDirectory().getAbsolutePath();
        return p.startsWith(root) ? "Internal storage" + p.substring(root.length()) : p;
    }

    /** " (9.70 GB)", measured once per folder off the main thread (11,000 files). */
    private String size(File dir)
    {
        if (dir.equals(sizeOf) && sizeCache >= 0) return " (" + SteamDepot.megabytes(sizeCache) + ")";
        if (!dir.equals(sizeOf))
        {
            sizeOf = dir;
            sizeCache = -1;
            Thread t = new Thread(() ->
            {
                long n = GameFiles.sizeOf(dir);
                main.post(() -> { if (dir.equals(sizeOf)) { sizeCache = n; refresh(); } });
            }, "GameFiles-size");
            t.setDaemon(true);
            t.start();
        }
        return "";
    }

    // ── Steam ──────────────────────────────────────────────────────────────────────────────

    private void onDownload()
    {
        if (downloading) { cancel = true; state.setText("Game files: stopping…"); return; }
        TokenStore.Credentials c = steam.credentials();
        if (c == null) { steam.signIn(this::onDownload); return; }
        downloading = true;
        cancel = false;
        state.setText("Game files: connecting to Steam…");
        detail.setText("Keep this screen open. A download that stops carries on where it was.");
        detail.setVisibility(TextView.VISIBLE);
        bar.setProgress(0);
        bar.setVisibility(ProgressBar.VISIBLE);
        download.setText("Stop");
        Ui.enable(choose, false);
        Ui.enable(delete, false);
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        Thread t = new Thread(() ->
        {
            final String problem = run(c);
            main.post(() ->
            {
                downloading = false;
                if (activity.isDestroyed()) return;
                activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
                LauncherLog.log(problem == null ? "Game files downloaded from Steam" : "Game download: " + problem);
                if (problem != null && !cancel)
                    new AlertDialog.Builder(activity).setTitle("The download did not finish").setMessage(problem)
                        .setPositiveButton("OK", null).show();
                sizeOf = null;
                refresh();
            });
        }, "Game-download");
        t.setDaemon(true);
        t.start();
    }

    /** The whole Windows depot into the download folder. Null, or what went wrong. */
    private String run(TokenStore.Credentials c)
    {
        File dir = GameFiles.downloadDir(activity);
        SteamSession s = new SteamSession();
        try
        {
            GameFiles.unmarkDownloaded(activity);
            s.logOn(c);
            final long[] shown = { 0 };
            SteamDepot.download(s, GameFiles.APP, GameFiles.DEPOT, name -> true, dir, new SteamDepot.Listener()
            {
                private long startBytes = -1, startTime;

                @Override public void progress(long done, long total)
                {
                    long now = android.os.SystemClock.elapsedRealtime();
                    if (startBytes < 0) { startBytes = done; startTime = now; }
                    synchronized (shown)
                    {
                        if (now - shown[0] < 500 && done < total) return;
                        shown[0] = now;
                    }
                    final double rate = now > startTime ? (done - startBytes) * 1000.0 / (now - startTime) : 0;
                    final String text = "Game files: " + SteamDepot.megabytes(done) + " of " + SteamDepot.megabytes(total)
                        + (rate > 0 ? String.format(java.util.Locale.ROOT, "  ·  %.1f MB/s", rate / 1048576.0) : "");
                    final int permille = total > 0 ? (int) (done * 1000 / total) : 0;
                    main.post(() -> { if (downloading && !cancel) { state.setText(text); bar.setProgress(permille); } });
                }
                @Override public void status(String text) {}
                @Override public boolean cancelled() { return cancel; }
            });
            String problem = GameFiles.problemWith(dir);
            if (problem != null) return "Steam's files are not the game this app expects. " + problem;
            GameFiles.markDownloaded(activity);
            return null;
        }
        catch (SteamDepot.NotOwnedException e)
        {
            return "This Steam account does not own MOUSE: P.I. For Hire.";
        }
        catch (SteamSession.SignedOutException e)
        {
            return "The Steam sign-in expired. Sign in again (Steam Cloud saves, below), then download once more.";
        }
        catch (java.util.concurrent.CancellationException e)
        {
            return "Stopped. Download from Steam carries on where it was.";
        }
        catch (Throwable t)
        {
            return LauncherLog.describe(t) + "\n\nWhat was downloaded is kept: try again to carry on.";
        }
        finally
        {
            s.close();
        }
    }

    // ── a folder ───────────────────────────────────────────────────────────────────────────

    private void onChoose()
    {
        // The game is read as plain files, wherever the player put them: that is the "all files"
        // permission (the folder picker alone would only give slow, per-file access).
        if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager())
        {
            new AlertDialog.Builder(activity).setTitle("Allow access to the folder")
                .setMessage("To read the game from a folder you copied onto this phone, allow this app to access"
                    + " files on the next screen, then come back. The game's files are only read, never changed.")
                .setPositiveButton("Continue", (d, w) ->
                {
                    try
                    {
                        activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION,
                            Uri.parse("package:" + activity.getPackageName())), accessRequest);
                    }
                    catch (Exception e)
                    {
                        activity.startActivityForResult(new Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION), accessRequest);
                    }
                })
                .setNegativeButton("Cancel", null).show();
            return;
        }
        try { activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), pickRequest); }
        catch (Exception e) { LauncherLog.log("No folder picker on this device", e); }
    }

    /** Back from the permission screen: on to the picker when it was granted. */
    void onAccessResult()
    {
        if (Build.VERSION.SDK_INT < 30 || Environment.isExternalStorageManager()) onChoose();
    }

    void onPicked(int result, Intent data)
    {
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return;
        File dir = GameFiles.pathOf(data.getData());
        String problem = dir == null ? "That place is not a folder on this phone's storage. Copy the game onto the"
            + " phone itself (or its SD card) and choose it there." : GameFiles.problemWith(dir);
        if (problem != null)
        {
            new AlertDialog.Builder(activity).setTitle("That folder is not the game").setMessage(problem)
                .setPositiveButton("OK", null).show();
            return;
        }
        GameFiles.setChosen(activity, dir);
        LauncherLog.log("Game folder: " + shown(dir));
        sizeOf = null;
        refresh();
    }

    private void onDelete()
    {
        final File chosen = GameFiles.chosen(activity);
        if (chosen != null)
        {
            new AlertDialog.Builder(activity).setTitle("Forget the chosen folder?")
                .setMessage("The folder and the game in it stay as they are; this app just stops using it.")
                .setPositiveButton("Forget", (d, w) -> { GameFiles.setChosen(activity, null); sizeOf = null; refresh(); })
                .setNegativeButton("Cancel", null).show();
            return;
        }
        new AlertDialog.Builder(activity).setTitle("Delete the downloaded game files?")
            .setMessage("Frees the space the Steam download takes on this phone. Saves are not touched.")
            .setPositiveButton("Delete", (d, w) ->
            {
                state.setText("Game files: deleting…");
                Ui.enable(download, false);
                Ui.enable(delete, false);
                Thread t = new Thread(() ->
                {
                    GameFiles.deleteTree(GameFiles.downloadDir(activity));
                    main.post(() -> { LauncherLog.log("Downloaded game files deleted"); sizeOf = null; refresh(); });
                }, "GameFiles-delete");
                t.setDaemon(true);
                t.start();
            })
            .setNegativeButton("Cancel", null).show();
    }
}
