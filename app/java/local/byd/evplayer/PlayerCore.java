package local.byd.evplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.media.AudioFocusRequest;
import android.media.AudioManager;
import android.media.MediaPlayer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import java.util.ArrayList;
import java.util.List;

/**
 * 播放核心。所有 MediaPlayer 操作都在一条专用线程上执行，界面线程只收回调。
 *
 * 车外通道的申请 / 释放由 Session 负责；播放器用通道返回的那组音频属性来建。
 *
 * 通道只在真正出声时占着：通道被占着时系统会静音其它媒体，
 * 所以暂停、停止、列表播完都必须马上释放，否则车里的导航和音乐会没声。
 */
final class PlayerCore {
    interface Callback {
        /** 车外通道状态（给人看的一句话）。 */
        void onChannel(String state, boolean ok);

        /** 当前曲目下标（-1 = 没有）和是否正在出声。 */
        void onTrack(int index, boolean playing);

        void onProgress(int posMs, int durMs);
    }

    private final Context ctx;
    private final AudioManager am;
    private final HandlerThread thread = new HandlerThread("EvPlayer");
    private final Handler h;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Callback cb;

    private final List<Track> tracks = new ArrayList<>();

    private Session session;
    private boolean channelOpen;
    private volatile boolean external = true;
    private boolean forceInside;
    private int seekAfterStart = -1;
    private String cachedTone;
    /** 送去车外的数字电平（0~1）。车外喇叭功放有保护，电平高了会周期性掐断。 */
    private float outLevel = 1.0f;
    /** 均衡器设置（每段可调）。车外是小喇叭，低频压多少由用户自己调。 */
    private final EqSettings eq;
    private android.media.audiofx.Equalizer eqFx;
    /** 系统的响度增强音效：比目标安静的歌靠它提升（自带限幅，不会削波）。 */
    private android.media.audiofx.LoudnessEnhancer le;
    private final GainManager gain;
    /** 当前这首的归一化增益和手动微调（单位 0.1 dB），只在这条专用线程上读写。 */
    private int normDb10;
    private int trimDb;

    private MediaPlayer mp;
    private AudioFocusRequest focus;
    private int index = -1;
    private boolean playing;

    private final Runnable ticker = new Runnable() {
        @Override
        public void run() {
            final MediaPlayer p = mp;
            if (p == null || !playing) return;
            try {
                final int pos = p.getCurrentPosition();
                final int dur = p.getDuration();
                if (cb != null) {
                    ui.post(new Runnable() {
                        @Override
                        public void run() {
                            cb.onProgress(pos, dur);
                        }
                    });
                }
            } catch (Throwable ignored) {
                // 取进度失败就这一帧不更新
            }
            h.postDelayed(this, 500);
        }
    };

    PlayerCore(Context c) {
        ctx = c.getApplicationContext();
        am = ctx.getSystemService(AudioManager.class);
        gain = new GainManager(ctx);
        eq = new EqSettings(ctx);
        thread.start();
        h = new Handler(thread.getLooper());
    }

    GainManager gain() {
        return gain;
    }

    void setCallback(Callback c) {
        cb = c;
    }

    List<Track> getTracks() {
        synchronized (tracks) {
            return new ArrayList<>(tracks);
        }
    }

    void setTracks(final List<Track> t) {
        h.post(new Runnable() {
            @Override
            public void run() {
                synchronized (tracks) {
                    tracks.clear();
                    tracks.addAll(t);
                }
                index = -1;
            }
        });
    }

    void addTrack(final Track t) {
        h.post(new Runnable() {
            @Override
            public void run() {
                synchronized (tracks) {
                    tracks.add(t);
                }
            }
        });
    }

    void setExternal(final boolean on) {
        h.post(new Runnable() {
            @Override
            public void run() {
                external = on;
                if (!on) {
                    releaseChannel();
                    postChannel("车外播放：关（只在车内出声）", true);
                } else {
                    postChannel("车外播放：开（按播放时自动申请）", true);
                }
            }
        });
    }

    void play(final int i) {
        h.post(new Runnable() {
            @Override
            public void run() {
                start(i);
            }
        });
    }

