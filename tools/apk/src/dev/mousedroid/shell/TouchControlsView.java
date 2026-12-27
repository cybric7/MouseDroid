package dev.mousedroid.shell;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.util.SparseArray;
import android.view.MotionEvent;
import android.view.View;

import java.util.ArrayList;
import java.util.List;

// The on-screen controls: drawn over the game and turned into a gamepad.
// Ported from SilksongAndroid's TouchControlsView; what is new is everything a
// first-person shooter needs.
//
//   - Buttons and sticks set the state of a virtual gamepad (PadState). The
//     move stick is analog.
//   - While the game is being played (it has the cursor locked), a finger on
//     empty screen turns the view, and so does a finger that went down on a
//     button and then slides -- firing and aiming with the same thumb.
//   - In menus the game's own touch handling is what the player wants, so a
//     touch on empty screen is not taken (the view returns false and the game
//     gets it), and only the few buttons a menu has a use for are shown.
//
// Half folded (TabletopMode) the game is only the part of the window above the
// fold, and the part below it is the controller: the layout's "tabletop"
// profile sits there, a floating stick's range stays there, and in a menu a
// touch there that hits no button goes nowhere (the game's picture is not
// under it).
//
// Outside gameplay a D-pad ("menu arrows") is shown as well, for the screens
// that only listen to it: the screen borders and the lockpicking minigame. A
// finger on it presses the arrow it is over and can slide to another one;
// holding it holds the arrow.
//
// The same view is the editor. In edit mode nothing is pressed: a touch picks
// a control up and moves it, a second finger pinches it bigger or smaller.
final class TouchControlsView extends View
{
    interface KeySink { void onKey(int keyCode, boolean down); }
    interface SelectionListener { void onSelectionChanged(ControlsLayout.Control selected); }

    private ControlsLayout layout;
    private KeySink sink;
    private SelectionListener selectionListener;
    private boolean editing;
    private boolean gameplay;
    private final float density;
    // Half folded: where the game ends and the area under the fold starts, in
    // the window's coordinates; -1 when the game has the whole window.
    private int gameBottomInWindow = -1, areaTopInWindow = -1;
    private final int[] at = new int[2];

    private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint text = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Paint bitmapPaint = new Paint(Paint.ANTI_ALIAS_FLAG | Paint.FILTER_BITMAP_FLAG);
    private final Paint guide = new Paint(Paint.ANTI_ALIAS_FLAG);
    private final Path path = new Path();
    private final RectF rect = new RectF();

    // -- play state ----------------------------------------------------------

    private static final class Stick
    {
        float cx, cy;            // where the stick's base is now
        float dx, dy;            // knob offset, as a fraction of the radius
        boolean[] held = new boolean[4];
        int pointer = -1;
    }

    /** A finger that turns the view: where it was, and whether it has started to. */
    private static final class Look
    {
        float x, y, startX, startY;
        float nowX, nowY;   // where the finger is, whether or not it has turned anything
        boolean live;
    }

    private final SparseArray<ControlsLayout.Control> owner = new SparseArray<>();
    private final SparseArray<Look> looks = new SparseArray<>();
    private final List<ControlsLayout.Control> pressed = new ArrayList<>();
    private final java.util.IdentityHashMap<ControlsLayout.Control, Stick> sticks =
        new java.util.IdentityHashMap<>();
    /** The arrow each D-pad holds down: a PadState D-pad bit (0 up, 1 down, 2 left, 3 right). */
    private final java.util.IdentityHashMap<ControlsLayout.Control, Integer> arrows =
        new java.util.IdentityHashMap<>();

    // The weapon wheel. Holding the Weapons button (gamepad Y) for a quarter of a second
    // opens it, letting go picks the weapon highlighted and closes it -- and while it is
    // open the game shows the cursor, which is how this view tells a menu. So a Weapons
    // button held when a menu opens is kept held (everything else is let go, as for any
    // menu), and one finger picks a slot as the left stick would: the finger holding the
    // button, sliding from where it was when the wheel opened, or a second finger dragged
    // anywhere. The wheel keeps its highlight when the stick returns to the middle.
    private int aimPointer = -1;
    private float aimX, aimY;
    private static final float AIM_DP = 40f;   // finger travel for a full stick push

    // The game says whether it is being played or showing a menu; asked a few
    // times a second, which is as fast as a menu opens.
    private final Runnable modePoll = new Runnable()
    {
        @Override public void run()
        {
            boolean now = PadState.gameplay();
            if (now != gameplay)
            {
                gameplay = now;
                if (!editing)
                {
                    if (now) releaseAll();
                    else releaseForMenu();
                }
                invalidate();
                syncStickViews();
            }
            postDelayed(this, 100);
        }
    };

