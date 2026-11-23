package dev.mousedroid.shell;

import android.app.Activity;
import android.app.AlertDialog;
import android.graphics.Color;
import android.graphics.drawable.GradientDrawable;
import android.view.Gravity;
import android.view.View;
import android.widget.FrameLayout;
import android.widget.HorizontalScrollView;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

// Editing the on-screen controls without leaving the game: a small pencil over
// the game that, held, turns the controls in place into their edit mode.
// While editing, a control is dragged to move it and pinched (or -/+) to
// resize it; nothing is pressed and the game is paused underneath.
//
// SilksongAndroid splits this between an in-game editor (move and resize) and
// a fuller one in its launcher. There is no launcher here yet, so this one
// does all of it: hide and show, what a button does, new buttons, opacity,
// look sensitivity and reset.
//
// The pencil wants a hold, not a tap, so that a thumb slipping onto it in a
// fight does not take the controls away. A tap says as much.
final class InGameControlsEditor
{
    interface Host
    {
        /** Editing started or stopped: pause or resume the game. */
        void onEditingChanged(boolean editing);
        /** Throw away unsaved changes by re-reading the saved layout. */
        void reload();
    }

    private final Activity activity;
    private final FrameLayout root;
    private final TouchControlsView controls;
    private final Host host;
    private final float density;
    private final TextView editButton;
    private HorizontalScrollView toolbarScroll;
    private TextView sizeLabel, hideButton, actionButton, opacityLabel, lookLabel;
    private boolean editing;
    private boolean toolbarAtTop = true;
    private boolean buttonWanted = true;

    InGameControlsEditor(Activity activity, FrameLayout root, TouchControlsView controls, Host host)
    {
        this.activity = activity;
        this.root = root;
        this.controls = controls;
        this.host = host;
        density = activity.getResources().getDisplayMetrics().density;

        editButton = new TextView(activity);
        editButton.setText("✎");
        editButton.setTextColor(0xCCFFFFFF);
        editButton.setTextSize(15);
        editButton.setGravity(Gravity.CENTER);
        editButton.setAlpha(0.5f);
        editButton.setContentDescription("Edit on-screen controls");
        GradientDrawable bg = new GradientDrawable();
        bg.setShape(GradientDrawable.OVAL);
        bg.setColor(0x66000000);
        bg.setStroke(Math.max(1, dp(1.5f)), 0x88FFFFFF);
        editButton.setBackground(bg);
        editButton.setOnClickListener(v ->
            Toast.makeText(activity, "Hold to edit the on-screen controls", Toast.LENGTH_SHORT).show());
        editButton.setOnLongClickListener(v -> { start(); return true; });
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(dp(32), dp(32),
            Gravity.TOP | Gravity.CENTER_HORIZONTAL);
        // Below the status bar, which stays up over the game on large screens.
        lp.topMargin = dp(36);
        root.addView(editButton, lp);

        controls.setSelectionListener(c -> updateToolbar());
    }

    boolean isEditing() { return editing; }

    /** The pencil follows the controls: away while a controller is in use. */
    void setButtonVisible(boolean visible)
    {
        buttonWanted = visible;
        if (!editing) editButton.setVisibility(visible ? View.VISIBLE : View.GONE);
    }

    void start()
    {
        if (editing || controls.getLayout() == null) return;
        editing = true;
        controls.setEditing(true);
        controls.select(null);
        editButton.setVisibility(View.GONE);
        if (toolbarScroll == null) buildToolbar();
        toolbarScroll.setVisibility(View.VISIBLE);
        updateToolbar();
        host.onEditingChanged(true);
        // Each posture has its own arrangement; say which one this is.
        Toast.makeText(activity, (controls.getLayout().tabletop() ? "Half-folded layout: d" : "D")
            + "rag a control to move it · pinch or −/+ to resize", Toast.LENGTH_SHORT).show();
    }

    /** Leaves edit mode, keeping the changes (saved) or throwing them away. */
    void finish(boolean keep)
    {
        if (!editing) return;
        editing = false;
        ControlsLayout layout = controls.getLayout();
        if (keep && layout != null) layout.save(activity);
        controls.select(null);
        controls.setEditing(false);
        if (toolbarScroll != null) toolbarScroll.setVisibility(View.GONE);
        editButton.setVisibility(buttonWanted ? View.VISIBLE : View.GONE);
        host.onEditingChanged(false);
        if (!keep) host.reload();
        else Toast.makeText(activity, "Controls saved", Toast.LENGTH_SHORT).show();
    }

