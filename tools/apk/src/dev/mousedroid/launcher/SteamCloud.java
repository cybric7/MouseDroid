package dev.mousedroid.launcher;

import com.google.protobuf.ByteString;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.Deflater;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import java.util.zip.ZipOutputStream;

import in.dragonbra.javasteam.enums.EResult;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientBeginFileUpload_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientCommitFileUpload_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientDeleteFile_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_ClientFileDownload_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_EnumerateUserFiles_Request;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_EnumerateUserFiles_Response;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.CCloud_UserFile;
import in.dragonbra.javasteam.protobufs.steamclient.SteammessagesCloudSteamclient.ClientCloudFileUploadBlockDetails;
import in.dragonbra.javasteam.rpc.service.Cloud;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.SteamUnifiedMessages;
import in.dragonbra.javasteam.steam.handlers.steamunifiedmessages.callback.ServiceMethodResponse;

/**
 * Steam Cloud for one app over the Cloud unified service (ported from SilksongAndroid's
 * SteamCloudClient): list, download, upload, delete. File bodies go over plain HTTPS to the
 * URLs Steam hands out. Steam may store a file as a one-entry zip named "data".
 */
final class SteamCloud
{
    static final class CloudFile
    {
        final String path;      // as Steam names it, e.g. %WinAppDataLocalLow%Fumi Games/MOUSE/Save/save0.rsf
        final long size, timestamp;
        final String sha;       // hex SHA-1 of the raw content, lower case ("" if Steam sent none)

        CloudFile(String path, long size, long timestamp, String sha)
        {
            this.path = path; this.size = size; this.timestamp = timestamp;
            this.sha = sha == null ? "" : sha.toLowerCase();
        }
    }

    private final Cloud cloud;

    SteamCloud(SteamSession session)
    {
        cloud = session.client().getHandler(SteamUnifiedMessages.class).createService(Cloud.class);
    }

    List<CloudFile> list(int appId) throws Exception
    {
        List<CloudFile> all = new ArrayList<>();
        int start = 0;
        while (true)
        {
            ServiceMethodResponse<CCloud_EnumerateUserFiles_Response.Builder> r = cloud.enumerateUserFiles(
                CCloud_EnumerateUserFiles_Request.newBuilder().setAppid(appId).setStartIndex(start).setCount(500).build())
                .toFuture().get(30, TimeUnit.SECONDS);
            check(r.getResult(), "list the cloud files");
            List<CCloud_UserFile> files = r.getBody().getFilesList();
            for (CCloud_UserFile f : files)
                all.add(new CloudFile(f.getFilename(), f.getFileSize() & 0xffffffffL, f.getTimestamp(), f.getFileSha()));
            start += files.size();
            if (files.size() < 500) break;
        }
        return all;
    }

    byte[] download(int appId, String path) throws Exception
    {
        ServiceMethodResponse<CCloud_ClientFileDownload_Response.Builder> r = cloud.clientFileDownload(
            CCloud_ClientFileDownload_Request.newBuilder().setAppid(appId).setFilename(path).build())
            .toFuture().get(30, TimeUnit.SECONDS);
        check(r.getResult(), "download " + path);
        CCloud_ClientFileDownload_Response.Builder b = r.getBody();
        if (b.getUrlHost().isEmpty()) throw new Exception("Steam gave no download address for " + path);
        HttpURLConnection c = open((b.getUseHttps() ? "https://" : "http://") + b.getUrlHost() + b.getUrlPath(), "GET");
        for (CCloud_ClientFileDownload_Response.HTTPHeaders h : b.getRequestHeadersList())
            c.setRequestProperty(h.getName(), h.getValue());
        byte[] raw;
        try
        {
            int code = c.getResponseCode();
            if (code / 100 != 2) throw new Exception("HTTP " + code + " downloading " + path);
            try (InputStream in = c.getInputStream()) { raw = readAll(in); }
        }
        finally { c.disconnect(); }
        boolean zipped = b.getRawFileSize() > 0 && b.getRawFileSize() != b.getFileSize()
            && raw.length >= 4 && raw[0] == 'P' && raw[1] == 'K' && raw[2] == 3 && raw[3] == 4;
        byte[] data = zipped ? unzip(raw) : raw;
        if (b.getRawFileSize() > 0 && data.length != b.getRawFileSize())
            throw new Exception("Download of " + path + " is " + data.length + " bytes, expected " + b.getRawFileSize());
        return data;
    }

