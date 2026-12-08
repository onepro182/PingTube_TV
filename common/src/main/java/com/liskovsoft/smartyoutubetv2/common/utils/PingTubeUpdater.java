package com.liskovsoft.smartyoutubetv2.common.utils;

import android.content.Context;
import android.content.pm.PackageInfo;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;

import com.liskovsoft.sharedutils.helpers.DeviceHelpers;
import com.liskovsoft.sharedutils.helpers.FileHelpers;
import com.liskovsoft.sharedutils.helpers.Helpers;
import com.liskovsoft.sharedutils.locale.LocaleUtility;

import org.json.JSONArray;
import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.List;

/**
 * PingTube: own update flow. The old one downloaded the whole APK (about 28 MB) before telling that an update exists, in one go,
 * and gave up after 60 s: on a slow link the check looked frozen and never found the update. Here the check reads only the small
 * manifest (short timeouts), and the APK is downloaded only when the user taps Install, with progress and resume.
 */
public final class PingTubeUpdater {
    public static final class Info {
        public String versionName;
        public int versionCode;
        public List<String> changelog = new ArrayList<>();
        public String[] urls;
    }

    public interface CheckCallback {
        /** @param info null when the app is up to date */
        void onResult(Info info);
        void onError(String message);
    }

    public interface DownloadCallback {
        void onProgress(long doneBytes, long totalBytes);
        void onDone(String path);
        void onError(String message);
    }

    private static final int CONNECT_TIMEOUT_MS = 8_000;
    private static final int READ_TIMEOUT_MS = 15_000;
    private static final int MIN_APK_SIZE_BYTES = 1_000_000;
    private static final int MAX_ATTEMPTS = 4;
    private static final Handler sMain = new Handler(Looper.getMainLooper());
    private static volatile boolean sDownloading;

    private PingTubeUpdater() {
    }

    public static boolean isDownloading() {
        return sDownloading;
    }

    /** Reads the manifest on a background thread. The callback runs on the main thread. */
    public static void check(Context context, String[] manifestUrls, CheckCallback callback) {
        final Context app = context.getApplicationContext();
        Thread t = new Thread(() -> {
            Info info = null;
            String error = null;
            boolean got = false;

            for (String url : manifestUrls) {
                try {
                    String body = readText(url);
                    info = parse(app, body);
                    got = true;
                    break;
                } catch (Exception e) {
                    error = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                }
            }

            final Info result = info;
            final String err = error;
            final boolean ok = got;
            sMain.post(() -> {
                if (ok) {
                    callback.onResult(result);
                } else {
                    callback.onError(err != null ? err : "no manifest");
                }
            });
        }, "pingtube-update-check");
        t.setDaemon(true);
        t.start();
    }

    private static Info parse(Context context, String body) throws Exception {
        JSONObject root = new JSONObject(body);
        JSONObject pkg = root.getJSONObject("package");

        int bestCode = -1;
        String bestName = null;
        List<int[]> unused = new ArrayList<>();
        final int current = getCurrentVersionCode(context);
        List<String> changelog = new ArrayList<>();
        // version entries, newest first by versionCode
        List<JSONObject> versions = new ArrayList<>();
        JSONArray names = root.names();

        for (int i = 0; names != null && i < names.length(); i++) {
            String name = names.getString(i);
            if ("package".equals(name)) {
                continue;
            }
            JSONObject v = root.getJSONObject(name);
            v.put("versionName", name);
            versions.add(v);
            int code = v.getInt("versionCode");
            if (code > bestCode) {
                bestCode = code;
                bestName = name;
            }
        }

        if (bestCode <= current) {
            return null;
        }

        // newest first
        java.util.Collections.sort(versions, (a, b) -> Integer.compare(b.optInt("versionCode"), a.optInt("versionCode")));
        String lang = LocaleUtility.getCurrentLanguage(context);

        for (JSONObject v : versions) {
            if (v.optInt("versionCode") <= current) {
                continue;
            }
            JSONArray log = v.optJSONArray("changelog_" + lang);
            if (log == null) {
                log = v.optJSONArray("changelog");
            }
            for (int i = 0; log != null && i < log.length(); i++) {
                changelog.add(log.getString(i));
            }
        }

        Info info = new Info();
        info.versionName = bestName;
        info.versionCode = bestCode;
        info.changelog = changelog;
        info.urls = pickUrls(pkg);

        return info;
    }

    private static String[] pickUrls(JSONObject pkg) throws Exception {
        String abiKey = "downloadUrlList_" + DeviceHelpers.getPrimaryAbi();
        JSONArray arr = pkg.has(abiKey) ? pkg.getJSONArray(abiKey) : pkg.optJSONArray("downloadUrlList");
        List<String> urls = new ArrayList<>();

        if (arr != null) {
            for (int i = 0; i < arr.length(); i++) {
                urls.add(arr.getString(i));
            }
        } else if (pkg.has("downloadUrl")) {
            urls.add(pkg.getString("downloadUrl"));
        }

        return urls.toArray(new String[0]);
    }

