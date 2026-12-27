package dev.mousedroid.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import dev.mousedroid.shell.FrameGen;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Locale;

/**
 * The launcher's "Frame generation" card: Lossless Scaling frame generation (shell/FrameGen).
 *
 * Lossless Scaling is not part of this app. The player owns it (Steam, app 993090) and either
 * lets the launcher download its Lossless.dll with their Steam sign-in (only that one file, as
 * D:\Games\Bloodborne-Android does) or chooses a copy with the system file picker. Either way the
 * file ends up in the app's private storage and is used from there. The settings take effect the
 * next time the game starts.
 */
final class FrameGenCard implements Download.Card
{
    /** Lossless Scaling on Steam. */
    private static final int LOSSLESS_APP = 993090;

    /** What the card needs from the launcher: the Steam sign-in it already has. */
    interface Host
    {
        /** The saved sign-in, or null. */
        TokenStore.Credentials credentials();
        /** Opens the sign-in screen; [then] runs on the main thread once signed in. */
        void signIn(Runnable then);
    }

    private static final int[] MULTIPLIERS = { 0, 2, 3, 4 };
    private static final String[] NAMES = { "Off", "2×", "3×", "4×" };

    private final Activity activity;
    private final SharedPreferences prefs;
    private final int requestCode;
    private final Host host;
    private final Handler main = new Handler(Looper.getMainLooper());

    private TextView dllLine, flowLabel, lastRun, hint;
    private Button choose, remove, steam;
    private final Button[] modes = new Button[MULTIPLIERS.length];
    private SeekBar flow;
    private CheckBox performance, fp16;

    /** @param requestCode the activity's request code for the file picker (see onPicked). */
    FrameGenCard(Activity activity, SharedPreferences prefs, int requestCode, Host host)
    {
        this.activity = activity;
        this.prefs = prefs;
        this.requestCode = requestCode;
        this.host = host;
    }

    private Ui.Section section;

