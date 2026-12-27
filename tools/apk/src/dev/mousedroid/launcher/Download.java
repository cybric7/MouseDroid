package dev.mousedroid.launcher;

import android.os.Handler;
import android.os.Looper;

/**
 * A download that belongs to the app, not to the screen that started it (build/BuildRun.kt does
 * the same for the build). Android makes the launcher's screen anew when the dark theme comes on
 * in the evening, for one. The new screen's card then shows the download that is running and can
 * stop it; before, it offered to start a second one, which wrote into the same files.
 * Everything here is used on the main thread only, except where it says otherwise.
 */
final class Download
{
    /** The game's files (GameCard) and Lossless.dll (FrameGenCard). */
    static final Download GAME = new Download(), LOSSLESS = new Download();

    /** Runs on a thread of its own. Returns what went wrong, in words for the player, or null. */
    interface Work { String run(Download d); }

    /** The card on the screen; a new one takes the place of the one before it. */
    interface Card
    {
        /** The download started, or its text or progress changed. */
        void downloading(Download d);
        /** It is over: what went wrong or null, and whether the player stopped it. */
        void ended(String problem, boolean stopped);
    }

    private final Handler main = new Handler(Looper.getMainLooper());
    private Card card;
    private boolean running;
    private volatile boolean stopped;
    String text = "";
    int permille;

    private Download() {}

    boolean running() { return running; }

    /** Any thread: true once the player gave up. */
    boolean stopped() { return stopped; }

    void attach(Card c)
    {
        card = c;
        if (running) c.downloading(this);
    }

    void start(String name, String firstText, Work work)
    {
        if (running) return;
        running = true;
        stopped = false;
        text = firstText;
        permille = 0;
        if (card != null) card.downloading(this);
        Thread t = new Thread(() ->
        {
            final String problem = work.run(this);
            main.post(() ->
            {
                running = false;
                if (card != null) card.ended(problem, stopped);
            });
        }, name);
        t.setDaemon(true);
        t.start();
    }

    void stop(String text)
    {
        if (!running) return;
        stopped = true;
        this.text = text;
        if (card != null) card.downloading(this);
    }

    /** Any thread: what the card shows from now on. */
    void show(String text, int permille)
    {
        main.post(() ->
        {
            if (!running || stopped) return;
            this.text = text;
            this.permille = permille;
            if (card != null) card.downloading(this);
        });
    }
}
