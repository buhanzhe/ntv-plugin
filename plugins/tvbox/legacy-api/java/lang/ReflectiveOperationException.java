package java.lang;

/**
 * Gson's ReflectionHelper has this type in a method signature. Dalvik verifies
 * the whole class, even though the method for Java records is never called here.
 */
public class ReflectiveOperationException extends Exception {
    public ReflectiveOperationException() {}
    public ReflectiveOperationException(String message) { super(message); }
    public ReflectiveOperationException(Throwable cause) { super(cause); }
    public ReflectiveOperationException(String message, Throwable cause) { super(message, cause); }
}
