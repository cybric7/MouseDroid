package dev.mousedroid.shell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.util.Log;
import android.view.KeyEvent;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

// An on-screen controls layout, and the player's own edits to it.
// Ported from SilksongAndroid (tools/depot-to-apk/shell/ControlsLayout.java).
//
// What differs is what a control does. Silksong's buttons press keyboard keys;
// MOUSE is a first-person shooter with full controller support, so here a
// button is a button of a virtual gamepad (PadState, tools/compat/Pad.cs) and
// a stick is one of its analog sticks. The game then treats the on-screen
// controls as a controller: its own bindings, prompts and menus apply. A
// button can also be a keyboard key, for the few actions the game gives a key
// but no controller button (the weapon number keys).
//
// Two things under <external files>/controls/:
//
//   theme/            optional: an extracted GameHub .gtheme (layout.json at
//                     formatVersion 2 + assets/). Absent means the built-in
//                     layout, which has no art.
//   user.json         what the player changed in the editor: per profile, per
//                     control id a position, a size and whether it is hidden;
//                     what each button does; buttons added; one opacity; look
//                     sensitivity. The layout itself is never rewritten, so
//                     "reset" is always possible.
//
// There are two profiles, because a half-open foldable is held differently:
// "normal" (the whole screen) and "tabletop" (half folded: the game above the
// fold, the controls below it, see TabletopMode). Only where things sit
// differs between them; what a button does, the added buttons, opacity and
// look sensitivity are the same in both.
//
// Positions are fractions of the window, the centre of the control. Sizes are
// density-independent.
final class ControlsLayout
{
    static final String TAG = "MouseControls";

    /** The names are Silksong's, so user.json reads the same. */
    static final String PROFILE_NORMAL = "normal";
    static final String PROFILE_TABLETOP = "tabletop";

    /** A button's height at scale 1, in dp. Its width is this times its aspect. */
    static final float BUTTON_DP = 48f;
    /** A joystick's diameter at scale 1, in dp. */
    static final float JOYSTICK_DP = 120f;
    /** The menu arrows' diameter at scale 1, in dp. */
    static final float DPAD_DP = 128f;
    /** Degrees the view turns per dp of finger travel, unless the player changed it. */
    static final float DEFAULT_LOOK = 0.22f;

    /**
     * What a button can do. `code` is what is stored: a controller button's
     * short name, or "K" + a Windows virtual-key code for a keyboard key.
     * Names are the game's default controller bindings (DefaultInput).
     */
    static final class Action
    {
        final String code, name, menuName;
        Action(String code, String name, String menuName) { this.code = code; this.name = name; this.menuName = menuName; }
    }

    static final Action[] ACTIONS = {
        new Action("RT", "Fire", null),
        new Action("LT", "Alt fire", null),
        new Action("A", "Jump", "OK"),
        new Action("X", "Use", null),
        new Action("B", "Kick", "Back"),
        new Action("LS", "Dash", null),
        new Action("RS", "Crouch", null),
        new Action("RB", "Hook", null),
        new Action("LB", "Heli", null),
        new Action("Y", "Weapons", null),
        new Action("Up", "Power-up", null),
        new Action("Left", "Dynamite", null),
        new Action("Right", "Light", null),
        new Action("Down", "Map", null),
        new Action("Start", "Pause", "Menu"),
        new Action("Select", "Select", null),
        new Action("K49", "Weapon 1", null),
        new Action("K50", "Weapon 2", null),
        new Action("K51", "Weapon 3", null),
        new Action("K52", "Weapon 4", null),
        new Action("K53", "Weapon 5", null),
        new Action("K54", "Weapon 6", null),
        new Action("K55", "Weapon 7", null),
        new Action("K56", "Weapon 8", null),
        new Action("K57", "Weapon 9", null),
        new Action("K48", "Weapon 0", null),
    };

    static Action action(String code)
    {
        for (Action a : ACTIONS) if (a.code.equals(code)) return a;
        return null;
    }

    /** What a button's code is called: the game's action, or the key's own name. */
    static String actionName(String code)
    {
        Action a = action(code);
        if (a != null) return a.name;
        if (code != null && code.startsWith("K"))
            return KeyEvent.keyCodeToString(fromVirtualKey(parseInt(code.substring(1)))).replace("KEYCODE_", "");
        return code == null ? "" : code;
    }

