package local.byd.evplayer;

import android.content.Context;
import android.media.AudioAttributes;
import android.os.Handler;
import android.os.HandlerThread;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * 车外音频通道：取音频属性 → 申请 → 等就绪 → 释放。
 * 系统接口通过反射调用。正在出声时占着通道，不出声就释放。
 */
final class Session {
    final Context ctx;

    Class<?> clsBam, clsReq, clsCb;
    Constructor<?> ctorBam;
    Method mGet, mReq, mAb;
    Object bam;

    AudioAttributes attrsFk;   // 系统返回的
    AudioAttributes attrsSelf; // 自行构造的备选
    Object request;
    HandlerThread ht;
    CountDownLatch latch;

    static final int NO_RESULT = Integer.MIN_VALUE;
    int requestCode = NO_RESULT;
    Throwable reqError;
    boolean ready;
    boolean classesOk, methodsOk, selfOk, hiddenBypassed;

    Session(Context c) {
        ctx = c.getApplicationContext();
    }

    /** @return true 表示接口可用。 */
    boolean initClasses() {
        try {
            clsBam = Class.forName("android.media.BydAudioManager");
            clsReq = Class.forName("android.media.CarExternalAudioRequest");
            clsCb = Class.forName("android.media.CarExternalAudioRequest$Callback");
        } catch (Throwable e) {
            classesOk = false;
            L.line(L.Lv.BAD, "这台车机的系统里没有车外音频接口");
            L.tech(Ref.desc(e));
            return false;
        }
        classesOk = true;

        try {
            lookup();
            L.line(L.Lv.OK, "车外音频接口可用");
        } catch (Throwable e) {
            L.line(L.Lv.WARN, "直接调用拿不到接口方法，改用备用方式");
            L.tech(Ref.desc(e));
            String r = Hidden.exempt();
            if (!"OK".equals(r)) {
                methodsOk = false;
                L.line(L.Lv.BAD, "备用方式失败：" + r);
                return false;
            }
            try {
                lookup();
                hiddenBypassed = true;
                L.line(L.Lv.OK, "车外音频接口可用（备用方式）");
            } catch (Throwable e2) {
                methodsOk = false;
                L.line(L.Lv.BAD, "这版车机固件里没有这些接口");
                L.tech(Ref.desc(e2));
                return false;
            }
        }
        methodsOk = true;

        boolean itf = clsCb.isInterface();
        if (!itf) {
            L.line(L.Lv.BAD, "就绪回调接口与预期不符，无法使用");
        }
        return itf;
    }

    private void lookup() throws Exception {
        ctorBam = Ref.ctor(clsBam, Context.class);
        mGet = Ref.method(clsBam, "getAudioAttributes", int.class);
        mReq = Ref.method(clsBam, "requestCarExternalAudio", clsReq);
        mAb = Ref.method(clsBam, "abandonCarExternalAudio", clsReq);
    }

    /** 系统没有返回属性时这里是 null，当成一种明确的失败来讲。 */
    boolean fetchFrameworkAttrs() {
        try {
            if (bam == null) bam = ctorBam.newInstance(ctx);
            Object a = mGet.invoke(bam, 11002);
            if (a == null) {
                L.line(L.Lv.BAD, "系统没有返回车外音频属性");
                return false;
            }
            attrsFk = (AudioAttributes) a;
            L.line(L.Lv.OK, "已取得车外音频属性");
            return true;
        } catch (Throwable e) {
            e = Ref.root(e);
            L.line(L.Lv.BAD, (e instanceof SecurityException) ? "系统拒绝了取车外音频属性" : "取车外音频属性时出错");
            L.tech(Ref.desc(e));
            return false;
        }
    }

