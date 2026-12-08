package com.sawt.common.security;

import com.sawt.common.exception.ErrorResponse;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;
import tools.jackson.databind.ObjectMapper;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Enforces the 256 KB maximum request body size on {@code POST /api/v1/sync/upload}.
 * <p>
 * Handles both {@code Content-Length} headers and chunked transfer encoding by buffering up to
 * {@link #MAX_BYTES} + 1 bytes before controller deserialization, returning {@code 413 SYNC_BATCH_TOO_LARGE}
 * if exceeded.
 */
@Component
public class SyncPayloadSizeFilter extends OncePerRequestFilter {

    public static final int MAX_BYTES = 262_144; // 256 KB
    private static final String SYNC_UPLOAD_PATH = "/api/v1/sync/upload";

    private final ObjectMapper objectMapper;

    public SyncPayloadSizeFilter(ObjectMapper objectMapper) {
        this.objectMapper = objectMapper;
    }

    @Override
    protected boolean shouldNotFilter(HttpServletRequest request) {
        return !HttpMethod.POST.matches(request.getMethod())
                || !SYNC_UPLOAD_PATH.equals(request.getRequestURI());
    }

    @Override
    protected void doFilterInternal(
            HttpServletRequest request,
            HttpServletResponse response,
            FilterChain filterChain
    ) throws ServletException, IOException {
        if (request.getContentLengthLong() > MAX_BYTES) {
            writePayloadTooLarge(response);
            return;
        }

        ByteArrayOutputStream buffer = new ByteArrayOutputStream();
        byte[] chunk = new byte[8192];
        int totalRead = 0;
        try (ServletInputStream in = request.getInputStream()) {
            int read;
            while ((read = in.read(chunk)) != -1) {
                totalRead += read;
                if (totalRead > MAX_BYTES) {
                    writePayloadTooLarge(response);
                    return;
                }
                buffer.write(chunk, 0, read);
            }
        }

        HttpServletRequest wrapped = new CachedBodyRequestWrapper(request, buffer.toByteArray());
        filterChain.doFilter(wrapped, response);
    }

    private void writePayloadTooLarge(HttpServletResponse response) throws IOException {
        response.setStatus(HttpStatus.CONTENT_TOO_LARGE.value());
        response.setContentType(MediaType.APPLICATION_JSON_VALUE);
        ErrorResponse error = new ErrorResponse(
                "SYNC_BATCH_TOO_LARGE",
                "Sync upload batch exceeds the 256 KB maximum payload size.",
                RequestIdFilter.getCurrentRequestId()
        );
        response.getWriter().write(objectMapper.writeValueAsString(error));
    }

    private static final class CachedBodyRequestWrapper extends HttpServletRequestWrapper {

        private final byte[] body;

        CachedBodyRequestWrapper(HttpServletRequest request, byte[] body) {
            super(request);
            this.body = body;
        }

        @Override
        public ServletInputStream getInputStream() {
            ByteArrayInputStream bais = new ByteArrayInputStream(body);
            return new ServletInputStream() {
                @Override
                public boolean isFinished() {
                    return bais.available() == 0;
                }

                @Override
                public boolean isReady() {
                    return true;
                }

                @Override
                public void setReadListener(ReadListener readListener) {
                    throw new UnsupportedOperationException("Async read not supported");
                }

                @Override
                public int read() {
                    return bais.read();
                }
            };
        }

        @Override
        public BufferedReader getReader() {
            String encoding = getCharacterEncoding();
            Charset charset = encoding != null ? Charset.forName(encoding) : StandardCharsets.UTF_8;
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }

        @Override
        public int getContentLength() {
            return body.length;
        }

        @Override
        public long getContentLengthLong() {
            return body.length;
        }
    }
}