    /** The gamepad button a code names (a PadState bit), or -1. */
    static int padBit(String code)
    {
        if (code == null) return -1;
        switch (code)
        {
            case "A": return PadState.SOUTH;
            case "B": return PadState.EAST;
            case "X": return PadState.WEST;
            case "Y": return PadState.NORTH;
            case "LB": return PadState.LEFT_SHOULDER;
            case "RB": return PadState.RIGHT_SHOULDER;
            case "LT": return PadState.LEFT_TRIGGER;
            case "RT": return PadState.RIGHT_TRIGGER;
            case "LS": return PadState.LEFT_STICK;
            case "RS": return PadState.RIGHT_STICK;
            case "Start": return PadState.START;
            case "Select": return PadState.SELECT;
            case "Up": return PadState.DPAD_UP;
            case "Down": return PadState.DPAD_DOWN;
            case "Left": return PadState.DPAD_LEFT;
            case "Right": return PadState.DPAD_RIGHT;
            default: return -1;
        }
    }

    static final class Icon
    {
        String path;
        float scale = 1f, alpha = 1f;
        /** GameHub's "crop" fills the control and trims the image; "fit" shows all of it. */
        boolean crop = true;
        Bitmap bitmap;
    }

    static final class Control
    {
        String id, type, label, shape;
        float x, y, scale = 1f, aspect = 1f;
        boolean hidden;
        int fill = 0x55000000, stroke = 0x80FFFFFF, pressedFill = 0x15FFFFFF,
            pressedStroke = 0xC0FFFFFF, stickFill = 0x66FFFFFF, stickPressedFill = 0x15FFFFFF;
        float strokeWidth = 1.5f, alpha = 1f, activeAlpha = 1f;
        Icon icon, activeIcon, innerIcon, outerIcon, activeInnerIcon, activeOuterIcon;
        boolean dynamic, followFinger;
        float dynamicW, dynamicH;

        /** Button: what it does (see Action), and what the layout made it do. */
        String code, defCode;
        /** Button: the gamepad bit it holds, or -1 when it presses `key` (an Android key code). */
        int pad = -1, key;
        /** Joystick: 0 the left analog stick, 1 the right, -1 four keys (up, down, left, right). */
        int stick = -1;
        int[] keys = new int[0];

        /** Where the layout put it, for "reset". */
        float defX, defY, defScale;
        boolean defHidden;
        /** Added by the player in the editor rather than by the layout. */
        boolean added;
        /** Shown only outside gameplay (the menu arrows). */
        boolean menuOnly;

        boolean isJoystick() { return "joystick".equals(type); }
        /** Four arrows in one control: the gamepad's D-pad. */
        boolean isDpad() { return "dpad".equals(type); }
        boolean rebound() { return !isJoystick() && !isDpad() && code != null && !code.equals(defCode); }

        void setCode(String newCode)
        {
            code = newCode;
            pad = padBit(newCode);
            key = pad < 0 && newCode != null && newCode.startsWith("K")
                ? fromVirtualKey(parseInt(newCode.substring(1))) : 0;
        }

        /**
         * Shown outside gameplay too. Menus are touched directly, so most of the
         * controls would only be in the way there; what touch cannot do is
         * "press any button", confirm, go back and open the pause menu.
         */
        boolean showsInMenu()
        {
            return menuOnly || "A".equals(code) || "B".equals(code) || "Start".equals(code);
        }

        String caption(boolean gameplay)
        {
            Action a = action(code);
            if (!gameplay && a != null && a.menuName != null) return a.menuName;
            if (added || rebound() || label == null) return actionName(code);
            return label;
        }
    }

    final List<Control> controls = new ArrayList<>();
    float opacity = 0.7f;
    /** Degrees per dp of finger travel. */
    float look = DEFAULT_LOOK;
    String name = "Built-in";
    boolean themed;

    final String profile;
    /** Tabletop: where the area under the fold starts, as a fraction of the controls' height. */
    private float areaTop;

    private ControlsLayout(String profile) { this.profile = profile; }

