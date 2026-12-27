package tech.wenisch.napoli.cluster;

/** Sign-in cannot proceed. The message is shown to the person, so it must never contain credentials. */
public class LoginRejectedException extends RuntimeException {

    public LoginRejectedException(String message) {
        super(message);
    }
}