    @SuppressWarnings("deprecation")
    private static int getCurrentVersionCode(Context context) throws Exception {
        PackageInfo pi = context.getPackageManager().getPackageInfo(context.getPackageName(), 0);
        return pi.versionCode;
    }

    private static HttpURLConnection open(String url, long rangeStart) throws Exception {
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setInstanceFollowRedirects(true);
        conn.setRequestProperty("User-Agent", "PingTube-Updater");
        conn.setRequestProperty("Accept-Encoding", "identity");
        if (rangeStart > 0) {
            conn.setRequestProperty("Range", "bytes=" + rangeStart + "-");
        }
        return conn;
    }

    private static String readText(String url) throws Exception {
        // Cache buster: GitHub raw is cached up to 5 min, a query string asks for its own copy only when the CDN honors it. Harmless.
        HttpURLConnection conn = open(url, 0);
        try {
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IllegalStateException("HTTP " + code);
            }
            try (InputStream in = conn.getInputStream()) {
                java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
                byte[] buf = new byte[4096];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    if (out.size() > 512 * 1024) {
                        throw new IllegalStateException("manifest too big");
                    }
                }
                return out.toString("UTF-8");
            }
        } finally {
            conn.disconnect();
        }
    }

    /** Downloads on a background thread, resuming a partial file. Callbacks run on the main thread. */
    public static void download(Context context, String[] urls, DownloadCallback callback) {
        if (sDownloading) {
            return;
        }
        sDownloading = true;
        final Context app = context.getApplicationContext();

        Thread t = new Thread(() -> {
            String path = null;
            String error = "no download url";

            try {
                File dir = FileHelpers.getCacheDir(app);
                if (dir == null) {
                    throw new IllegalStateException("no cache dir");
                }
                File part = new File(dir, "update.apk.part");
                File apk = new File(dir, "update.apk");

                for (String url : urls) {
                    for (int attempt = 1; attempt <= MAX_ATTEMPTS && path == null; attempt++) {
                        try {
                            downloadTo(url, part, callback);
                            if (!part.exists() || part.length() < MIN_APK_SIZE_BYTES) {
                                part.delete();
                                throw new IllegalStateException("file too small");
                            }
                            if (apk.exists()) {
                                apk.delete();
                            }
                            if (!part.renameTo(apk)) {
                                throw new IllegalStateException("rename failed");
                            }
                            @SuppressWarnings("deprecation")
                            PackageInfo arch = app.getPackageManager().getPackageArchiveInfo(apk.getPath(), 0);
                            if (arch == null || !app.getPackageName().equals(arch.packageName)) {
                                apk.delete();
                                throw new IllegalStateException("bad package");
                            }
                            path = apk.getPath();
                        } catch (Exception e) {
                            error = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
                            // keep the partial file: the next attempt resumes it
                            if ("IllegalStateException: bad package".equals(error) || "IllegalStateException: file too small".equals(error)) {
                                break;
                            }
                        }
                    }
                    if (path != null) {
                        break;
                    }
                }
            } catch (Exception e) {
                error = e.getClass().getSimpleName() + (e.getMessage() != null ? ": " + e.getMessage() : "");
            }

            final String resultPath = path;
            final String err = error;
            sDownloading = false;
            sMain.post(() -> {
                if (resultPath != null) {
                    callback.onDone(resultPath);
                } else {
                    callback.onError(err);
                }
            });
        }, "pingtube-update-download");
        t.setDaemon(true);
        t.start();
    }

    private static void downloadTo(String url, File part, DownloadCallback callback) throws Exception {
        long have = part.exists() ? part.length() : 0;
        HttpURLConnection conn = open(url, have);

        try {
            int code = conn.getResponseCode();
            boolean append;
            long total;

            if (code == 206) {
                append = true;
                total = have + conn.getContentLengthLong();
            } else if (code == 200) {
                append = false;
                have = 0;
                total = conn.getContentLengthLong();
            } else if (code == 416) {
                part.delete();
                throw new IllegalStateException("HTTP 416");
            } else {
                throw new IllegalStateException("HTTP " + code);
            }

            long done = have;
            long lastReport = 0;

            try (InputStream in = conn.getInputStream(); OutputStream out = new FileOutputStream(part, append)) {
                byte[] buf = new byte[32 * 1024];
                int n;
                while ((n = in.read(buf)) != -1) {
                    out.write(buf, 0, n);
                    done += n;
                    long now = System.currentTimeMillis();
                    if (now - lastReport > 3_000) {
                        lastReport = now;
                        final long d = done;
                        final long tt = total;
                        sMain.post(() -> callback.onProgress(d, tt));
                    }
                }
            }

            if (total > 0 && done < total) {
                throw new IllegalStateException("incomplete " + done + "/" + total);
            }
        } finally {
            conn.disconnect();
        }
    }

    public static void install(Context context, String apkPath) {
        Helpers.installPackage(context, apkPath);
    }
}