    boolean tabletop() { return PROFILE_TABLETOP.equals(profile); }

    static File dir(Context context)
    {
        File ext = context.getExternalFilesDir(null);
        return new File(ext != null ? ext : context.getFilesDir(), "controls");
    }

    static File themeDir(Context context) { return new File(dir(context), "theme"); }
    static File userFile(Context context) { return new File(dir(context), "user.json"); }

    /** The whole-screen layout, with the player's edits applied. */
    static ControlsLayout load(Context context) { return load(context, PROFILE_NORMAL, 0f); }

    /**
     * The layout for a profile, with the player's edits applied.
     *
     * @param areaTop for the tabletop profile: where the area under the fold
     *        starts, as a fraction of the controls' height. Used only to place
     *        controls the player has not positioned yet.
     */
    static ControlsLayout load(Context context, String profile, float areaTop)
    {
        ControlsLayout layout = new ControlsLayout(profile);
        layout.areaTop = clamp(areaTop, 0f, 0.9f);
        File themeDir = themeDir(context);
        File themeJson = new File(themeDir, "layout.json");
        if (themeJson.isFile())
        {
            try
            {
                layout.parse(new JSONObject(readText(themeJson)), themeDir, context);
                layout.themed = true;
            }
            catch (Exception e)
            {
                Log.e(TAG, "Imported layout is unreadable; using the built-in one", e);
                layout.controls.clear();
            }
        }
        if (!layout.themed) layout.builtIn();
        layout.addMenuArrows();
        layout.addExtras(context);
        // Half folded, the area under the fold is the controller: a wide, low
        // screen of its own, much like a phone's. The layout is laid into it
        // as it would be into that screen -- same place across, squeezed into
        // the area's height. The player can move all of it.
        if (layout.tabletop())
            for (Control c : layout.controls) c.y = layout.areaTop + c.y * (1f - layout.areaTop);
        for (Control c : layout.controls)
        {
            c.defX = c.x;
            c.defY = c.y;
            c.defScale = c.scale;
            c.defHidden = c.hidden;
        }
        layout.applyEdits(context);
        return layout;
    }

    /** Puts every control back where the layout has it. */
    void reset()
    {
        List<Control> extras = new ArrayList<>();
        for (Control c : controls) if (c.added) extras.add(c);
        controls.removeAll(extras);
        for (Control c : controls)
        {
            if (!c.isJoystick() && !c.isDpad()) c.setCode(c.defCode);
            c.x = c.defX;
            c.y = c.defY;
            c.scale = c.defScale;
            c.hidden = c.defHidden;
        }
        opacity = 0.7f;
        look = DEFAULT_LOOK;
    }

    void save(Context context)
    {
        try
        {
            File file = userFile(context);
            JSONObject root = file.isFile() ? new JSONObject(readText(file)) : new JSONObject();
            JSONObject profiles = root.optJSONObject("profiles");
            if (profiles == null) profiles = new JSONObject();
            JSONObject mine = new JSONObject();
            for (Control c : controls)
            {
                // Only what the player changed: a control left alone follows
                // the layout, including a new layout that reuses its id.
                boolean moved = Math.abs(c.x - c.defX) > 1e-4f || Math.abs(c.y - c.defY) > 1e-4f
                    || Math.abs(c.scale - c.defScale) > 1e-4f || c.hidden != c.defHidden;
                if (!moved && !c.added) continue;
                JSONObject o = new JSONObject();
                o.put("x", c.x);
                o.put("y", c.y);
                o.put("scale", c.scale);
                o.put("hidden", c.hidden);
                mine.put(c.id, o);
            }
            // This profile's positions; the other profile's edits are kept.
            profiles.put(profile, mine);
            root.put("profiles", profiles);
            JSONObject keys = new JSONObject();
            JSONArray extras = new JSONArray();
            for (Control c : controls)
            {
                if (c.added)
                {
                    JSONObject o = new JSONObject();
                    o.put("id", c.id);
                    o.put("code", c.code);
                    extras.put(o);
                }
                else if (c.rebound()) keys.put(c.id, c.code);
            }
            root.put("keys", keys);
            root.put("extras", extras);
            root.put("opacity", opacity);
            root.put("look", look);
            file.getParentFile().mkdirs();
            File tmp = new File(file.getPath() + ".part");
            try (FileOutputStream out = new FileOutputStream(tmp))
            {
                out.write(root.toString(1).getBytes(StandardCharsets.UTF_8));
            }
            if (!tmp.renameTo(file)) throw new java.io.IOException("rename to " + file);
            Log.i(TAG, "Saved the " + profile + " controls layout");
        }
        catch (Exception e)
        {
            Log.e(TAG, "Could not save the controls layout", e);
        }
    }

