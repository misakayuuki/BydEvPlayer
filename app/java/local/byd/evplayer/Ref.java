package local.byd.evplayer;

import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** 反射小工具：找方法 / 找构造、解包真实异常。类名不叫 R，避免和 aapt2 生成的 R 类重名。 */
final class Ref {
    private Ref() {}

    /** 走"按参数个数兜底"匹配到的次数（调试用）。 */
    static int fallbackHits;

    /** 反射调用失败时异常外面会包一层 InvocationTargetException，这里把它解掉，拿到真正的异常。 */
    static Throwable root(Throwable t) {
        Throwable c = t;
        while (c instanceof InvocationTargetException && c.getCause() != null) c = c.getCause();
        return c;
    }

    /** "类名: message"，用户要看的就是 requires android.permission.XXX 这种原文。 */
    static String desc(Throwable t) {
        Throwable r = root(t);
        String m = r.getMessage();
        return r.getClass().getName() + (m == null ? "（没有 message）" : ": " + m);
    }

    /**
     * 先按精确参数类型找，找不到就按"名字相同 + 参数个数相同"兜底。
     * getDeclaredMethod 只查本类，getInstance 这类方法常声明在父类上，所以要沿继承链往上找。
     */
    static Method method(Class<?> c, String name, Class<?>... params) throws NoSuchMethodException {
        NoSuchMethodException first = null;
        for (Class<?> k = c; k != null; k = k.getSuperclass()) {
            try {
                Method m = k.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException e) {
                if (first == null) first = e;
            }
            for (Method m : k.getDeclaredMethods()) {
                if (m.getName().equals(name) && m.getParameterCount() == params.length) {
                    m.setAccessible(true);
                    fallbackHits++;
                    return m;
                }
            }
        }
        throw first != null ? first : new NoSuchMethodException(c.getName() + "." + name);
    }

    static Constructor<?> ctor(Class<?> c, Class<?>... params) throws NoSuchMethodException {
        try {
            Constructor<?> k = c.getDeclaredConstructor(params);
            k.setAccessible(true);
            return k;
        } catch (NoSuchMethodException exact) {
            for (Constructor<?> k : c.getDeclaredConstructors()) {
                if (k.getParameterCount() == params.length) {
                    k.setAccessible(true);
                    fallbackHits++;
                    return k;
                }
            }
            throw exact;
        }
    }
}
