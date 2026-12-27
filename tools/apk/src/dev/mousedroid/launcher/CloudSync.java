package dev.mousedroid.launcher;

import android.content.Context;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Date;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Two-way sync of MOUSE's save folder with Steam Cloud.
 *
 * Where things are:
 *   Windows  %USERPROFILE%/AppData/LocalLow/Fumi Games/MOUSE/Save/*.rsf   (Steam Auto-Cloud)
 *   Cloud    %WinAppDataLocalLow%Fumi Games/MOUSE/Save/<name>.rsf
 *   Android  Application.persistentDataPath/Save/ = <ext files>/Save/  (PlayerDataSerializer)
 * Save/ holds profile.rsf, its backup, save<N>.rsf and checkpoint<N>.rsf. Local/ holds per-machine
 * settings and is not in the cloud, so it is left alone here too.
 *
 * Deciding direction: the launcher remembers, per account, the SHA-1 each file had the last time
 * phone and cloud agreed (the "base"). A side whose content differs from the base has changed.
 * Only one side changed -> copy it over (or delete, if that side deleted it). Both changed ->
 * conflict, the user picks a side for the whole set (slots and profile belong together).
 * A phone with no save at all has lost them, not deleted them: the base is forgotten.
 * The cloud side's content is Steam's SHA-1 when it reports one. For MOUSE it reports none, so a
 * cloud file is known by the timestamp recorded with the base; a file whose timestamp is new is
 * downloaded once and compared by content (saves are small).
 *
 * Anything on the phone that is about to be overwritten or deleted is first copied to
 * <ext files>/SaveBackups/<time>/ (the newest 10 are kept).
 */
final class CloudSync
{
    static final int APP_ID = 2416450;
    static final String CLOUD_PREFIX = "%WinAppDataLocalLow%Fumi Games/MOUSE/Save/";
    private static final int KEEP_BACKUPS = 10;

    enum Mode { SYNC, CLOUD_WINS, PHONE_WINS }
    enum Action { NONE, DOWNLOAD, UPLOAD, DELETE_CLOUD, DELETE_LOCAL, CONFLICT }

    static final class Item
    {
        final String name;
        final File local;
        final SteamCloud.CloudFile cloud;   // null if not in the cloud
        final String localSha;              // null if not on the phone
        Action action;

        Item(String name, File local, SteamCloud.CloudFile cloud, String localSha)
        {
            this.name = name; this.local = local; this.cloud = cloud; this.localSha = localSha;
        }
    }

    static final class Plan
    {
        final List<Item> items = new ArrayList<>();
        String prefix = CLOUD_PREFIX;

        List<Item> with(Action a)
        {
            List<Item> r = new ArrayList<>();
            for (Item i : items) if (i.action == a) r.add(i);
            return r;
        }

        boolean writesPhone() { return !with(Action.DOWNLOAD).isEmpty() || !with(Action.DELETE_LOCAL).isEmpty(); }

        boolean nothingToDo()
        {
            for (Item i : items) if (i.action != Action.NONE) return false;
            return true;
        }

        /** Resolves every conflict towards one side. */
        void resolve(boolean cloudWins)
        {
            for (Item i : items)
            {
                if (i.action != Action.CONFLICT) continue;
                if (cloudWins) i.action = i.cloud == null ? Action.DELETE_LOCAL : Action.DOWNLOAD;
                else i.action = i.localSha == null ? Action.DELETE_CLOUD : Action.UPLOAD;
            }
        }

        String summary()
        {
            int d = with(Action.DOWNLOAD).size(), u = with(Action.UPLOAD).size();
            int dl = with(Action.DELETE_LOCAL).size(), dc = with(Action.DELETE_CLOUD).size();
            int c = with(Action.CONFLICT).size();
            List<String> parts = new ArrayList<>();
            if (d > 0) parts.add(d + " to download");
            if (u > 0) parts.add(u + " to upload");
            if (dl > 0) parts.add(dl + " removed on the phone (deleted in the cloud)");
            if (dc > 0) parts.add(dc + " removed from the cloud (deleted on the phone)");
            if (c > 0) parts.add(c + " in conflict");
            return parts.isEmpty() ? "already in sync" : String.join(", ", parts);
        }
    }

    static File saveDir(Context c) { return new File(c.getExternalFilesDir(null), "Save"); }

    static File backupRoot(Context c) { return new File(c.getExternalFilesDir(null), "SaveBackups"); }

