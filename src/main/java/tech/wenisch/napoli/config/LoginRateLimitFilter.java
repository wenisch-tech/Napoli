package tech.wenisch.napoli.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/** Limits how often one address may try to sign in. */
@Component
public class LoginRateLimitFilter extends OncePerRequestFilter {

    private static final long WINDOW_MILLIS = 60_000;

    private record Window(long start, int count) {
    }

    private final Map<String, Window> windows = new ConcurrentHashMap<>();
    private final int limit;

    public LoginRateLimitFilter(NapoliProperties properties) {
        this.limit = properties.loginAttemptsPerMinute();
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !(request.getMethod().equals("POST")
                && request.getRequestURI().startsWith(request.getContextPath() + "/api/session"));
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long now = System.currentTimeMillis();
        if (windows.size() > 10_000) {
            windows.values().removeIf(w -> now - w.start() > WINDOW_MILLIS);
        }
        Window window = windows.merge(request.getRemoteAddr(), new Window(now, 1),
                (old, fresh) -> now - old.start() > WINDOW_MILLIS ? fresh : new Window(old.start(), old.count() + 1));
        if (window.count() > limit) {
            response.setStatus(429);
            response.setContentType("application/json");
            response.getWriter().write("{\"message\":\"Too many sign-in attempts. Wait a minute and try again.\"}");
            return;
        }
        chain.doFilter(request, response);
    }
}
