package local.byd.evplayer;

import android.graphics.Typeface;
import android.os.Handler;
import android.os.Looper;
import android.text.SpannableStringBuilder;
import android.text.Spanned;
import android.text.style.ForegroundColorSpan;
import android.text.style.RelativeSizeSpan;
import android.text.style.StyleSpan;
import android.view.View;
import android.widget.ScrollView;
import android.widget.TextView;
import java.util.ArrayList;

/**
 * 界面日志。任何线程都能调，内部统一切到主线程刷新。
 *
 * 标记故意用 √ × ! i 这些 CJK 字体里一定有的字符，并且每个标记都带中文说明
 * （通过 / 失败 / 注意 / 信息），就算符号显示成方框也不会误读。
 */
final class L {
    enum Lv {
        // 深色界面用亮色
        OK("√ 通过  ", 0xFF4ADE80),
        BAD("× 失败  ", 0xFFFF6B6B),
        WARN("! 注意  ", 0xFFFFB020),
        INFO("i 信息  ", 0xFFB0BEC5),
        STEP("● ", 0xFF7FB3FF),
        RUN("~ ", 0xFFCF9FFF);

        final String mark;
        final int color;

        Lv(String mark, int color) {
            this.mark = mark;
            this.color = color;
        }
    }

    private static final int TECH_COLOR = 0xFF8A9AA8;
    private static final Handler UI = new Handler(Looper.getMainLooper());
    private static final ArrayList<String> PLAIN = new ArrayList<>();
    private static final Object LOCK = new Object();

    private static TextView tv;
    private static ScrollView sv;
    /** 可选：只显示"最新一行"的小条（日志面板折叠时用）。 */
    private static TextView strip;

    private L() {}

    static void init(TextView textView, ScrollView scrollView) {
        tv = textView;
        sv = scrollView;
    }

    static void setStrip(TextView stripView) {
        strip = stripView;
    }

    /** 一行"人话结论"：标记加粗，正文同色。 */
    static void line(final Lv lv, final String text) {
        android.util.Log.i("BydEvPlayer", lv.mark + text);
        add(lv.mark, text, lv.color, 1f);
    }

    /** 一行灰色小字的技术细节（异常原文、返回码、反射到的签名）。 */
    static void tech(String text) {
        android.util.Log.d("BydEvPlayer", text);
        add("      ", text, TECH_COLOR, 0.85f);
    }

    private static void add(final String mark, final String body, final int color, final float size) {
        synchronized (LOCK) {
            PLAIN.add(mark + body);
        }
        UI.post(new Runnable() {
            @Override
            public void run() {
                if (tv == null) return;
                SpannableStringBuilder old = tv.getText() instanceof SpannableStringBuilder
                        ? (SpannableStringBuilder) tv.getText() : new SpannableStringBuilder(tv.getText());
                // TextView 会往它持有的 Spannable 里塞自己的 span，所以每次都基于副本追加，不共用对象。
                SpannableStringBuilder buf = new SpannableStringBuilder(old);
                int s0 = buf.length();
                buf.append(mark);
                buf.setSpan(new ForegroundColorSpan(color), s0, buf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                buf.setSpan(new StyleSpan(Typeface.BOLD), s0, buf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                int s1 = buf.length();
                buf.append(body).append('\n');
                buf.setSpan(new ForegroundColorSpan(color), s1, buf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                if (size != 1f) {
                    buf.setSpan(new RelativeSizeSpan(size), s1, buf.length(), Spanned.SPAN_EXCLUSIVE_EXCLUSIVE);
                }
                tv.setText(buf);
                if (strip != null) {
                    strip.setText(mark.trim() + " " + body);
                    strip.setTextColor(color);
                }
                if (sv != null) {
                    sv.post(new Runnable() {
                        @Override
                        public void run() {
                            sv.fullScroll(View.FOCUS_DOWN);
                        }
                    });
                }
            }
        });
    }

    /** 导出用的纯文本。 */
    static String plain() {
        synchronized (LOCK) {
            StringBuilder sb = new StringBuilder();
            for (String s : PLAIN) sb.append(s).append('\n');
            return sb.toString();
        }
    }

    static int count() {
        synchronized (LOCK) {
            return PLAIN.size();
        }
    }

    static void clear() {
        synchronized (LOCK) {
            PLAIN.clear();
        }
        UI.post(new Runnable() {
            @Override
            public void run() {
                if (tv != null) tv.setText("");
            }
        });
    }
}
