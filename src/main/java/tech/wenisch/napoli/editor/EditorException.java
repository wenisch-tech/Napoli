package tech.wenisch.napoli.editor;

import org.springframework.http.HttpStatus;

/** Why a draft cannot be used or a change was not made, in words for the person who asked. */
public class EditorException extends RuntimeException {

    private final HttpStatus status;

    public EditorException(HttpStatus status, String message) {
        super(message);
        this.status = status;
    }

    public EditorException(String message) {
        this(HttpStatus.BAD_REQUEST, message);
    }

    public HttpStatus status() {
        return status;
    }
}
