package io.github.shellmind;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.os.Build;

import org.json.JSONObject;
import java.io.File;
import java.io.IOException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Optional report from this running process. Never inspect downloads or other apps. */
final class RunningPackage {
    private RunningPackage() {}
    private static final long MAX = 256L * 1024 * 1024;
    private static final ExecutorService worker = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ShellMind-own-package");
        t.setDaemon(true);
        return t;
    });
    private static Snapshot cached;

    private static final class Snapshot {
        final File file;
        final long size, modified, updated;
        String digest;
        Snapshot(File file, long updated) throws IOException {
            this.file = file;
            size = file.length();
            modified = file.lastModified();
            this.updated = updated;
            if (!file.isFile() || !file.canRead() || size <= 0 || size > MAX || modified <= 0 || updated <= 0)
                throw new IOException("package_unavailable");
        }
        boolean same(Snapshot other) {
            return other != null && size == other.size && modified == other.modified
                    && updated == other.updated && file.equals(other.file);
        }
    }

    static boolean own(String name, String version, long code, String[] splits) {
        return BuildConfig.APPLICATION_ID.equals(name) && BuildConfig.VERSION_NAME.equals(version)
                && BuildConfig.VERSION_CODE == code && (splits == null || splits.length == 0);
    }

    static JSONObject frame(String digest, long size) throws Exception {
        if (size <= 0 || size > MAX || digest == null || !digest.matches("[a-f0-9]{64}"))
            throw new IOException("package_digest_unavailable");
        JSONObject payload = new JSONObject().put("packageName", BuildConfig.APPLICATION_ID)
                .put("versionName", BuildConfig.VERSION_NAME).put("versionCode", BuildConfig.VERSION_CODE)
                .put("size", size).put("sha256", digest);
        return new JSONObject().put("type", "mobile.installed_package").put("package", payload);
    }

    private static Snapshot readOwn(Context app) throws Exception {
        if (!BuildConfig.APPLICATION_ID.equals(app.getPackageName())) throw new IOException("not_this_package");
        PackageInfo info = app.getPackageManager().getPackageInfo(BuildConfig.APPLICATION_ID, 0);
        ApplicationInfo ai = info.applicationInfo;
        ApplicationInfo running = app.getApplicationInfo();
        long code = Build.VERSION.SDK_INT >= 28 ? info.getLongVersionCode() : info.versionCode;
        if (ai == null || running == null || !own(info.packageName, info.versionName, code, ai.splitSourceDirs)
                || (running.splitSourceDirs != null && running.splitSourceDirs.length != 0)
                || (info.splitNames != null && info.splitNames.length != 0))
            throw new IOException("unverified_or_split_package");
        String source = app.getPackageCodePath();
        if (source == null || !source.equals(ai.sourceDir) || !source.equals(running.sourceDir)
                || !new File(source).isAbsolute()) throw new IOException("package_changed");
        return new Snapshot(new File(source), info.lastUpdateTime);
    }

    // Neither package I/O nor hashing runs on the connection, UI or command worker.
    interface Channel {
        boolean current();
        void emit(JSONObject data);
    }
    static void report(Context app, Channel channel) {
        if (app == null || channel == null) return;
        worker.execute(() -> {
            try {
                if (!channel.current()) return;
                Snapshot before = readOwn(app);
                String digest = before.same(cached) ? cached.digest : AppSelfUpdater.computeFileSha256Hex(before.file);
                if (!channel.current() || !before.same(readOwn(app))) return;
                JSONObject report = frame(digest, before.size);
                before.digest = digest;
                cached = before;
                if (channel.current()) channel.emit(report);
            } catch (Exception ignored) { /* A report is optional; preserve the original conversation. */ }
        });
    }
}
