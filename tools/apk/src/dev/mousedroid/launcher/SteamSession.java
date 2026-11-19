package dev.mousedroid.launcher;

import java.io.Closeable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.handlers.steamuser.LogOnDetails;
import in.dragonbra.javasteam.steam.handlers.steamuser.SteamUser;
import in.dragonbra.javasteam.steam.handlers.steamuser.callback.LoggedOnCallback;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackManager;
import in.dragonbra.javasteam.steam.steamclient.callbackmgr.CallbackMsg;
import in.dragonbra.javasteam.steam.steamclient.callbacks.ConnectedCallback;
import in.dragonbra.javasteam.steam.steamclient.callbacks.DisconnectedCallback;
import in.dragonbra.javasteam.util.compat.Consumer;

/**
 * One short-lived connection to Steam (after SilksongAndroid's SteamSession): a SteamClient, its
 * callback manager and a thread pumping callbacks. Every user action opens its own session.
 * Callbacks arrive on the pump thread, not the main thread.
 */
final class SteamSession implements Closeable
{
    private final SteamClient client;
    private final CallbackManager callbacks;
    private final AtomicBoolean running = new AtomicBoolean(true);
    private final Thread pump;
    /** The 32-bit account id of the signed-in user, once logged on (0 before). */
    long accountId;

    SteamSession()
    {
        SteamCrypto.install();
        client = new SteamClient();
        callbacks = new CallbackManager(client);
        pump = new Thread(() ->
        {
            while (running.get() && !Thread.currentThread().isInterrupted())
            {
                try { callbacks.runWaitCallbacks(100L); }
                catch (Throwable t)
                {
                    if (t instanceof InterruptedException || !running.get()) break;
                    LauncherLog.log("Steam callback error", t);
                }
            }
        }, "SteamSession-pump");
        pump.setDaemon(true);
        pump.start();
    }

    SteamClient client() { return client; }

    <T extends CallbackMsg> Closeable subscribe(Class<T> type, Consumer<T> handler)
    {
        return callbacks.subscribe(type, handler);
    }

    void connect() throws Exception
    {
        CountDownLatch done = new CountDownLatch(1);
        AtomicBoolean ok = new AtomicBoolean(false);
        Closeable a = subscribe(ConnectedCallback.class, cb -> { ok.set(true); done.countDown(); });
        Closeable b = subscribe(DisconnectedCallback.class, cb -> done.countDown());
        try
        {
            client.connect();
            if (!done.await(25, TimeUnit.SECONDS)) throw new Exception("Steam did not answer (timeout)");
            if (!ok.get()) throw new Exception("Could not connect to Steam");
        }
        finally { quiet(a); quiet(b); }
    }

    /** Connects and logs on with a saved refresh token. Retries when Steam says TryAnotherCM. */
    void logOn(TokenStore.Credentials creds) throws Exception
    {
        EResult last = null;
        for (int attempt = 1; attempt <= 3; attempt++)
        {
            connect();
            SteamUser user = client.getHandler(SteamUser.class);
            CountDownLatch done = new CountDownLatch(1);
            AtomicReference<LoggedOnCallback> result = new AtomicReference<>();
            Closeable sub = subscribe(LoggedOnCallback.class, cb -> { result.set(cb); done.countDown(); });
            try
            {
                LogOnDetails d = new LogOnDetails();
                d.setUsername(creds.accountName);
                d.setAccessToken(creds.refreshToken);
                d.setShouldRememberPassword(true);
                user.logOn(d);
                if (!done.await(25, TimeUnit.SECONDS)) throw new Exception("Steam did not answer the logon (timeout)");
            }
            finally { quiet(sub); }
            last = result.get().getResult();
            if (last == EResult.OK)
            {
                try { accountId = result.get().getClientSteamID().getAccountID(); } catch (Throwable ignored) {}
                return;
            }
            if (last != EResult.TryAnotherCM) break;
            try { client.disconnect(); } catch (Throwable ignored) {}
            Thread.sleep(500L * attempt);
        }
        if (last == EResult.InvalidPassword || last == EResult.AccessDenied || last == EResult.Expired)
            throw new SignedOutException("Steam rejected the saved sign-in (" + last + "). Sign in again.");
        throw new Exception("Steam logon failed: " + last);
    }

    /** The saved token no longer works: the user must sign in again. */
    static final class SignedOutException extends Exception
    {
        SignedOutException(String m) { super(m); }
    }

    @Override public void close()
    {
        try { client.disconnect(); } catch (Throwable ignored) {}
        running.set(false);
        pump.interrupt();
        try { pump.join(2000); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
    }

    private static void quiet(Closeable c)
    {
        try { c.close(); } catch (Exception ignored) {}
    }
}