    // Redraws while playing go no faster than the game's own frames. The controls are
    // a window of their own over the game's surface; redrawn on every touch event they
    // ran at the screen's 120 Hz while a thumb was on the stick, over a game limited to,
    // say, 40 (and the phone's FPS overlay, which counts every frame, showed the mix).
    // So a change only marks the view, and it is drawn on the first screen refresh
    // after the game has finished a new frame (PadState.gameFrame) -- or after
    // MAX_WAIT_NS when the game shows nothing new (loading), so feedback never stalls.
    //
    // And while playing each stick is drawn by a small view of its own over this one
    // (StickView): a moving knob repaints a stick-sized patch, not this whole-screen view.
    // Repainting the full window at every game frame on a busy GPU delayed the game's own
    // frames: walking at a 40 fps limit, 35-44 % of them were shown on time against
    // 82-93 % without the repaint (measured 2026-11-23).
    private static final long MAX_WAIT_NS = 100_000_000L;
    private boolean redrawWanted, redrawPosted, mainWanted;
    private final java.util.Set<ControlsLayout.Control> sticksWanted =
        java.util.Collections.newSetFromMap(new java.util.IdentityHashMap<>());
    private int drawnFrame;
    private long wantedSince;
    private final android.view.Choreographer.FrameCallback redraw = new android.view.Choreographer.FrameCallback()
    {
        @Override public void doFrame(long now)
        {
            redrawPosted = false;
            if (!redrawWanted) return;
            int frame = PadState.gameFrame();
            if (frame == 0 || frame != drawnFrame || now - wantedSince > MAX_WAIT_NS)
            {
                drawnFrame = frame;
                redrawWanted = false;
                if (mainWanted) invalidate();
                for (ControlsLayout.Control c : sticksWanted)
                {
                    StickView v = stickViews.get(c);
                    if (v != null) v.place();
                    else invalidate();
                }
                mainWanted = false;
                sticksWanted.clear();
                return;
            }
            redrawPosted = true;
            android.view.Choreographer.getInstance().postFrameCallback(this);
        }
    };

    /** Asks for a redraw of this view, paced to the game's frames (see above). */
    private void requestRedraw() { request(null); }

    /** Asks for a redraw of one stick, paced to the game's frames (see above). */
    private void requestStick(ControlsLayout.Control c) { request(c); }

    private void request(ControlsLayout.Control stick)
    {
        if (editing) { invalidate(); return; }
        if (stick != null && stickViews.containsKey(stick)) sticksWanted.add(stick);
        else mainWanted = true;
        if (!redrawWanted)
        {
            redrawWanted = true;
            wantedSince = System.nanoTime();
        }
        if (!redrawPosted)
        {
            redrawPosted = true;
            android.view.Choreographer.getInstance().postFrameCallback(redraw);
        }
    }

    // -- the sticks' own views -----------------------------------------------

    private final java.util.IdentityHashMap<ControlsLayout.Control, StickView> stickViews =
        new java.util.IdentityHashMap<>();

    /** One stick, drawn by drawStick in a view the size of the stick and its knob's reach. */
    private final class StickView extends View
    {
        final ControlsLayout.Control c;

        StickView(ControlsLayout.Control c)
        {
            super(TouchControlsView.this.getContext());
            this.c = c;
            setWillNotDraw(false);
            setFocusable(false);
            // Not clickable: touches go on to the controls view underneath, which handles them.
        }

        /** Where the stick is now (its base follows a floating thumb), and a repaint. */
        void place()
        {
            Stick s = sticks.get(c);
            boolean active = s != null && s.pointer >= 0;
            float x = active ? s.cx : cx(c), y = active ? s.cy : cy(c);
            int half = (int) Math.ceil(reach(c));
            android.view.ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp != null && lp.width != 2 * half)
            {
                lp.width = lp.height = 2 * half;
                setLayoutParams(lp);
            }
            setTranslationX(x - half);
            setTranslationY(y - half);
            invalidate();
        }

