package dev.mousedroid.launcher;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import dev.mousedroid.shell.HeatControl;

import java.util.Locale;

/**
 * The launcher's "Render scale & heat" card: the share of the game's Resolution the game draws
 * at, FSR 1 upscaling, and automatic heat control. Read by the game when it starts
 * (shell/HeatControl, tools/compat/RenderScale.cs).
 */
final class RenderCard
{
    /** The slider's stops, %. No 95: the render pipeline draws anything within 5 % of full size at full size. */
    private static final int[] STOPS = { 50, 55, 60, 65, 70, 75, 80, 85, 90, 100 };

    private final Activity activity;
    private final SharedPreferences prefs;
    private Ui.Section section;
    private TextView scaleLabel;
    private SeekBar scale;
    private CheckBox fsr, heat;

    RenderCard(Activity activity, SharedPreferences prefs)
    {
        this.activity = activity;
        this.prefs = prefs;
    }

    LinearLayout build()
    {
        section = new Ui.Section(activity, "Render scale & heat", "render");
        LinearLayout card = section.body;
        card.addView(Ui.text(activity, "The game draws its picture at this share of its Resolution setting and"
            + " stretches it to the screen. Lower runs cooler and faster; on a tablet at a high resolution the"
            + " GPU can otherwise run at its limit (around 105 °C) the whole time.", 14, Ui.DIM, false));

        scaleLabel = Ui.text(activity, "", 14, Ui.TEXT, false);
        card.addView(scaleLabel, Ui.matchWrap(activity, 12));
        scale = new SeekBar(activity);
        scale.setMax(STOPS.length - 1);
        scale.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        scale.setThumbTintList(ColorStateList.valueOf(Ui.ACCENT));
        scale.setProgress(stopOf(HeatControl.scalePercent(prefs)));
        scale.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener()
        {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user)
            {
                if (user) prefs.edit().putInt(HeatControl.KEY_SCALE, STOPS[progress]).apply();
                refresh();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        card.addView(scale, Ui.matchWrap(activity, 2));

        fsr = check("FSR 1 upscaling (sharper edges than plain stretching)", HeatControl.KEY_FSR, HeatControl.DEFAULT_FSR);
        card.addView(fsr, Ui.matchWrap(activity, 6));
        card.addView(Ui.text(activity, "Used whenever the game draws below 100 %, including when heat control"
            + " lowers it.", 13, Ui.DIM, false));

        heat = check("Automatic heat control", HeatControl.KEY_HEAT, HeatControl.DEFAULT_HEAT);
        card.addView(heat, Ui.matchWrap(activity, 10));
        card.addView(Ui.text(activity, String.format(Locale.ROOT, "While the GPU is above %.0f °C the render scale"
            + " goes down a step at a time, and back up once it has cooled below %.0f °C. It never goes below"
            + " %d %%.", HeatControl.HOT, HeatControl.COOL, HeatControl.MIN_SCALE), 13, Ui.DIM, false));

        card.addView(Ui.text(activity, "Changes apply the next time the game starts.", 13, Ui.DIM, false),
            Ui.matchWrap(activity, 10));
        refresh();
        return section.root;
    }

    private CheckBox check(String label, String key, boolean def)
    {
        CheckBox c = new CheckBox(activity);
        c.setText(label);
        c.setTextColor(Ui.TEXT);
        c.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
        c.setChecked(prefs.getBoolean(key, def));
        c.setOnCheckedChangeListener((v, on) ->
        {
            prefs.edit().putBoolean(key, on).apply();
            refresh();
        });
        return c;
    }

    private static int stopOf(int percent)
    {
        for (int i = STOPS.length - 1; i >= 0; i--) if (percent >= STOPS[i]) return i;
        return 0;
    }

    void refresh()
    {
        if (scaleLabel == null) return;
        int p = STOPS[scale.getProgress()];
        scaleLabel.setText(String.format(Locale.ROOT, "Render scale: %d %%", p));
        boolean heatOn = heat != null && heat.isChecked();
        boolean fsrOn = fsr != null && fsr.isChecked();
        section.summary.setText(String.format(Locale.ROOT, "%d %%%s · heat control %s", p,
            fsrOn ? " · FSR" : "", heatOn ? "on" : "off"));
    }
}