    /** The save files on the phone by name; none when the game has not saved yet. */
    private static Map<String, File> localSaves(Context context) throws Exception
    {
        if (context.getExternalFilesDir(null) == null) throw new Exception("this phone's storage is not available right now");
        File dir = saveDir(context);
        File[] files = dir.listFiles();
        if (files == null && dir.exists()) throw new Exception("the save folder on this phone cannot be read");
        Map<String, File> locals = new HashMap<>();
        if (files != null)
            for (File f : files)
                if (f.isFile() && f.getName().endsWith(".rsf") && !f.getName().startsWith(".")) locals.put(f.getName(), f);
        return locals;
    }

    /**
     * Call this before the game starts. When the phone's saves are gone (the folder was deleted, say) the
     * record of the last sync goes too: with it, the next sync would take the new profile the game
     * is about to write for the newest one, and every save the game does not write for a deleted one.
     */
    static void beforeGame(Context context)
    {
        try { if (localSaves(context).isEmpty()) Manifest.forget(context); }
        catch (Exception e) { LauncherLog.log("Could not look at the phone's saves", e); }
    }

    // ── planning ───────────────────────────────────────────────────────────────────────────

    static Plan plan(Context context, SteamCloud cloud, String account, Mode mode) throws Exception
    {
        File dir = saveDir(context);
        Map<String, File> locals = localSaves(context);
        if (locals.isEmpty())
        {
            // The game never deletes its profile, so a phone without a single save has lost them; the
            // player did not delete them one by one. The record of the last sync would say they
            // did, and every save would be deleted from the cloud as well. Without it they come back.
            if (mode == Mode.PHONE_WINS) throw new Exception("there are no saves on this phone to put in Steam Cloud");
            Manifest.forget(context);
        }
        Plan plan = new Plan();

        List<SteamCloud.CloudFile> all = cloud.list(APP_ID);
        plan.prefix = derivePrefix(all);
        Map<String, SteamCloud.CloudFile> remote = new HashMap<>();
        for (SteamCloud.CloudFile f : all)
        {
            String rest = norm(f.path);
            if (!rest.startsWith(norm(plan.prefix))) continue;
            rest = rest.substring(norm(plan.prefix).length());
            if (rest.contains("/") || !rest.endsWith(".rsf")) continue;
            remote.put(rest, f);
        }
        LauncherLog.log("Cloud: " + all.size() + " file(s), " + remote.size() + " save file(s) under " + plan.prefix);

        Manifest base = Manifest.load(context, account);
        boolean baseChanged = false;
        TreeSet<String> names = new TreeSet<>(remote.keySet());
        names.addAll(locals.keySet());
        for (String n : names)
        {
            File lf = locals.get(n);
            SteamCloud.CloudFile cf = remote.get(n);
            String L = lf == null ? null : SteamCloud.hex(SteamCloud.sha1(Files.readAllBytes(lf.toPath())));
            Item it = new Item(n, lf != null ? lf : new File(dir, n), cf, L);
            String C = cf == null ? null : cloudId(cf, base);
            String M = base.sha(n);
            if (C != null && C.startsWith("time:") && L != null)
            {
                // Steam sent no SHA-1 and this is not a timestamp we recorded: read the file itself
                // (saves are a few hundred KB) rather than call it changed. When it matches a side
                // we know, its timestamp is recorded so the next sync need not read it again.
                try
                {
                    String real = SteamCloud.hex(SteamCloud.sha1(cloud.download(APP_ID, cf.path)));
                    if (real.equals(L) || real.equals(M)) { base.put(n, real, cf.timestamp); baseChanged = true; }
                    C = real;
                }
                catch (Exception e) { LauncherLog.log("  could not read " + n + " from the cloud to compare it", e); }
            }
            it.action = decide(mode, L, C, M);
            plan.items.add(it);
            if (it.action != Action.NONE)
                LauncherLog.log("  " + n + ": " + it.action + " (phone " + shortSha(L) + ", cloud " + shortSha(C) + ", last sync " + shortSha(M) + ")");
        }
        if (baseChanged) base.save();
        LauncherLog.log("Plan: " + plan.summary());
        return plan;
    }