        @Override protected void onDraw(Canvas canvas)
        {
            if (layout == null) return;
            canvas.translate(-getTranslationX(), -getTranslationY());
            drawStick(canvas, c, layout.opacity * (c.hidden ? 0.3f : 1f));
        }
    }

    /** Half the size of a stick's view: its radius, the knob's at the rim, and the outline. */
    private float reach(ControlsLayout.Control c)
    {
        float r = width(c) / 2f;
        ControlsLayout.Icon inner = c.activeInnerIcon != null ? c.activeInnerIcon : c.innerIcon;
        float knob = Math.max(0.42f, inner != null ? inner.scale : 0f);
        if (c.innerIcon != null) knob = Math.max(knob, c.innerIcon.scale);
        return r * (1f + knob) + Math.max(1f, c.strokeWidth) * density + 2f;
    }

    /**
     * The sticks' views, one per stick of the layout, next to this view in its parent: shown
     * while playing (in the editor this view draws the sticks itself) and where the sticks are.
     */
    private void syncStickViews()
    {
        android.view.ViewParent p = getParent();
        if (!(p instanceof android.view.ViewGroup) || layout == null) return;
        android.view.ViewGroup parent = (android.view.ViewGroup) p;
        for (java.util.Iterator<java.util.Map.Entry<ControlsLayout.Control, StickView>> it = stickViews.entrySet().iterator(); it.hasNext(); )
        {
            java.util.Map.Entry<ControlsLayout.Control, StickView> e = it.next();
            if (!layout.controls.contains(e.getKey()) || e.getValue().getParent() != parent)
            {
                if (e.getValue().getParent() instanceof android.view.ViewGroup)
                    ((android.view.ViewGroup) e.getValue().getParent()).removeView(e.getValue());
                it.remove();
            }
        }
        for (ControlsLayout.Control c : layout.controls)
        {
            if (!c.isJoystick()) continue;
            StickView v = stickViews.get(c);
            if (v == null)
            {
                v = new StickView(c);
                stickViews.put(c, v);
                parent.addView(v, parent.indexOfChild(this) + 1, new android.widget.FrameLayout.LayoutParams(1, 1));
            }
            // Hidden with this view too (a physical controller in use, MouseActivity.noticePad):
            // the stick views are its siblings, so they do not go with it by themselves.
            boolean show = !editing && getVisibility() == VISIBLE && shown(c) && getWidth() > 0;
            v.setVisibility(show ? VISIBLE : GONE);
            if (show) v.place();
        }
    }

    @Override public void setVisibility(int visibility)
    {
        super.setVisibility(visibility);
        syncStickViews();
    }

    @Override protected void onSizeChanged(int w, int h, int oldw, int oldh)
    {
        super.onSizeChanged(w, h, oldw, oldh);
        post(this::syncStickViews);
    }

    // -- edit state ----------------------------------------------------------

    private ControlsLayout.Control selected;
    private int dragPointer = -1;
    private float grabX, grabY;
    private float pinchStart, pinchScale;

    TouchControlsView(Context context)
    {
        super(context);
        density = context.getResources().getDisplayMetrics().density;
        text.setColor(0xFFFFFFFF);
        text.setTextAlign(Paint.Align.CENTER);
        text.setFakeBoldText(true);
        text.setShadowLayer(2f * density, 0f, 0f, 0xC0000000);
        guide.setStyle(Paint.Style.STROKE);
        guide.setColor(0x88FFFFFF);
        guide.setStrokeWidth(2f * density);
        guide.setPathEffect(new android.graphics.DashPathEffect(new float[] { 12f * density, 8f * density }, 0));
        setWillNotDraw(false);
    }

    void setLayout(ControlsLayout layout)
    {
        releaseAll();
        this.layout = layout;
        sticks.clear();
        selected = null;
        if (selectionListener != null) selectionListener.onSelectionChanged(null);
        applyLook();
        invalidate();
        syncStickViews();
    }

    /** Tells the game how far the view turns per pixel of finger travel. */
    void applyLook()
    {
        if (layout != null) PadState.sensitivity(layout.look / density);
    }

    /** Half folded: the split, in window pixels. Negative: the game has the whole window. */
    void setFold(int gameBottom, int areaTop)
    {
        gameBottomInWindow = gameBottom;
        areaTopInWindow = areaTop;
        invalidate();
    }

    /** Where the game's picture ends, in this view's coordinates; 0 when it fills the window. */
    private float gameBottom()
    {
        if (gameBottomInWindow < 0) return 0f;
        getLocationInWindow(at);
        return Math.max(0f, Math.min(getHeight(), gameBottomInWindow - at[1]));
    }

    /** Where the area under the fold starts, in this view's coordinates; 0 when there is none. */
    private float areaTop()
    {
        if (areaTopInWindow < 0) return 0f;
        getLocationInWindow(at);
        return Math.max(0f, Math.min(getHeight(), areaTopInWindow - at[1]));
    }

    ControlsLayout getLayout() { return layout; }
    void setKeySink(KeySink sink) { this.sink = sink; }
    void setSelectionListener(SelectionListener l) { selectionListener = l; }
    void setEditing(boolean editing) { releaseAll(); this.editing = editing; invalidate(); syncStickViews(); }
    ControlsLayout.Control getSelected() { return selected; }

    /** Lets go of everything this view is holding down. */
    void releaseAll()
    {
        for (ControlsLayout.Control c : new ArrayList<>(pressed)) release(c);
        for (ControlsLayout.Control c : new ArrayList<>(sticks.keySet())) endStick(c);
        for (ControlsLayout.Control c : new ArrayList<>(arrows.keySet())) setArrow(c, -1);
        owner.clear();
        looks.clear();
        pressed.clear();
        aimPointer = -1;
        PadState.releaseAll();
        invalidate();
        syncStickViews();
    }

    /**
     * A menu has opened: let go of everything but a held Weapons button, which may have
     * opened it (the weapon wheel, see aimPointer). Its finger then picks the slot.
     */
    private void releaseForMenu()
    {
        ControlsLayout.Control weapons = null;
        int weaponsPointer = -1;
        for (int i = 0; i < owner.size(); i++)
        {
            ControlsLayout.Control c = owner.valueAt(i);
            if (c.pad == PadState.NORTH && pressed.contains(c))
            {
                weapons = c;
                weaponsPointer = owner.keyAt(i);
                break;
            }
        }
        if (weapons == null) { releaseAll(); return; }
        Look look = looks.get(weaponsPointer);
        for (ControlsLayout.Control c : new ArrayList<>(pressed)) if (c != weapons) release(c);
        for (ControlsLayout.Control c : new ArrayList<>(sticks.keySet())) endStick(c);
        for (ControlsLayout.Control c : new ArrayList<>(arrows.keySet())) setArrow(c, -1);
        // Only the fingers holding the Weapons button stay; others lifting now do nothing.
        for (int i = owner.size() - 1; i >= 0; i--) if (owner.valueAt(i) != weapons) owner.removeAt(i);
        looks.clear();
        PadState.stick(0, 0f, 0f);
        PadState.stick(1, 0f, 0f);
        aimPointer = weaponsPointer;
        aimX = look != null ? look.nowX : cx(weapons);
        aimY = look != null ? look.nowY : cy(weapons);
        invalidate();
        syncStickViews();
    }

    /** The weapon wheel is open: a held Weapons button carried into a menu (releaseForMenu). */
    private boolean wheelOpen()
    {
        if (gameplay) return false;
        for (ControlsLayout.Control c : pressed) if (c.pad == PadState.NORTH) return true;
        return false;
    }

    /** A wheel-picking finger at (x, y): the left stick, pushed from where the finger started. */
    private void aim(float x, float y)
    {
        float r = AIM_DP * density;
        float dx = (x - aimX) / r, dy = (y - aimY) / r;
        float mag = (float) Math.sqrt(dx * dx + dy * dy);
        if (mag > 1f) { dx /= mag; dy /= mag; }
        PadState.stick(0, dx, -dy);
    }

    @Override protected void onAttachedToWindow()
    {
        super.onAttachedToWindow();
        removeCallbacks(modePoll);
        post(modePoll);
        post(this::syncStickViews);
    }

    @Override protected void onDetachedFromWindow()
    {
        removeCallbacks(modePoll);
        android.view.Choreographer.getInstance().removeFrameCallback(redraw);
        redrawPosted = redrawWanted = false;
        releaseAll();
        super.onDetachedFromWindow();
    }

    @Override public void onWindowFocusChanged(boolean hasWindowFocus)
    {
        super.onWindowFocusChanged(hasWindowFocus);
        if (!hasWindowFocus) releaseAll();
    }

    // -- geometry ------------------------------------------------------------

    private boolean shown(ControlsLayout.Control c)
    {
        if (editing) return true;
        if (c.hidden) return false;
        // Held into a menu (the Weapons button holding the weapon wheel open).
        if (pressed.contains(c)) return true;
        if (c.menuOnly) return !gameplay;
        return gameplay || c.showsInMenu();
    }

    private float height(ControlsLayout.Control c)
    {
        float dp = c.isJoystick() ? ControlsLayout.JOYSTICK_DP
            : c.isDpad() ? ControlsLayout.DPAD_DP : ControlsLayout.BUTTON_DP;
        return dp * c.scale * density;
    }

    private float width(ControlsLayout.Control c)
    {
        return c.isJoystick() || c.isDpad() ? height(c) : height(c) * c.aspect;
    }

    private float cx(ControlsLayout.Control c) { return c.x * getWidth(); }
    private float cy(ControlsLayout.Control c) { return c.y * getHeight(); }

    private void bounds(ControlsLayout.Control c, float x, float y, RectF out)
    {
        float w = width(c) / 2f, h = height(c) / 2f;
        out.set(x - w, y - h, x + w, y + h);
    }

    /** The control under a point: buttons first, then a stick's own circle, then its floating zone. */
    private ControlsLayout.Control hit(float x, float y, boolean includeZones)
    {
        if (layout == null) return null;
        List<ControlsLayout.Control> list = layout.controls;
        for (int i = list.size() - 1; i >= 0; i--)
        {
            ControlsLayout.Control c = list.get(i);
            if (!shown(c) || c.isJoystick()) continue;
            bounds(c, cx(c), cy(c), rect);
            float slop = 6f * density;
            rect.inset(-slop, -slop);
            if (rect.contains(x, y)) return c;
        }
        for (int i = list.size() - 1; i >= 0; i--)
        {
            ControlsLayout.Control c = list.get(i);
            if (!shown(c) || !c.isJoystick() || taken(c)) continue;
            float r = width(c) / 2f;
            float ddx = x - cx(c), ddy = y - cy(c);
            if (ddx * ddx + ddy * ddy <= r * r * 1.1f) return c;
        }
        if (!includeZones) return null;
        for (int i = list.size() - 1; i >= 0; i--)
        {
            ControlsLayout.Control c = list.get(i);
            if (!shown(c) || !c.isJoystick() || !c.dynamic || taken(c)) continue;
            zone(c, rect);
            if (rect.contains(x, y)) return c;
        }
        return null;
    }

    /** One thumb per stick: another finger beside it, or on it, does something else. */
    private boolean taken(ControlsLayout.Control c)
    {
        Stick s = sticks.get(c);
        return s != null && s.pointer >= 0;
    }

    /** A floating stick's catchment: its range around where it sits, kept on screen. */
    private void zone(ControlsLayout.Control c, RectF out)
    {
        // Half folded, a stick under the fold has that area as its screen.
        float top = areaTop();
        if (cy(c) < top) top = 0f;
        float w = Math.max(c.dynamicW * getWidth(), width(c));
        float h = Math.max(c.dynamicH * (getHeight() - top), height(c));
        float x = cx(c), y = cy(c);
        out.set(x - w / 2f, y - h / 2f, x + w / 2f, y + h / 2f);
        if (out.left < 0) out.offset(-out.left, 0);
        if (out.right > getWidth()) out.offset(getWidth() - out.right, 0);
        if (out.top < top) out.offset(0, top - out.top);
        if (out.bottom > getHeight()) out.offset(0, getHeight() - out.bottom);
        if (out.top < top) out.top = top;
    }

    // -- input ---------------------------------------------------------------

    @Override public boolean onTouchEvent(MotionEvent e)
    {
        if (layout == null) return false;
        return editing ? onEditTouch(e) : onPlayTouch(e);
    }

    private boolean onPlayTouch(MotionEvent e)
    {
        int action = e.getActionMasked();
        int index = e.getActionIndex();
        switch (action)
        {
            case MotionEvent.ACTION_DOWN:
            case MotionEvent.ACTION_POINTER_DOWN:
            {
                int id = e.getPointerId(index);
                float x = e.getX(index), y = e.getY(index);
                if (wheelOpen())
                {
                    // Another finger while the weapon wheel is open: it picks the weapon.
                    aimPointer = id;
                    aimX = x;
                    aimY = y;
                    PadState.stick(0, 0f, 0f);
                    return true;
                }
                ControlsLayout.Control c = hit(x, y, gameplay);
                if (c == null)
                {
                    if (gameplay)
                    {
                        startLook(id, x, y, true);
                        return true;
                    }
                    // A menu, and below the game's picture: nothing is there.
                    if (gameBottomInWindow >= 0 && y >= gameBottom()) return true;
                    // A menu: let the game have the touch. (A later finger of a
                    // gesture this view already owns cannot be handed over.)
                    return action != MotionEvent.ACTION_DOWN;
                }
                if (c.isJoystick()) startStick(c, id, x, y);
                else if (c.isDpad())
                {
                    // One finger per D-pad: a second one is ignored.
                    if (stillHeld(c)) return true;
                    moveArrow(c, x, y);
                }
                else
                {
                    press(c);
                    // The thumb that fires also aims, once it starts to slide.
                    if (gameplay) startLook(id, x, y, false);
                }
                owner.put(id, c);
                if (c.isJoystick()) requestStick(c);
                else requestRedraw();
                return true;
            }
            case MotionEvent.ACTION_MOVE:
            {
                // Only a stick looks different after a move (a D-pad redraws itself
                // when its arrow changes); a finger turning the view changes nothing on it.
                for (int i = 0; i < e.getPointerCount(); i++)
                {
                    int id = e.getPointerId(i);
                    if (id == aimPointer && wheelOpen()) { aim(e.getX(i), e.getY(i)); continue; }
                    ControlsLayout.Control c = owner.get(id);
                    if (c != null && c.isJoystick()) { moveStick(c, e.getX(i), e.getY(i)); requestStick(c); }
                    else if (c != null && c.isDpad()) moveArrow(c, e.getX(i), e.getY(i));
                    Look look = looks.get(id);
                    if (look != null) moveLook(look, e.getX(i), e.getY(i));
                }
                return true;
            }
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_POINTER_UP:
            {
                int id = e.getPointerId(index);
                looks.remove(id);
                if (id == aimPointer)
                {
                    // The highlighted slot stays highlighted with the stick back in the middle.
                    aimPointer = -1;
                    PadState.stick(0, 0f, 0f);
                }
                ControlsLayout.Control c = owner.get(id);
                owner.remove(id);
                if (c != null)
                {
                    if (c.isJoystick()) endStick(c);
                    else if (c.isDpad()) setArrow(c, -1);
                    else if (!stillHeld(c)) release(c);
                }
                if (c != null && c.isJoystick()) requestStick(c);
                else requestRedraw();
                return true;
            }
            case MotionEvent.ACTION_CANCEL:
                releaseAll();
                return true;
            default:
                return true;
        }
    }

    private void startLook(int id, float x, float y, boolean live)
    {
        Look look = new Look();
        look.x = look.startX = look.nowX = x;
        look.y = look.startY = look.nowY = y;
        look.live = live;
        looks.put(id, look);
    }

    private void moveLook(Look look, float x, float y)
    {
        look.nowX = x;
        look.nowY = y;
        if (!look.live)
        {
            // On a button: a press is not a swipe until it clearly moves.
            float sx = x - look.startX, sy = y - look.startY, slop = 10f * density;
            if (sx * sx + sy * sy < slop * slop) return;
            look.live = true;
        }
        else if (gameplay) PadState.look(x - look.x, y - look.y);
        look.x = x;
        look.y = y;
    }

    private boolean stillHeld(ControlsLayout.Control c)
    {
        for (int i = 0; i < owner.size(); i++) if (owner.valueAt(i) == c) return true;
        return false;
    }

    private void press(ControlsLayout.Control c)
    {
        if (pressed.contains(c)) return;
        pressed.add(c);
        if (c.pad >= 0) PadState.button(c.pad, true);
        else if (c.key != 0 && sink != null) sink.onKey(c.key, true);
        performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
    }

    private void release(ControlsLayout.Control c)
    {
        if (!pressed.remove(c)) return;
        if (c.pad >= 0) PadState.button(c.pad, false);
        else if (c.key != 0 && sink != null) sink.onKey(c.key, false);
    }

    private Stick stick(ControlsLayout.Control c)
    {
        Stick s = sticks.get(c);
        if (s == null)
        {
            s = new Stick();
            sticks.put(c, s);
        }
        return s;
    }

    private void startStick(ControlsLayout.Control c, int pointer, float x, float y)
    {
        Stick s = stick(c);
        s.pointer = pointer;
        float r = width(c) / 2f;
        float ddx = x - cx(c), ddy = y - cy(c);
        boolean onStick = ddx * ddx + ddy * ddy <= r * r;
        if (c.dynamic && !onStick)
        {
            // Floating: the stick comes to the thumb rather than the other way.
            s.cx = Math.max(r, Math.min(getWidth() - r, x));
            s.cy = Math.max(r, Math.min(getHeight() - r, y));
        }
        else
        {
            s.cx = cx(c);
            s.cy = cy(c);
        }
        moveStick(c, x, y);
    }

    private void moveStick(ControlsLayout.Control c, float x, float y)
    {
        Stick s = stick(c);
        float r = width(c) / 2f;
        float ddx = x - s.cx, ddy = y - s.cy;
        float dist = (float) Math.sqrt(ddx * ddx + ddy * ddy);
        if (dist > r)
        {
            if (c.followFinger)
            {
                // Drag the base along behind the thumb, so reversing direction
                // never needs the thumb to travel back past the old centre.
                float pull = (dist - r) / dist;
                s.cx += ddx * pull;
                s.cy += ddy * pull;
            }
            ddx *= r / dist;
            ddy *= r / dist;
        }
        s.dx = ddx / r;
        s.dy = ddy / r;
        if (c.stick >= 0)
        {
            PadState.stick(c.stick, s.dx, -s.dy);
            return;
        }
        float mag = (float) Math.sqrt(s.dx * s.dx + s.dy * s.dy);
        boolean live = mag > 0.25f;
        // 0 up, 1 down, 2 left, 3 right.
        setDirection(c, s, 0, live && s.dy < -0.4f);
        setDirection(c, s, 1, live && s.dy > 0.4f);
        setDirection(c, s, 2, live && s.dx < -0.4f);
        setDirection(c, s, 3, live && s.dx > 0.4f);
    }

    private void endStick(ControlsLayout.Control c)
    {
        Stick s = stick(c);
        if (c.stick >= 0) PadState.stick(c.stick, 0f, 0f);
        for (int i = 0; i < 4; i++) setDirection(c, s, i, false);
        s.pointer = -1;
        s.dx = s.dy = 0f;
    }

    /**
     * The arrow under a finger on a D-pad: by the direction from its centre,
     * whichever axis is further out. The middle presses nothing, and the
     * finger may leave the control without letting go. The arrow held keeps
     * a little of an edge, so a thumb resting on a diagonal does not flicker.
     */
    private void moveArrow(ControlsLayout.Control c, float x, float y)
    {
        float r = width(c) / 2f;
        float dx = x - cx(c), dy = y - cy(c);
        Integer held = arrows.get(c);
        int now = held != null ? held : -1;
        int dir;
        if (dx * dx + dy * dy < 0.04f * r * r) dir = -1;
        else
        {
            float ax = Math.abs(dx), ay = Math.abs(dy);
            if (now == PadState.DPAD_LEFT || now == PadState.DPAD_RIGHT) ax *= 1.2f;
            else if (now == PadState.DPAD_UP || now == PadState.DPAD_DOWN) ay *= 1.2f;
            dir = ax > ay ? (dx < 0 ? PadState.DPAD_LEFT : PadState.DPAD_RIGHT)
                          : (dy < 0 ? PadState.DPAD_UP : PadState.DPAD_DOWN);
        }
        setArrow(c, dir);
    }

    private void setArrow(ControlsLayout.Control c, int dir)
    {
        Integer held = arrows.get(c);
        int now = held != null ? held : -1;
        if (now == dir) return;
        if (now >= 0) PadState.button(now, false);
        if (dir >= 0)
        {
            PadState.button(dir, true);
            arrows.put(c, dir);
            performHapticFeedback(android.view.HapticFeedbackConstants.VIRTUAL_KEY);
        }
        else arrows.remove(c);
        requestRedraw();
    }

    private void setDirection(ControlsLayout.Control c, Stick s, int dir, boolean down)
    {
        if (s.held[dir] == down) return;
        s.held[dir] = down;
        if (sink != null && dir < c.keys.length && c.keys[dir] != 0) sink.onKey(c.keys[dir], down);
    }

    private boolean onEditTouch(MotionEvent e)
    {
        int action = e.getActionMasked();
        switch (action)
        {
            case MotionEvent.ACTION_DOWN:
            {
                float x = e.getX(), y = e.getY();
                ControlsLayout.Control c = hit(x, y, false);
                select(c);
                if (c != null)
                {
                    dragPointer = e.getPointerId(0);
                    grabX = x - cx(c);
                    grabY = y - cy(c);
                }
                return true;
            }
            case MotionEvent.ACTION_POINTER_DOWN:
                if (selected != null && e.getPointerCount() == 2)
                {
                    pinchStart = spacing(e);
                    pinchScale = selected.scale;
                    dragPointer = -1;
                }
                return true;
            case MotionEvent.ACTION_MOVE:
                if (selected == null) return true;
                if (e.getPointerCount() >= 2 && pinchStart > 0)
                {
                    float s = pinchScale * spacing(e) / pinchStart;
                    selected.scale = ControlsLayout.clamp(s, 0.3f, 4f);
                    if (selectionListener != null) selectionListener.onSelectionChanged(selected);
                    invalidate();
                }
                else if (dragPointer >= 0)
                {
                    int i = e.findPointerIndex(dragPointer);
                    if (i < 0) return true;
                    selected.x = ControlsLayout.clamp((e.getX(i) - grabX) / getWidth(), 0f, 1f);
                    selected.y = ControlsLayout.clamp((e.getY(i) - grabY) / getHeight(), 0f, 1f);
                    invalidate();
                }
                return true;
            case MotionEvent.ACTION_POINTER_UP:
                if (e.getPointerCount() <= 2) pinchStart = 0;
                return true;
            case MotionEvent.ACTION_UP:
            case MotionEvent.ACTION_CANCEL:
                dragPointer = -1;
                pinchStart = 0;
                return true;
            default:
                return true;
        }
    }

    private static float spacing(MotionEvent e)
    {
        float x = e.getX(0) - e.getX(1), y = e.getY(0) - e.getY(1);
        return (float) Math.sqrt(x * x + y * y);
    }

    void select(ControlsLayout.Control c)
    {
        selected = c;
        if (selectionListener != null) selectionListener.onSelectionChanged(c);
        invalidate();
    }

    // -- drawing -------------------------------------------------------------

    @Override protected void onDraw(Canvas canvas)
    {
        if (layout == null) return;
        if (editing)
        {
            canvas.drawColor(0x66000000);
            // Half folded: where the fold is.
            float foldY = areaTop();
            if (foldY > 0f) canvas.drawLine(0f, foldY, getWidth(), foldY, guide);
        }
        for (ControlsLayout.Control c : layout.controls)
        {
            if (!shown(c)) continue;
            float a = layout.opacity * (c.hidden ? 0.3f : 1f);
            if (c.isJoystick()) { if (editing || !stickViews.containsKey(c)) drawStick(canvas, c, a); }
            else if (c.isDpad()) drawDpad(canvas, c, a);
            else drawButton(canvas, c, a);
            if (editing && c == selected)
            {
                bounds(c, cx(c), cy(c), rect);
                rect.inset(-6f * density, -6f * density);
                stroke.setColor(0xFFE0B04A);
                stroke.setStrokeWidth(3f * density);
                stroke.setStyle(Paint.Style.STROKE);
                canvas.drawRect(rect, stroke);
                if (c.isJoystick() && c.dynamic)
                {
                    zone(c, rect);
                    canvas.drawRect(rect, guide);
                }
            }
        }
    }

    private void drawButton(Canvas canvas, ControlsLayout.Control c, float alpha)
    {
        boolean down = pressed.contains(c);
        float x = cx(c), y = cy(c);
        bounds(c, x, y, rect);
        if (down) rect.inset(rect.width() * 0.03f, rect.height() * 0.03f);
        int a = Math.round(255 * alpha * (down ? c.activeAlpha : c.alpha));
        // In the editor every button says what it does; in play, what it does now.
        String label = c.caption(editing || gameplay);

        ControlsLayout.Icon icon = down && c.activeIcon != null ? c.activeIcon : c.icon;
        if (icon != null)
        {
            drawBitmap(canvas, icon, rect, a);
            if (down)
            {
                shape(c, rect);
                fill.setStyle(Paint.Style.FILL);
                fill.setColor(c.pressedFill);
                fill.setAlpha(Math.round(Math.min(255, (c.pressedFill >>> 24)) * alpha));
                canvas.drawPath(path, fill);
            }
            // Its art shows what it used to do; say what it does now.
            if (c.rebound()) drawBadge(canvas, label, rect, alpha);
            return;
        }

        shape(c, rect);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(down ? 0xFFFFFFFF : c.fill);
        fill.setAlpha(Math.round((down ? 0x70 : (c.fill >>> 24)) * alpha));
        canvas.drawPath(path, fill);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1f, c.strokeWidth) * density);
        stroke.setColor(down ? c.pressedStroke : c.stroke);
        stroke.setAlpha(Math.round(((down ? c.pressedStroke : c.stroke) >>> 24) * alpha));
        canvas.drawPath(path, stroke);
        if (label != null && !label.isEmpty())
        {
            text.setTextSize(Math.min(rect.height() * 0.34f,
                rect.width() * 0.86f / Math.max(1, label.length()) * 1.7f));
            text.setAlpha(Math.round(235 * alpha));
            canvas.drawText(label, rect.centerX(), rect.centerY() - (text.descent() + text.ascent()) / 2f, text);
        }
    }

    private void drawBadge(Canvas canvas, String label, RectF r, float alpha)
    {
        text.setTextSize(Math.max(10f * density, r.height() * 0.2f));
        float w = text.measureText(label) + 8f * density, h = text.getTextSize() * 1.3f;
        RectF b = new RectF(r.centerX() - w / 2f, r.bottom - h * 0.6f, r.centerX() + w / 2f, r.bottom + h * 0.4f);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(0xCC000000);
        fill.setAlpha(Math.round(0xCC * alpha));
        canvas.drawRoundRect(b, h / 2f, h / 2f, fill);
        text.setAlpha(Math.round(240 * alpha));
        canvas.drawText(label, b.centerX(), b.centerY() - (text.descent() + text.ascent()) / 2f, text);
    }

    private void drawDpad(Canvas canvas, ControlsLayout.Control c, float alpha)
    {
        float x = cx(c), y = cy(c), r = width(c) / 2f;
        Integer held = arrows.get(c);
        rect.set(x - r, y - r, x + r, y + r);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(c.fill);
        fill.setAlpha(Math.round((c.fill >>> 24) * alpha));
        canvas.drawCircle(x, y, r, fill);
        if (held != null)
        {
            // The quarter of the circle that is pressed.
            float start = held == PadState.DPAD_RIGHT ? -45f : held == PadState.DPAD_DOWN ? 45f
                : held == PadState.DPAD_LEFT ? 135f : 225f;
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(Math.round(0x60 * alpha));
            canvas.drawArc(rect, start, 90f, true, fill);
        }
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(Math.max(1f, c.strokeWidth) * density);
        stroke.setColor(c.stroke);
        stroke.setAlpha(Math.round((c.stroke >>> 24) * alpha));
        canvas.drawCircle(x, y, r, stroke);
        // The four arrows, pointing out.
        float tip = r * 0.86f, base = r * 0.50f, half = r * 0.22f;
        for (int dir = 0; dir < 4; dir++)
        {
            float ux = dir == PadState.DPAD_LEFT ? -1f : dir == PadState.DPAD_RIGHT ? 1f : 0f;
            float uy = dir == PadState.DPAD_UP ? -1f : dir == PadState.DPAD_DOWN ? 1f : 0f;
            path.reset();
            path.moveTo(x + ux * tip, y + uy * tip);
            path.lineTo(x + ux * base - uy * half, y + uy * base + ux * half);
            path.lineTo(x + ux * base + uy * half, y + uy * base - ux * half);
            path.close();
            boolean down = held != null && held == dir;
            fill.setColor(0xFFFFFFFF);
            fill.setAlpha(Math.round((down ? 0xF0 : 0xB0) * alpha));
            canvas.drawPath(path, fill);
        }
        // In the editor, say when it is shown.
        if (editing)
        {
            text.setTextSize(r * 0.24f);
            text.setAlpha(Math.round(235 * alpha));
            canvas.drawText("Menu", x, y - (text.descent() + text.ascent()) / 2f, text);
        }
    }

    private void drawStick(Canvas canvas, ControlsLayout.Control c, float alpha)
    {
        Stick s = sticks.get(c);
        boolean active = s != null && s.pointer >= 0;
        float x = active ? s.cx : cx(c), y = active ? s.cy : cy(c);
        float r = width(c) / 2f;
        rect.set(x - r, y - r, x + r, y + r);
        int a = Math.round(255 * alpha * (active ? c.activeAlpha : c.alpha));

        ControlsLayout.Icon outer = active && c.activeOuterIcon != null ? c.activeOuterIcon : c.outerIcon;
        if (outer != null) drawBitmap(canvas, outer, rect, a);
        else
        {
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(c.fill);
            fill.setAlpha(Math.round((c.fill >>> 24) * alpha));
            canvas.drawCircle(x, y, r, fill);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(1f, c.strokeWidth) * density);
            stroke.setColor(c.stroke);
            stroke.setAlpha(Math.round((c.stroke >>> 24) * alpha));
            canvas.drawCircle(x, y, r, stroke);
        }

        float kx = x + (active ? s.dx * r : 0f), ky = y + (active ? s.dy * r : 0f);
        ControlsLayout.Icon inner = active && c.activeInnerIcon != null ? c.activeInnerIcon : c.innerIcon;
        if (inner != null)
        {
            float kr = r * inner.scale;
            rect.set(kx - kr, ky - kr, kx + kr, ky + kr);
            drawBitmap(canvas, inner, rect, a);
        }
        else
        {
            float kr = r * 0.42f;
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(active ? 0xFFFFFFFF : c.stickFill);
            fill.setAlpha(Math.round((active ? 0xA0 : (c.stickFill >>> 24)) * alpha));
            canvas.drawCircle(kx, ky, kr, fill);
        }
    }

    private void drawBitmap(Canvas canvas, ControlsLayout.Icon icon, RectF dst, int alpha)
    {
        Bitmap b = icon.bitmap;
        bitmapPaint.setAlpha(Math.round(alpha * Math.max(0.05f, icon.alpha)));
        float w = dst.width(), h = dst.height();
        float bw = b.getWidth(), bh = b.getHeight();
        float scale = icon.crop ? Math.max(w / bw, h / bh) : Math.min(w / bw, h / bh);
        float sw = bw * scale, sh = bh * scale;
        RectF out = new RectF(dst.centerX() - sw / 2f, dst.centerY() - sh / 2f,
                              dst.centerX() + sw / 2f, dst.centerY() + sh / 2f);
        canvas.save();
        if (icon.crop) canvas.clipRect(dst);
        canvas.drawBitmap(b, null, out, bitmapPaint);
        canvas.restore();
    }

    private void shape(ControlsLayout.Control c, RectF r)
    {
        path.reset();
        String shape = c.shape == null ? "circle" : c.shape;
        if ("circle".equals(shape) && Math.abs(r.width() - r.height()) < 1f)
            path.addOval(r, Path.Direction.CW);
        else
        {
            float radius = Math.min(r.width(), r.height()) * 0.3f;
            path.addRoundRect(r, radius, radius, Path.Direction.CW);
        }
    }
}
