package dev.mousedroid.launcher;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;

import java.io.File;
import java.util.List;

/**
 * The launcher's "Sound" card: the built-in sound engine (the default) or Audiokinetic's Wwise,
 * whose libraries only the player can supply (WwiseFiles says why and what is accepted).
 */
final class WwiseCard
{
    private final Activity activity;
    private final int pickRequest, accessRequest;
    private final Handler main = new Handler(Looper.getMainLooper());
    private TextView state, detail;
    private Button choose, remove;
    private android.widget.RadioButton builtin, original;
    private volatile boolean busy;

    /** The request codes are the activity's, for the folder picker and the storage permission. */
    WwiseCard(Activity activity, int pickRequest, int accessRequest)
    {
        this.activity = activity;
        this.pickRequest = pickRequest;
        this.accessRequest = accessRequest;
    }

    Ui.Section section;

    LinearLayout build()
    {
        section = new Ui.Section(activity, "Sound", "sound");
        LinearLayout card = section.body;
        state = section.summary;
        card.addView(Ui.text(activity, "The built-in engine plays the game's own sound banks: effects, music, dialogue,"
            + " 3D positioning, reverb and the mixer's effects. Nothing to install. Only controller rumble is not"
            + " there yet.", 14, Ui.DIM, false));
        android.widget.RadioGroup choice = new android.widget.RadioGroup(activity);
        builtin = new android.widget.RadioButton(activity);
        builtin.setText("Built-in engine (recommended)");
        builtin.setTextColor(Ui.TEXT);
        builtin.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        original = new android.widget.RadioButton(activity);
        original.setText("Original Wwise " + WwiseFiles.VERSION);
        original.setTextColor(Ui.TEXT);
        original.setButtonTintList(android.content.res.ColorStateList.valueOf(Ui.ACCENT));
        choice.addView(builtin);
        choice.addView(original);
        (dev.mousedroid.shell.GameCode.wantsWwise(activity) ? original : builtin).setChecked(true);
        choice.setOnCheckedChangeListener((g, id) ->
        {
            boolean wwise = original.isChecked();
            dev.mousedroid.shell.GameCode.setWantsWwise(activity, wwise);
            LauncherLog.log("Sound engine: " + (wwise ? "original Wwise" : "built-in"));
            refresh();
        });
        card.addView(choice, Ui.matchWrap(activity, 8));
        card.addView(Ui.text(activity, "Audiokinetic's original engine is optional and only you can bring it: with a"
            + " free Audiokinetic account, get Wwise " + WwiseFiles.VERSION + " in the Audiokinetic Launcher on a PC"
            + " (Android platform, Mastering Suite plug-in, Unity integration), copy that folder onto this phone and"
            + " choose it here.", 13, Ui.DIM, false), Ui.matchWrap(activity, 10));
        detail = Ui.text(activity, "", 13, Ui.DIM, false);
        card.addView(detail, Ui.matchWrap(activity, 4));
        LinearLayout row = Ui.row(activity);
        choose = Ui.button(activity, "Choose folder…", false);
        choose.setOnClickListener(v -> onChoose());
        row.addView(choose, Ui.weight(activity, 0));
        remove = Ui.button(activity, "Remove", false);
        remove.setOnClickListener(v -> onRemove());
        row.addView(remove, Ui.weight(activity, 8));
        card.addView(row, Ui.matchWrap(activity, 10));
        refresh();
        return section.root;
    }

    void refresh()
    {
        if (state == null || busy) return;
        List<String> missing = WwiseFiles.missing(activity);
        boolean any = missing.size() < WwiseFiles.NAMES.length;
        boolean wantWwise = dev.mousedroid.shell.GameCode.wantsWwise(activity);
        if (!wantWwise)
        {
            state.setText("Built-in engine");
            detail.setText(missing.isEmpty() ? "Wwise " + WwiseFiles.VERSION + " is imported too; choose it above to use it." : "");
        }
        else if (missing.isEmpty())
        {
            state.setText("Original Wwise " + WwiseFiles.VERSION);
            detail.setText("");
        }
        else if (any)
        {
            state.setText("Wwise is incomplete: the built-in engine plays");
            detail.setText("Still missing: " + String.join(", ", missing));
        }
        else
        {
            state.setText("Wwise is not imported: the built-in engine plays");
            detail.setText("");
        }
        detail.setVisibility(detail.getText().length() == 0 ? TextView.GONE : TextView.VISIBLE);
        Ui.enable(choose, true);
        Ui.enable(remove, any);
    }

    private void onChoose()
    {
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
    }

    void onPicked(int result, Intent data)
    {
        if (result != Activity.RESULT_OK || data == null || data.getData() == null) return;
        final File folder = GameFiles.pathOf(data.getData());
        if (folder == null || !folder.isDirectory())
        {
            message("That place cannot be read", "Choose a folder on this phone's own storage.");
            return;
        }
        busy = true;
        state.setText("Looking through the folder…");
        Ui.enable(choose, false);
        Ui.enable(remove, false);
        Thread t = new Thread(() ->
        {
            WwiseFiles.Result found = null;
            String problem = null;
            try
            {
                found = WwiseFiles.importFrom(activity, folder,
                    text -> main.post(() -> { if (busy) state.setText(text); }));
            }
            catch (Throwable e) { problem = LauncherLog.describe(e); }
            final WwiseFiles.Result r = found;
            final String failed = problem;
            main.post(() ->
            {
                busy = false;
                if (activity.isDestroyed()) return;
                refresh();
                List<String> missing = WwiseFiles.missing(activity);
                if (failed != null) message("The folder could not be read", failed);
                else if (missing.isEmpty()) LauncherLog.log("Sound is ready: the Wwise libraries were found");
                else if (r.imported.isEmpty() && !r.wrongVersion.isEmpty())
                    message("That is another version of Wwise", "The game needs Wwise " + WwiseFiles.VERSION
                        + " (build 9056) exactly; the libraries in that folder are from a different version or"
                        + " build:\n\n" + String.join("\n", r.wrongVersion));
                else
                    message(r.imported.isEmpty() ? "No Wwise libraries in that folder" : "Some are still missing",
                        "Not found: " + String.join(", ", missing) + ".\n\n" + WwiseFiles.ENGINE + " and "
                            + WwiseFiles.MOTION + " are in the Unity integration (Unity.Android.tar.xz); "
                            + WwiseFiles.MASTERING + " is in the Mastering Suite plug-in's Android files.");
            });
        }, "Wwise-import");
        t.setDaemon(true);
        t.start();
    }

    private void onRemove()
    {
        new AlertDialog.Builder(activity).setTitle("Remove the Wwise libraries?")
            .setMessage("The copies in this app are deleted and the built-in sound engine plays instead. Your own files are not touched.")
            .setPositiveButton("Remove", (d, w) -> { WwiseFiles.remove(activity); LauncherLog.log("Wwise libraries removed"); refresh(); })
            .setNegativeButton("Cancel", null).show();
    }

    private void message(String title, String text)
    {
        new AlertDialog.Builder(activity).setTitle(title).setMessage(text).setPositiveButton("OK", null).show();
    }
}
