package com.debugagent.web;

import com.debugagent.inspector.UncaughtExceptionBuffer;
import jakarta.servlet.Filter;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletRequest;
import jakarta.servlet.ServletResponse;
import java.io.IOException;

/**
 * Records what the host's filter chain throws (M10, get_recent_errors with source servlet): registered
 * with the lowest precedence, so it sees the exception on its way out. It changes nothing else - the
 * exception goes on exactly as before.
 */
public class UncaughtExceptionFilter implements Filter {
    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain) throws IOException, ServletException {
        try {
            chain.doFilter(request, response);
        } catch (IOException | ServletException | RuntimeException | Error e) {
            UncaughtExceptionBuffer.record(e, "servlet");
            throw e;
        }
    }
}
