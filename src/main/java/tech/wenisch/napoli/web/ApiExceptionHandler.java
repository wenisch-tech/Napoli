package tech.wenisch.napoli.web;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpSession;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;
import tech.wenisch.napoli.assistant.AssistantException;
import tech.wenisch.napoli.cluster.ClusterUnavailableException;
import tech.wenisch.napoli.cluster.LoginRejectedException;
import tech.wenisch.napoli.cluster.SessionExpiredException;
import tech.wenisch.napoli.editor.EditorException;

import java.util.Map;
import java.util.NoSuchElementException;

@RestControllerAdvice
public class ApiExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(ApiExceptionHandler.class);

    @ExceptionHandler(LoginRejectedException.class)
    ResponseEntity<Map<String, String>> rejected(LoginRejectedException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(SessionExpiredException.class)
    ResponseEntity<Map<String, String>> expired(SessionExpiredException e, HttpServletRequest request) {
        HttpSession session = request.getSession(false);
        if (session != null) {
            session.invalidate();
        }
        return error(HttpStatus.UNAUTHORIZED, e.getMessage());
    }

    @ExceptionHandler(ClusterUnavailableException.class)
    ResponseEntity<Map<String, String>> unavailable(ClusterUnavailableException e) {
        log.warn("Cluster unavailable: {}", e.getMessage());
        return error(HttpStatus.BAD_GATEWAY, e.getMessage());
    }

    @ExceptionHandler(EditorException.class)
    ResponseEntity<Map<String, String>> refused(EditorException e) {
        return error(e.status(), e.getMessage());
    }

    @ExceptionHandler(AssistantException.class)
    ResponseEntity<Map<String, String>> model(AssistantException e) {
        return error(HttpStatus.BAD_REQUEST, e.getMessage());
    }

    @ExceptionHandler(NoSuchElementException.class)
    ResponseEntity<Map<String, String>> missing(NoSuchElementException e) {
        return error(HttpStatus.NOT_FOUND, e.getMessage());
    }

    private static ResponseEntity<Map<String, String>> error(HttpStatus status, String message) {
        return ResponseEntity.status(status).body(Map.of("message", message));
    }
}
