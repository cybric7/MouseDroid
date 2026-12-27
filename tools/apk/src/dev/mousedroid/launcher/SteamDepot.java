package dev.mousedroid.launcher;

import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import in.dragonbra.javasteam.enums.EDepotFileFlag;
import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.steam.cdn.Client;
import in.dragonbra.javasteam.steam.cdn.Server;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSProductInfo;
import in.dragonbra.javasteam.steam.handlers.steamapps.PICSRequest;
import in.dragonbra.javasteam.steam.handlers.steamapps.SteamApps;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.DepotKeyCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSProductInfoCallback;
import in.dragonbra.javasteam.steam.handlers.steamapps.callback.PICSTokensCallback;
import in.dragonbra.javasteam.steam.handlers.steamcontent.SteamContent;
import in.dragonbra.javasteam.steam.steamclient.SteamClient;
import in.dragonbra.javasteam.types.ChunkData;
import in.dragonbra.javasteam.types.DepotManifest;
import in.dragonbra.javasteam.types.FileData;
import in.dragonbra.javasteam.types.KeyValue;
import kotlinx.coroutines.CoroutineScope;
import kotlinx.coroutines.CoroutineScopeKt;
import kotlinx.coroutines.Dispatchers;
import kotlinx.coroutines.future.FutureKt;

/**
 * Downloads files of a Steam app the signed-in account owns, straight from Steam's content
 * servers: the game itself (the whole Windows depot) and Lossless.dll (one file of Lossless
 * Scaling). Steam hands out a depot's key only to accounts that own the app, so nothing here
 * works for a game that was not bought.
 *
 * Resumable at the level of Steam's own chunks (about 1 MB each): a file is written to
 * "<name>.part"; when a run starts again, every chunk already there is recognised by its SHA-1
 * (which is the chunk's id in the manifest) and not fetched again. A file is renamed to its real
 * name only when all of it is there. A finished file is compared with the manifest by content
 * every time: an update of the game can change one and leave its length as it was.
 *
 * The protocol is JavaSteam's (MIT); the same calls D:\Games\Bloodborne-Android makes for its
 * Lossless.dll download, here with several chunks in flight.
 */
final class SteamDepot
{
    interface Listener
    {
        /** Called often, from any thread. [done] and [total] are bytes of the files asked for. */
        void progress(long done, long total);
        void status(String text);
        /** True once the user gave up: the download stops with a CancellationException. */
        boolean cancelled();
    }

    /** Which files of a depot are wanted; the name uses forward slashes. */
    interface Filter { boolean wants(String name); }

    /** The account does not own the app (no depot of it gave a key). */
    static final class NotOwnedException extends Exception
    {
        NotOwnedException(String m) { super(m); }
    }

    private static final long TIMEOUT = 60;
    private static final int WORKERS = 8, TRIES = 6, CHUNK_TRIES = 10, OPEN_FILES = 16;

    private SteamDepot() {}

