package dev.mousedroid.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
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
final class GameCard implements Download.Card
{
    private final Activity activity;
    private final FrameGenCard.Host steam;
    private final int pickRequest, accessRequest;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView state, detail;
    private Button download, choose, delete;
    private ProgressBar bar;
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

    Ui.Section section;

    LinearLayout build()
    {
        section = new Ui.Section(activity, "Game files", "game");
        LinearLayout card = section.body;
        state = section.summary;
        card.addView(Ui.text(activity, "Your own copy of MOUSE: P.I. For Hire. Download it from your Steam library"
            + " (about " + (GameFiles.ABOUT_BYTES >> 30) + " GB), or copy steamapps/common/MOUSE from a PC and"
            + " choose that folder.", 14, Ui.DIM, false));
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
        Download.GAME.attach(this);
        return section.root;
    }

    void refresh()
    {
        if (state == null || Download.GAME.running()) return;
        File chosen = GameFiles.chosen(activity);
        String chosenProblem = chosen == null ? null : GameFiles.problemWith(chosen);
        File current = GameFiles.current(activity);
        boolean partial = GameFiles.downloadStarted(activity);
        if (current != null)
        {
            boolean own = current.equals(chosen);
            String where = (own ? "In the folder you chose: " : "Downloaded from Steam: ") + shown(current);
            if (FreeSpace.notNeeded(activity, current))
            {
                // Built from these files: say that they can go, for whoever kept them to try the game first.
                state.setText("Ready" + size(current) + ", not needed to play");
                String amount = sizeCache >= 0 && current.equals(sizeOf) ? SteamDepot.megabytes(sizeCache) : null;
                File img = FreeSpace.image(activity);
                String hint = own
                    ? "The game is built and plays without this folder. Delete it with a file manager to free "
                        + (amount != null ? amount : "its space") + "."
                    : "The game is built and plays without these files. Delete frees "
                        + (amount != null ? amount : "their space")
                        + (img.isFile() ? ", and the build's " + SteamDepot.megabytes(img.length()) + " working copy of the data with them" : "")
                        + ".";
                detail.setText(where + "\n" + hint + " Keep " + (own ? "it" : "them")
                    + " to build again after an update of MOUSE or of this app.");
            }
            else
            {
                state.setText("Ready" + size(current));
                detail.setText(where);
            }
        }
        else if (chosen != null)
        {
            state.setText("The chosen folder cannot be used");
            detail.setText(shown(chosen) + "\n" + chosenProblem);
        }
        else if (partial)
        {
            state.setText("The download is not finished");
            detail.setText("Download from Steam carries on where it stopped.");
        }
        else if (FreeSpace.builtFrom(activity) != null)
        {
            state.setText("Not on this phone, not needed to play");
            detail.setText("The game is built. Get the game files again only to build again, after an update"
                + " of MOUSE or of this app.");
        }
        else
        {
            state.setText("Not on this phone yet");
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

    private static String shown(File f) { return GameFiles.shown(f); }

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
        if (Download.GAME.running()) { Download.GAME.stop("Stopping…"); return; }
        TokenStore.Credentials c = steam.credentials();
        if (c == null) { steam.signIn(this::onDownload); return; }
        final Context app = activity.getApplicationContext();
        Download.GAME.start("Game-download", "Connecting to Steam…", d ->
        {
            String problem = run(app, c, d);
            LauncherLog.log(problem == null ? "Game files downloaded from Steam" : "Game download: " + problem);
            return problem;
        });
    }

    /** The running download, also one that another screen started before this one was made. */
    @Override public void downloading(Download d)
    {
        state.setText(d.text);
        detail.setText("Keep this screen open. A download that stops carries on where it was.");
        detail.setVisibility(TextView.VISIBLE);
        bar.setProgress(d.permille);
        bar.setVisibility(ProgressBar.VISIBLE);
        download.setText("Stop");
        Ui.enable(download, true);
        Ui.enable(choose, false);
        Ui.enable(delete, false);
        activity.getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
    }

    @Override public void ended(String problem, boolean stopped)
    {
        if (activity.isDestroyed()) return;
        activity.getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        if (problem != null && !stopped)
            new AlertDialog.Builder(activity).setTitle("The download did not finish").setMessage(problem)
                .setPositiveButton("OK", null).show();
        sizeOf = null;
        refresh();
    }

    /** The whole Windows depot into the download folder. Null, or what went wrong. */
    private static String run(Context app, TokenStore.Credentials c, Download d)
    {
        File dir = GameFiles.downloadDir(app);
        SteamSession s = new SteamSession();
        try
        {
            GameFiles.unmarkDownloaded(app);
            s.logOn(c);
            final long[] shown = { 0 };
            SteamDepot.download(s, GameFiles.APP, GameFiles.DEPOT, name -> true, dir, new SteamDepot.Listener()
            {
                private volatile long startBytes = -1;
                private long startTime;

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
                    final String text = "Downloading: " + SteamDepot.megabytes(done) + " of " + SteamDepot.megabytes(total)
                        + (rate > 0 ? String.format(java.util.Locale.ROOT, "  ·  %.1f MB/s", rate / 1048576.0) : "");
                    final int permille = total > 0 ? (int) (done * 1000 / total) : 0;
                    d.show(text, permille);
                }
                // Before the first byte: what it is waiting for. Afterwards it names every file.
                @Override public void status(String text) { if (startBytes < 0) d.show(text, 0); }
                @Override public boolean cancelled() { return d.stopped(); }
            });
            String problem = GameFiles.problemWith(dir);
            if (problem != null) return "Steam's files are not the game this app expects. " + problem;
            GameFiles.markDownloaded(app);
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
        // The game is read as plain files, wherever the player put them (several GB, and by
        // native code too): the storage permission. The folder picker is only how the folder
        // is pointed at.
        if (activity.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            != android.content.pm.PackageManager.PERMISSION_GRANTED)
        {
            activity.requestPermissions(new String[] { android.Manifest.permission.READ_EXTERNAL_STORAGE,
                android.Manifest.permission.WRITE_EXTERNAL_STORAGE }, accessRequest);
            return;
        }
        try { activity.startActivityForResult(new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE), pickRequest); }
        catch (Exception e) { LauncherLog.log("No folder picker on this device", e); }
    }

