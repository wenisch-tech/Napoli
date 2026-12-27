package tech.wenisch.napoli.cluster;

/** The cluster no longer accepts the session's credential. */
public class SessionExpiredException extends RuntimeException {

    public SessionExpiredException() {
        super("The cluster no longer accepts your credential. Sign in again.");
    }
}