    LinearLayout build()
    {
        section = new Ui.Section(activity, "Frame generation", "framegen");
        LinearLayout card = section.body;
        card.addView(Ui.text(activity, "Lossless Scaling shows 2 to 4 frames for every frame the game renders. It needs"
            + " Lossless.dll from your own copy of Lossless Scaling: get just that file from Steam, or copy it from a"
            + " PC and choose it.", 14, Ui.DIM, false));

        dllLine = Ui.text(activity, "", 14, Ui.TEXT, false);
        card.addView(dllLine, Ui.matchWrap(activity, 10));
        LinearLayout files = Ui.row(activity);
        steam = Ui.button(activity, "Get from Steam", false);
        steam.setOnClickListener(v -> fromSteam());
        files.addView(steam, Ui.weight(activity, 0));
        choose = Ui.button(activity, "Choose file…", false);
        choose.setOnClickListener(v -> pick());
        files.addView(choose, Ui.weight(activity, 8));
        remove = Ui.button(activity, "Remove", false);
        remove.setOnClickListener(v -> confirmRemove());
        files.addView(remove, Ui.weight(activity, 8));
        card.addView(files, Ui.matchWrap(activity, 8));

        LinearLayout row = Ui.row(activity);
        for (int i = 0; i < MULTIPLIERS.length; i++)
        {
            final int multiplier = MULTIPLIERS[i];
            modes[i] = Ui.button(activity, NAMES[i], false);
            modes[i].setOnClickListener(v ->
            {
                prefs.edit().putInt(FrameGen.KEY_MULTIPLIER, multiplier).apply();
                refresh();
            });
            row.addView(modes[i], Ui.weight(activity, i == 0 ? 0 : 8));
        }
        card.addView(row, Ui.matchWrap(activity, 14));
        hint = Ui.text(activity, "", 14, Ui.ACCENT, false);
        card.addView(hint, Ui.matchWrap(activity, 6));

        flowLabel = Ui.text(activity, "", 14, Ui.TEXT, false);
        card.addView(flowLabel, Ui.matchWrap(activity, 10));
        flow = new SeekBar(activity);
        flow.setMax(15); // 0.25 .. 1.00 in steps of 0.05
        flow.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        flow.setThumbTintList(ColorStateList.valueOf(Ui.ACCENT));
        flow.setProgress((clampFlow(prefs.getInt(FrameGen.KEY_FLOW, 75)) - 25) / 5);
        flow.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener()
        {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user)
            {
                if (user) prefs.edit().putInt(FrameGen.KEY_FLOW, 25 + progress * 5).apply();
                showFlow();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        card.addView(flow, Ui.matchWrap(activity, 2));

        performance = check("Performance mode (the lighter model, recommended)", FrameGen.KEY_PERFORMANCE);
        card.addView(performance, Ui.matchWrap(activity, 6));
        fp16 = check("Half precision, FP16 (faster, recommended)", FrameGen.KEY_FP16);
        card.addView(fp16);

        card.addView(Ui.text(activity, "Works best when the game already runs at 30 FPS or more, and adds a little"
            + " input lag. Changes apply the next time the game starts. The engine is Bloodframe, based on lsfg-vk"
            + " 1.0 by PancakeTAS (MIT).", 13, Ui.DIM, false), Ui.matchWrap(activity, 8));
        lastRun = Ui.text(activity, "", 13, Ui.DIM, false);
        card.addView(lastRun, Ui.matchWrap(activity, 6));
        refresh();
        Download.LOSSLESS.attach(this);
        return section.root;
    }

    private static int clampFlow(int percent) { return Math.max(25, Math.min(100, percent)); }

    private CheckBox check(String label, String key)
    {
        CheckBox c = new CheckBox(activity);
        c.setText(label);
        c.setTextColor(Ui.TEXT);
        c.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
        c.setChecked(prefs.getBoolean(key, true));
        c.setOnCheckedChangeListener((v, on) -> prefs.edit().putBoolean(key, on).apply());
        return c;
    }

    private void showFlow()
    {
        flowLabel.setText(String.format(Locale.ROOT, "Flow scale: %.2f (lower is faster, the motion is coarser)",
            (25 + flow.getProgress() * 5) / 100f));
    }

    /** Everything on the card from what is stored; also when the launcher comes back to the front. */
    void refresh()
    {
        if (dllLine == null) return;
        File dll = FrameGen.dll(activity);
        boolean has = FrameGen.hasDll(activity), downloading = Download.LOSSLESS.running();
        if (!downloading)
            dllLine.setText(has
                ? String.format(Locale.ROOT, "Lossless.dll: ready (%.1f MB)", dll.length() / 1048576f)
                : "Lossless.dll: not here yet");
        steam.setText(downloading ? "Cancel" : "Get from Steam");
        Ui.enable(choose, !downloading);
        Ui.enable(remove, has && !downloading);

        int multiplier = prefs.getInt(FrameGen.KEY_MULTIPLIER, 0);
        for (int i = 0; i < modes.length; i++)
        {
            boolean on = MULTIPLIERS[i] == multiplier;
            GradientDrawable bg = new GradientDrawable();
            bg.setCornerRadius(Ui.dp(activity, 10));
            bg.setColor(on ? Ui.ACCENT : 0xFF2C2C2C);
            modes[i].setBackground(bg);
            modes[i].setTextColor(on ? Ui.ACCENT_TEXT : Ui.TEXT);
        }
        boolean on = multiplier >= 2;
        hint.setText(on && !has ? "Stays off until Lossless.dll is here." : "");
        hint.setVisibility(on && !has ? TextView.VISIBLE : TextView.GONE);
        Ui.enable(flow, on);
        Ui.enable(flowLabel, on);
        Ui.enable(performance, on);
        Ui.enable(fp16, on);
        showFlow();
        String mode = "Off";
        for (int i = 0; i < MULTIPLIERS.length; i++) if (MULTIPLIERS[i] == multiplier) mode = NAMES[i];
        section.summary.setText(!on ? "Off" : has ? mode : mode + "  ·  needs Lossless.dll");

        String last = null;
        try
        {
            File status = FrameGen.statusFile(activity);
            if (status.isFile()) last = new String(Files.readAllBytes(status.toPath()), StandardCharsets.UTF_8).trim();
        }
        catch (Exception ignored) { }
        lastRun.setText(last == null || last.isEmpty() ? "" : "Last run: " + last);
        lastRun.setVisibility(last == null || last.isEmpty() ? TextView.GONE : TextView.VISIBLE);
    }

    // ── Lossless.dll from Steam ────────────────────────────────────────────────────────────

    private void fromSteam()
    {
        if (Download.LOSSLESS.running()) { Download.LOSSLESS.stop("Lossless.dll: cancelling…"); return; }
        TokenStore.Credentials c = host.credentials();
        if (c == null) { host.signIn(this::fromSteam); return; }
        final Context app = activity.getApplicationContext();
        Download.LOSSLESS.start("Lossless-steam", "Lossless.dll: connecting to Steam…", d ->
        {
            String problem = download(app, c, d);
            LauncherLog.log(problem == null ? "Lossless.dll downloaded from Steam" : "Lossless.dll: " + problem);
            return problem;
        });
    }

    @Override public void downloading(Download d)
    {
        dllLine.setText(d.text);
        refresh();
    }

    @Override public void ended(String problem, boolean stopped)
    {
        if (activity.isDestroyed()) return;
        if (problem != null && !stopped)
            new AlertDialog.Builder(activity).setTitle("Lossless.dll was not downloaded").setMessage(problem)
                .setPositiveButton("OK", null).show();
        refresh();
    }

    /** Only Lossless.dll, out of Lossless Scaling's Windows depot. Null, or what went wrong. */
    private static String download(Context app, TokenStore.Credentials c, Download d)
    {
        File dir = new File(FrameGen.dll(app).getParentFile(), "steam");
        SteamSession s = new SteamSession();
        try
        {
            s.logOn(c);
            int files = SteamDepot.download(s, LOSSLESS_APP, 0, name -> name.equalsIgnoreCase("Lossless.dll"), dir,
                new SteamDepot.Listener()
                {
                    @Override public void progress(long done, long total)
                    {
                        final int percent = total > 0 ? (int) (done * 100 / total) : 0;
                        d.show("Lossless.dll: downloading… " + percent + "%", percent * 10);
                    }
                    @Override public void status(String text) {}
                    @Override public boolean cancelled() { return d.stopped(); }
                });
            File got = new File(dir, "Lossless.dll");
            if (files == 0 || !got.isFile()) return "Lossless.dll is not among Lossless Scaling's files on Steam.";
            if (!FrameGen.isPeFile(got)) return "The downloaded file is not a Windows DLL.";
            File target = FrameGen.dll(app);
            target.delete();
            if (!got.renameTo(target)) return "Lossless.dll could not be saved.";
            return null;
        }
        catch (SteamDepot.NotOwnedException e)
        {
            return "This Steam account does not own Lossless Scaling. Buy it on Steam, or choose a Lossless.dll file.";
        }
        catch (SteamSession.SignedOutException e)
        {
            return "The Steam sign-in expired. Sign in again (Steam Cloud saves, above), then try once more.";
        }
        catch (java.util.concurrent.CancellationException e)
        {
            return "Cancelled.";
        }
        catch (Throwable t)
        {
            return LauncherLog.describe(t);
        }
        finally
        {
            s.close();
            deleteTree(dir);
        }
    }

    private static void deleteTree(File f)
    {
        File[] inside = f.listFiles();
        if (inside != null) for (File x : inside) deleteTree(x);
        f.delete();
    }

    // ── Lossless.dll from a file ───────────────────────────────────────────────────────────

    private void pick()
    {
        Intent pick = new Intent(Intent.ACTION_OPEN_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE).setType("*/*");
        try { activity.startActivityForResult(pick, requestCode); }
        catch (Exception e) { LauncherLog.log("No file picker on this device", e); }
    }

    /** The activity's onActivityResult for [requestCode]. */
    void onPicked(int result, Intent data)
    {
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return;
        final Uri source = data.getData();
        dllLine.setText("Lossless.dll: copying…");
        Thread copy = new Thread(() ->
        {
            final String problem = copy(source);
            main.post(() ->
            {
                if (activity.isDestroyed()) return;
                LauncherLog.log(problem == null ? "Lossless.dll is ready" : "Lossless.dll not saved: " + problem);
                if (problem != null)
                    new AlertDialog.Builder(activity).setTitle("That file was not used").setMessage(problem)
                        .setPositiveButton("OK", null).show();
                refresh();
            });
        }, "Lossless-dll");
        copy.setDaemon(true);
        copy.start();
    }

    /** Copies the chosen file into the app's storage when it is a Windows DLL. Null, or what is wrong with it. */
    private String copy(Uri source)
    {
        File target = FrameGen.dll(activity), part = new File(target.getPath() + ".part");
        try (InputStream in = activity.getContentResolver().openInputStream(source);
             FileOutputStream out = new FileOutputStream(part))
        {
            if (in == null) throw new IOException("The file could not be opened.");
            byte[] buffer = new byte[65536];
            long total = 0;
            int count;
            while ((count = in.read(buffer)) > 0)
            {
                total += count;
                if (total > FrameGen.MAX_DLL_BYTES) throw new IOException("The file is too large to be Lossless.dll.");
                out.write(buffer, 0, count);
            }
            out.getFD().sync();
            if (total == 0) throw new IOException("The file is empty.");
            if (!FrameGen.isPeFile(part)) throw new IOException("That is not a Windows DLL. Choose Lossless.dll from"
                + " the Lossless Scaling folder (steamapps/common/Lossless Scaling on a PC).");
            if (!part.renameTo(target)) throw new IOException("Lossless.dll could not be saved.");
            return null;
        }
        catch (Exception e)
        {
            part.delete();
            return e.getMessage() != null ? e.getMessage() : e.toString();
        }
    }

    private void confirmRemove()
    {
        new AlertDialog.Builder(activity).setTitle("Remove Lossless.dll?")
            .setMessage("The copy in this app is deleted; frame generation stays off until you choose the file again."
                + " Your own file is not touched.")
            .setPositiveButton("Remove", (d, w) ->
            {
                FrameGen.dll(activity).delete();
                LauncherLog.log("Lossless.dll removed");
                refresh();
            })
            .setNegativeButton("Cancel", null).show();
    }
}