    /** The answer to the permission question: on to the picker when it was yes. */
    void onAccessResult()
    {
        if (activity.checkSelfPermission(android.Manifest.permission.READ_EXTERNAL_STORAGE)
            == android.content.pm.PackageManager.PERMISSION_GRANTED) onChoose();
        else LauncherLog.log("Without the storage permission a folder cannot be read; Download from Steam needs none");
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
        // Built from the download: the game plays without it, and the build's working copy of the
        // data goes with it (FreeSpace). Otherwise only the download goes.
        final boolean built = FreeSpace.notNeeded(activity, GameFiles.downloadDir(activity));
        new AlertDialog.Builder(activity).setTitle("Delete the downloaded game files?")
            .setMessage(built
                ? "The game is built and plays without them. This frees the space the Steam download takes, and the"
                    + " build's working copy of the game's data with it. You need the game files again only to build"
                    + " again, after an update of MOUSE or of this app. Saves are not touched."
                : "Frees the space the Steam download takes on this phone. Saves are not touched.")
            .setPositiveButton("Delete", (d, w) ->
            {
                state.setText("Deleting…");
                Ui.enable(download, false);
                Ui.enable(delete, false);
                Thread t = new Thread(() ->
                {
                    if (built) FreeSpace.free(activity);
                    else GameFiles.deleteTree(GameFiles.downloadDir(activity));
                    main.post(() -> { LauncherLog.log("Downloaded game files deleted"); sizeOf = null; refresh(); });
                }, "GameFiles-delete");
                t.setDaemon(true);
                t.start();
            })
            .setNegativeButton("Cancel", null).show();
    }
}