    private static Action decide(Mode mode, String L, String C, String M)
    {
        if (L != null && C != null && L.equals(C)) return Action.NONE;
        if (mode == Mode.CLOUD_WINS) return C == null ? Action.DELETE_LOCAL : Action.DOWNLOAD;
        if (mode == Mode.PHONE_WINS) return L == null ? Action.DELETE_CLOUD : Action.UPLOAD;
        if (L == null && C == null) return Action.NONE;
        if (L != null && C != null)
        {
            if (M == null) return Action.CONFLICT;          // never synced: no way to tell who changed
            if (L.equals(M)) return Action.DOWNLOAD;        // only the cloud changed
            if (C.equals(M)) return Action.UPLOAD;          // only the phone changed
            return Action.CONFLICT;
        }
        if (C == null) // only on the phone
            return M != null && L.equals(M) ? Action.DELETE_LOCAL   // was synced, then deleted in the cloud
                 : M == null ? Action.UPLOAD : Action.CONFLICT;     // new on the phone / deleted in cloud but changed here
        // only in the cloud
        return M != null && C.equals(M) ? Action.DELETE_CLOUD       // was synced, then deleted on the phone
             : M == null ? Action.DOWNLOAD : Action.CONFLICT;
    }

    /** The cloud file's content id: Steam's SHA-1, or (if it sent none) a stand-in from its timestamp. */
    private static String cloudId(SteamCloud.CloudFile f, Manifest base)
    {
        if (!f.sha.isEmpty()) return f.sha;
        String n = f.path.substring(f.path.lastIndexOf('/') + 1);
        return base.cloudTime(n) == f.timestamp && base.sha(n) != null ? base.sha(n) : "time:" + f.timestamp;
    }

    // ── applying ───────────────────────────────────────────────────────────────────────────

    /** Returns the number of files that failed. */
    static int apply(Context context, SteamCloud cloud, String account, Plan plan) throws Exception
    {
        if (!plan.with(Action.CONFLICT).isEmpty()) throw new IllegalStateException("unresolved conflicts");
        File dir = saveDir(context);
        dir.mkdirs();
        if (plan.writesPhone()) backup(context, "before-download");

        Manifest base = Manifest.load(context, account);
        int failed = 0;
        Set<String> uploaded = new HashSet<>();
        for (Item it : plan.items)
        {
            try
            {
                switch (it.action)
                {
                    case NONE:
                        if (it.localSha != null && it.cloud != null) base.put(it.name, it.localSha, it.cloud.timestamp);
                        break;
                    case DOWNLOAD:
                    {
                        byte[] data = cloud.download(APP_ID, it.cloud.path);
                        String sha = SteamCloud.hex(SteamCloud.sha1(data));
                        if (!it.cloud.sha.isEmpty() && !sha.equals(it.cloud.sha))
                            throw new Exception("checksum mismatch");
                        File tmp = new File(dir, "." + it.name + ".part");
                        try (FileOutputStream o = new FileOutputStream(tmp)) { o.write(data); o.getFD().sync(); }
                        if (!tmp.renameTo(it.local)) { it.local.delete(); if (!tmp.renameTo(it.local)) throw new Exception("could not replace " + it.name); }
                        it.local.setLastModified(it.cloud.timestamp * 1000L);
                        base.put(it.name, sha, it.cloud.timestamp);
                        LauncherLog.log("  downloaded " + it.name + " (" + data.length + " bytes)");
                        break;
                    }
                    case UPLOAD:
                    {
                        byte[] data = Files.readAllBytes(it.local.toPath());
                        long ts = Math.max(1, it.local.lastModified() / 1000L);
                        String path = it.cloud != null ? it.cloud.path : plan.prefix + it.name;
                        boolean sent = cloud.upload(APP_ID, path, data, ts);
                        base.put(it.name, SteamCloud.hex(SteamCloud.sha1(data)), -1);
                        uploaded.add(it.name);
                        LauncherLog.log(sent ? "  uploaded " + it.name + " (" + data.length + " bytes)"
                                             : "  " + it.name + ": already in the cloud, identical");
                        break;
                    }
                    case DELETE_CLOUD:
                        cloud.delete(APP_ID, it.cloud.path);
                        base.remove(it.name);
                        LauncherLog.log("  removed " + it.name + " from the cloud");
                        break;
                    case DELETE_LOCAL:
                        if (!it.local.delete() && it.local.exists()) throw new Exception("could not delete " + it.name);
                        base.remove(it.name);
                        LauncherLog.log("  removed " + it.name + " from the phone");
                        break;
                    default:
                        break;
                }
            }
            catch (Exception e)
            {
                failed++;
                LauncherLog.log("  " + it.name + " FAILED", e);
            }
        }
        // Uploaded files: Steam stamps them itself; remember its timestamps (used only when Steam
        // reports no SHA-1 for a file). Steam sends no SHA-1 for MOUSE's saves at all, so a file
        // uploaded in this run is matched by name: what the cloud holds under it is what we sent.
        if (!uploaded.isEmpty())
        {
            try
            {
                for (SteamCloud.CloudFile f : cloud.list(APP_ID))
                {
                    String n = f.path.substring(f.path.lastIndexOf('/') + 1);
                    String sha = base.sha(n);
                    if (sha == null || !uploaded.contains(n)) continue;
                    if (f.sha.isEmpty() || sha.equals(f.sha)) base.put(n, sha, f.timestamp);
                }
            }
            catch (Exception e) { LauncherLog.log("(could not re-read cloud timestamps)", e); }
        }
        base.save();
        return failed;
    }