    /** Returns false if the cloud already held exactly this file, so nothing was sent. */
    boolean upload(int appId, String path, byte[] data, long timestamp) throws Exception
    {
        byte[] sha = sha1(data);
        byte[] body = zip(data);
        if (body.length >= data.length) body = data;
        ServiceMethodResponse<CCloud_ClientBeginFileUpload_Response.Builder> begin = cloud.clientBeginFileUpload(
            CCloud_ClientBeginFileUpload_Request.newBuilder()
                .setAppid(appId).setFilename(path)
                .setFileSize(body.length).setRawFileSize(data.length)
                .setFileSha(ByteString.copyFrom(sha)).setTimeStamp(timestamp)
                .setCanEncrypt(false).setIsSharedFile(false).build())
            .toFuture().get(30, TimeUnit.SECONDS);
        // DuplicateRequest: the cloud already has this name with this SHA-1 (seen with a phone save
        // identical to the PC's). No upload was started, so there is no lease to commit either.
        if (begin.getResult() == EResult.DuplicateRequest) return false;
        check(begin.getResult(), "start uploading " + path);
        boolean ok = false;
        try
        {
            for (ClientCloudFileUploadBlockDetails blk : begin.getBody().getBlockRequestsList())
            {
                byte[] part;
                if (blk.hasExplicitBodyData() && blk.getExplicitBodyData().size() > 0) part = blk.getExplicitBodyData().toByteArray();
                else
                {
                    part = new byte[blk.getBlockLength()];
                    System.arraycopy(body, (int) blk.getBlockOffset(), part, 0, part.length);
                }
                HttpURLConnection c = open((blk.getUseHttps() ? "https://" : "http://") + blk.getUrlHost() + blk.getUrlPath(),
                    blk.getHttpMethod() == 2 ? "POST" : "PUT");
                c.setRequestProperty("Content-Type", "application/octet-stream");
                for (ClientCloudFileUploadBlockDetails.HTTPHeaders h : blk.getRequestHeadersList())
                    c.setRequestProperty(h.getName(), h.getValue());
                c.setDoOutput(true);
                c.setFixedLengthStreamingMode(part.length);
                try
                {
                    try (OutputStream o = c.getOutputStream()) { o.write(part); }
                    int code = c.getResponseCode();
                    if (code / 100 != 2) throw new Exception("HTTP " + code + " uploading " + path);
                }
                finally { c.disconnect(); }
            }
            ok = true;
        }
        finally
        {
            // The commit must happen whatever the transfers do: Steam holds a lease on the name until
            // it does, and refuses new uploads of the file (TooManyPending) meanwhile. The transfer's
            // own error is the one that goes on from here.
            if (!ok)
                try { commit(appId, path, sha, false); }
                catch (Exception e) { LauncherLog.log("Cloud commit failed for " + path, e); }
        }
        // Only this makes it the cloud's file. Without Steam's yes it must not count as sent: the
        // sync would record it as agreed, and next time put the cloud's older save over this one.
        commit(appId, path, sha, true);
        return true;
    }

    private void commit(int appId, String path, byte[] sha, boolean transferred) throws Exception
    {
        ServiceMethodResponse<CCloud_ClientCommitFileUpload_Response.Builder> r = cloud.clientCommitFileUpload(
            CCloud_ClientCommitFileUpload_Request.newBuilder()
                .setAppid(appId).setFilename(path).setFileSha(ByteString.copyFrom(sha))
                .setTransferSucceeded(transferred).build())
            .toFuture().get(30, TimeUnit.SECONDS);
        if (!transferred) return;
        check(r.getResult(), "finish uploading " + path);
        if (r.getBody().hasFileCommitted() && !r.getBody().getFileCommitted())
            throw new Exception("Steam Cloud did not keep " + path);
    }

    void delete(int appId, String path) throws Exception
    {
        ServiceMethodResponse<?> r = cloud.clientDeleteFile(CCloud_ClientDeleteFile_Request.newBuilder()
            .setAppid(appId).setFilename(path).setIsExplicitDelete(true).build()).toFuture().get(30, TimeUnit.SECONDS);
        check(r.getResult(), "delete " + path);
    }

    // ── helpers ────────────────────────────────────────────────────────────────────────────

    static String hex(byte[] b)
    {
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(String.format("%02x", x));
        return s.toString();
    }

    static byte[] sha1(byte[] data) throws Exception
    {
        return MessageDigest.getInstance("SHA-1").digest(data);
    }

    private static void check(EResult r, String what) throws Exception
    {
        if (r != EResult.OK) throw new Exception("Steam Cloud could not " + what + " (" + r + ")");
    }

    private static HttpURLConnection open(String url, String method) throws Exception
    {
        HttpURLConnection c = (HttpURLConnection) new URL(url).openConnection();
        c.setRequestMethod(method);
        c.setConnectTimeout(30000);
        c.setReadTimeout(60000);
        return c;
    }

    private static byte[] readAll(InputStream in) throws Exception
    {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        byte[] buf = new byte[16384];
        int n;
        while ((n = in.read(buf)) > 0) o.write(buf, 0, n);
        return o.toByteArray();
    }

    private static byte[] unzip(byte[] z) throws Exception
    {
        try (ZipInputStream zin = new ZipInputStream(new ByteArrayInputStream(z)))
        {
            if (zin.getNextEntry() == null) throw new Exception("empty zip from Steam Cloud");
            return readAll(zin);
        }
    }

    private static byte[] zip(byte[] raw) throws Exception
    {
        ByteArrayOutputStream o = new ByteArrayOutputStream(raw.length / 2 + 256);
        try (ZipOutputStream z = new ZipOutputStream(o))
        {
            z.setLevel(Deflater.BEST_COMPRESSION);
            z.putNextEntry(new ZipEntry("data"));
            z.write(raw);
            z.closeEntry();
        }
        return o.toByteArray();
    }
}
