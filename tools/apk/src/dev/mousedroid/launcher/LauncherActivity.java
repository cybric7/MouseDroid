package dev.mousedroid.launcher;

import android.app.Activity;
import android.app.ActivityManager;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.ProgressBar;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;

import java.io.File;
import java.text.DateFormat;
import java.util.ArrayDeque;
import java.util.Date;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * The app's front door: Play, Steam sign-in, Steam Cloud saves, and the settings the game reads
 * when it starts (half-folded mode, frame generation).
 *
 * Runs in its own process (":launcher") so it survives the game, which ends its process when the
 * player quits; the launcher then resumes and uploads what the game saved. The game activity
 * (dev.mousedroid.shell.MouseActivity) runs in the main process, on top of this one in the task.
 * Both share the same storage, so the save folder is <ext files>/Save for both.
 */
public class LauncherActivity extends Activity
{
    private static final String GAME_ACTIVITY = "dev.mousedroid.shell.MouseActivity";
    /** The "Buy me a coffee" link at the top of the launcher (Cybric's Donatello page). Empty: the link says "Coming soon". */
    private static final String BUY_ME_A_COFFEE_URL = "https://donatello.to/Cybric";
    private static final int SECTION_GAP = 10;
    private static final int REQ_LOGIN = 1, REQ_LOSSLESS_DLL = 2, REQ_GAME_FOLDER = 3, REQ_FILE_ACCESS = 4,
        REQ_WWISE_FOLDER = 5, REQ_WWISE_ACCESS = 6;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final ExecutorService worker = Executors.newSingleThreadExecutor();
    private SharedPreferences prefs;
    private TokenStore tokens;

    private Button play, signIn, sync, more;
    private TextView account, saves, status, log;
    private ProgressBar busyBar;
    private CheckBox syncBefore, uploadAfter;
    private final ArrayDeque<String> logLines = new ArrayDeque<>();
    private boolean busy, returningFromGame;
    /** The question which saves to keep, once it was asked. */
    private AlertDialog conflict;
    /** What asked for the sign-in screen, when it was not the Sign in button (run once signed in). */
    private Runnable afterSignIn;
    /** The Steam sign-in, for the cards that download with it (the game, Lossless.dll). */
    private final FrameGenCard.Host steamHost = new FrameGenCard.Host()
    {
        @Override public TokenStore.Credentials credentials() { return tokens.read(); }
        @Override public void signIn(Runnable then) { signInThen(then); }
    };
    private FrameGenCard frameGen;
    private GameCard gameFiles;
    private WwiseCard sound;
    private Ui.Section steamSection, logSection;
    private View statusRow;

    @Override protected void onCreate(Bundle b)
    {
        super.onCreate(b);
        LauncherLog.init(this);
        prefs = getSharedPreferences("launcher", MODE_PRIVATE);
        tokens = new TokenStore(this);
        returningFromGame = b != null && b.getBoolean("returning");
        getWindow().setStatusBarColor(Ui.BG);
        getWindow().setNavigationBarColor(Ui.BG);
        setContentView(build());
        LauncherLog.setListener(this::addLogLine);
    }

    @Override protected void onSaveInstanceState(Bundle out)
    {
        super.onSaveInstanceState(out);
        out.putBoolean("returning", returningFromGame);
    }

    @Override protected void onDestroy()
    {
        if (conflict != null) conflict.cancel();   // nobody can answer it any more, and a sync waits for it
        LauncherLog.setListener(null);
        worker.shutdown();
        super.onDestroy();
    }

    @Override protected void onResume()
    {
        super.onResume();
        refresh();
        if (returningFromGame)
        {
            returningFromGame = false;
            if (signedIn() && uploadAfter.isChecked()) main.postDelayed(this::afterGame, 1500);
        }
    }

    // ── layout ─────────────────────────────────────────────────────────────────────────────