    /**
     * Downloads the files [filter] wants from the app's Windows depots into [dir], keeping their
     * paths. [onlyDepot] limits it to one depot (0: every Windows depot of the app).
     * Returns how many files are now in place.
     */
    static int download(SteamSession session, int app, int onlyDepot, Filter filter, File dir, Listener listener)
        throws Exception
    {
        SteamClient steam = session.client();
        SteamApps apps = steam.getHandler(SteamApps.class);
        SteamContent content = steam.getHandler(SteamContent.class);
        CoroutineScope scope = CoroutineScopeKt.CoroutineScope(Dispatchers.getIO());
        // One CDN client for every depot: its close() shuts down the SteamClient's shared OkHttp
        // dispatcher, so a client per depot left the next depot with "executor rejected"
        // (Lossless Scaling has several Windows depots).
        Client cdn = new Client(steam);
        try
        {
            listener.status("Asking Steam about the files…");
            PICSTokensCallback tokens = apps.picsGetAccessTokens(app).toFuture().get(TIMEOUT, TimeUnit.SECONDS);
            Long token = tokens.getAppTokens().get(app);
            PICSProductInfo info = null;
            for (PICSProductInfoCallback cb : apps.picsGetProductInfo(new PICSRequest(app, token == null ? 0L : token))
                    .toFuture().get(TIMEOUT, TimeUnit.SECONDS).getResults())
                if (cb.getApps().containsKey(app)) info = cb.getApps().get(app);
            if (info == null) throw new IOException("Steam did not return the app's details.");

            List<long[]> depots = new ArrayList<>(); // {depot id, public manifest id}
            for (KeyValue depot : info.getKeyValues().get("depots").getChildren())
            {
                int id;
                try { id = Integer.parseInt(depot.getName()); } catch (Exception notADepot) { continue; }
                if (onlyDepot != 0 && id != onlyDepot) continue;
                KeyValue pub = depot.get("manifests").get("public");
                long manifest = pub.get("gid").asLong(0L);
                if (manifest == 0) manifest = pub.asLong(0L);
                String os = depot.get("config").get("oslist").asString();
                StringBuilder config = new StringBuilder();
                for (KeyValue c : depot.get("config").getChildren())
                    config.append(' ').append(c.getName()).append('=').append(c.getValue());
                LauncherLog.log("Steam depot " + id + ": manifest " + manifest + config);
                // Steam China's copy (Lossless Scaling: depot 993092, an older Lossless.dll) would
                // otherwise overwrite the global one it shares its file names with.
                String realm = depot.get("config").get("realm").asString();
                if (realm != null && !realm.isEmpty() && !realm.equals("steamglobal")) continue;
                if (manifest != 0 && (os == null || os.isEmpty() || os.contains("windows")))
                    depots.add(new long[] { id, manifest });
            }
            if (depots.isEmpty()) throw new IOException("The app has no Windows download on Steam.");

            boolean owned = false;
            int files = 0;
            for (long[] d : depots)
            {
                int depotId = (int) d[0];
                long manifestId = d[1];
                DepotKeyCallback key = apps.getDepotDecryptionKey(depotId, app).toFuture().get(TIMEOUT, TimeUnit.SECONDS);
                if (key.getResult() != EResult.OK) continue;
                owned = true;
                List<Server> servers = usable(FutureKt.asCompletableFuture(content.getServersForSteamPipe(null, null, scope))
                    .get(TIMEOUT, TimeUnit.SECONDS), app);
                if (servers.isEmpty()) throw new IOException("Steam named no content servers.");
                Long code = FutureKt.asCompletableFuture(
                    content.getManifestRequestCode(depotId, app, manifestId, "public", null, scope)).get(TIMEOUT, TimeUnit.SECONDS);
                DepotManifest manifest = null;
                Exception last = null;
                for (int i = 0; i < Math.min(servers.size(), TRIES) && manifest == null; i++)
                {
                    check(listener);
                    try
                    {
                        manifest = cdn.downloadManifestFuture(depotId, manifestId, code == null ? 0L : code,
                            servers.get(i), key.getDepotKey()).get(TIMEOUT, TimeUnit.SECONDS);
                    }
                    catch (Exception e) { last = e; }
                }
                if (manifest == null) throw last != null ? last : new IOException("No manifest");
                files += fetch(cdn, depotId, key.getDepotKey(), servers, manifest, filter, dir, listener);
            }
            if (!owned) throw new NotOwnedException("This Steam account does not own it.");
            return files;
        }
        finally
        {
            cdn.close();
            CoroutineScopeKt.cancel(scope, null);
        }
    }

    /**
     * The servers worth asking, least loaded first, as DepotDownloader picks them: Steam's own
     * content servers ("SteamCache", "CDN") that serve this app over HTTPS, not ISP caches or
     * Steam China.
     */
    private static List<Server> usable(List<Server> all, int app)
    {
        List<Server> out = new ArrayList<>();
        if (all == null) return out;
        for (Server s : all)
        {
            String type = s.getType();
            if (!"SteamCache".equals(type) && !"CDN".equals(type)) continue;
            if (s.getSteamChinaOnly()) continue;
            // Plain-HTTP servers (seen: alibaba, edgenext) are refused by Android's cleartext
            // policy for this app, so every try on one is lost.
            if (s.getProtocol() != Server.ConnectionProtocol.HTTPS) continue;
            int[] allowed = s.getAllowedAppIds();
            if (allowed != null && allowed.length > 0)
            {
                boolean ok = false;
                for (int a : allowed) if (a == app) { ok = true; break; }
                if (!ok) continue;
            }
            out.add(s);
        }
        if (out.isEmpty()) out.addAll(all);   // nothing matched: better any server than none
        out.sort((a, b) -> Float.compare(a.getWeightedLoad(), b.getWeightedLoad()));
        StringBuilder names = new StringBuilder();
        for (Server s : out) names.append(names.length() == 0 ? "" : ", ").append(s.getHost()).append(" (").append(s.getType()).append(")");
        LauncherLog.log("Steam content servers: " + names);
        return out;
    }

    private static void check(Listener l)
    {
        if (l.cancelled() || Thread.currentThread().isInterrupted()) throw new CancellationException();
    }

    private static boolean isDirectory(FileData f)
    {
        try { return f.getFlags().contains(EDepotFileFlag.Directory); }
        catch (Throwable t) { return false; }
    }