    // -- toolbar -------------------------------------------------------------

    private void buildToolbar()
    {
        // Two rows: the selected control's on top, the whole layout's below.
        LinearLayout box = new LinearLayout(activity);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = dp(6);
        box.setPadding(pad, pad, pad, pad);
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xE0202228);
        bg.setCornerRadius(dp(14));
        box.setBackground(bg);
        LinearLayout toolbar = row();
        box.addView(toolbar);

        toolbar.addView(button("−", v -> resize(1f / 1.1f)));
        sizeLabel = label("size", 52);
        toolbar.addView(sizeLabel);
        toolbar.addView(button("+", v -> resize(1.1f)));
        hideButton = button("Hide", v -> toggleHidden());
        hideButton.setMinWidth(dp(70));
        toolbar.addView(hideButton);
        actionButton = button("Action", v -> pickAction());
        actionButton.setMinWidth(dp(84));
        toolbar.addView(actionButton);
        toolbar.addView(button("+ Add", v -> addButton()));
        toolbar.addView(gap());
        toolbar.addView(button("Cancel", v -> finish(false)));
        TextView done = button("Done", v -> finish(true));
        ((GradientDrawable) done.getBackground()).setColor(0xFF7A5A20);
        toolbar.addView(done);

        toolbar = row();
        ((LinearLayout.LayoutParams) toolbar.getLayoutParams()).topMargin = dp(6);
        box.addView(toolbar);
        toolbar.addView(button("◐−", v -> opacity(-0.1f)));
        opacityLabel = label("", 44);
        toolbar.addView(opacityLabel);
        toolbar.addView(button("◐+", v -> opacity(0.1f)));
        toolbar.addView(gap());
        toolbar.addView(button("−", v -> look(1f / 1.15f)));
        lookLabel = label("", 76);
        toolbar.addView(lookLabel);
        toolbar.addView(button("+", v -> look(1.15f)));
        toolbar.addView(gap());
        toolbar.addView(button("Reset", v -> new AlertDialog.Builder(activity)
            .setMessage("Put every control back where it started?")
            .setPositiveButton("Reset", (d, w) -> {
                controls.getLayout().reset();
                controls.applyLook();
                controls.select(null);
                controls.invalidate();
                updateToolbar();
            })
            .setNegativeButton(android.R.string.cancel, null)
            .show()));
        toolbar.addView(button("⇅", v -> {
            toolbarAtTop = !toolbarAtTop;
            placeToolbar();
        }));