    /** A new button for an action, in the middle of the controls' area, selected by the editor. */
    Control addButton(String code)
    {
        Control c = new Control();
        c.id = "added-" + Long.toHexString(System.currentTimeMillis());
        initAdded(c, code);
        c.x = c.defX = 0.5f;
        c.y = c.defY = areaTop + 0.5f * (1f - areaTop);
        controls.add(c);
        return c;
    }

    private static void initAdded(Control c, String code)
    {
        c.type = "button";
        c.added = true;
        c.shape = "circle";
        c.scale = c.defScale = 1.1f;
        c.defCode = code;
        c.setCode(code);
    }

    private void addExtras(Context context)
    {
        File file = userFile(context);
        if (!file.isFile()) return;
        try
        {
            JSONArray extras = new JSONObject(readText(file)).optJSONArray("extras");
            if (extras == null) return;
            for (int i = 0; i < extras.length(); i++)
            {
                JSONObject o = extras.optJSONObject(i);
                if (o == null || !o.has("id")) continue;
                Control c = new Control();
                c.id = o.optString("id");
                initAdded(c, o.optString("code", "A"));
                // Unplaced in this profile: the middle (moved under the fold by load).
                c.x = 0.5f;
                c.y = 0.5f;
                controls.add(c);
            }
        }
        catch (Exception e)
        {
            Log.e(TAG, "Ignoring unreadable added controls", e);
        }
    }

    private void applyEdits(Context context)
    {
        File file = userFile(context);
        if (!file.isFile()) return;
        try
        {
            JSONObject root = new JSONObject(readText(file));
            opacity = clamp((float) root.optDouble("opacity", opacity), 0.1f, 1f);
            look = clamp((float) root.optDouble("look", look), 0.02f, 2f);
            JSONObject keys = root.optJSONObject("keys");
            if (keys != null)
                for (Control c : controls)
                    if (!c.isJoystick() && !c.isDpad() && !c.added && keys.has(c.id)) c.setCode(keys.optString(c.id, c.code));
            JSONObject profiles = root.optJSONObject("profiles");
            JSONObject mine = profiles != null ? profiles.optJSONObject(profile) : null;
            if (mine == null) return;
            for (Control c : controls)
            {
                JSONObject o = mine.optJSONObject(c.id);
                if (o == null) continue;
                c.x = clamp((float) o.optDouble("x", c.x), 0f, 1f);
                c.y = clamp((float) o.optDouble("y", c.y), 0f, 1f);
                c.scale = clamp((float) o.optDouble("scale", c.scale), 0.3f, 4f);
                c.hidden = o.optBoolean("hidden", c.hidden);
            }
        }
        catch (Exception e)
        {
            Log.e(TAG, "Ignoring unreadable control edits", e);
        }
    }

    // -- the built-in layout --------------------------------------------------
    //
    // A shooter's usual arrangement: a floating move stick under the left
    // thumb, fire and the movement actions around the right thumb, the rarely
    // used ones along the top. Everything else on the screen turns the view.