    /** 播放 / 暂停合一。 */
    void togglePause() {
        h.post(new Runnable() {
            @Override
            public void run() {
                if (mp == null) {
                    if (!tracks.isEmpty()) start(Math.max(index, 0));
                    return;
                }
                if (playing) {
                    try {
                        mp.pause();
                    } catch (Throwable ignored) {
                        // 已经停了就算了
                    }
                    playing = false;
                    releaseChannel();   // 不出声就不该占着通道
                    postTrack();
                } else {
                    resume();
                }
            }
        });
    }

    void stop() {
        h.post(new Runnable() {
            @Override
            public void run() {
                stopPlayback();
            }
        });
    }

    void next() {
        h.post(new Runnable() {
            @Override
            public void run() {
                int n;
                synchronized (tracks) {
                    n = tracks.size();
                }
                if (n == 0) return;
                start((index + 1) % n);
            }
        });
    }

    void prev() {
        h.post(new Runnable() {
            @Override
            public void run() {
                int n;
                synchronized (tracks) {
                    n = tracks.size();
                }
                if (n == 0) return;
                int i = index - 1;
                if (i < 0) i = n - 1;
                start(i);
            }
        });
    }

    void seekTo(final int ms) {
        h.post(new Runnable() {
            @Override
            public void run() {
                if (mp == null) return;
                try {
                    mp.seekTo(ms);
                } catch (Throwable ignored) {
                    // 没在播放时拖动，忽略
                }
            }
        });
    }

    /** 调整系统媒体音量（车外扬声器跟着这一路音量走）。 */
    void volume(final int delta) {
        h.post(new Runnable() {
            @Override
            public void run() {
                if (am == null) return;
                try {
                    int cur = am.getStreamVolume(AudioManager.STREAM_MUSIC);
                    int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    int v = Math.max(0, Math.min(max, cur + delta));
                    am.setStreamVolume(AudioManager.STREAM_MUSIC, v, 0);
                    L.line(L.Lv.INFO, "媒体音量 " + v + " / " + max);
                } catch (Throwable e) {
                    L.line(L.Lv.WARN, "这台车机不让 App 调音量，请用车上的音量键");
                    L.tech(Ref.desc(Ref.root(e)));
                }
            }
        });
    }

    /** 退出界面时调用：停止播放、释放通道、结束线程。 */
    void release() {
        h.post(new Runnable() {
            @Override
            public void run() {
                stopPlayback();
                thread.quitSafely();
            }
        });
    }

    // ------------------------------------------------------------------ 内部，全部跑在专用线程

