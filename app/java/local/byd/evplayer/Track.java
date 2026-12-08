package local.byd.evplayer;

import android.net.Uri;
import java.util.Locale;

/** 一个可播放条目：path / uri / asset 三者取其一。 */
final class Track {
    static final String ASSET_PREFIX = "asset:///";

    final String title;
    final String path;
    final Uri uri;
    /** 时长（毫秒），未知为 -1。 */
    long durMs = -1;
    /** 文件大小（字节），未知为 0。 */
    long sizeBytes;
    /** 副标题里的补充说明（例如"内置"）。 */
    String note;

    Track(String title, String path, Uri uri) {
        this.title = title;
        this.path = path;
        this.uri = uri;
    }

    static Track asset(String title, String assetName) {
        Track t = new Track(title, ASSET_PREFIX + assetName, null);
        t.durMs = 9950;
        t.note = "内置";
        return t;
    }

    boolean isAsset() {
        return path != null && path.startsWith(ASSET_PREFIX);
    }

    /** 列表里的第二行：时长 · 大小。 */
    String describe() {
        StringBuilder sb = new StringBuilder();
        if (durMs > 0) {
            int s = Math.round(durMs / 1000f);
            sb.append(String.format(Locale.US, "%d:%02d", s / 60, s % 60));
        }
        if (sizeBytes > 0) {
            if (sb.length() > 0) sb.append("  ·  ");
            if (sizeBytes >= 1024L * 1024L) {
                sb.append(String.format(Locale.US, "%.1f MB", sizeBytes / 1024.0 / 1024.0));
            } else {
                sb.append(String.format(Locale.US, "%d KB", sizeBytes / 1024));
            }
        }
        if (note != null) {
            if (sb.length() > 0) sb.append("  ·  ");
            sb.append(note);
        }
        return sb.length() > 0 ? sb.toString() : " ";
    }
}