    private void builtIn()
    {
        Control move = new Control();
        move.id = "move";
        move.type = "joystick";
        move.stick = 0;
        move.x = 0.15f;
        move.y = 0.70f;
        move.scale = 1.2f;
        move.fill = 0x33000000;
        move.strokeWidth = 2f;
        move.dynamic = true;
        move.followFinger = true;
        move.dynamicW = 0.36f;
        move.dynamicH = 0.62f;
        controls.add(move);

        button("fire", "RT", 0.870f, 0.600f, 1.65f);
        button("altfire", "LT", 0.745f, 0.690f, 1.15f);
        button("jump", "A", 0.935f, 0.815f, 1.25f);
        button("use", "X", 0.820f, 0.850f, 1.15f);
        button("dash", "LS", 0.700f, 0.880f, 1.05f);
        button("crouch", "RS", 0.590f, 0.905f, 1.0f);
        button("kick", "B", 0.950f, 0.420f, 1.05f);
        button("hook", "RB", 0.845f, 0.370f, 1.05f);
        button("heli", "LB", 0.745f, 0.440f, 1.0f);
        button("weapons", "Y", 0.945f, 0.200f, 1.05f);
        button("powerup", "Up", 0.085f, 0.170f, 0.9f);
        button("dynamite", "Left", 0.045f, 0.290f, 0.9f);
        button("light", "Right", 0.125f, 0.290f, 0.9f);
        button("map", "Down", 0.085f, 0.410f, 0.9f);
        Control pause = button("pause", "Start", 0.60f, 0.075f, 0.62f);
        pause.aspect = 2.2f;
        pause.shape = "rect";
        // A second fire button under the left hand, for firing while the right
        // thumb is busy aiming; off until the player wants it.
        button("fire2", "RT", 0.060f, 0.560f, 1.2f).hidden = true;
    }

    /**
     * Arrows for the menus, whatever the layout: menus are touched directly,
     * but a few screens only listen to the D-pad -- the screen borders
     * (Settings, and the first-run setup) and the lockpicking minigame, which
     * the game opens as a window over play, so it counts as a menu here too.
     * In play the D-pad is the power-up / dynamite / light / map buttons.
     * Bottom left: where the move stick is in play, free in the menus.
     */
    private void addMenuArrows()
    {
        Control c = new Control();
        c.id = "menu-arrows";
        c.type = "dpad";
        c.shape = "circle";
        c.menuOnly = true;
        c.x = 0.11f;
        c.y = 0.85f;
        c.scale = 1f;
        c.fill = 0x40000000;
        controls.add(c);
    }

    private Control button(String id, String code, float x, float y, float scale)
    {
        Control c = new Control();
        c.id = id;
        c.type = "button";
        c.shape = "circle";
        c.x = x;
        c.y = y;
        c.scale = scale;
        c.defCode = code;
        c.setCode(code);
        c.label = actionName(code);
        controls.add(c);
        return c;
    }

    // -- an imported GameHub layout -------------------------------------------