    private View build()
    {
        ScrollView scroll = new ScrollView(this);
        scroll.setBackgroundColor(Ui.BG);
        scroll.setFillViewport(true);
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = Ui.dp(this, 20);
        root.setPadding(p, p, p, p);
        scroll.addView(root);

        // Support link, top right: an outlined pill in the accent colour. On a row of its own
        // above the logo, so it never covers the logo on a narrow screen.
        TextView coffee = Ui.text(this, "☕  Buy me a coffee", 14, Ui.ACCENT, true);
        coffee.setGravity(Gravity.CENTER);
        coffee.setPadding(Ui.dp(this, 14), Ui.dp(this, 8), Ui.dp(this, 16), Ui.dp(this, 8));
        GradientDrawable pill = new GradientDrawable();
        pill.setCornerRadius(Ui.dp(this, 999));
        pill.setColor(0x26E8C46A);   // the accent at 15%
        pill.setStroke(Ui.dp(this, 1.5f), Ui.ACCENT);
        coffee.setBackground(new RippleDrawable(ColorStateList.valueOf(0x55E8C46A), pill, null));
        coffee.setOnClickListener(v -> openCoffee());
        LinearLayout.LayoutParams coffeeLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        coffeeLp.gravity = Gravity.END;
        root.addView(coffee, coffeeLp);

        // The logo (res/drawable-nodpi/logo.png; the APK has no R class, so it is looked up by name).
        ImageView logo = new ImageView(this);
        int logoId = getResources().getIdentifier("logo", "drawable", getPackageName());
        if (logoId != 0) logo.setImageResource(logoId);
        logo.setAdjustViewBounds(true);
        logo.setContentDescription("MOUSE: P.I. For Hire");
        LinearLayout.LayoutParams logoLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, Ui.dp(this, 168));
        logoLp.gravity = Gravity.CENTER_HORIZONTAL;
        logoLp.topMargin = Ui.dp(this, 4);
        root.addView(logo, logoLp);

        play = Ui.button(this, "Play", true);
        play.setOnClickListener(v -> onPlay());
        root.addView(play, Ui.matchWrap(this, 20));

        LinearLayout st = Ui.row(this);
        st.setGravity(Gravity.CENTER);
        busyBar = new ProgressBar(this);
        busyBar.setVisibility(View.GONE);
        st.addView(busyBar, new LinearLayout.LayoutParams(Ui.dp(this, 20), Ui.dp(this, 20)));
        status = Ui.text(this, "", 14, Ui.ACCENT, false);
        status.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams statusLp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        statusLp.leftMargin = Ui.dp(this, 8);
        st.addView(status, statusLp);
        root.addView(st, Ui.matchWrap(this, 10));
        // The status line takes no room while there is nothing to say.
        st.setVisibility(View.GONE);
        status.addTextChangedListener(new android.text.TextWatcher()
        {
            @Override public void beforeTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void onTextChanged(CharSequence s, int a, int b, int c) {}
            @Override public void afterTextChanged(android.text.Editable s) { showStatusRow(); }
        });
        statusRow = st;

        // The player's own copy of the game: a Steam download or a folder they copied over.
        // Open until the game files are there, since nothing else works before.
        gameFiles = new GameCard(this, steamHost, REQ_GAME_FOLDER, REQ_FILE_ACCESS);
        root.addView(gameFiles.build(), Ui.matchWrap(this, 14));
        if (GameFiles.current(this) == null) gameFiles.section.setExpanded(true, false);

        // The on-phone build. Its screen is Kotlin (tools/apk/src-kt/dev/mousedroid/build),
        // compiled after this file, hence the name.
        Ui.Section build = new Ui.Section(this, "Build on this phone", null).link(() -> startActivity(
            new Intent().setClassName(getPackageName(), "dev.mousedroid.build.BuildActivity")));
        build.summary.setText("Make the game from your game files");
        root.addView(build.root, Ui.matchWrap(this, SECTION_GAP));

        // Steam account + cloud
        steamSection = new Ui.Section(this, "Steam Cloud saves", "steam");
        root.addView(steamSection.root, Ui.matchWrap(this, SECTION_GAP));
        LinearLayout steam = steamSection.body;
        account = Ui.text(this, "Sign in to keep this phone's saves in sync with your PC.", 14, Ui.DIM, false);
        steam.addView(account);
        saves = Ui.text(this, "", 14, Ui.DIM, false);
        steam.addView(saves, Ui.matchWrap(this, 2));

