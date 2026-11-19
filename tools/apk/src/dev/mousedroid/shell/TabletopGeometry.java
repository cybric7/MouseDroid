package dev.mousedroid.shell;

// How a half-folded window is shared out: the game above the fold, the
// on-screen controls below it. Shared by the game's view (TabletopMode), the
// controls' automatic placement (ControlsLayout) and the controls themselves
// (TouchControlsView), so all three agree.
//
// Ported from SilksongAndroid, where the area under the fold also holds the
// dual-screen menu. MOUSE has no such menu: the whole area is the controller.
//
// The fold is where the device says it is, not assumed to be the middle, and
// any gap a hinge has is left empty.
final class TabletopGeometry
{
    final int windowW, windowH;
    /** The game: the full width, from the top down to here. */
    final int gameBottom;
    /** The area under the fold: the full width, from here to the bottom. */
    final int areaTop;

    /**
     * @param foldTop    the top of the fold (or of a hinge's gap), in window pixels
     * @param foldBottom its bottom; the same as foldTop for a fold with no gap
     */
    TabletopGeometry(int windowW, int windowH, int foldTop, int foldBottom)
    {
        this.windowW = Math.max(1, windowW);
        this.windowH = Math.max(2, windowH);
        gameBottom = clamp(foldTop, 1, this.windowH - 1);
        areaTop = clamp(foldBottom, gameBottom, this.windowH - 1);
    }

    boolean same(TabletopGeometry o)
    {
        return o != null && o.windowW == windowW && o.windowH == windowH
            && o.gameBottom == gameBottom && o.areaTop == areaTop;
    }

    private static int clamp(int v, int lo, int hi) { return Math.max(lo, Math.min(hi, v)); }

    @Override public String toString()
    {
        return "window " + windowW + "x" + windowH + ", game " + windowW + "x" + gameBottom
            + ", controls from " + areaTop;
    }
}
