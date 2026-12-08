package local.byd.evplayer;

import android.Manifest;
import android.app.Activity;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.content.res.ColorStateList;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.ClipDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.LayerDrawable;
import android.graphics.drawable.StateListDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.text.TextUtils;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.AdapterView;
import android.widget.BaseAdapter;
import android.widget.Button;
import android.widget.Checkable;
import android.widget.LinearLayout;
import android.widget.ListView;
import android.widget.ScrollView;
import android.widget.SeekBar;
import android.widget.TextView;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 车外播放器（横屏车机界面）。
 *
 * 左栏整列是文件列表；右栏从上到下：状态卡 → 进度条 → 走带按钮 → 输出电平 → 开关。
 * 运行日志默认折叠成底部一行"最新消息"，点「日志」或那一行才展开。
 * 真正干活的都在 PlayerCore（专用线程）和 Session（车外通道的申请与释放）。
 */
public class MainActivity extends Activity implements PlayerCore.Callback {
    // ---- 配色：深色底 + 青绿强调，车机白天夜里都看得清 ----
    static final int C_BG = 0xFF0E1217;
    static final int C_PANEL = 0xFF171D26;
    static final int C_PANEL2 = 0xFF232C38;
    static final int C_ACCENT = 0xFF2BD4A4;
    static final int C_ACCENT_SOFT = 0xFF173A32;
    static final int C_TEXT = 0xFFE9EEF4;
    static final int C_SUB = 0xFF94A3B3;
    static final int C_ERR = 0xFFFF6B6B;

    private static final int REQ_STORAGE = 2001;
    private static final int REQ_PICK = 2002;

    /** 输出电平档位（百分比），从高到低。车外喇叭功放有保护，电平太高会周期性掐断。 */
    private static final int[] LEVELS = {100, 80, 65, 50, 40, 30, 20};
    /** 默认 50%：车外喇叭是给提示音和人声用的，满电平放音乐容易触发功放保护。 */
    private static final int DEFAULT_LEVEL_IDX = 3;

    private final ExecutorService scanner = Executors.newSingleThreadExecutor();
    /** 响度分析单独一条线程，不跟扫描抢，分析慢也不耽误重新扫描。 */
    private final ExecutorService analyzer = Executors.newSingleThreadExecutor();
    private volatile boolean analyzing;
    /** 列表里显示的全部条目，顺序和 ListView 一致。 */
    private final List<Track> shown = new ArrayList<>();
    /** 用「选文件」手动选进来的。 */
    private final List<Track> picked = new ArrayList<>();
    private Track builtin;

    /** 记住用户的设置：电平、低频削减、车外播放开关，重开 App 不丢。 */
    private SharedPreferences cfg;
    private PlayerCore core;
    private TrackAdapter adapter;
    private int levelIdx = DEFAULT_LEVEL_IDX;
    private int checkedIndex = -1;
    private boolean logOpen;
    private boolean dragging;
    private volatile boolean scanning;

    private TextView channelText;
    private TextView banner;
    private TextView subText;
    private View statusCard;
    private LinearLayout.LayoutParams statusLp;
    /** 状态卡里的两块：正在播放的信息，和点「均衡器」后显示的设置面板。两者只显示一个。 */
    private LinearLayout statusInner;
    private LinearLayout eqPanel;
    private Button chipEqOn;
    private int[] eqHz = PlayerCore.DEFAULT_BANDS;
    private int eqMinDb = -15;
    private int eqMaxDb = 15;
    private TextView[] eqValues;
    private TextView levelText;
    private TextView trimText;
    private TextView targetText;
    private TextView posText;
    private TextView durText;
    private TextView listTitle;
    private TextView strip;
    private TextView logView;
    private Button playBtn;
    private Button chipExt;
    private Button chipBass;
    private Button chipNorm;
    private Button chipLog;
    private SeekBar seek;
    private ListView list;
    private ScrollView logScroll;
    private LinearLayout.LayoutParams logScrollLp;

    // ------------------------------------------------------------------ 生命周期

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        getWindow().setStatusBarColor(C_BG);
        getWindow().setNavigationBarColor(C_BG);

        cfg = getSharedPreferences("cfg", MODE_PRIVATE);
        levelIdx = cfg.getInt("levelIdx", DEFAULT_LEVEL_IDX);
        if (levelIdx < 0 || levelIdx >= LEVELS.length) levelIdx = DEFAULT_LEVEL_IDX;

        buildUi();
        L.init(logView, logScroll);
        L.setStrip(strip);

        builtin = Track.asset("内置测试音（10 秒，不需要任何权限）", "test_tone.wav");
        shown.add(builtin);
        core = new PlayerCore(this);
        core.setCallback(this);
        core.setExternal(cfg.getBoolean("external", true));
        core.setOutLevel(LEVELS[levelIdx] / 100f);
        setChip(chipExt, cfg.getBoolean("external", true));
        setChip(chipBass, core.eq().enabled());
        setChip(chipNorm, core.gain().normEnabled());
        updateLevelText();
        updateTargetText();
        rebuildList();

        L.line(L.Lv.INFO, "点左侧列表里的一首开始播放；开着「车外播放」时声音从车外扬声器出");

