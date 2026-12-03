package limitium.art.camunda.backend.config;

import jakarta.servlet.FilterChain;
import jakarta.servlet.ReadListener;
import jakarta.servlet.ServletException;
import jakarta.servlet.ServletInputStream;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletRequestWrapper;
import jakarta.servlet.http.HttpServletResponse;
import org.springframework.http.HttpStatus;
import org.springframework.web.filter.OncePerRequestFilter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;

/**
 * Caps the size of an API request's body ({@code dmn.web.max-body-size}). A table, its tests or a
 * question are kilobytes; without a cap one request could make the server hold any amount of XML or
 * JSON in memory. A declared length over the cap is refused before anything is read; a body sent
 * without one is counted as it is read, and reading it fails ({@link TooLarge}, answered 413) once it
 * passes the cap.
 */
public class BodyLimitFilter extends OncePerRequestFilter {

    /** Reading a body that passed the cap; {@code ApiErrors} answers it with 413. */
    public static class TooLarge extends IOException {
        public TooLarge(long max) {
            super(message(max));
        }
    }

    private final long max;

    public BodyLimitFilter(long maxBytes) {
        this.max = maxBytes;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response, FilterChain chain)
            throws ServletException, IOException {
        long declared = request.getContentLengthLong();
        if (declared > max) {
            ErrorBody.write(response, HttpStatus.PAYLOAD_TOO_LARGE, HttpStatus.PAYLOAD_TOO_LARGE.name(), message(max));
            return;
        }
        // A declared length is enforced by the server itself; only a body without one needs counting.
        chain.doFilter(declared >= 0 ? request : new Counted(request, max), response);
    }

    static String message(long max) {
        String size = max % (1024 * 1024) == 0 ? max / (1024 * 1024) + " MB"
                : max % 1024 == 0 ? max / 1024 + " KB" : max + " bytes";
        return "the request is larger than the " + size + " this server accepts";
    }

    /** A request whose body fails to read past the cap. */
    private static final class Counted extends HttpServletRequestWrapper {
        private final long max;
        private ServletInputStream stream;

        Counted(HttpServletRequest request, long max) {
            super(request);
            this.max = max;
        }

        @Override
        public ServletInputStream getInputStream() throws IOException {
            if (stream == null) {
                stream = new CountingStream(super.getInputStream(), max);
            }
            return stream;
        }

        @Override
        public BufferedReader getReader() throws IOException {
            String encoding = getCharacterEncoding();
            Charset charset = encoding == null ? StandardCharsets.UTF_8 : Charset.forName(encoding);
            return new BufferedReader(new InputStreamReader(getInputStream(), charset));
        }
    }

    private static final class CountingStream extends ServletInputStream {
        private final ServletInputStream in;
        private final long max;
        private long read;

        CountingStream(ServletInputStream in, long max) {
            this.in = in;
            this.max = max;
        }

        @Override
        public int read() throws IOException {
            int b = in.read();
            if (b >= 0) {
                count(1);
            }
            return b;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            int n = in.read(buffer, offset, length);
            if (n > 0) {
                count(n);
            }
            return n;
        }

        private void count(int n) throws TooLarge {
            read += n;
            if (read > max) {
                throw new TooLarge(max);
            }
        }

        @Override
        public boolean isFinished() {
            return in.isFinished();
        }

        @Override
        public boolean isReady() {
            return in.isReady();
        }

        @Override
        public void setReadListener(ReadListener listener) {
            in.setReadListener(listener);
        }
    }
}