        LinearLayout r1 = Ui.row(this);
        signIn = Ui.button(this, "Sign in", false);
        signIn.setOnClickListener(v -> onSignInOut());
        r1.addView(signIn, Ui.weight(this, 0));
        sync = Ui.button(this, "Sync now", false);
        sync.setOnClickListener(v -> runSync(CloudSync.Mode.SYNC, null));
        r1.addView(sync, Ui.weight(this, 8));
        more = Ui.button(this, "More…", false);
        more.setOnClickListener(v -> onMore());
        r1.addView(more, Ui.weight(this, 8));
        steam.addView(r1, Ui.matchWrap(this, 12));

        syncBefore = check("Download newer cloud saves before playing", "sync_before", true);
        steam.addView(syncBefore, Ui.matchWrap(this, 8));
        uploadAfter = check("Upload saves after playing", "upload_after", true);
        steam.addView(uploadAfter);

        // The built-in sound engine, or Wwise from the player's own files (WwiseFiles).
        sound = new WwiseCard(this, REQ_WWISE_FOLDER, REQ_WWISE_ACCESS);
        root.addView(sound.build(), Ui.matchWrap(this, SECTION_GAP));

        // Render scale, FSR 1 upscaling and automatic heat control. Read by the game when it
        // starts (shell/HeatControl).
        root.addView(new RenderCard(this, prefs).build(), Ui.matchWrap(this, SECTION_GAP));

        // Lossless Scaling frame generation, on the player's own Lossless.dll. Read by the game
        // when it starts (shell/FrameGen).
        frameGen = new FrameGenCard(this, prefs, REQ_LOSSLESS_DLL, steamHost);
        root.addView(frameGen.build(), Ui.matchWrap(this, SECTION_GAP));

        // Gyro aiming. Read by the game when it starts (shell/GyroAim).
        root.addView(new GyroCard(this, prefs).build(), Ui.matchWrap(this, SECTION_GAP));

        // Foldables. Read by the game when it starts (MouseActivity).
        Ui.Section foldSection = new Ui.Section(this, "Foldables", "fold");
        root.addView(foldSection.root, Ui.matchWrap(this, SECTION_GAP));
        CheckBox tabletop = check("Half-folded mode", "tabletop", true);
        tabletop.setOnCheckedChangeListener((v, on) ->
        {
            prefs.edit().putBoolean("tabletop", on).apply();
            foldSection.summary.setText(on ? "Half-folded mode on" : "Half-folded mode off");
        });
        foldSection.summary.setText(tabletop.isChecked() ? "Half-folded mode on" : "Half-folded mode off");
        foldSection.body.addView(tabletop);
        foldSection.body.addView(Ui.text(this, "Hold the phone half open like a laptop: the game takes the half above"
            + " the fold, the on-screen controls the half below it.", 14, Ui.DIM, false), Ui.matchWrap(this, 4));

        // log
        logSection = new Ui.Section(this, "Activity", "log");
        root.addView(logSection.root, Ui.matchWrap(this, SECTION_GAP));
        logSection.summary.setText("Nothing yet");
        log = Ui.text(this, "", 12, Ui.DIM, false);
        log.setTypeface(android.graphics.Typeface.MONOSPACE);
        logSection.body.addView(log);

