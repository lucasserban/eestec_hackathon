package ro.ppc.filegrid.trace;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * Assigns (or propagates) X-Trace-Id on every request, exposes it in the
 * response and in MDC (structured logs). Spans are persisted for operations
 * worth tracing: writes, downloads, verifications — not for UI polling.
 * Async requests (CompletableFuture controllers) keep the same trace id on
 * their second dispatch.
 */
@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class TraceFilter extends OncePerRequestFilter {

    private static final Pattern TRACED_GET = Pattern.compile("^/api/v1/files/[^/]+/(content|verify)$");
    private static final String ATTR_TRACE = TraceFilter.class.getName() + ".traceId";
    private static final String ATTR_RECORDING = TraceFilter.class.getName() + ".recording";
    private static final String ATTR_SPAN = TraceFilter.class.getName() + ".span";

    private final TraceRecorder recorder;

    public TraceFilter(TraceRecorder recorder) {
        this.recorder = recorder;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        String traceId = (String) request.getAttribute(ATTR_TRACE);
        boolean firstDispatch = traceId == null;
        boolean recording;
        if (firstDispatch) {
            traceId = TraceContext.sanitize(request.getHeader(TraceContext.HEADER));
            if (traceId == null) traceId = TraceContext.newTraceId();
            String path = request.getRequestURI();
            recording = path.startsWith("/api/") && shouldRecord(request.getMethod(), path);
            request.setAttribute(ATTR_TRACE, traceId);
            request.setAttribute(ATTR_RECORDING, recording);
            response.setHeader(TraceContext.HEADER, traceId);
        } else {
            recording = Boolean.TRUE.equals(request.getAttribute(ATTR_RECORDING));
        }
        TraceContext.set(traceId, recording);

        TraceRecorder.Span total = (TraceRecorder.Span) request.getAttribute(ATTR_SPAN);
        if (firstDispatch && recording) {
            Map<String, Object> attrs = new LinkedHashMap<>();
            attrs.put("method", request.getMethod());
            attrs.put("path", request.getRequestURI());
            attrs.put("clientIp", request.getRemoteAddr());
            long len = request.getContentLengthLong();
            if (len >= 0) attrs.put("bytesIn", len);
            recorder.event("RECEIVED", attrs);
            total = recorder.start("REQUEST_COMPLETED");
            request.setAttribute(ATTR_SPAN, total);
        }
        try {
            chain.doFilter(request, response);
        } finally {
            if (total != null && !request.isAsyncStarted()) {
                total.attr("httpStatus", response.getStatus());
                if (response.getStatus() >= 500) total.warn("HTTP " + response.getStatus()); else total.end();
                request.removeAttribute(ATTR_SPAN);
            }
            TraceContext.clear();
        }
    }

    @Override
    protected boolean shouldNotFilterAsyncDispatch() {
        return false;
    }

    private static boolean shouldRecord(String method, String path) {
        if ("GET".equals(method)) return TRACED_GET.matcher(path).matches();
        if (path.startsWith("/api/v1/auth/")) return false;
        return "POST".equals(method) || "PUT".equals(method) || "PATCH".equals(method) || "DELETE".equals(method);
    }
}
