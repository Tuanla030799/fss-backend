package com.fss.backend.common;

import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletRequestWrapper;
import jakarta.servlet.http.HttpServletRequest;

import java.util.Enumeration;

/** The network address a request really came from, for rate limits and security notices. */
public final class ClientAddress {
    private ClientAddress() {
    }

    /**
     * The last entry of {@code X-Forwarded-For} is the one added by our own proxy (the Heroku router, or Nginx in the
     * Docker setup), so a client cannot fake it. Earlier entries are whatever the client sent, and that is what
     * {@code getRemoteAddr()} reports once Spring has applied the forwarded headers, so it is not used here.
     */
    public static String of(HttpServletRequest request) {
        // Spring's ForwardedHeaderFilter hides the forwarded headers; they are still on the container's own request.
        ServletRequest original = request;
        while (original instanceof ServletRequestWrapper wrapper) original = wrapper.getRequest();
        if (original instanceof HttpServletRequest http) {
            String last = null;
            Enumeration<String> values = http.getHeaders("X-Forwarded-For");
            while (values != null && values.hasMoreElements()) {
                for (String part : values.nextElement().split(",")) {
                    if (!part.isBlank()) last = part.trim();
                }
            }
            if (last != null) return last;
        }
        return original.getRemoteAddr();
    }
}