    private static int fetch(Client cdn, int depotId, byte[] key, List<Server> servers, DepotManifest manifest,
                             Filter filter, File dir, Listener listener) throws Exception
    {
        List<FileData> wanted = new ArrayList<>();
        long total = 0;
        for (FileData f : manifest.getFiles())
        {
            String name = f.getFileName().replace('\\', '/');
            if (name.contains("../") || name.startsWith("/")) continue; // never outside dir
            if (isDirectory(f)) { new File(dir, name).mkdirs(); continue; }
            if (!filter.wants(name)) continue;
            if (wanted.size() < 5) // which depot a single-file pick (Lossless.dll) comes from
                LauncherLog.log("Steam depot " + depotId + ": " + name + " (" + f.getTotalSize() + " bytes)");
            wanted.add(f);
            total += f.getTotalSize();
        }
        final long totalBytes = total;
        final AtomicLong done = new AtomicLong();
        final AtomicInteger nextServer = new AtomicInteger();
        final java.util.concurrent.atomic.AtomicReference<Exception> failure = new java.util.concurrent.atomic.AtomicReference<>();
        final AtomicInteger finished = new AtomicInteger();
        // Several files at once: most of a game's files are smaller than one chunk, and one at a
        // time would spend the download waiting on round trips.
        final java.util.concurrent.Semaphore open = new java.util.concurrent.Semaphore(OPEN_FILES);
        ExecutorService pool = Executors.newFixedThreadPool(WORKERS, r ->
        {
            Thread t = new Thread(r, "SteamDepot");
            t.setDaemon(true);
            return t;
        });
        try
        {
            // Finished by an earlier run, and still what Steam has: nothing to fetch.
            listener.status("Checking the files already here…");
            List<Future<Boolean>> current = new ArrayList<>();
            for (FileData f : wanted)
                current.add(pool.submit(() -> isCurrent(new File(dir, f.getFileName().replace('\\', '/')), f, listener)));
            List<FileData> todo = new ArrayList<>();
            int count = 0;
            long missing = 0;
            for (int i = 0; i < wanted.size(); i++)
            {
                FileData f = wanted.get(i);
                if (finished(current.get(i))) { done.addAndGet(f.getTotalSize()); count++; }
                else { todo.add(f); missing += f.getTotalSize(); }
            }
            listener.progress(done.get(), totalBytes);
            if (todo.isEmpty()) return count;
            dir.mkdirs();
            long free = dir.getUsableSpace();
            if (free > 0 && free < missing + (256L << 20))
                throw new IOException("Not enough free space: " + megabytes(missing) + " still to download, "
                    + megabytes(free) + " free.");

            for (FileData f : todo)
            {
                while (!open.tryAcquire(200, TimeUnit.MILLISECONDS))
                {
                    check(listener);
                    if (failure.get() != null) throw failure.get();
                }
                check(listener);
                if (failure.get() != null) throw failure.get();
                final String name = f.getFileName().replace('\\', '/');
                final File target = new File(dir, name), part = new File(dir, name + ".part");
                File parent = target.getParentFile();
                if (parent != null) parent.mkdirs();
                listener.status(shortName(name));
                final RandomAccessFile raf = new RandomAccessFile(part, "rw");
                final boolean resumed = raf.length() > 0;
                if (raf.length() != f.getTotalSize()) raf.setLength(f.getTotalSize());
                final FileChannel channel = raf.getChannel();
                final List<ChunkData> chunks = f.getChunks();
                final AtomicInteger left = new AtomicInteger(chunks.size());
                // Runs once, when the file's last chunk is in (or at once for an empty file).
                final Runnable complete = () ->
                {
                    try
                    {
                        channel.force(false);
                        raf.close();
                        target.delete();
                        if (!part.renameTo(target)) throw new IOException("Could not save " + name);
                        finished.incrementAndGet();
                    }
                    catch (Exception e) { failure.compareAndSet(null, e); }
                    finally { open.release(); }
                };
                if (chunks.isEmpty()) { complete.run(); continue; }
                for (ChunkData chunk : chunks)
                {
                    pool.execute(() ->
                    {
                        try
                        {
                            if (failure.get() == null)
                            {
                                chunk(cdn, depotId, key, servers, nextServer, chunk, channel, resumed, listener);
                                listener.progress(done.addAndGet(chunk.getUncompressedLength()), totalBytes);
                            }
                        }
                        catch (Exception e) { failure.compareAndSet(null, e); }
                        catch (Throwable t) { failure.compareAndSet(null, new IOException(t.toString())); }
                        finally
                        {
                            if (left.decrementAndGet() == 0)
                            {
                                if (failure.get() == null) complete.run();
                                else { try { raf.close(); } catch (IOException ignored) { } open.release(); }
                            }
                        }
                    });
                }
            }
            // Every file's permit is back when all of them are closed.
            while (!open.tryAcquire(OPEN_FILES, 200, TimeUnit.MILLISECONDS))
            {
                if (listener.cancelled()) failure.compareAndSet(null, new CancellationException());
            }
            if (failure.get() != null) throw failure.get();
            return count + finished.get();
        }
        finally
        {
            pool.shutdownNow();
        }
    }

