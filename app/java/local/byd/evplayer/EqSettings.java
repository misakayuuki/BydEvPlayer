package local.byd.evplayer;

import android.content.Context;
import android.content.SharedPreferences;

/**
 * 均衡器设置：每一段一个电平（整 dB），加一个总开关。存在 SharedPreferences 里，重开不丢。
 * 车外是小喇叭，低频压得越多越不容易触发功放保护；具体压多少由用户自己调。
 */
final class EqSettings {
    private final SharedPreferences p;

    EqSettings(Context c) {
        // 和"车外播放"等设置放在同一个文件里；开关沿用旧键名，老用户的设置不丢
        p = c.getApplicationContext().getSharedPreferences("cfg", Context.MODE_PRIVATE);
    }

    boolean enabled() {
        return p.getBoolean("bassCut", true);
    }

    void setEnabled(boolean on) {
        p.edit().putBoolean("bassCut", on).apply();
    }

    /** 没调过的段按频段给默认值：250Hz 以下 -15 dB，400Hz 以下 -6 dB，其余 0。 */
    private static int defaultDb(int hz) {
        if (hz < 250) return -15;
        if (hz < 400) return -6;
        return 0;
    }

    /** 某一段的电平（整 dB），夹在音效允许的范围内。 */
    int levelDb(int band, int hz, int minDb, int maxDb) {
        int v = p.getInt("eq" + band, defaultDb(hz));
        if (v < minDb) v = minDb;
        if (v > maxDb) v = maxDb;
        return v;
    }

    void setLevelDb(int band, int db) {
        p.edit().putInt("eq" + band, db).apply();
    }

    /** 把所有段设成同一个值。 */
    void setAll(int[] hz, int db) {
        SharedPreferences.Editor e = p.edit();
        for (int b = 0; b < hz.length; b++) e.putInt("eq" + b, db);
        e.apply();
    }

    /** 预设：250Hz 以下压到 lowDb，250~400Hz 压它的一半，其余不动。 */
    void preset(int[] hz, int lowDb) {
        SharedPreferences.Editor e = p.edit();
        for (int b = 0; b < hz.length; b++) {
            int h = hz[b];
            int v;
            if (h < 250) {
                v = lowDb;
            } else if (h < 400) {
                v = lowDb / 2;
            } else {
                v = 0;
            }
            e.putInt("eq" + b, v);
        }
        e.apply();
    }

    static String db(int v) {
        return (v > 0 ? "+" : "") + v + "dB";
    }
}
