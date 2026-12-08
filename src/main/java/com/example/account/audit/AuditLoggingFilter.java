
package com.example.account.audit;

import java.io.IOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.Ordered;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import org.springframework.web.util.ContentCachingRequestWrapper;
import org.springframework.web.util.ContentCachingResponseWrapper;

@Component
@Order(Ordered.HIGHEST_PRECEDENCE)
public class AuditLoggingFilter extends OncePerRequestFilter {

    private static final Logger log =
            LoggerFactory.getLogger(AuditLoggingFilter.class);

    private static final Pattern SENSITIVE_FIELDS = Pattern.compile(
        "(?i)(\"(?:password|otp|pin|token|accessToken|refreshToken"
        + "|secret|authorization)\"\\s*:\\s*\")[^\"]*(\")"
    );

    private final ApiAuditLogService auditLogService;

    public AuditLoggingFilter(ApiAuditLogService auditLogService) {
        this.auditLogService = auditLogService;
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain)
            throws ServletException, IOException {

        ContentCachingRequestWrapper wrappedRequest =
                new ContentCachingRequestWrapper(request);

        ContentCachingResponseWrapper wrappedResponse =
                new ContentCachingResponseWrapper(response);

        String traceId = UUID.randomUUID().toString();
        long startNanos = System.nanoTime();

        LocalDateTime startedAt = LocalDateTime.now();
        String errorMessage = null;

        wrappedResponse.setHeader("X-Trace-Id", traceId);

        try {
            filterChain.doFilter(wrappedRequest, wrappedResponse);

        } catch (IOException | ServletException | RuntimeException ex) {

            errorMessage = ex.getClass().getSimpleName()
                    + ": " + ex.getMessage();

            if (!wrappedResponse.isCommitted()
                    && wrappedResponse.getStatus() < 400) {
                wrappedResponse.setStatus(
                        HttpServletResponse.SC_INTERNAL_SERVER_ERROR);
            }

            throw ex;

        } finally {
            LocalDateTime completedAt = LocalDateTime.now();

            long executionTimeMs =
                    (System.nanoTime() - startNanos) / 1_000_000;

            int status = wrappedResponse.getStatus();

            String requestBody = readBody(
                    wrappedRequest.getContentAsByteArray(),
                    wrappedRequest.getCharacterEncoding());

            String responseBody = readBody(
                    wrappedResponse.getContentAsByteArray(),
                    wrappedResponse.getCharacterEncoding());

            requestBody = maskSensitiveData(requestBody);
            responseBody = maskSensitiveData(responseBody);

            if (errorMessage == null && status >= 400) {
                errorMessage = responseBody;

                if (errorMessage != null
                        && errorMessage.length() > 4000) {
                    errorMessage = errorMessage.substring(0, 4000);
                }
            }

            ApiAuditLog auditLog = new ApiAuditLog();
            auditLog.setTraceId(traceId);
            auditLog.setMethod(request.getMethod());
            auditLog.setApiEndpoint(request.getRequestURI());
            auditLog.setRequestBody(requestBody);
            auditLog.setResponseBody(responseBody);
            auditLog.setStatus(status);
            auditLog.setStartedAt(startedAt);
            auditLog.setCompletedAt(completedAt);
            auditLog.setExecutionTimeMs(executionTimeMs);
            auditLog.setErrorMessage(errorMessage);

            try {
                auditLogService.saveAuditLog(auditLog);
            } catch (Exception auditException) {
                // Audit database failure must not replace the API result.
                log.error("Unable to save API audit log. Trace ID: {}",
                        traceId, auditException);
            } finally {
                // Essential: return the cached response to the client.
                wrappedResponse.copyBodyToResponse();
            }
        }
    }

    private String readBody(byte[] body, String encoding) {
        if (body == null || body.length == 0) {
            return null;
        }

        Charset charset = StandardCharsets.UTF_8;

        if (encoding != null) {
            try {
                charset = Charset.forName(encoding);
            } catch (IllegalArgumentException ex) {
                log.debug("Unsupported body encoding: {}", encoding);
            }
        }

        return new String(body, charset);
    }

    private String maskSensitiveData(String body) {
        if (body == null || body.isEmpty()) {
            return body;
        }

        return SENSITIVE_FIELDS.matcher(body)
                .replaceAll("$1***$2");
    }
}