    /** Copies the phone's save files to SaveBackups/<time>-<why>/ and prunes old backups. */
    static File backup(Context context, String why) throws Exception
    {
        File[] files = saveDir(context).listFiles((d, n) -> n.endsWith(".rsf") && !n.startsWith("."));
        if (files == null || files.length == 0) return null;
        File root = backupRoot(context);
        File to = new File(root, new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(new Date()) + "-" + why);
        to.mkdirs();
        for (File f : files)
        {
            File t = new File(to, f.getName());
            Files.copy(f.toPath(), t.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
            t.setLastModified(f.lastModified());
        }
        File[] all = root.listFiles(File::isDirectory);
        if (all != null && all.length > KEEP_BACKUPS)
        {
            Arrays.sort(all);
            for (int i = 0; i < all.length - KEEP_BACKUPS; i++) deleteTree(all[i]);
        }
        LauncherLog.log("Backed up " + files.length + " save file(s) to " + to.getName());
        return to;
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    /** The cloud folder that holds profile.rsf (normally CLOUD_PREFIX). */
    private static String derivePrefix(List<SteamCloud.CloudFile> files)
    {
        String best = null;
        for (SteamCloud.CloudFile f : files)
        {
            String p = f.path.replace('\\', '/');
            if (!p.endsWith("/profile.rsf")) continue;
            String dir = p.substring(0, p.lastIndexOf('/') + 1);
            if (best == null || dir.length() < best.length()) best = dir;
        }
        return best != null ? best : CLOUD_PREFIX;
    }

    private static String norm(String p) { return p.replace('\\', '/').toLowerCase(Locale.ROOT); }

    private static String shortSha(String s) { return s == null ? "-" : s.length() > 8 ? s.substring(0, 8) : s; }

    private static void deleteTree(File f)
    {
        File[] kids = f.listFiles();
        if (kids != null) for (File k : kids) deleteTree(k);
        f.delete();
    }

    /** Per-account record of what each file was at the last agreement. */
    static final class Manifest
    {
        private final File file;
        private final JSONObject json;

        private Manifest(File file, JSONObject json) { this.file = file; this.json = json; }

        static Manifest load(Context c, String account)
        {
            File f = new File(c.getFilesDir(), "cloud-base-" + account.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9_.-]", "_") + ".json");
            JSONObject j = new JSONObject();
            try { if (f.isFile()) j = new JSONObject(new String(Files.readAllBytes(f.toPath()), "UTF-8")); }
            catch (Exception e) { LauncherLog.log("cloud sync record unreadable, starting over", e); }
            return new Manifest(f, j);
        }

        static void forget(Context c)
        {
            File[] fs = c.getFilesDir().listFiles((d, n) -> n.startsWith("cloud-base-"));
            if (fs != null) for (File f : fs) f.delete();
        }

        String sha(String name)
        {
            JSONObject o = json.optJSONObject(name);
            return o == null ? null : o.optString("sha", null);
        }

        long cloudTime(String name)
        {
            JSONObject o = json.optJSONObject(name);
            return o == null ? -1 : o.optLong("time", -1);
        }

        void put(String name, String sha, long cloudTime)
        {
            try { json.put(name, new JSONObject().put("sha", sha).put("time", cloudTime)); }
            catch (Exception ignored) {}
        }

        void remove(String name) { json.remove(name); }

        void save() throws Exception
        {
            File tmp = new File(file.getPath() + ".tmp");
            Files.write(tmp.toPath(), json.toString(1).getBytes("UTF-8"));
            if (!tmp.renameTo(file)) throw new Exception("could not save the cloud sync record");
        }

    }
}