        toolbarScroll = new HorizontalScrollView(activity);
        toolbarScroll.setHorizontalScrollBarEnabled(false);
        toolbarScroll.addView(box);
        root.addView(toolbarScroll);
        placeToolbar();
    }

    private LinearLayout row()
    {
        LinearLayout row = new LinearLayout(activity);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER_VERTICAL);
        row.setLayoutParams(new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT));
        return row;
    }

    private void placeToolbar()
    {
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            (toolbarAtTop ? Gravity.TOP : Gravity.BOTTOM) | Gravity.CENTER_HORIZONTAL);
        lp.topMargin = dp(40);
        lp.bottomMargin = dp(16);
        toolbarScroll.setLayoutParams(lp);
    }

    private ControlsLayout.Control selectedOrToast()
    {
        ControlsLayout.Control c = controls.getSelected();
        if (c == null) Toast.makeText(activity, "Tap a control first", Toast.LENGTH_SHORT).show();
        return c;
    }

    private void resize(float factor)
    {
        ControlsLayout.Control c = selectedOrToast();
        if (c == null) return;
        c.scale = ControlsLayout.clamp(c.scale * factor, 0.3f, 4f);
        controls.invalidate();
        updateToolbar();
    }

    private void toggleHidden()
    {
        ControlsLayout.Control c = selectedOrToast();
        if (c == null) return;
        if (c.added)
        {
            // A button the player added is removed outright rather than hidden.
            controls.getLayout().controls.remove(c);
            controls.select(null);
            controls.invalidate();
            return;
        }
        c.hidden = !c.hidden;
        controls.invalidate();
        updateToolbar();
    }

    /** What the selected button does: one of the game's actions. */
    private void pickAction()
    {
        ControlsLayout.Control c = selectedOrToast();
        if (c == null) return;
        if (c.isJoystick() || c.isDpad())
        {
            Toast.makeText(activity, c.isDpad() ? "The menu arrows are the D-pad; there is no action to choose"
                : "A stick has no action to choose", Toast.LENGTH_SHORT).show();
            return;
        }
        chooseAction("What should this button do?", code -> {
            c.setCode(code);
            controls.invalidate();
            updateToolbar();
        });
    }

    /** A new button, for an action the layout has no button for. */
    private void addButton()
    {
        ControlsLayout layout = controls.getLayout();
        if (layout == null) return;
        chooseAction("Add a button for", code -> {
            controls.select(layout.addButton(code));
            controls.invalidate();
            Toast.makeText(activity, "Added; drag it where you want it", Toast.LENGTH_SHORT).show();
        });
    }

    private interface OnAction { void chosen(String code); }

    private void chooseAction(String title, OnAction then)
    {
        String[] names = new String[ControlsLayout.ACTIONS.length];
        for (int i = 0; i < names.length; i++)
        {
            ControlsLayout.Action a = ControlsLayout.ACTIONS[i];
            names[i] = a.code.startsWith("K") ? a.name : a.name + "  (" + a.code + ")";
        }
        new AlertDialog.Builder(activity)
            .setTitle(title)
            .setItems(names, (d, which) -> then.chosen(ControlsLayout.ACTIONS[which].code))
            .setNegativeButton(android.R.string.cancel, null)
            .show();
    }

    private void opacity(float delta)
    {
        ControlsLayout layout = controls.getLayout();
        if (layout == null) return;
        layout.opacity = ControlsLayout.clamp(Math.round((layout.opacity + delta) * 10f) / 10f, 0.1f, 1f);
        controls.invalidate();
        updateToolbar();
    }

    private void look(float factor)
    {
        ControlsLayout layout = controls.getLayout();
        if (layout == null) return;
        layout.look = ControlsLayout.clamp(layout.look * factor, 0.02f, 2f);
        controls.applyLook();
        updateToolbar();
    }

    private void updateToolbar()
    {
        if (sizeLabel == null) return;
        ControlsLayout.Control c = controls.getSelected();
        sizeLabel.setText(c == null ? "size" : Math.round(c.scale * 100) + "%");
        hideButton.setText(c != null && c.added ? "Remove" : (c != null && c.hidden ? "Show" : "Hide"));
        actionButton.setText(c == null ? "Action" : c.isJoystick() ? "Stick"
            : c.isDpad() ? "Arrows" : ControlsLayout.actionName(c.code));
        ControlsLayout layout = controls.getLayout();
        opacityLabel.setText(layout == null ? "" : Math.round(layout.opacity * 100) + "%");
        lookLabel.setText(layout == null ? ""
            : "look " + Math.round(layout.look / ControlsLayout.DEFAULT_LOOK * 100) + "%");
    }

    private TextView button(String text, View.OnClickListener click)
    {
        TextView b = new TextView(activity);
        b.setText(text);
        b.setTextColor(Color.WHITE);
        b.setTextSize(15);
        b.setSingleLine(true);
        b.setGravity(Gravity.CENTER);
        b.setPadding(dp(14), dp(8), dp(14), dp(8));
        b.setMinWidth(dp(44));
        GradientDrawable bg = new GradientDrawable();
        bg.setColor(0xFF33363F);
        bg.setCornerRadius(dp(10));
        b.setBackground(bg);
        b.setOnClickListener(click);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
        lp.setMargins(dp(3), 0, dp(3), 0);
        b.setLayoutParams(lp);
        return b;
    }

    private TextView label(String text, int widthDp)
    {
        TextView t = new TextView(activity);
        t.setText(text);
        t.setTextColor(0xCCFFFFFF);
        t.setTextSize(14);
        t.setSingleLine(true);
        t.setGravity(Gravity.CENTER);
        t.setLayoutParams(new LinearLayout.LayoutParams(dp(widthDp), LinearLayout.LayoutParams.WRAP_CONTENT));
        return t;
    }

    private View gap()
    {
        View v = new View(activity);
        v.setLayoutParams(new LinearLayout.LayoutParams(dp(10), 1));
        return v;
    }

    private int dp(float v) { return Math.round(v * density); }
}