        return scroll;
    }

    private void showStatusRow()
    {
        if (statusRow == null) return;
        boolean any = busy || status.length() > 0;
        statusRow.setVisibility(any ? View.VISIBLE : View.GONE);
    }

    private void openCoffee()
    {
        if (BUY_ME_A_COFFEE_URL.isEmpty())
        {
            Toast.makeText(this, "Coming soon", Toast.LENGTH_SHORT).show();
            return;
        }
        try { startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(BUY_ME_A_COFFEE_URL))); }
        catch (Exception e) { LauncherLog.log("No browser to open the link", e); }
    }

    private CheckBox check(String label, String key, boolean def)
    {
        CheckBox c = new CheckBox(this);
        c.setText(label);
        c.setTextColor(Ui.TEXT);
        c.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        c.setChecked(prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean(key, on).apply());
        return c;
    }

    private void addLogLine(String line)
    {
        logLines.addLast(line);
        while (logLines.size() > 12) logLines.removeFirst();
        log.setText(String.join("\n", logLines));
        logSection.summary.setText(line);
    }

    private void refresh()
    {
        TokenStore.Credentials c = tokens.read();
        steamSection.summary.setText(c == null ? "Not signed in" : "Signed in as " + c.accountName);
        account.setVisibility(c == null ? View.VISIBLE : View.GONE);
        signIn.setText(c == null ? "Sign in" : "Sign out");
        saves.setText(describeLocalSaves());
        Ui.enable(play, !busy);
        Ui.enable(signIn, !busy);
        Ui.enable(sync, !busy && c != null);
        Ui.enable(more, !busy);
        Ui.enable(syncBefore, c != null);
        Ui.enable(uploadAfter, c != null);
        busyBar.setVisibility(busy ? View.VISIBLE : View.GONE);
        showStatusRow();
        if (frameGen != null) frameGen.refresh();   // "Last run" changes while the game plays
        if (gameFiles != null) gameFiles.refresh();
        if (sound != null) sound.refresh();
    }

    private String describeLocalSaves()
    {
        File[] fs = CloudSync.saveDir(this).listFiles((d, n) -> n.endsWith(".rsf") && !n.startsWith("."));
        int slots = 0;
        long newest = 0;
        if (fs != null)
            for (File f : fs)
            {
                if (f.getName().startsWith("save") || f.getName().startsWith("checkpoint")) slots++;
                newest = Math.max(newest, f.lastModified());
            }
        if (slots == 0) return "On this phone: no saved games yet.";
        return "On this phone: " + slots + " save slot(s), last changed "
            + DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(new Date(newest)) + ".";
    }

    private boolean signedIn() { return tokens.read() != null; }

    private void setBusy(boolean b, String msg)
    {
        busy = b;
        if (msg != null) status.setText(msg);
        refresh();
    }

    // ── actions ────────────────────────────────────────────────────────────────────────────

    private void onSignInOut()
    {
        if (tokens.read() == null)
        {
            startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN);
            return;
        }
        new AlertDialog.Builder(this)
            .setTitle("Sign out of Steam?")
            .setMessage("Saves on this phone stay. Cloud sync stops until you sign in again.")
            .setPositiveButton("Sign out", (d, w) ->
            {
                tokens.clear();
                CloudSync.Manifest.forget(this);
                LauncherLog.log("Signed out of Steam");
                status.setText("");
                refresh();
            })
            .setNegativeButton("Cancel", null).show();
    }

    @Override protected void onActivityResult(int req, int res, Intent data)
    {
        super.onActivityResult(req, res, data);
        if (req == REQ_LOSSLESS_DLL) { frameGen.onPicked(res, data); return; }
        if (req == REQ_GAME_FOLDER) { gameFiles.onPicked(res, data); return; }
        if (req == REQ_WWISE_FOLDER) { sound.onPicked(res, data); return; }
        if (req == REQ_LOGIN)
        {
            Runnable then = afterSignIn;
            afterSignIn = null;
            if (res != RESULT_OK) return;
            refresh();
            if (then != null) then.run();
            else runSync(CloudSync.Mode.SYNC, null);   // first look at the cloud right away
        }
    }

    @Override public void onRequestPermissionsResult(int req, String[] permissions, int[] results)
    {
        super.onRequestPermissionsResult(req, permissions, results);
        if (req == REQ_FILE_ACCESS) gameFiles.onAccessResult();
        if (req == REQ_WWISE_ACCESS) sound.onAccessResult();
    }

    /** The Steam sign-in screen for something other than the saves; [then] runs once signed in. */
    void signInThen(Runnable then)
    {
        afterSignIn = then;
        startActivityForResult(new Intent(this, LoginActivity.class), REQ_LOGIN);
    }

    private void onMore()
    {
        String[] items = {
            "Replace the phone's saves with Steam Cloud",
            "Replace Steam Cloud with the phone's saves",
            "Back up the phone's saves now",
        };
        new AlertDialog.Builder(this).setTitle("Saves").setItems(items, (d, which) ->
        {
            if (which == 0) confirm("Replace the phone's saves?",
                "Every save on this phone is replaced by the Steam Cloud copy. The current files are backed up first (SaveBackups).",
                () -> runSync(CloudSync.Mode.CLOUD_WINS, null));
            else if (which == 1) confirm("Replace the Steam Cloud saves?",
                "Steam Cloud gets exactly the saves on this phone; cloud saves that are not on the phone are deleted. "
                    + "Your PC downloads them the next time Steam starts the game.",
                () -> runSync(CloudSync.Mode.PHONE_WINS, null));
            else worker.execute(() ->
            {
                try
                {
                    File to = CloudSync.backup(this, "manual");
                    LauncherLog.log(to == null ? "Nothing to back up" : "Backup in Android/data/" + getPackageName() + "/files/SaveBackups/" + to.getName());
                }
                catch (Exception e) { LauncherLog.log("Backup failed", e); }
            });
        }).show();
        if (!signedIn()) LauncherLog.log("(sign in to use the cloud options)");
    }

    private void confirm(String title, String msg, Runnable yes)
    {
        if (!signedIn()) { LauncherLog.log("Sign in to Steam first"); return; }
        new AlertDialog.Builder(this).setTitle(title).setMessage(msg)
            .setPositiveButton("Replace", (d, w) -> yes.run())
            .setNegativeButton("Cancel", null).show();
    }

    private void onPlay()
    {
        if (busy) return;
        if (signedIn() && syncBefore.isChecked() && !gameRunning())
            runSync(CloudSync.Mode.SYNC, this::launchGame);
        else launchGame();
    }

    private void afterGame()
    {
        if (busy || !signedIn()) return;
        if (gameRunning())
        {
            LauncherLog.log("Game still running; saves will sync next time");
            return;
        }
        runSync(CloudSync.Mode.SYNC, null);
    }

    private void launchGame()
    {
        // Only the APK without an engine (NO_GAME=1) can lack something here: everything the
        // game runs on is then made by "Build on this phone", and starting the game before
        // that would end in a crash with no explanation.
        String missing = dev.mousedroid.shell.GameCode.missing(this);
        if (missing != null)
        {
            LauncherLog.log("Play: " + missing);
            status.setText("Build the game first.");
            new AlertDialog.Builder(this).setTitle("The game is not built yet")
                .setMessage("This app carries no game: it builds it on this phone from your own copy."
                    + " Still missing: " + missing + ".\n\n"
                    + "1. Get the game's files under \"Game files\" (from Steam, or a folder you copied over).\n"
                    + "2. Open \"Build on this phone\" and press Start.")
                .setPositiveButton("Open the build screen", (d, w) -> startActivity(
                    new Intent().setClassName(getPackageName(), "dev.mousedroid.build.BuildActivity")))
                .setNegativeButton("Not now", null).show();
            return;
        }
        try
        {
            Intent i = new Intent();
            i.setClassName(getPackageName(), GAME_ACTIVITY);
            CloudSync.beforeGame(this);
            returningFromGame = true;
            status.setText("");
            startActivity(i);
        }
        catch (Exception e)
        {
            returningFromGame = false;
            LauncherLog.log("Could not start the game", e);
        }
    }

    /** True while the game's process (the package's main process) is alive. */
    private boolean gameRunning()
    {
        ActivityManager am = (ActivityManager) getSystemService(ACTIVITY_SERVICE);
        List<ActivityManager.RunningAppProcessInfo> ps = am.getRunningAppProcesses();
        if (ps != null)
            for (ActivityManager.RunningAppProcessInfo p : ps)
                if (getPackageName().equals(p.processName)) return true;
        return false;
    }

    // ── sync ───────────────────────────────────────────────────────────────────────────────

    /**
     * Plans a sync on the worker thread, asks about conflicts on the main thread, applies, then
     * runs [then] (on the main thread) unless the user cancelled. A failed sync still runs [then]
     * so a network problem never keeps anyone from playing.
     */
    private void runSync(CloudSync.Mode mode, Runnable then)
    {
        TokenStore.Credentials c = tokens.read();
        if (c == null || busy) { if (then != null && !busy) then.run(); return; }
        setBusy(true, "Checking Steam Cloud…");
        worker.execute(() ->
        {
            SteamSession s = new SteamSession();
            try
            {
                s.logOn(c);
                SteamCloud cloud = new SteamCloud(s);
                CloudSync.Plan plan = CloudSync.plan(this, cloud, c.accountName, mode);
                if (!plan.with(CloudSync.Action.CONFLICT).isEmpty())
                {
                    Boolean cloudWins = askConflict(plan);
                    if (cloudWins == null)
                    {
                        LauncherLog.log("Sync cancelled; nothing changed");
                        endSync("Sync cancelled.", null);
                        return;
                    }
                    plan.resolve(cloudWins);
                }
                if (plan.writesPhone() && gameRunning())
                {
                    LauncherLog.log("The game is running; close it before downloading saves");
                    endSync("Close the game first, then sync.", null);
                    return;
                }
                if (plan.nothingToDo())
                {
                    endSync("Saves are in sync with Steam Cloud.", then);
                    return;
                }
                main.post(() -> status.setText("Syncing: " + plan.summary() + "…"));
                int failed = CloudSync.apply(this, cloud, c.accountName, plan);
                endSync(failed == 0 ? "Synced: " + plan.summary() + "." : failed + " file(s) failed to sync; see Activity.", then);
            }
            catch (SteamSession.SignedOutException e)
            {
                LauncherLog.log(e.getMessage());
                tokens.clear();
                endSync("Steam sign-in expired. Sign in again.", then);
            }
            catch (Throwable t)
            {
                LauncherLog.log("Sync failed", t);
                endSync("Sync failed: " + LauncherLog.describe(t), then);
            }
            finally
            {
                s.close();
            }
        });
    }

    private void endSync(String msg, Runnable then)
    {
        main.post(() ->
        {
            setBusy(false, msg);
            if (then != null) then.run();
        });
    }

    /** Blocks the worker until the user picks a side. TRUE = cloud, FALSE = phone, null = cancel. */
    private Boolean askConflict(CloudSync.Plan plan) throws InterruptedException
    {
        final Object lock = new Object();
        final Boolean[] answer = { null };
        final boolean[] answered = { false };
        StringBuilder sb = new StringBuilder("These saves changed both on this phone and in Steam Cloud since they were last synced:\n");
        DateFormat df = DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.SHORT);
        for (CloudSync.Item it : plan.with(CloudSync.Action.CONFLICT))
        {
            sb.append("\n• ").append(it.name).append("\n   phone: ")
              .append(it.localSha == null ? "deleted" : df.format(new Date(it.local.lastModified())))
              .append("   cloud: ").append(it.cloud == null ? "deleted" : df.format(new Date(it.cloud.timestamp * 1000L)));
        }
        sb.append("\n\nKeep which side? The other side's files are replaced (phone files are backed up first).");
        main.post(() ->
        {
            // The screen went away while the saves were compared: no question, and nothing changes.
            if (isFinishing() || isDestroyed()) { reply(lock, answer, answered, null); return; }
            busyBar.setVisibility(View.GONE);
            AlertDialog d = new AlertDialog.Builder(this)
                .setTitle("Save conflict")
                .setMessage(sb.toString())
                .setPositiveButton("Use Steam Cloud", (x, w) -> reply(lock, answer, answered, Boolean.TRUE))
                .setNegativeButton("Use this phone", (x, w) -> reply(lock, answer, answered, Boolean.FALSE))
                .setNeutralButton("Cancel", (x, w) -> reply(lock, answer, answered, null))
                .setOnCancelListener(x -> reply(lock, answer, answered, null))
                .create();
            d.show();
            conflict = d;
            TextView m = d.findViewById(android.R.id.message);
            if (m != null) m.setGravity(Gravity.START);
        });
        synchronized (lock)
        {
            while (!answered[0]) lock.wait();
        }
        main.post(() -> busyBar.setVisibility(View.VISIBLE));
        return answer[0];
    }

    private static void reply(Object lock, Boolean[] answer, boolean[] answered, Boolean value)
    {
        synchronized (lock)
        {
            if (answered[0]) return;
            answer[0] = value;
            answered[0] = true;
            lock.notifyAll();
        }
    }
}