    private void parse(JSONObject root, File assets, Context context)
    {
        JSONObject n = root.optJSONObject("name");
        JSONObject locales = n != null ? n.optJSONObject("locales") : null;
        if (locales != null) name = locales.optString("default", name);
        float global = (float) optObject(root, "settings").optDouble("globalScale", 1.0);

        JSONArray list = root.optJSONArray("controls");
        if (list == null) return;
        int target = Math.round(context.getResources().getDisplayMetrics().density * JOYSTICK_DP * 2f);
        for (int i = 0; i < list.length(); i++)
        {
            JSONObject o = list.optJSONObject(i);
            if (o == null) continue;
            Control c = new Control();
            c.id = o.optString("id", "control" + i);
            c.type = o.optString("type", "button");
            if (!"button".equals(c.type) && !"joystick".equals(c.type))
            {
                Log.w(TAG, "Skipping unsupported control type " + c.type);
                continue;
            }
            JSONObject pos = optObject(o, "position");
            c.x = clamp((float) pos.optDouble("x", 0.5), 0f, 1f);
            c.y = clamp((float) pos.optDouble("y", 0.5), 0f, 1f);
            c.scale = (float) pos.optDouble("scale", 1.0) * global;

            JSONObject props = optObject(o, "properties");
            c.aspect = clamp(parseFloat(props.optString("aspectRatio", "1"), 1f), 0.25f, 6f);
            c.dynamic = "true".equals(props.optString("isDynamic"));
            c.followFinger = "true".equals(props.optString("followFinger"));
            c.dynamicW = parseFloat(props.optString("dynamicRangeWidth", "0"), 0f);
            c.dynamicH = parseFloat(props.optString("dynamicRangeHeight", "0"), 0f);

            JSONObject look = optObject(o, "appearance");
            c.label = look.isNull("label") ? null : look.optString("label", null);
            c.shape = look.optString("shape", "circle");
            c.fill = color(look, "fillColor", c.fill);
            c.stroke = color(look, "strokeColor", c.stroke);
            c.pressedFill = color(look, "pressedFillColor", c.pressedFill);
            c.pressedStroke = color(look, "pressedStrokeColor", c.pressedStroke);
            c.stickFill = color(look, "stickFillColor", c.stickFill);
            c.stickPressedFill = color(look, "stickPressedFillColor", c.stickPressedFill);
            c.strokeWidth = (float) look.optDouble("strokeWidth", c.strokeWidth);
            c.alpha = (float) look.optDouble("alpha", 1.0);
            c.activeAlpha = (float) look.optDouble("activeAlpha", 1.0);
            c.icon = icon(look, "icon", assets, target);
            c.activeIcon = icon(look, "activeIcon", assets, target);
            c.innerIcon = icon(look, "innerIcon", assets, target);
            c.outerIcon = icon(look, "outerIcon", assets, target);
            c.activeInnerIcon = icon(look, "activeInnerIcon", assets, target);
            c.activeOuterIcon = icon(look, "activeOuterIcon", assets, target);

            JSONObject map = optObject(o, "mapping");
            if (c.isJoystick())
            {
                int[] vks = { virtualKey(optObject(map, "up")), virtualKey(optObject(map, "down")),
                              virtualKey(optObject(map, "left")), virtualKey(optObject(map, "right")) };
                String which = (map.optString("class") + " " + map.optString("stick") + " " + map.optString("axis"))
                    .toLowerCase(java.util.Locale.ROOT);
                // W A S D is "move" and the mouse is "look" on the PC: as analog
                // sticks they are the same actions, with every angle in between.
                if (vks[0] == 'W' && vks[1] == 'S' && vks[2] == 'A' && vks[3] == 'D') c.stick = 0;
                else if (which.contains("right") || which.contains("mouse")) c.stick = 1;
                else if (vks[0] == 0 && vks[1] == 0 && vks[2] == 0 && vks[3] == 0) c.stick = 0;
                else
                    c.keys = new int[] { fromVirtualKey(vks[0]), fromVirtualKey(vks[1]),
                                         fromVirtualKey(vks[2]), fromVirtualKey(vks[3]) };
            }
            else
            {
                c.defCode = code(map);
                if (c.defCode == null)
                {
                    Log.w(TAG, "Skipping " + c.id + ": nothing this port can press");
                    continue;
                }
                c.setCode(c.defCode);
            }
            controls.add(c);
        }
    }

    /** What a GameHub button mapping presses here, or null. */
    private static String code(JSONObject mapping)
    {
        String kind = mapping.optString("class");
        if ("keyboard".equals(kind))
        {
            int vk = mapping.optInt("keyCode", 0);
            return fromVirtualKey(vk) != 0 ? "K" + vk : null;
        }
        if ("mouse".equals(kind))
            return "right".equalsIgnoreCase(mapping.optString("button")) ? "LT" : "RT";
        if (!"gamepad".equals(kind)) return null;
        switch (mapping.optString("button").toLowerCase(java.util.Locale.ROOT))
        {
            case "a": return "A";
            case "b": return "B";
            case "x": return "X";
            case "y": return "Y";
            case "lb": case "l1": return "LB";
            case "rb": case "r1": return "RB";
            case "lt": case "l2": return "LT";
            case "rt": case "r2": return "RT";
            case "leftstickclick": case "ls": case "l3": return "LS";
            case "rightstickclick": case "rs": case "r3": return "RS";
            case "start": case "menu": case "options": return "Start";
            case "select": case "back": case "view": case "share": return "Select";
            case "dpadup": case "up": return "Up";
            case "dpaddown": case "down": return "Down";
            case "dpadleft": case "left": return "Left";
            case "dpadright": case "right": return "Right";
            default: return null;
        }
    }

    private static int virtualKey(JSONObject mapping)
    {
        return "keyboard".equals(mapping.optString("class")) ? mapping.optInt("keyCode", 0) : 0;
    }

