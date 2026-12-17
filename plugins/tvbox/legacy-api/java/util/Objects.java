package java.util;

/** API 19 methods for CatVod on older Dalvik. The platform class takes precedence. */
public final class Objects {
    private Objects() {}

    public static <T> T requireNonNull(T value) {
        if (value == null) throw new NullPointerException();
        return value;
    }

    public static <T> T requireNonNull(T value, String message) {
        if (value == null) throw new NullPointerException(message);
        return value;
    }

    public static boolean equals(Object a, Object b) {
        return a == b || (a != null && a.equals(b));
    }

    public static boolean deepEquals(Object a, Object b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        if (!a.getClass().isArray()) return a.equals(b);
        return Arrays.deepEquals(new Object[] {a}, new Object[] {b});
    }

    public static int hashCode(Object value) {
        return value == null ? 0 : value.hashCode();
    }

    public static int hash(Object... values) {
        return Arrays.hashCode(values);
    }

    public static String toString(Object value) {
        return String.valueOf(value);
    }

    public static String toString(Object value, String fallback) {
        return value == null ? fallback : value.toString();
    }

    public static <T> int compare(T a, T b, Comparator<? super T> comparator) {
        return a == b ? 0 : comparator.compare(a, b);
    }
}
