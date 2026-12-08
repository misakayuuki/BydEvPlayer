package local.byd.evplayer;

import java.lang.reflect.Method;

/** 系统接口反射的备用方式：普通反射拿不到时才启用。 */
final class Hidden {
    private static String result;

    private Hidden() {}

    /** @return "OK" 表示放行成功，否则返回失败原因。 */
    static synchronized String exempt() {
        if (result != null) return result;
        try {
            Method forName = Class.class.getDeclaredMethod("forName", String.class);
            Method getDeclaredMethod = Class.class.getDeclaredMethod("getDeclaredMethod", String.class, Class[].class);
            Class<?> vmRuntime = (Class<?>) forName.invoke(null, "dalvik.system.VMRuntime");
            Method getRuntime = (Method) getDeclaredMethod.invoke(vmRuntime, "getRuntime", null);
            Method setExemptions = (Method) getDeclaredMethod.invoke(vmRuntime, "setHiddenApiExemptions",
                    new Class<?>[] {String[].class});
            Object runtime = getRuntime.invoke(null);
            setExemptions.invoke(runtime, (Object) new String[] {"L"});
            result = "OK";
        } catch (Throwable t) {
            result = Ref.desc(t);
        }
        return result;
    }
}
