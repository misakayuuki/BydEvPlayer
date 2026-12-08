package local.byd.evplayer;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 响度归一 + 每首歌的音量记忆。数据都存在 SharedPreferences 里，重开 App 不丢。
 *
 * 归一化：所有歌都对齐到一个固定的"响度目标"（dBFS），和库里有什么歌无关。
 * 比目标响的歌衰减（走播放器自己的音量），比目标轻的歌提升（走系统的响度增强音效，
 * 它最多 +10 dB，自带限幅）。目标值本身可以调，它是唯一决定"整体多响"的旋钮。
 */
final class GainManager {
    /** 每首歌的手动微调范围。 */
    static final int TRIM_MIN_DB = -12;
    static final int TRIM_MAX_DB = 12;
    /**
     * 提升的"期望"上限：+24.0 dB。系统响度增强音效实际能给多少由它自己决定，
     * 播放核心会先按需要的量去要，音效不接受再退到 +10 dB。这里只是不让数字无限大。
     */
    static final int BOOST_WANT_MAX_DB10 = 240;
    /** 衰减的下限：-30 dB，再小就等于静音了。 */
    static final int CUT_MIN_DB10 = -300;
    /** 响度目标的可调范围：最低 -30 dB，最高 0 dBFS（数字满幅）。 */
    static final int TARGET_MIN_DB10 = -300;
    static final int TARGET_MAX_DB10 = 0;
    /** 默认目标：-9.0 dBFS（本工具自己的响度口径），正好落在常见流行乐 / 电音 Remix 的中心。 */
    static final int TARGET_DEFAULT_DB10 = -90;

    private final SharedPreferences p;

    GainManager(Context c) {
        p = c.getApplicationContext().getSharedPreferences("gain", Context.MODE_PRIVATE);
    }

    boolean normEnabled() {
        return p.getBoolean("norm", true);
    }

    void setNormEnabled(boolean on) {
        p.edit().putBoolean("norm", on).apply();
    }

    /** 响度目标（0.1 dB）。 */
    int targetDb10() {
        int v = p.getInt("target", TARGET_DEFAULT_DB10);
        if (v > TARGET_MAX_DB10) v = TARGET_MAX_DB10;
        if (v < TARGET_MIN_DB10) v = TARGET_MIN_DB10;
        return v;
    }

    /** 调整响度目标并保存。@return 调整后的值。 */
    int adjustTarget(int deltaDb) {
        int v = targetDb10() + deltaDb * 10;
        if (v > TARGET_MAX_DB10) v = TARGET_MAX_DB10;
        if (v < TARGET_MIN_DB10) v = TARGET_MIN_DB10;
        p.edit().putInt("target", v).apply();
        return v;
    }

    /** 一首歌的身份：本地文件用路径，手动选的用 uri。 */
    static String id(Track t) {
        if (t.path != null) return t.path;
        return t.uri == null ? "" : t.uri.toString();
    }

    /** 分析缓存的键：路径 + 大小 + 修改时间，文件被换掉就重算。 */
    private static String analysisKey(Track t) {
        if (t.path == null) return null;
        java.io.File f = new java.io.File(t.path);
        return "a:" + t.path + "|" + f.length() + "|" + f.lastModified();
    }

    /** 分析过但解不了的会记成 "bad"，所以"有缓存"和"有结果"是两回事。 */
    boolean isCached(Track t) {
        String k = analysisKey(t);
        return k != null && p.contains(k);
    }

    /** @return null 表示还没有可用的分析结果。 */
    Loudness.Result result(Track t) {
        String k = analysisKey(t);
        if (k == null || !p.contains(k)) return null;
        String[] parts = p.getString(k, "").split(",");
        if (parts.length != 2) return null;
        try {
            return new Loudness.Result(Integer.parseInt(parts[0]), Integer.parseInt(parts[1]));
        } catch (NumberFormatException e) {
            return null;
        }
    }

    void put(Track t, Loudness.Result r) {
        String k = analysisKey(t);
        if (k == null) return;
        p.edit().putString(k, r == null ? "bad" : r.rmsDb10 + "," + r.peakDb10).apply();
    }

    /** 这一首的归一化增益（0.1 dB）：目标响度减去它自己的响度。没开或没分析过为 0。 */
    int normGainDb10(Track t, int target) {
        if (!normEnabled()) return 0;
        Loudness.Result r = result(t);
        if (r == null) return 0;
        int g = target - r.rmsDb10;
        if (g > BOOST_WANT_MAX_DB10) g = BOOST_WANT_MAX_DB10;
        if (g < CUT_MIN_DB10) g = CUT_MIN_DB10;
        return g;
    }

    /**
     * 提升已经给到实际能给的量之后，离目标还差多少（0.1 dB）。
     * @param acceptedBoostDb10 音效实际接受的提升量；没提升传 0。
     */
    int remainingDb10(Track t, int target, int acceptedBoostDb10) {
        Loudness.Result r = result(t);
        if (r == null) return 0;
        int needed = target - r.rmsDb10;
        if (needed <= 0 || needed <= acceptedBoostDb10) return 0;
        return needed - acceptedBoostDb10;
    }

    /** 这一首的手动微调（整 dB），没调过为 0。 */
    int trimDb(Track t) {
        return p.getInt("t:" + id(t), 0);
    }

    /** 调整这一首的微调并保存。@return 调整后的值。 */
    int adjustTrim(Track t, int deltaDb) {
        int v = trimDb(t) + deltaDb;
        if (v < TRIM_MIN_DB) v = TRIM_MIN_DB;
        if (v > TRIM_MAX_DB) v = TRIM_MAX_DB;
        p.edit().putInt("t:" + id(t), v).apply();
        return v;
    }

    static String db10(int v) {
        String sign = v > 0 ? "+" : (v < 0 ? "-" : "");
        int a = Math.abs(v);
        return sign + (a / 10) + "." + (a % 10) + "dB";
    }
}
