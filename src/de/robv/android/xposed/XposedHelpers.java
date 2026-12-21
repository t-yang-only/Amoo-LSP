package de.robv.android.xposed;

public final class XposedHelpers {

    public static void findAndHookMethod(Class<?> clazz, String methodName,
            Object... parameterTypesAndCallback) {
    }

    public static void findAndHookMethod(String className, ClassLoader classLoader, String methodName,
            Object... parameterTypesAndCallback) {
    }

    public static Class<?> findClass(String className, ClassLoader classLoader) {
        return null;
    }

    public static Object getStaticObjectField(Class<?> clazz, String fieldName) {
        return null;
    }

    public static Object getObjectField(Object obj, String fieldName) {
        return null;
    }

    public static Object callMethod(Object obj, String methodName, Object... args) {
        return null;
    }
}