        if (checkSelfPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
                == PackageManager.PERMISSION_GRANTED) {
            scan();
        } else {
            L.line(L.Lv.INFO, "需要存储权限才能找到本机的音乐文件，请在弹出的窗口里点允许");
            requestPermissions(new String[] {Manifest.permission.READ_EXTERNAL_STORAGE}, REQ_STORAGE);
        }
    }

    @Override
    protected void onDestroy() {
        core.release();
        scanner.shutdownNow();
        analyzer.shutdownNow();
        super.onDestroy();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQ_STORAGE) return;
        boolean ok = grantResults.length > 0 && grantResults[0] == PackageManager.PERMISSION_GRANTED;
        L.line(ok ? L.Lv.OK : L.Lv.BAD, ok
                ? "存储权限：已允许"
                : "存储权限：被拒绝。现在只能播内置测试音，或者用「选文件」手动选；要找本机音乐请去系统设置里开权限");
        if (ok) scan();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQ_PICK || resultCode != RESULT_OK || data == null || data.getData() == null) return;
        Uri u = data.getData();
        try {
            getContentResolver().takePersistableUriPermission(u, Intent.FLAG_GRANT_READ_URI_PERMISSION);
        } catch (Throwable ignored) {
            // 不是所有来源都支持持久授权，不支持就只在这一次有效
        }
        Track t = new Track("选择的文件：" + lastName(u), null, u);
        t.note = "手动选择";
        picked.add(t);
        shown.add(t);
        rebuildList();
        core.play(shown.size() - 1);
    }

    private static String lastName(Uri u) {
        String s = u.getLastPathSegment();
        if (s == null) s = u.toString();
        int slash = s.lastIndexOf('/');
        return slash >= 0 ? s.substring(slash + 1) : s;
    }

    // ------------------------------------------------------------------ 扫描

    private void scan() {
        if (scanning) return;
        scanning = true;
        core.stop();
        L.line(L.Lv.STEP, "开始扫描本机音频（车机存储、U 盘、SD 卡）…");
        scanner.execute(new Runnable() {
            @Override
            public void run() {
                final List<Track> found = AudioLibrary.scan(getApplicationContext());
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        scanning = false;
                        shown.clear();
                        shown.add(builtin);
                        shown.addAll(picked);
                        shown.addAll(found);
                        rebuildList();
                        if (listTitle != null) listTitle.setText("本机音频 · " + found.size() + " 首");
                        if (found.isEmpty()) {
                            L.line(L.Lv.WARN, "没找到本机音频文件。可以用「选文件」手动选一个，或者先播内置测试音试试通道");
                        } else {
                            L.line(L.Lv.OK, "找到 " + found.size() + " 个文件，点一首开始播放");
                        }
                        analyzeAll();
                    }
                });
            }
        });
    }

    /** 把还没分析过的歌逐首完整解码，算出响度。结果进缓存，文件不变就不用重算。 */
    private void analyzeAll() {
        if (analyzing) return;
        final List<Track> todo = new ArrayList<>();
        for (Track t : shown) {
            if (t.path != null && !t.isAsset() && !core.gain().isCached(t)) todo.add(t);
        }
        final int total = todo.size();
        if (total == 0) {
            core.refreshGain();
            return;
        }
        analyzing = true;
        L.line(L.Lv.STEP, "开始分析响度：" + total + " 首待分析（每首要完整解码一遍，在后台跑，不耽误播放）");
        final List<Track> snapshot = new ArrayList<>(shown);
        analyzer.execute(new Runnable() {
            @Override
            public void run() {
                int ok = 0;
                int bad = 0;
                for (Track t : todo) {
                    if (analyzer.isShutdown()) return;
                    Loudness.Result r = Loudness.analyze(t.path);
                    core.gain().put(t, r);
                    if (r != null) {
                        ok++;
                    } else {
                        bad++;
                    }
                    final int done = ok + bad;
                    if (done % 5 == 0 || done == total) {
                        final int okNow = ok;
                        runOnUiThread(new Runnable() {
                            @Override
                            public void run() {
                                L.line(L.Lv.INFO, "响度分析进度 " + done + " / " + total + "（成功 " + okNow + "）");
                                core.refreshGain();
                                if (adapter != null) adapter.notifyDataSetChanged();
                            }
                        });
                    }
                }
                final int okF = ok;
                final int badF = bad;
                // 报告库里最轻和最响是多少，方便决定目标值
                int lo = Integer.MAX_VALUE;
                int hi = Integer.MIN_VALUE;
                for (Track t : snapshot) {
                    Loudness.Result r = core.gain().result(t);
                    if (r != null) {
                        if (r.rmsDb10 < lo) lo = r.rmsDb10;
                        if (r.rmsDb10 > hi) hi = r.rmsDb10;
                    }
                }
                final int loF = lo;
                final int hiF = hi;
                runOnUiThread(new Runnable() {
                    @Override
                    public void run() {
                        analyzing = false;
                        String range = loF == Integer.MAX_VALUE ? "" : "；最轻 " + GainManager.db10(loF) + "，最响 " + GainManager.db10(hiF);
                        L.line(okF > 0 ? L.Lv.OK : L.Lv.WARN, "响度分析完成：成功 " + okF + " 首"
                                + (badF > 0 ? "，解不了 " + badF + " 首" : "") + range);
                        core.refreshGain();
                        if (adapter != null) adapter.notifyDataSetChanged();
                    }
                });
            }
        });
    }

    private void rebuildList() {
        if (adapter == null) return;
        checkedIndex = -1;
        list.clearChoices();
        adapter.notifyDataSetChanged();
        core.setTracks(shown);
    }

    // ------------------------------------------------------------------ PlayerCore 回调

    @Override
    public void onChannel(String state, boolean ok) {
        // 回调可能在界面销毁后才送达，控件不在就直接返回
        if (channelText == null) return;
        channelText.setText((ok ? "● " : "× ") + state);
        channelText.setTextColor(ok ? C_ACCENT : C_ERR);
    }

    @Override
    public void onTrack(int index, boolean playing) {
        if (banner == null || playBtn == null || list == null) return;
        if (index < 0 || index >= shown.size()) {
            banner.setText("点左侧列表里的一首开始");
            subText.setText(" ");
            trimText.setText("0dB");
            stylePlay(false, "播放");
            setChecked(-1);
            seek.setProgress(0);
            posText.setText("0:00");
            durText.setText("0:00");
            return;
        }
        Track t = shown.get(index);
        banner.setText(t.title);
        String gs = core.gainSummary();
        subText.setText(t.describe() + (gs.isEmpty() ? "" : "  ·  " + gs));
        int trim = core.gain().trimDb(t);
        trimText.setText((trim > 0 ? "+" : "") + trim + "dB");
        stylePlay(playing, playing ? "暂停" : "继续");
        setChecked(index);
        if (playing) list.smoothScrollToPosition(index);
    }

    private void setChecked(int index) {
        if (checkedIndex >= 0 && checkedIndex != index && checkedIndex < shown.size()) {
            list.setItemChecked(checkedIndex, false);
        }
        checkedIndex = index;
        if (index >= 0) list.setItemChecked(index, true);
    }

    private void stylePlay(boolean playing, String label) {
        playBtn.setText(label);
        playBtn.setTextColor(playing ? C_BG : C_TEXT);
        playBtn.setBackground(rounded(playing ? C_ACCENT : C_PANEL2, 12));
    }

    @Override
    public void onProgress(int posMs, int durMs) {
        if (seek == null || dragging) return;
        if (seek.getMax() != durMs && durMs > 0) seek.setMax(durMs);
        seek.setProgress(posMs);
        posText.setText(clock(posMs));
        durText.setText(clock(durMs));
    }

    private static String clock(int ms) {
        int s = Math.max(0, ms / 1000);
        return String.format(Locale.US, "%d:%02d", s / 60, s % 60);
    }

    // ------------------------------------------------------------------ 设置

    private void setLevel(int idx) {
        if (idx < 0 || idx >= LEVELS.length) return;
        levelIdx = idx;
        cfg.edit().putInt("levelIdx", idx).apply();
        updateLevelText();
        core.setOutLevel(LEVELS[idx] / 100f);
    }

    private void updateLevelText() {
        if (levelText != null) levelText.setText(LEVELS[levelIdx] + "%");
    }

    private void toggleLog() {
        logOpen = !logOpen;
        logScrollLp.weight = logOpen ? 1f : 0f;
        logScroll.setLayoutParams(logScrollLp);
        if (statusLp != null && statusCard != null) {
            statusLp.weight = logOpen ? 0f : 1f;
            statusCard.setLayoutParams(statusLp);
        }
        setChip(chipLog, logOpen);
    }

    // ------------------------------------------------------------------ 界面

    private int dp(float v) {
        return Math.round(v * getResources().getDisplayMetrics().density);
    }

    private GradientDrawable rounded(int color, float radiusDp) {
        GradientDrawable g = new GradientDrawable();
        g.setShape(GradientDrawable.RECTANGLE);
        g.setCornerRadius(dp(radiusDp));
        g.setColor(color);
        return g;
    }

    private TextView text(String s, float sp, int color, boolean bold) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(sp);
        t.setTextColor(color);
        if (bold) t.setTypeface(t.getTypeface(), Typeface.BOLD);
        t.setGravity(Gravity.CENTER_VERTICAL);
        return t;
    }

    /** 走带按钮：实心、白字，高度由父布局给。 */
    private Button button(String s, float sp) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(sp);
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        b.setTextColor(C_TEXT);
        b.setBackground(rounded(C_PANEL2, 12));
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        return b;
    }

    /** 圆形小按钮（电平 − / +）。 */
    private Button roundButton(String s) {
        Button b = new Button(this);
        b.setText(s);
        b.setTextSize(26);
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        b.setTextColor(C_TEXT);
        b.setBackground(rounded(C_PANEL2, 23));
        b.setPadding(0, 0, 0, 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        b.setGravity(Gravity.CENTER);
        return b;
    }

    /** 状态开关：开=青绿底深色字加实心圆点，关=深底灰字加空心圆点。 */
    private Button chip(String label) {
        Button b = new Button(this);
        b.setTag(label);
        b.setAllCaps(false);
        b.setTextSize(14);
        b.setTypeface(b.getTypeface(), Typeface.BOLD);
        b.setPadding(dp(4), 0, dp(4), 0);
        b.setMinWidth(0);
        b.setMinimumWidth(0);
        b.setMinHeight(0);
        b.setMinimumHeight(0);
        b.setStateListAnimator(null);
        return b;
    }

    /** 普通动作按钮（刷新、选文件）：不表示状态。 */
    private Button plainChip(String label) {
        Button b = chip(label);
        b.setText(label);
        b.setTextColor(C_TEXT);
        b.setBackground(rounded(C_PANEL2, 18));
        return b;
    }

    private void setChip(Button b, boolean on) {
        b.setText((on ? "● " : "○ ") + (String) b.getTag());
        b.setTextColor(on ? C_BG : C_SUB);
        b.setBackground(rounded(on ? C_ACCENT : C_PANEL2, 18));
    }

    private LinearLayout.LayoutParams side(int w, int h, float weight, int marginPx) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(w, h, weight);
        p.leftMargin = marginPx;
        p.rightMargin = marginPx;
        return p;
    }

    private LinearLayout.LayoutParams below(int heightDp, int gapDp) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(-1, heightDp > 0 ? dp(heightDp) : -2, 0f);
        p.topMargin = dp(gapDp);
        return p;
    }

    private LinearLayout row() {
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        return r;
    }

    private void buildUi() {
        LinearLayout root = new LinearLayout(this);
        root.setOrientation(LinearLayout.HORIZONTAL);
        root.setBackgroundColor(C_BG);
        root.setPadding(dp(14), dp(10), dp(14), dp(10));

        // ---------------- 左栏：整列都是列表 ----------------
        LinearLayout left = new LinearLayout(this);
        left.setOrientation(LinearLayout.VERTICAL);
        left.setBackground(rounded(C_PANEL, 16));
        left.setPadding(dp(4), dp(8), dp(4), dp(8));

        LinearLayout head = row();
        head.setPadding(dp(12), 0, dp(12), dp(4));
        listTitle = text("本机音频", 17, C_TEXT, true);
        head.addView(listTitle, new LinearLayout.LayoutParams(0, -2, 1f));
        head.addView(text("点一首播放", 13, C_SUB, false));
        left.addView(head, new LinearLayout.LayoutParams(-1, -2));

        adapter = new TrackAdapter();
        list = new ListView(this);
        list.setChoiceMode(ListView.CHOICE_MODE_SINGLE);
        list.setDivider(null);
        list.setSelector(new ColorDrawable(Color.TRANSPARENT));
        list.setCacheColorHint(Color.TRANSPARENT);
        list.setAdapter(adapter);
        list.setVerticalScrollBarEnabled(false);
        list.setFastScrollEnabled(true);
        list.setPadding(0, dp(4), 0, dp(8));
        list.setClipToPadding(false);
        list.setOnItemClickListener(new AdapterView.OnItemClickListener() {
            @Override
            public void onItemClick(AdapterView<?> parent, View view, int position, long id) {
                core.play(position);
            }
        });
        left.addView(list, new LinearLayout.LayoutParams(-1, 0, 1f));

        LinearLayout.LayoutParams leftLp = new LinearLayout.LayoutParams(0, -1, 0.37f);
        leftLp.rightMargin = dp(14);
        root.addView(left, leftLp);

        // ---------------- 右栏：正在播放 + 控制 ----------------
        LinearLayout right = new LinearLayout(this);
        right.setOrientation(LinearLayout.VERTICAL);

        // 状态卡在日志折叠时撑满剩余高度（内容垂直居中）；日志展开时收回紧凑高度，把空间让给日志
        statusCard = buildStatusCard();
        statusLp = below(0, 0);
        statusLp.weight = 1f;
        right.addView(statusCard, statusLp);
        right.addView(buildSeekRow(), below(32, 6));
        right.addView(buildTransport(), below(64, 10));
        right.addView(buildLevelRow(), below(60, 10));
        right.addView(buildTargetRow(), below(60, 10));
        right.addView(buildChipRow(), below(46, 10));

        // 日志面板：折叠时高度 0，由最底下的"最新一行"代替；展开时占满剩余高度
        logScroll = new ScrollView(this);
        logScroll.setBackground(rounded(C_PANEL, 16));
        logView = new TextView(this);
        logView.setTextSize(12);
        logView.setPadding(dp(14), dp(10), dp(14), dp(10));
        logScroll.addView(logView, new ScrollView.LayoutParams(-1, -2));
        logScrollLp = new LinearLayout.LayoutParams(-1, 0, 0f);
        logScrollLp.topMargin = dp(4);
        right.addView(logScroll, logScrollLp);

        strip = text("", 13, C_SUB, false);
        strip.setSingleLine(true);
        strip.setEllipsize(TextUtils.TruncateAt.END);
        strip.setPadding(dp(14), 0, dp(14), 0);
        strip.setBackground(rounded(C_PANEL, 12));
        strip.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleLog();
            }
        });
        LinearLayout.LayoutParams stripLp = new LinearLayout.LayoutParams(-1, dp(36), 0f);
        stripLp.topMargin = dp(4);
        right.addView(strip, stripLp);

        root.addView(right, new LinearLayout.LayoutParams(0, -1, 1f));
        setContentView(root);
    }

    private View buildStatusCard() {
        LinearLayout box = new LinearLayout(this);
        box.setOrientation(LinearLayout.VERTICAL);
        box.setBackground(rounded(C_PANEL, 16));

        // 正在播放的信息
        statusInner = new LinearLayout(this);
        statusInner.setOrientation(LinearLayout.VERTICAL);
        statusInner.setPadding(dp(22), dp(16), dp(22), dp(18));
        statusInner.setGravity(Gravity.CENTER_VERTICAL);
        channelText = text("● 车外播放：开（按播放时自动申请通道）", 14, C_ACCENT, false);
        channelText.setPadding(0, 0, 0, dp(6));
        banner = text("点左侧列表里的一首开始", 26, C_TEXT, true);
        banner.setMaxLines(2);
        banner.setEllipsize(TextUtils.TruncateAt.END);
        banner.setLineSpacing(0f, 1.15f);
        subText = text(" ", 14, C_SUB, false);
        subText.setSingleLine(true);
        subText.setEllipsize(TextUtils.TruncateAt.END);
        subText.setPadding(0, dp(6), 0, 0);
        statusInner.addView(channelText, new LinearLayout.LayoutParams(-1, -2));
        statusInner.addView(banner, new LinearLayout.LayoutParams(-1, -2));
        statusInner.addView(subText, new LinearLayout.LayoutParams(-1, -2));
        box.addView(statusInner, new LinearLayout.LayoutParams(-1, -1));

        // 均衡器设置面板：平时不显示，内容在打开时按车机实际的频段生成
        eqPanel = new LinearLayout(this);
        eqPanel.setOrientation(LinearLayout.VERTICAL);
        eqPanel.setPadding(dp(18), dp(12), dp(18), dp(12));
        eqPanel.setVisibility(View.GONE);
        box.addView(eqPanel, new LinearLayout.LayoutParams(-1, -1));
        return box;
    }

    /** 打开均衡器设置：日志要先收起，给面板腾地方。 */
    private void openEq() {
        if (eqPanel == null || statusInner == null) return;
        if (logOpen) toggleLog();
        statusInner.setVisibility(View.GONE);
        eqPanel.setVisibility(View.VISIBLE);
        eqPanel.removeAllViews();
        TextView loading = text("正在读取车机均衡器的频段…", 15, C_SUB, false);
        eqPanel.addView(loading, new LinearLayout.LayoutParams(-1, -2));
        core.loadEqInfo(new PlayerCore.EqInfoCb() {
            @Override
            public void onEqInfo(PlayerCore.EqInfo info) {
                buildEqPanel(info);
            }
        });
    }

    private void closeEq() {
        if (eqPanel == null || statusInner == null) return;
        statusInner.setVisibility(View.VISIBLE);
        eqPanel.setVisibility(View.GONE);
        setChip(chipBass, core.eq().enabled());
    }

    private void buildEqPanel(PlayerCore.EqInfo info) {
        if (eqPanel == null || eqPanel.getVisibility() != View.VISIBLE) return;
        eqHz = info != null ? info.hz : PlayerCore.DEFAULT_BANDS;
        eqMinDb = info != null ? info.minDb : -15;
        eqMaxDb = info != null ? info.maxDb : 15;
        eqPanel.removeAllViews();

        LinearLayout top = row();
        top.addView(text("均衡器设置", 20, C_TEXT, true), new LinearLayout.LayoutParams(0, -2, 1f));
        chipEqOn = chip("启用");
        setChip(chipEqOn, core.eq().enabled());
        chipEqOn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = !core.eq().enabled();
                setChip(chipEqOn, on);
                core.setEqEnabled(on);
            }
        });
        LinearLayout.LayoutParams onLp = new LinearLayout.LayoutParams(-2, dp(44));
        onLp.leftMargin = dp(4);
        onLp.rightMargin = dp(4);
        top.addView(chipEqOn, onLp);

        // 预设：250Hz 以下分别压到 0 / -6 / -12 / -18 dB
        String[] names = {"关", "轻", "中", "强"};
        final int[] lows = {0, -6, -12, -18};
        for (int i = 0; i < names.length; i++) {
            final int low = lows[i];
            Button b = plainChip(names[i]);
            b.setPadding(dp(16), 0, dp(16), 0);
            b.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    core.applyEqPreset(low, new PlayerCore.EqInfoCb() {
                        @Override
                        public void onEqInfo(PlayerCore.EqInfo info2) {
                            buildEqPanel(info2);
                        }
                    });
                }
            });
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, dp(44));
            lp.leftMargin = dp(4);
            lp.rightMargin = dp(4);
            top.addView(b, lp);
        }
        Button back = plainChip("返回");
        back.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                closeEq();
            }
        });
        LinearLayout.LayoutParams backLp = new LinearLayout.LayoutParams(-2, dp(44));
        backLp.leftMargin = dp(10);
        top.addView(back, backLp);
        LinearLayout.LayoutParams topLp = new LinearLayout.LayoutParams(-1, -2);
        eqPanel.addView(top, topLp);

        // 每段一列：频段名在上，下面横排「减  当前值  加」。纵排会让按钮被面板底边切掉。
        LinearLayout bands = new LinearLayout(this);
        bands.setOrientation(LinearLayout.HORIZONTAL);
        bands.setGravity(Gravity.CENTER_VERTICAL);
        eqValues = new TextView[eqHz.length];
        for (int b = 0; b < eqHz.length; b++) {
            final int band = b;
            LinearLayout col = new LinearLayout(this);
            col.setOrientation(LinearLayout.VERTICAL);
            col.setGravity(Gravity.CENTER_HORIZONTAL);
            String name = eqHz[b] >= 1000 ? (eqHz[b] / 1000) + "kHz" : eqHz[b] + "Hz";
            col.addView(text(name, 15, C_SUB, false), new LinearLayout.LayoutParams(-2, -2));

            LinearLayout ctl = new LinearLayout(this);
            ctl.setOrientation(LinearLayout.HORIZONTAL);
            ctl.setGravity(Gravity.CENTER_VERTICAL);
            Button minus = roundButton("-");
            minus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onBand(band, -1);
                }
            });
            ctl.addView(minus, new LinearLayout.LayoutParams(dp(46), dp(46)));
            TextView value = text("", 20, C_TEXT, true);
            value.setGravity(Gravity.CENTER);
            value.setSingleLine(true);
            eqValues[b] = value;
            ctl.addView(value, new LinearLayout.LayoutParams(0, dp(46), 1f));
            Button plus = roundButton("+");
            plus.setOnClickListener(new View.OnClickListener() {
                @Override
                public void onClick(View v) {
                    onBand(band, 1);
                }
            });
            ctl.addView(plus, new LinearLayout.LayoutParams(dp(46), dp(46)));

            col.addView(ctl, new LinearLayout.LayoutParams(-1, -2));
            LinearLayout.LayoutParams colLp = new LinearLayout.LayoutParams(0, -2, 1f);
            colLp.leftMargin = dp(6);
            colLp.rightMargin = dp(6);
            bands.addView(col, colLp);
        }
        LinearLayout.LayoutParams bandsLp = new LinearLayout.LayoutParams(-1, -2);
        bandsLp.topMargin = dp(10);
        eqPanel.addView(bands, bandsLp);
        refreshEqValues();

        TextView hint = text("数值越小这一频段越弱。车外是小喇叭，把低频（60 / 230Hz）压低一些不容易触发功放保护。", 12, C_SUB, false);
        LinearLayout.LayoutParams hintLp = new LinearLayout.LayoutParams(-1, -2);
        hintLp.topMargin = dp(8);
        eqPanel.addView(hint, hintLp);
    }

    private void refreshEqValues() {
        if (eqValues == null) return;
        for (int b = 0; b < eqValues.length; b++) {
            if (eqValues[b] != null) {
                eqValues[b].setText(EqSettings.db(core.eq().levelDb(b, eqHz[b], eqMinDb, eqMaxDb)));
            }
        }
    }

    private void onBand(int band, int delta) {
        int cur = core.eq().levelDb(band, eqHz[band], eqMinDb, eqMaxDb);
        int next = cur + delta;
        if (next < eqMinDb) next = eqMinDb;
        if (next > eqMaxDb) next = eqMaxDb;
        core.setEqBand(band, next);
        // 调了就把均衡器打开，不然调了没反应
        if (!core.eq().enabled()) {
            setChip(chipEqOn, true);
            core.setEqEnabled(true);
        }
        if (eqValues != null && band < eqValues.length && eqValues[band] != null) {
            eqValues[band].setText(EqSettings.db(next));
        }
    }

    private View buildSeekRow() {
        LinearLayout r = row();
        r.setPadding(dp(4), 0, dp(4), 0);
        posText = text("0:00", 13, C_SUB, false);
        durText = text("0:00", 13, C_SUB, false);

        seek = new SeekBar(this);
        seek.setMax(1);
        GradientDrawable track = rounded(C_PANEL2, 4);
        ClipDrawable prog = new ClipDrawable(rounded(C_ACCENT, 4), Gravity.LEFT, ClipDrawable.HORIZONTAL);
        LayerDrawable layers = new LayerDrawable(new Drawable[] {track, prog});
        layers.setId(0, android.R.id.background);
        layers.setId(1, android.R.id.progress);
        // 轨道只有 8dp 高，垂直居中；整条控件留 28dp 高方便手指点
        layers.setLayerHeight(0, dp(8));
        layers.setLayerHeight(1, dp(8));
        layers.setLayerGravity(0, Gravity.CENTER_VERTICAL);
        layers.setLayerGravity(1, Gravity.CENTER_VERTICAL);
        seek.setProgressDrawable(layers);
        GradientDrawable thumb = rounded(C_TEXT, 10);
        thumb.setSize(dp(20), dp(20));
        seek.setThumb(thumb);
        seek.setThumbOffset(dp(10));
        seek.setPadding(dp(10), 0, dp(10), 0);
        seek.setOnSeekBarChangeListener(new SeekBar.OnSeekBarChangeListener() {
            @Override
            public void onProgressChanged(SeekBar sb, int p, boolean fromUser) {
                if (fromUser) posText.setText(clock(p));
            }

            @Override
            public void onStartTrackingTouch(SeekBar sb) {
                dragging = true;
            }

            @Override
            public void onStopTrackingTouch(SeekBar sb) {
                dragging = false;
                core.seekTo(sb.getProgress());
            }
        });

        LinearLayout.LayoutParams posLp = new LinearLayout.LayoutParams(-2, -2);
        posLp.rightMargin = dp(10);
        r.addView(posText, posLp);
        r.addView(seek, new LinearLayout.LayoutParams(0, dp(28), 1f));
        LinearLayout.LayoutParams durLp = new LinearLayout.LayoutParams(-2, -2);
        durLp.leftMargin = dp(10);
        r.addView(durText, durLp);
        return r;
    }

    private View buildTransport() {
        LinearLayout r = row();
        Button prev = button("上一首", 17);
        playBtn = button("播放", 19);
        Button stop = button("停止", 17);
        Button next = button("下一首", 17);
        prev.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.prev();
            }
        });
        playBtn.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.togglePause();
            }
        });
        stop.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.stop();
            }
        });
        next.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.next();
            }
        });
        r.addView(prev, side(0, -1, 1f, dp(6)));
        r.addView(playBtn, side(0, -1, 1.4f, dp(6)));
        r.addView(stop, side(0, -1, 1f, dp(6)));
        r.addView(next, side(0, -1, 1f, dp(6)));
        stylePlay(false, "播放");
        return r;
    }

    private View buildLevelRow() {
        LinearLayout r = row();
        r.setPadding(dp(18), 0, dp(18), 0);
        r.setBackground(rounded(C_PANEL, 16));
        TextView label = text("总电平", 15, C_SUB, false);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(-2, -2);
        labelLp.rightMargin = dp(14);
        r.addView(label, labelLp);

        Button minus = roundButton("-");
        Button plus = roundButton("+");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setLevel(levelIdx + 1);
            }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                setLevel(levelIdx - 1);
            }
        });
        r.addView(minus, side(dp(46), dp(46), 0f, 0));
        levelText = text("", 24, C_TEXT, true);
        levelText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams levelLp = new LinearLayout.LayoutParams(dp(100), -2);
        levelLp.leftMargin = dp(6);
        r.addView(levelText, levelLp);
        LinearLayout.LayoutParams plusLp = side(dp(46), dp(46), 0f, 0);
        plusLp.leftMargin = dp(6);
        r.addView(plus, plusLp);

        // 本曲微调：按歌分别记住
        TextView trimLabel = text("本曲", 15, C_SUB, false);
        LinearLayout.LayoutParams trimLabelLp = new LinearLayout.LayoutParams(-2, -2);
        trimLabelLp.leftMargin = dp(26);
        trimLabelLp.rightMargin = dp(14);
        r.addView(trimLabel, trimLabelLp);
        Button trimMinus = roundButton("-");
        Button trimPlus = roundButton("+");
        trimMinus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.trimBy(-1);
            }
        });
        trimPlus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.trimBy(1);
            }
        });
        r.addView(trimMinus, side(dp(46), dp(46), 0f, 0));
        trimText = text("0dB", 22, C_TEXT, true);
        trimText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams trimLp = new LinearLayout.LayoutParams(dp(110), -2);
        trimLp.leftMargin = dp(6);
        r.addView(trimText, trimLp);
        LinearLayout.LayoutParams trimPlusLp = side(dp(46), dp(46), 0f, 0);
        trimPlusLp.leftMargin = dp(6);
        r.addView(trimPlus, trimPlusLp);

        TextView hint = text("本曲调整按歌记住", 12, C_SUB, false);
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        hint.setPadding(dp(16), 0, 0, 0);
        r.addView(hint, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    /** 响度目标行：所有歌都对齐到这个固定值，数值越大整体越响。 */
    private View buildTargetRow() {
        LinearLayout r = row();
        r.setPadding(dp(18), 0, dp(18), 0);
        r.setBackground(rounded(C_PANEL, 16));
        TextView label = text("响度目标", 15, C_SUB, false);
        LinearLayout.LayoutParams labelLp = new LinearLayout.LayoutParams(-2, -2);
        labelLp.rightMargin = dp(14);
        r.addView(label, labelLp);
        Button minus = roundButton("-");
        Button plus = roundButton("+");
        minus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.targetBy(-1);
                updateTargetText();
            }
        });
        plus.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                core.targetBy(1);
                updateTargetText();
            }
        });
        r.addView(minus, side(dp(46), dp(46), 0f, 0));
        targetText = text("", 24, C_TEXT, true);
        targetText.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams valueLp = new LinearLayout.LayoutParams(dp(110), -2);
        valueLp.leftMargin = dp(6);
        r.addView(targetText, valueLp);
        LinearLayout.LayoutParams plusLp = side(dp(46), dp(46), 0f, 0);
        plusLp.leftMargin = dp(6);
        r.addView(plus, plusLp);
        TextView hint = text("所有歌都对齐到这个响度，越大越响", 12, C_SUB, false);
        hint.setSingleLine(true);
        hint.setEllipsize(TextUtils.TruncateAt.END);
        hint.setPadding(dp(16), 0, 0, 0);
        r.addView(hint, new LinearLayout.LayoutParams(0, -2, 1f));
        return r;
    }

    private void updateTargetText() {
        if (targetText != null) targetText.setText(GainManager.db10(core.gain().targetDb10()));
    }

    private View buildChipRow() {
        LinearLayout r = row();
        chipExt = chip("车外播放");
        chipBass = chip("均衡器");
        chipNorm = chip("响度归一");
        Button refresh = plainChip("刷新");
        Button pick = plainChip("选文件");
        chipLog = chip("日志");

        chipExt.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = !cfg.getBoolean("external", true);
                cfg.edit().putBoolean("external", on).apply();
                setChip(chipExt, on);
                core.setExternal(on);
            }
        });
        chipBass.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                openEq();
            }
        });
        chipNorm.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                boolean on = !core.gain().normEnabled();
                setChip(chipNorm, on);
                core.setNorm(on);
            }
        });
        refresh.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                scan();
            }
        });
        pick.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                pick();
            }
        });
        chipLog.setOnClickListener(new View.OnClickListener() {
            @Override
            public void onClick(View v) {
                toggleLog();
            }
        });

        r.addView(chipExt, side(0, -1, 1f, dp(5)));
        r.addView(chipBass, side(0, -1, 1f, dp(5)));
        r.addView(chipNorm, side(0, -1, 1f, dp(5)));
        r.addView(refresh, side(0, -1, 0.9f, dp(5)));
        r.addView(pick, side(0, -1, 0.9f, dp(5)));
        r.addView(chipLog, side(0, -1, 0.9f, dp(5)));
        setChip(chipLog, false);
        return r;
    }

    private void pick() {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.addCategory(Intent.CATEGORY_OPENABLE);
        i.setType("audio/*");
        try {
            startActivityForResult(i, REQ_PICK);
        } catch (Throwable e) {
            L.line(L.Lv.BAD, "这台车机上没有系统文件选择器，用不了「选文件」");
            L.tech(Ref.desc(Ref.root(e)));
        }
    }

    // ------------------------------------------------------------------ 列表

    /**
     * 列表行。系统列表在单选模式下只对实现了 Checkable 的行设选中态，
     * 所以行容器要自己实现 Checkable，再把选中态映射成 activated 让配色生效。
     */
    private final class Row extends LinearLayout implements Checkable {
        private boolean checked;
        final TextView title;
        final TextView sub;

        Row() {
            super(MainActivity.this);
            setOrientation(LinearLayout.VERTICAL);
            setPadding(dp(14), dp(7), dp(10), dp(7));
            title = text("", 15, C_TEXT, false);
            title.setSingleLine(true);
            title.setEllipsize(TextUtils.TruncateAt.END);
            // 当前曲目：青绿加粗；其它：普通白字。跟着行的 activated 状态走。
            title.setTextColor(new ColorStateList(
                    new int[][] { {android.R.attr.state_activated}, {-android.R.attr.state_activated}},
                    new int[] {C_ACCENT, C_TEXT}));
            sub = text("", 12, C_SUB, false);
            sub.setSingleLine(true);
            sub.setEllipsize(TextUtils.TruncateAt.END);
            sub.setPadding(0, dp(2), 0, 0);
            addView(title, new LinearLayout.LayoutParams(-1, -2));
            addView(sub, new LinearLayout.LayoutParams(-1, -2));

            StateListDrawable bg = new StateListDrawable();
            bg.addState(new int[] {android.R.attr.state_pressed}, rounded(C_PANEL2, 10));
            bg.addState(new int[] {android.R.attr.state_activated}, rounded(C_ACCENT_SOFT, 10));
            bg.addState(new int[] {}, rounded(Color.TRANSPARENT, 10));
            setBackground(bg);
        }

        @Override
        public void setChecked(boolean c) {
            if (c == checked) return;
            checked = c;
            setActivated(c);
        }

        @Override
        public boolean isChecked() {
            return checked;
        }

        @Override
        public void toggle() {
            setChecked(!checked);
        }
    }

    private final class TrackAdapter extends BaseAdapter {
        @Override
        public int getCount() {
            return shown.size();
        }

        @Override
        public Object getItem(int position) {
            return shown.get(position);
        }

        @Override
        public long getItemId(int position) {
            return position;
        }

        @Override
        public View getView(int position, View convertView, ViewGroup parent) {
            Row r;
            if (convertView instanceof Row) {
                r = (Row) convertView;
            } else {
                r = new Row();
            }
            Track t = shown.get(position);
            r.title.setText(t.title);
            String sub = t.describe();
            // 分析过的歌在第二行末尾显示它的响度
            Loudness.Result lr = core == null ? null : core.gain().result(t);
            if (lr != null) sub += "  ·  响度 " + GainManager.db10(lr.rmsDb10);
            r.sub.setText(sub);
            return r;
        }
    }
}
