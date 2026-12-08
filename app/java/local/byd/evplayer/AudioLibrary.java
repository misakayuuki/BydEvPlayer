package local.byd.evplayer;

import android.content.Context;
import android.database.Cursor;
import android.os.Build;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.provider.MediaStore;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;

/**
 * 找本机音频。两条路一起走，合并去重：
 *   1) 系统媒体库（MediaStore）——快，覆盖车机存储和已被索引的 U 盘 / SD 卡
 *   2) 直接遍历存储目录——补上媒体库还没索引到的文件
 */
final class AudioLibrary {
    private static final String[] EXT = {
            "mp3", "wav", "flac", "m4a", "aac", "ogg", "opus", "amr", "wma", "mid", "aiff", "ape"
    };
    private static final long TIME_BUDGET_MS = 20000;
    private static final int MAX_FILES = 5000;
    private static final int MAX_DEPTH = 8;

    private AudioLibrary() {}

    static boolean isAudio(String name) {
        int d = name.lastIndexOf('.');
        if (d < 0 || d == name.length() - 1) return false;
        String e = name.substring(d + 1).toLowerCase(Locale.ROOT);
        for (String x : EXT) {
            if (x.equals(e)) return true;
        }
        return false;
    }

    /** 同步扫描，请在后台线程调用。 */
    static List<Track> scan(Context ctx) {
        long t0 = android.os.SystemClock.elapsedRealtime();
        LinkedHashSet<String> paths = new LinkedHashSet<>();
        int fromDb = 0;
        // 路径 → {时长毫秒, 文件大小}，媒体库里有现成的就不用再解一遍文件头
        java.util.HashMap<String, long[]> meta = new java.util.HashMap<>();
        try (Cursor c = ctx.getContentResolver().query(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                new String[] {MediaStore.MediaColumns.DATA, MediaStore.Audio.AudioColumns.DURATION,
                        MediaStore.MediaColumns.SIZE}, null, null, null)) {
            if (c != null) {
                while (c.moveToNext()) {
                    String p = c.getString(0);
                    if (p != null && isAudio(p) && paths.add(p)) fromDb++;
                    if (p != null && !c.isNull(1)) {
                        meta.put(p, new long[] {c.getLong(1), c.isNull(2) ? 0 : c.getLong(2)});
                    }
                }
            }
        } catch (Throwable e) {
            L.tech("查媒体库失败：" + Ref.desc(e));
        }

        int before = paths.size();
        long deadline = System.currentTimeMillis() + TIME_BUDGET_MS;
        int[] seen = {0};
        List<File> roots = roots(ctx);
        for (File r : roots) {
            int n0 = paths.size();
            walk(r, 0, paths, deadline, seen);
            if (paths.size() != n0) L.tech("目录 " + r + "：找到 " + (paths.size() - n0) + " 个");
        }

        List<Track> out = new ArrayList<>();
        int probed = 0;
        for (String p : paths) {
            // 媒体库给出的路径不一定读得到（别的用户的、或已经被删了），逐个确认
            File f = new File(p);
            if (!f.canRead()) continue;
            Track t = new Track(f.getName(), p, null);
            long[] m = meta.get(p);
            if (m != null) {
                t.durMs = m[0];
                t.sizeBytes = m[1] > 0 ? m[1] : f.length();
            } else {
                t.sizeBytes = f.length();
                // 媒体库没收录的文件，读一次文件头拿时长；太多就不管了，免得扫描变慢
                if (probed < 200) {
                    t.durMs = durationOf(p);
                    probed++;
                }
            }
            out.add(t);
        }
        Collections.sort(out, new Comparator<Track>() {
            @Override
            public int compare(Track a, Track b) {
                return a.title.compareToIgnoreCase(b.title);
            }
        });
        L.line(L.Lv.INFO, "扫描完成：媒体库 " + fromDb + " 个，遍历目录新增 " + (paths.size() - before)
                + " 个，可读 " + out.size() + " 个，耗时 " + (android.os.SystemClock.elapsedRealtime() - t0) + " ms");
        return out;
    }

    /** 读文件头取时长（毫秒），读不了返回 -1。请在后台线程调用。 */
    private static long durationOf(String path) {
        android.media.MediaMetadataRetriever mmr = null;
        try {
            mmr = new android.media.MediaMetadataRetriever();
            mmr.setDataSource(path);
            String d = mmr.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION);
            return d == null ? -1 : Long.parseLong(d);
        } catch (Throwable e) {
            return -1;
        } finally {
            if (mmr != null) {
                try {
                    mmr.release();
                } catch (Throwable ignored) {
                    // 释放失败没有补救手段
                }
            }
        }
    }

    private static List<File> roots(Context ctx) {
        LinkedHashSet<File> roots = new LinkedHashSet<>();
        try {
            File ext = Environment.getExternalStorageDirectory();
            if (ext != null) roots.add(ext);
        } catch (Throwable ignored) {
            // 没有外部存储就走下面两条
        }
        if (Build.VERSION.SDK_INT >= 30) {
            try {
                StorageManager sm = ctx.getSystemService(StorageManager.class);
                if (sm != null) {
                    for (StorageVolume v : sm.getStorageVolumes()) {
                        File d = v.getDirectory();
                        if (d != null) roots.add(d);
                    }
                }
            } catch (Throwable ignored) {
                // 系统接口不给就退回到列 /storage
            }
        }
        try {
            File[] fs = new File("/storage").listFiles();
            if (fs != null) {
                for (File f : fs) {
                    String n = f.getName();
                    // emulated 上面已经按当前用户加过了；self 不是真实存储
                    if (!"emulated".equals(n) && !"self".equals(n)) roots.add(f);
                }
            }
        } catch (Throwable ignored) {
            // 列不出 /storage 就只扫上面拿到的
        }
        return new ArrayList<>(roots);
    }

    private static void walk(File dir, int depth, LinkedHashSet<String> out, long deadline, int[] seen) {
        if (depth > MAX_DEPTH || seen[0] > MAX_FILES || System.currentTimeMillis() > deadline) return;
        File[] fs = dir.listFiles();
        if (fs == null) return;
        for (File f : fs) {
            if (f.isDirectory()) {
                String n = f.getName();
                // 隐藏目录和每个 App 自己的数据目录不用看
                if (n.startsWith(".") || "Android".equals(n)) continue;
                walk(f, depth + 1, out, deadline, seen);
            } else if (isAudio(f.getName())) {
                seen[0]++;
                if (f.canRead()) out.add(f.getAbsolutePath());
            }
        }
    }
}