    /** Whether a file is there and has the content the manifest names (its SHA-1). */
    private static boolean isCurrent(File file, FileData f, Listener listener) throws Exception
    {
        if (!file.isFile() || file.length() != f.getTotalSize()) return false;
        byte[] want = f.getFileHash();
        if (want == null || want.length != 20) return true;   // Steam gave none: the length has to do
        MessageDigest sha = MessageDigest.getInstance("SHA-1");
        byte[] buffer = new byte[(int) Math.max(1, Math.min(1 << 20, file.length()))];
        try (FileInputStream in = new FileInputStream(file))
        {
            int n;
            while ((n = in.read(buffer)) > 0) { check(listener); sha.update(buffer, 0, n); }
        }
        catch (IOException e) { return false; }   // cannot be read: fetch it again
        return Arrays.equals(sha.digest(), want);
    }

    private static boolean finished(Future<Boolean> f) throws Exception
    {
        try { return f.get(); }
        catch (ExecutionException e) { throw e.getCause() instanceof Exception ? (Exception) e.getCause() : e; }
    }

    /** One chunk into its place in the file, unless what is there already is that chunk. */
    private static void chunk(Client cdn, int depotId, byte[] key, List<Server> servers, AtomicInteger nextServer,
                              ChunkData chunk, FileChannel channel, boolean lookFirst, Listener listener) throws Exception
    {
        int length = chunk.getUncompressedLength();
        // With a depot key, JavaSteam wants room for the chunk as sent (its CompressedLength), and an
        // incompressible chunk (MOUSE's data.unity3d and bundles are compressed already) is sent
        // slightly larger than it is. Its error then wrongly says "since no depot key was provided".
        byte[] buffer = new byte[Math.max(length, chunk.getCompressedLength())];
        if (lookFirst && chunk.getChunkID() != null)
        {
            ByteBuffer have = ByteBuffer.wrap(buffer, 0, length);
            long at = chunk.getOffset();
            while (have.hasRemaining())
            {
                int n = channel.read(have, at + have.position());
                if (n <= 0) break;
            }
            if (!have.hasRemaining())
            {
                MessageDigest sha = MessageDigest.getInstance("SHA-1");
                sha.update(buffer, 0, length);
                if (Arrays.equals(sha.digest(), chunk.getChunkID())) return;
            }
        }
        // A busy content server answers 503 for a while; one bad answer must not end a 10 GB
        // download. Each try goes to the next server, waiting longer each time (about a minute
        // in all before the chunk, and with it the run, gives up).
        Exception last = null;
        for (int attempt = 0; attempt < CHUNK_TRIES; attempt++)
        {
            check(listener);
            Server server = servers.get(Math.floorMod(nextServer.getAndIncrement(), servers.size()));
            try
            {
                int written = cdn.downloadDepotChunkFuture(depotId, chunk, server, buffer, key).get(TIMEOUT, TimeUnit.SECONDS);
                if (written != length) throw new IOException("A chunk came back with the wrong length");
                ByteBuffer out = ByteBuffer.wrap(buffer, 0, written);
                long at = chunk.getOffset();
                while (out.hasRemaining()) channel.write(out, at + out.position());
                return;
            }
            catch (InterruptedException | CancellationException e) { throw new CancellationException(); }
            catch (Exception e)
            {
                last = e; // another content server, after a breath
                LauncherLog.log("  chunk try " + (attempt + 1) + "/" + CHUNK_TRIES + " on " + server.getHost() + ": " + e);
                try { Thread.sleep(Math.min(500L << attempt, 10_000L)); }
                catch (InterruptedException i) { throw new CancellationException(); }
            }
        }
        throw last != null ? last : new IOException("A chunk could not be downloaded");
    }

    private static String shortName(String name)
    {
        int slash = name.lastIndexOf('/');
        return slash < 0 ? name : name.substring(slash + 1);
    }

    static String megabytes(long bytes)
    {
        return bytes >= 1L << 30 ? String.format(Locale.ROOT, "%.2f GB", bytes / 1073741824.0)
            : String.format(Locale.ROOT, "%.0f MB", bytes / 1048576.0);
    }
}
