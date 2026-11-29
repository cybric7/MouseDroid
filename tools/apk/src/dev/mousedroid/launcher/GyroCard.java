package dev.mousedroid.launcher;

import android.app.Activity;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.widget.CheckBox;
import android.widget.LinearLayout;
import android.widget.SeekBar;
import android.widget.TextView;

import dev.mousedroid.shell.GyroAim;

import java.util.Locale;

/**
 * The launcher's "Gyro aiming" card: on/off and sensitivity. Read by the game when it starts
 * (shell/GyroAim, tools/compat/Pad.cs).
 */
final class GyroCard
{
    private final Activity activity;
    private final SharedPreferences prefs;
    private Ui.Section section;
    private CheckBox on;
    private TextView sensLabel;
    private SeekBar sens;

    GyroCard(Activity activity, SharedPreferences prefs)
    {
        this.activity = activity;
        this.prefs = prefs;
    }

    LinearLayout build()
    {
        section = new Ui.Section(activity, "Gyro aiming", "gyro");
        LinearLayout card = section.body;

        on = new CheckBox(activity);
        on.setText("Aim by turning the device");
        on.setTextColor(Ui.TEXT);
        on.setButtonTintList(ColorStateList.valueOf(Ui.ACCENT));
        on.setChecked(prefs.getBoolean(GyroAim.KEY_ON, GyroAim.DEFAULT_ON));
        on.setOnCheckedChangeListener((v, checked) ->
        {
            prefs.edit().putBoolean(GyroAim.KEY_ON, checked).apply();
            refresh();
        });
        card.addView(on);
        card.addView(Ui.text(activity, "Turning or tilting the device turns the view, on top of the on-screen"
            + " look area and the controller's stick. Works while playing only, not in menus.", 14, Ui.DIM, false),
            Ui.matchWrap(activity, 4));

        sensLabel = Ui.text(activity, "", 14, Ui.TEXT, false);
        card.addView(sensLabel, Ui.matchWrap(activity, 12));
        sens = new SeekBar(activity);
        sens.setMax(GyroAim.MAX_SENS - GyroAim.MIN_SENS);
        sens.setProgressTintList(ColorStateList.valueOf(Ui.ACCENT));
        sens.setThumbTintList(ColorStateList.valueOf(Ui.ACCENT));
        sens.setProgress(GyroAim.sensTenths(prefs) - GyroAim.MIN_SENS);
        sens.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener()
        {
            @Override public void onProgressChanged(SeekBar s, int progress, boolean user)
            {
                if (user) prefs.edit().putInt(GyroAim.KEY_SENS, progress + GyroAim.MIN_SENS).apply();
                refresh();
            }
            @Override public void onStartTrackingTouch(SeekBar s) {}
            @Override public void onStopTrackingTouch(SeekBar s) {}
        });
        card.addView(sens, Ui.matchWrap(activity, 2));
        card.addView(Ui.text(activity, "1.0x turns the view as far as the device turns; higher turns it further.",
            13, Ui.DIM, false));

        card.addView(Ui.text(activity, "Changes apply the next time the game starts.", 13, Ui.DIM, false),
            Ui.matchWrap(activity, 10));
        refresh();
        return section.root;
    }

    private void refresh()
    {
        if (sensLabel == null) return;
        float x = (sens.getProgress() + GyroAim.MIN_SENS) / 10f;
        sensLabel.setText(String.format(Locale.ROOT, "Sensitivity: %.1fx", x));
        sens.setEnabled(on.isChecked());
        section.summary.setText(on.isChecked() ? String.format(Locale.ROOT, "On · %.1fx", x) : "Off");
    }
}