    private static Icon icon(JSONObject look, String field, File assets, int target)
    {
        JSONObject o = look.optJSONObject(field);
        if (o == null) return null;
        String path = o.optString("iconName", null);
        if (path == null || path.isEmpty()) return null;
        File file = new File(assets, path);
        // A theme is somebody else's zip: its paths stay inside its folder.
        try
        {
            if (!file.getCanonicalPath().startsWith(assets.getCanonicalPath() + File.separator))
                return null;
        }
        catch (java.io.IOException e) { return null; }
        if (!file.isFile()) return null;
        Icon icon = new Icon();
        icon.path = path;
        icon.scale = (float) o.optDouble("scale", 1.0);
        icon.alpha = (float) o.optDouble("alpha", 1.0);
        icon.crop = !"fit".equals(o.optString("scaleMode", "crop"));
        icon.bitmap = decode(file, target);
        return icon.bitmap != null ? icon : null;
    }

    /** Decoded no larger than needed: theme icons are often 1-2 MB PNGs. */
    private static Bitmap decode(File file, int target)
    {
        BitmapFactory.Options bounds = new BitmapFactory.Options();
        bounds.inJustDecodeBounds = true;
        BitmapFactory.decodeFile(file.getPath(), bounds);
        int sample = 1;
        while (Math.max(bounds.outWidth, bounds.outHeight) / (sample * 2) >= target) sample *= 2;
        BitmapFactory.Options opts = new BitmapFactory.Options();
        opts.inSampleSize = sample;
        return BitmapFactory.decodeFile(file.getPath(), opts);
    }

    /** Windows virtual-key code to Android key code. */
    static int fromVirtualKey(int vk)
    {
        if (vk >= 'A' && vk <= 'Z') return KeyEvent.KEYCODE_A + (vk - 'A');
        if (vk >= '0' && vk <= '9') return KeyEvent.KEYCODE_0 + (vk - '0');
        if (vk >= 0x70 && vk <= 0x7B) return KeyEvent.KEYCODE_F1 + (vk - 0x70);
        switch (vk)
        {
            case 0x08: return KeyEvent.KEYCODE_DEL;
            case 0x09: return KeyEvent.KEYCODE_TAB;
            case 0x0D: return KeyEvent.KEYCODE_ENTER;
            case 0x10: case 0xA0: return KeyEvent.KEYCODE_SHIFT_LEFT;
            case 0xA1: return KeyEvent.KEYCODE_SHIFT_RIGHT;
            case 0x11: case 0xA2: return KeyEvent.KEYCODE_CTRL_LEFT;
            case 0xA3: return KeyEvent.KEYCODE_CTRL_RIGHT;
            case 0x12: case 0xA4: return KeyEvent.KEYCODE_ALT_LEFT;
            case 0x1B: return KeyEvent.KEYCODE_ESCAPE;
            case 0x20: return KeyEvent.KEYCODE_SPACE;
            case 0x25: return KeyEvent.KEYCODE_DPAD_LEFT;
            case 0x26: return KeyEvent.KEYCODE_DPAD_UP;
            case 0x27: return KeyEvent.KEYCODE_DPAD_RIGHT;
            case 0x28: return KeyEvent.KEYCODE_DPAD_DOWN;
            default: return 0;
        }
    }

    /** GameHub stores ARGB as an unsigned 32-bit number, which may not fit an int. */
    private static int color(JSONObject o, String field, int fallback)
    {
        if (!o.has(field) || o.isNull(field)) return fallback;
        return (int) o.optLong(field, fallback & 0xFFFFFFFFL);
    }

    private static JSONObject optObject(JSONObject o, String field)
    {
        JSONObject v = o != null ? o.optJSONObject(field) : null;
        return v != null ? v : new JSONObject();
    }

    private static float parseFloat(String s, float fallback)
    {
        try { return Float.parseFloat(s); }
        catch (Exception e) { return fallback; }
    }

    private static int parseInt(String s)
    {
        try { return Integer.parseInt(s); }
        catch (Exception e) { return 0; }
    }

    static float clamp(float v, float lo, float hi) { return v < lo ? lo : (v > hi ? hi : v); }

    static String readText(File file) throws java.io.IOException
    {
        try (InputStream in = new FileInputStream(file))
        {
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            byte[] buf = new byte[16384];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            return out.toString("UTF-8");
        }
    }
}