    private void start(int i) {
        Track t;
        synchronized (tracks) {
            if (i < 0 || i >= tracks.size()) return;
            t = tracks.get(i);
        }

        boolean inside = !external || forceInside;
        forceInside = false;
        AudioAttributes attrs = null;
        if (!inside) {
            attrs = openChannel();
            if (attrs == null) {
                L.line(L.Lv.WARN, "车外通道没打开，这一首改为车内播放");
                inside = true;
            }
        }
        if (inside) {
            attrs = new AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build();
        }

        MediaPlayer old = mp;
        mp = null;
        h.removeCallbacks(ticker);
        releasePlayer(old);

        MediaPlayer p = new MediaPlayer();
        try {
            p.setAudioAttributes(attrs);
            if (t.isAsset()) {
                p.setDataSource(cachedAsset(t));
            } else if (t.path != null) {
                p.setDataSource(t.path);
            } else {
                p.setDataSource(ctx, t.uri);
            }
            p.prepare();
            applyTone(p, t);
            p.setOnCompletionListener(new MediaPlayer.OnCompletionListener() {
                @Override
                public void onCompletion(MediaPlayer m) {
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            onTrackEnd();
                        }
                    });
                }
            });
            p.setOnErrorListener(new MediaPlayer.OnErrorListener() {
                @Override
                public boolean onError(MediaPlayer m, int what, int extra) {
                    L.line(L.Lv.BAD, "播放器报错 what=" + what + " extra=" + extra
                            + "（MEDIA_ERROR(1) + UNSUPPORTED(-1010) 多半是这个格式车机解不了）");
                    h.post(new Runnable() {
                        @Override
                        public void run() {
                            stopPlayback();
                        }
                    });
                    return true;
                }
            });
            p.start();
            mp = p;
            index = i;
            playing = true;
            if (seekAfterStart >= 0) {
                try {
                    p.seekTo(seekAfterStart);
                } catch (Throwable ignored) {
                    // 跳转失败就从头播
                }
                seekAfterStart = -1;
            }
            requestFocus(attrs);
            L.line(inside ? L.Lv.INFO : L.Lv.OK, (inside ? "车内播放：" : "车外播放：") + t.title);
            postTrack();
            h.post(ticker);
        } catch (Throwable e) {
            releasePlayer(p);
            releaseEq();
            L.line(L.Lv.BAD, "打不开这个文件：" + Ref.desc(Ref.root(e)));
            releaseChannel();
            playing = false;
            index = -1;
            postTrack();
        }
    }

    /**
     * 内置测试音先拷到缓存目录再按路径播。
     * 不用 AssetManager.openFd()：它只支持"未压缩"打包的资产，而本机的打包工具写出来的是 deflate，
     * 一调就 FileNotFoundException；按路径播则和打包方式无关。只在专用线程上调用。
     */
    private String cachedAsset(Track t) throws java.io.IOException {
        if (cachedTone != null && new java.io.File(cachedTone).canRead()) return cachedTone;
        String name = t.path.substring(Track.ASSET_PREFIX.length());
        java.io.File out = new java.io.File(ctx.getCacheDir(), name);
        java.io.InputStream in = ctx.getAssets().open(name);
        try {
            java.io.FileOutputStream fo = new java.io.FileOutputStream(out);
            try {
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) fo.write(buf, 0, n);
            } finally {
                fo.close();
            }
        } finally {
            in.close();
        }
        cachedTone = out.getAbsolutePath();
        return cachedTone;
    }

    /** 申请车外通道；成功返回应该用的 AudioAttributes，失败返回 null。 */
    private AudioAttributes openChannel() {
        if (channelOpen && session != null) {
            AudioAttributes a = session.attrsFk != null ? session.attrsFk : session.attrsSelf;
            if (a != null) return a;
        }
        postChannel("正在申请车外通道…", true);
        if (session == null) session = new Session(ctx);
        if (!session.methodsOk && !session.initClasses()) {
            postChannel("车外音频接口不可用，改车内播放", false);
            return null;
        }
        if (session.attrsFk == null) session.fetchFrameworkAttrs();
        if (session.attrsFk == null && !session.buildSelfAttrs()) {
            postChannel("车外音频属性不可用，改车内播放", false);
            return null;
        }
        if (!session.request()) {
            session.abandon();
            postChannel("车外通道申请被拒（原因看右侧日志）", false);
            return null;
        }
        if (!session.awaitReady(3000)) {
            session.abandon();
            postChannel("车外通道没就绪（原因看右侧日志）", false);
            return null;
        }
        channelOpen = true;
        postChannel("车外通道：已打开，声音从车外出", true);
        return session.attrsFk != null ? session.attrsFk : session.attrsSelf;
    }

    private void releaseChannel() {
        if (session != null && channelOpen) {
            session.abandon();
            channelOpen = false;
            postChannel("车外通道：已释放，车内媒体恢复正常", true);
        }
        if (focus != null) {
            try {
                am.abandonAudioFocusRequest(focus);
            } catch (Throwable ignored) {
                // 释放焦点失败没有补救手段
            }
            focus = null;
        }
    }

    private void resume() {
        if (mp == null) return;
        if (external) {
            AudioAttributes a = openChannel();
            if (a == null) {
                // 通道没申请到：换成车内属性从原位置重开，
                // 避免"带着车外标签却没占着通道"这种不确定的状态
                int pos = 0;
                try {
                    pos = mp.getCurrentPosition();
                } catch (Throwable ignored) {
                    // 取不到就从头
                }
                forceInside = true;
                seekAfterStart = pos;
                start(index);
                return;
            }
            requestFocus(a);
        }
        try {
            mp.start();
            playing = true;
            postTrack();
            h.removeCallbacks(ticker);
            h.post(ticker);
        } catch (Throwable e) {
            L.line(L.Lv.BAD, "继续播放失败：" + Ref.desc(Ref.root(e)));
        }
    }

    private void onTrackEnd() {
        int n;
        synchronized (tracks) {
            n = tracks.size();
        }
        if (index + 1 < n) {
            start(index + 1);      // 连着播下一首，通道不放手，省得来回申请
        } else {
            playing = false;
            releasePlayer(mp);
            releaseEq();
            mp = null;
            releaseChannel();
            postTrack();
            L.line(L.Lv.STEP, "列表播完了");
        }
    }

    private void stopPlayback() {
        h.removeCallbacks(ticker);
        releasePlayer(mp);
        releaseEq();
        mp = null;
        playing = false;
        index = -1;
        releaseChannel();
        postTrack();
    }

    /** 整体数字电平，立即作用到正在播的那一路上。 */
    void setOutLevel(final float v) {
        h.post(new Runnable() {
            @Override
            public void run() {
                outLevel = Math.max(0f, Math.min(1f, v));
                L.line(L.Lv.INFO, "总电平 " + Math.round(outLevel * 100) + "%");
                reapply();
            }
        });
    }

    /** 本曲微调：每次 1 dB，按歌曲分别记住。正数更响、负数更轻。 */
    void trimBy(final int deltaDb) {
        h.post(new Runnable() {
            @Override
            public void run() {
                if (mp == null || index < 0) {
                    L.line(L.Lv.WARN, "先播一首歌，再调这一首的音量");
                    return;
                }
                Track t;
                synchronized (tracks) {
                    if (index >= tracks.size()) return;
                    t = tracks.get(index);
                }
                trimDb = gain.adjustTrim(t, deltaDb);
                L.line(L.Lv.INFO, "本曲音量 " + GainManager.db10(trimDb * 10) + "（已记住，只对这一首）");
                applyTone(mp, t);
                postGain();
            }
        });
    }

    /** 响度归一开关；切换后立刻按新设置重算当前这首。 */
    void setNorm(final boolean on) {
        h.post(new Runnable() {
            @Override
            public void run() {
                gain.setNormEnabled(on);
                L.line(L.Lv.INFO, on ? "响度归一：开" : "响度归一：关");
                reapply();
            }
        });
    }

    /** 响度目标：每次 1 dB，所有歌都对齐到这个值。数值越大整体越响。 */
    void targetBy(final int deltaDb) {
        h.post(new Runnable() {
            @Override
            public void run() {
                int v = gain.adjustTarget(deltaDb);
                L.line(L.Lv.INFO, "响度目标 " + GainManager.db10(v) + "（所有歌都对齐到它）");
                reapply();
                postGain();
            }
        });
    }

    /** 分析结果有更新（后台刚分析完几首）时调用：让正在播的那首用上新结果。 */
    void refreshGain() {
        h.post(new Runnable() {
            @Override
            public void run() {
                reapply();
            }
        });
    }

    /** 当前这首歌的增益说明，给界面副标题用。在专用线程外调用时可能拿到上一首的值。 */
    String gainSummary() {
        if (!gain.normEnabled() || normDb10 == 0) {
            return trimDb == 0 ? "" : "本曲 " + (trimDb > 0 ? "+" : "") + trimDb + "dB";
        }
        return "归一 " + GainManager.db10(normDb10) + (trimDb == 0 ? "" : "，本曲 " + (trimDb > 0 ? "+" : "") + trimDb + "dB");
    }

    private void reapply() {
        if (mp == null || index < 0) return;
        synchronized (tracks) {
            if (index < tracks.size()) applyTone(mp, tracks.get(index));
        }
    }

    private void postGain() {
        if (cb == null) return;
        final int i = index;
        final boolean p = playing;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onTrack(i, p);
            }
        });
    }

    /** 均衡器信息：每段的中心频率和音效允许的电平范围，给设置面板用。 */
    static final class EqInfo {
        final int[] hz;
        final int minDb;
        final int maxDb;

        EqInfo(int[] hz, int minDb, int maxDb) {
            this.hz = hz;
            this.minDb = minDb;
            this.maxDb = maxDb;
        }
    }

    interface EqInfoCb {
        void onEqInfo(EqInfo info);
    }

    /** 这台车机均衡器的频段（已实测）；读不到音效信息时设置面板用它。 */
    static final int[] DEFAULT_BANDS = {60, 230, 910, 3600, 14000};

    EqSettings eq() {
        return eq;
    }

    /**
     * 读均衡器有几段、每段中心频率、可调范围。借一个临时播放器的音频会话来问，
     * 不影响正在播的那一路；结果在界面线程回调，读不到时回调 null。
     */
    void loadEqInfo(final EqInfoCb cb) {
        h.post(new Runnable() {
            @Override
            public void run() {
                final EqInfo info = probeEq();
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onEqInfo(info);
                    }
                });
            }
        });
    }

    private EqInfo probeEq() {
        MediaPlayer tmp = null;
        android.media.audiofx.Equalizer e = null;
        try {
            tmp = new MediaPlayer();
            e = new android.media.audiofx.Equalizer(0, tmp.getAudioSessionId());
            short n = e.getNumberOfBands();
            int[] hz = new int[n];
            for (short b = 0; b < n; b++) hz[b] = e.getCenterFreq(b) / 1000;
            short[] r = e.getBandLevelRange();
            // 单位是毫贝（1 dB = 100 mB），转成整 dB
            return new EqInfo(hz, r[0] / 100, r[1] / 100);
        } catch (Throwable t) {
            L.line(L.Lv.WARN, "读不到均衡器信息，设置面板按默认的 5 段显示");
            L.tech(Ref.desc(Ref.root(t)));
            return null;
        } finally {
            if (e != null) {
                try {
                    e.release();
                } catch (Throwable ignored) {
                    // 释放失败没有补救手段
                }
            }
            if (tmp != null) {
                try {
                    tmp.release();
                } catch (Throwable ignored) {
                    // 释放失败没有补救手段
                }
            }
        }
    }

    /** 均衡器总开关。 */
    void setEqEnabled(final boolean on) {
        h.post(new Runnable() {
            @Override
            public void run() {
                eq.setEnabled(on);
                L.line(L.Lv.INFO, on ? "均衡器：开" : "均衡器：关");
                reapply();
            }
        });
    }

    /** 调某一段（整 dB），立即作用到正在播的那一路上。 */
    void setEqBand(final int band, final int db) {
        h.post(new Runnable() {
            @Override
            public void run() {
                eq.setLevelDb(band, db);
                reapply();
            }
        });
    }

    /** 应用一个预设，并把均衡器信息回报给界面刷新。 */
    void applyEqPreset(final int lowDb, final EqInfoCb cb) {
        h.post(new Runnable() {
            @Override
            public void run() {
                EqInfo info = probeEq();
                eq.preset(info != null ? info.hz : DEFAULT_BANDS, lowDb);
                eq.setEnabled(true);
                L.line(L.Lv.INFO, "均衡器预设：250Hz 以下 " + EqSettings.db(lowDb));
                reapply();
                final EqInfo f = info;
                ui.post(new Runnable() {
                    @Override
                    public void run() {
                        cb.onEqInfo(f);
                    }
                });
            }
        });
    }

    /**
     * 给这一路声音整形，三层：
     *   1) 音量 = 总电平 × 10^((归一增益 + 本曲微调)/20)。衰减用播放器自己的音量；
     *      提升用系统的响度增强音效（自带限幅，不会削波），能提多少由音效决定。
     *   2) 均衡器：每段按用户的设置来，挂在播放器自己的音频会话上，只影响这一路。
     * 两个音效都只作用于这一路，不动车里的其它声音。
     */
    private void applyTone(MediaPlayer p, Track t) {
        int target = gain.targetDb10();
        normDb10 = gain.normGainDb10(t, target);
        trimDb = gain.trimDb(t);
        int totalDb10 = normDb10 + trimDb * 10;
        float amp = outLevel;
        int boostDb10 = 0;
        if (totalDb10 < 0) {
            amp *= (float) Math.pow(10, totalDb10 / 200.0);
        } else {
            boostDb10 = totalDb10;
        }
        try {
            p.setVolume(amp, amp);
        } catch (Throwable ignored) {
            // 设不上就按系统音量走
        }
        releaseFx();
        int acceptedDb10 = boostDb10 > 0 ? attachBoost(p, boostDb10) : 0;
        int left = gain.remainingDb10(t, target, acceptedDb10);
        if (left > 0) {
            L.line(L.Lv.WARN, "这一首离目标响度还差 " + GainManager.db10(left) + "：已经提升了 "
                    + GainManager.db10(acceptedDb10) + "，到音效的上限了，只能这么响");
        }
        if (!eq.enabled()) {
            L.line(L.Lv.INFO, "均衡器：关");
            return;
        }
        try {
            android.media.audiofx.Equalizer e = new android.media.audiofx.Equalizer(0, p.getAudioSessionId());
            short n = e.getNumberOfBands();
            short[] range = e.getBandLevelRange();
            int minDb = range[0] / 100;
            int maxDb = range[1] / 100;
            StringBuilder sb = new StringBuilder();
            for (short b = 0; b < n; b++) {
                int hz = e.getCenterFreq(b) / 1000;
                int level = eq.levelDb(b, hz, minDb, maxDb);
                e.setBandLevel(b, (short) (level * 100));
                sb.append(hz).append("Hz ").append(EqSettings.db(level)).append("; ");
            }
            e.setEnabled(true);
            eqFx = e;
            L.line(L.Lv.OK, "均衡器：开（" + n + " 段）" + sb);
        } catch (Throwable err2) {
            L.line(L.Lv.WARN, "这台车机上均衡器用不了，设置没有生效");
            L.tech(Ref.desc(Ref.root(err2)));
        }
    }

    /**
     * 挂上响度增强音效。先按需要的量去要；音效不接受就退到 +10 dB；
     * 还不行就放弃。@return 实际接受的提升量（0.1 dB），没挂上为 0。
     */
    private int attachBoost(MediaPlayer p, int wantDb10) {
        int[] tries = wantDb10 > 100 ? new int[] {wantDb10, 100} : new int[] {wantDb10};
        for (int attempt : tries) {
            android.media.audiofx.LoudnessEnhancer e = null;
            try {
                e = new android.media.audiofx.LoudnessEnhancer(p.getAudioSessionId());
                // 单位是毫贝：1 dB = 100 mB，内部单位 0.1 dB 要乘 10
                e.setTargetGain(attempt * 10);
                e.setEnabled(true);
                le = e;
                if (attempt < wantDb10) {
                    L.line(L.Lv.INFO, "响度增强最多只能提 " + GainManager.db10(attempt)
                            + "，这一首想要的是 " + GainManager.db10(wantDb10));
                }
                return attempt;
            } catch (Throwable err) {
                if (e != null) {
                    try {
                        e.release();
                    } catch (Throwable ignored) {
                        // 释放失败没有补救手段
                    }
                }
                if (attempt == tries[tries.length - 1]) {
                    L.line(L.Lv.WARN, "这台车机上响度增强音效用不了，这一首提不上去");
                    L.tech(Ref.desc(Ref.root(err)));
                }
            }
        }
        return 0;
    }

    private void releaseEq() {
        releaseFx();
    }

    /** 两个音效都挂在播放器的音频会话上，换歌或重新整形前必须放掉。 */
    private void releaseFx() {
        if (eqFx != null) {
            try {
                eqFx.release();
            } catch (Throwable ignored) {
                // 释放失败没有补救手段
            }
            eqFx = null;
        }
        if (le != null) {
            try {
                le.release();
            } catch (Throwable ignored) {
                // 释放失败没有补救手段
            }
            le = null;
        }
    }

    private void requestFocus(AudioAttributes a) {
        if (focus != null || am == null || a == null) return;
        try {
            AudioFocusRequest f = new AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                    .setAudioAttributes(a).build();
            int r = am.requestAudioFocus(f);
            if (r == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
                focus = f;
            } else {
                L.line(L.Lv.WARN, "没抢到音频焦点（返回 " + r + "），可能正在通话或被别的 App 占着");
            }
        } catch (Throwable e) {
            L.tech("抢音频焦点出错：" + Ref.desc(e));
        }
    }

    private static void releasePlayer(MediaPlayer p) {
        if (p == null) return;
        try {
            if (p.isPlaying()) p.stop();
        } catch (Throwable ignored) {
            // 没在播就算了
        }
        try {
            p.release();
        } catch (Throwable ignored) {
            // 释放失败没有补救手段
        }
    }

    private void postChannel(String text, boolean ok) {
        final String t = text;
        final boolean o = ok;
        if (cb == null) return;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onChannel(t, o);
            }
        });
    }

    private void postTrack() {
        final int i = index;
        final boolean p = playing;
        if (cb == null) return;
        ui.post(new Runnable() {
            @Override
            public void run() {
                if (cb != null) cb.onTrack(i, p);
            }
        });
    }
}
