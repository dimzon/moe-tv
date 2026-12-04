package android.os;

/**
 * JVM-test stub. The mockable android.jar keeps the class but drops constructor arguments, so a
 * RemoteException built in a unit test has a null message — exactly the field whose remote stack
 * the crash-signature tests need to parse.
 */
public class RemoteException extends RuntimeException {
    public RemoteException() {
        super();
    }

    public RemoteException(String message) {
        super(message);
    }

    public RemoteException(String message, Throwable cause) {
        super(message, cause);
    }
}