    /** 自行构造一份同样用途的音频属性，作为系统没给时的备选。 */
    boolean buildSelfAttrs() {
        try {
            AudioAttributes.Builder b = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA);
            try {
                Ref.method(AudioAttributes.Builder.class, "addTag", String.class).invoke(b, "EXTERNAL_VOICE");
            } catch (Throwable e) {
                Throwable r = Ref.root(e);
                if (!(r instanceof NoSuchMethodException)) throw e;
                L.line(L.Lv.WARN, "系统限制了该接口，改用备用方式");
                L.tech(Ref.desc(r));
                String h = Hidden.exempt();
                if (!"OK".equals(h)) throw new IllegalStateException("备用方式失败：" + h);
                hiddenBypassed = true;
                Ref.method(AudioAttributes.Builder.class, "addTag", String.class).invoke(b, "EXTERNAL_VOICE");
            }
            attrsSelf = b.build();
            selfOk = true;
            L.line(L.Lv.OK, "已构造车外音频属性（备用）");
            return true;
        } catch (Throwable e) {
            selfOk = false;
            L.line(L.Lv.BAD, "车外音频通道在这台车机上不可用");
            L.tech(Ref.desc(Ref.root(e)));
            return false;
        }
    }

    boolean request() {
        if (clsCb != null && !clsCb.isInterface()) {
            L.line(L.Lv.BAD, "就绪回调接口不可用，跳过申请");
            return false;
        }
        AudioAttributes use = attrsFk != null ? attrsFk : attrsSelf;
        if (use == null) {
            L.line(L.Lv.BAD, "没有可用的车外音频属性，跳过申请");
            return false;
        }
        try {
            if (bam == null) bam = ctorBam.newInstance(ctx);
            latch = new CountDownLatch(1);
            final CountDownLatch la = latch;
            Object cb = Proxy.newProxyInstance(clsCb.getClassLoader(), new Class<?>[] {clsCb},
                    new java.lang.reflect.InvocationHandler() {
                        @Override
                        public Object invoke(Object p, Method m, Object[] a) {
                            if (m.getName().equals("onCarExternalAudioReady")) {
                                la.countDown();
                                return null;
                            }
                            return defaultReturn(p, m, a);
                        }
                    });
            if (ht == null) {
                ht = new HandlerThread("EvPlayerExternalAudio");
                ht.start();
            }
            Constructor<?> cr = Ref.ctor(clsReq, AudioAttributes.class, Handler.class, clsCb);
            request = cr.newInstance(use, new Handler(ht.getLooper()), cb);
            Object r = mReq.invoke(bam, request);
            requestCode = ((Integer) r).intValue();
            if (requestCode == 0) {
                L.line(L.Lv.OK, "车外通道申请成功");
                return true;
            }
            L.line(L.Lv.BAD, "车外通道申请被拒绝（返回 " + requestCode + "）");
            return false;
        } catch (Throwable e) {
            e = Ref.root(e);
            reqError = e;
            L.line(L.Lv.BAD, (e instanceof SecurityException) ? "系统拒绝了车外通道申请" : "申请车外通道时出错");
            L.tech(Ref.desc(e));
            return false;
        }
    }

    private static Object defaultReturn(Object proxy, Method m, Object[] a) {
        String n = m.getName();
        if (n.equals("toString")) return "BydEvPlayerCallback";
        if (n.equals("hashCode")) return System.identityHashCode(proxy);
        if (n.equals("equals")) return Boolean.valueOf(proxy == a[0]);
        Class<?> rt = m.getReturnType();
        if (rt == boolean.class) return Boolean.FALSE;
        if (rt == int.class) return Integer.valueOf(0);
        if (rt == long.class) return Long.valueOf(0);
        if (rt == float.class) return Float.valueOf(0);
        if (rt == double.class) return Double.valueOf(0);
        if (rt == short.class) return Short.valueOf((short) 0);
        if (rt == byte.class) return Byte.valueOf((byte) 0);
        if (rt == char.class) return Character.valueOf((char) 0);
        return null;
    }

    /** 等就绪通知，最长等 ms 毫秒。 */
    boolean awaitReady(long ms) {
        if (requestCode != 0) {
            L.line(L.Lv.WARN, "申请没有成功，不等就绪通知");
            return false;
        }
        try {
            ready = latch.await(ms, TimeUnit.MILLISECONDS);
            if (ready) {
                L.line(L.Lv.OK, "车外通道已打开，可以播音了");
                return true;
            }
            L.line(L.Lv.BAD, (ms / 1000) + " 秒内车外通道没有就绪。"
                    + "常见原因：本车没有车外扬声器、车速不为 0、正在通话");
            return false;
        } catch (InterruptedException e) {
            L.line(L.Lv.WARN, "等待被中断（已停止）");
            return false;
        }
    }

    /** 释放车外通道。重复调用是安全的。 */
    void abandon() {
        if (request != null && mAb != null && bam != null) {
            try {
                mAb.invoke(bam, request);
                L.line(L.Lv.INFO, "已释放车外通道");
            } catch (Throwable e) {
                L.tech("释放车外通道失败：" + Ref.desc(Ref.root(e)));
            }
        }
        request = null;
        requestCode = NO_RESULT;
        if (ht != null) {
            ht.quitSafely();
            ht = null;
        }
    }
}
