package com.judepereira.jupiter.agent.mcp;
import java.io.BufferedInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet6Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Proxy;
import java.net.Socket;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.Semaphore;
import javax.net.ssl.SNIHostName;
import javax.net.ssl.SSLParameters;
import javax.net.ssl.SSLSocket;
import javax.net.ssl.SSLSocketFactory;
import org.springframework.stereotype.Component;

@Component
final class McpOAuthHttpsTransport implements McpOAuthHttp {
    private static final int TIMEOUT_MS = 10_000;
    private static final int MAX_HEAD = 16 * 1024;
    private static final int MAX_BODY = 128 * 1024;
    private static final int MAX_CHUNK_OVERHEAD = 64 * 1024;
    private final Semaphore requests = new Semaphore(16);

    @Override
    public Response send(URI endpoint, String contentType, byte[] body) throws IOException, InterruptedException {
        try (var response = open(endpoint, "application/json", contentType, body, Map.of())) {
            return new Response(response.status(), response.readBody(MAX_BODY));
        }
    }

    StreamResponse open(URI endpoint, String accept, String contentType, byte[] body, Map<String, List<String>> headers)
            throws IOException {
        if (!requests.tryAcquire()) {
            throw new IOException("Too many concurrent outbound MCP OAuth requests");
        }
        try {
            Socket tcp = new Socket(Proxy.NO_PROXY);
            return request(tcp, endpoint, accept, contentType, body, headers);
        } catch (IOException | RuntimeException e) {
            requests.release();
            throw e;
        }
    }

    private StreamResponse request(Socket tcp, URI endpoint, String accept, String contentType, byte[] body,
            Map<String, List<String>> headers) throws IOException {
        SSLSocket tls = null;
        try {
            String host = endpoint.getHost();
            int port = endpoint.getPort() < 0 ? 443 : endpoint.getPort();
            if (host == null || !"https".equalsIgnoreCase(endpoint.getScheme()) || endpoint.getRawUserInfo() != null
                    || endpoint.getRawFragment() != null) {
                throw new IOException();
            }
            InetAddress[] addresses = resolve(host);
            // Connect to the vetted address, without another lookup or a proxy; keep the
            // hostname for TLS and Host.
            tcp.connect(new InetSocketAddress(addresses[0], port), TIMEOUT_MS);
            tcp.setSoTimeout(TIMEOUT_MS);
            var factory = (SSLSocketFactory) SSLSocketFactory.getDefault();
            tls = (SSLSocket) factory.createSocket(tcp, host, port, true);
            SSLParameters parameters = tls.getSSLParameters();
            parameters.setEndpointIdentificationAlgorithm("HTTPS");
            if (literal(host) == null) {
                parameters.setServerNames(
                        List.of(new SNIHostName(host.endsWith(".") ? host.substring(0, host.length() - 1) : host)));
            }
            tls.setSSLParameters(parameters);
            tls.startHandshake();
            URI ascii = URI.create(endpoint.toASCIIString());
            String target = ascii.getRawPath().isEmpty() ? "/" : ascii.getRawPath();
            if (ascii.getRawQuery() != null) {
                target += "?" + ascii.getRawQuery();
            }
            String head = (body == null ? "GET" : "POST") + " " + target + " HTTP/1.1\r\nHost: "
                    + ascii.getRawAuthority() + "\r\nAccept: " + accept
                    + "\r\nAccept-Encoding: identity\r\nConnection: close\r\n";
            for (var entry : headers.entrySet()) {
                if (!entry.getKey().matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+") || entry.getKey().equalsIgnoreCase("Host")
                        || entry.getKey().equalsIgnoreCase("Connection")
                        || entry.getKey().equalsIgnoreCase("Content-Length")
                        || entry.getKey().equalsIgnoreCase("Accept")) {
                    throw new IOException("Unsupported MCP request header");
                }
                for (String value : entry.getValue()) {
                    if (value.indexOf('\r') >= 0 || value.indexOf('\n') >= 0) {
                        throw new IOException("Invalid MCP request header");
                    }
                    head += entry.getKey() + ": " + value + "\r\n";
                }
            }
            if (body != null) {
                head += "Content-Type: " + contentType + "\r\nContent-Length: " + body.length + "\r\n";
            }
            var out = tls.getOutputStream();
            out.write((head + "\r\n").getBytes(StandardCharsets.US_ASCII));
            if (body != null) {
                out.write(body);
            }
            out.flush();
            var in = new BufferedInputStream(tls.getInputStream());
            ResponseHead response;
            int interimResponses = 0;
            do {
                response = readHead(in);
                if (response.status() == 101) {
                    throw new IOException("HTTP protocol switching is unsupported");
                }
                if (response.status() < 200 && ++interimResponses > 8) {
                    throw new IOException("Too many interim HTTP responses");
                }
            } while (response.status() < 200);
            tls.setSoTimeout(0);
            return new StreamResponse(tls, in, response.status(), response.headers(), response.length(),
                    response.chunked(), requests);
        } catch (IOException | RuntimeException e) {
            try {
                if (tls == null) {
                    tcp.close();
                } else {
                    tls.close();
                }
            } catch (IOException closeFailure) {
                e.addSuppressed(closeFailure);
            }
            throw e;
        }
    }

    private static InetAddress[] resolve(String host) throws IOException {
        String name = host.toLowerCase(Locale.ROOT);
        if (name.endsWith(".")) {
            name = name.substring(0, name.length() - 1);
        }
        InetAddress literal = literal(host);
        if (literal == null && (!name.contains(".") || name.endsWith(".local") || name.endsWith(".internal")
                || name.endsWith(".localhost") || name.endsWith(".home.arpa") || name.endsWith(".onion")
                || name.endsWith(".test") || name.endsWith(".invalid"))) {
            throw new IOException();
        }
        InetAddress[] addresses = literal == null ? InetAddress.getAllByName(name + ".") : new InetAddress[]{literal};
        if (addresses.length == 0 || !Arrays.stream(addresses).allMatch(McpOAuthHttpsTransport::isPublic)) {
            throw new IOException();
        }
        return addresses;
    }

    private static InetAddress literal(String host) {
        try {
            return InetAddress.ofLiteral(host);
        } catch (IllegalArgumentException e) {
            return null;
        }
    }

    static boolean isPublic(InetAddress address) {
        if (address.isAnyLocalAddress() || address.isLoopbackAddress() || address.isLinkLocalAddress()
                || address.isSiteLocalAddress() || address.isMulticastAddress()) {
            return false;
        }
        byte[] bytes = address.getAddress();
        if (address instanceof Inet6Address) {
            int a = bytes[0] & 255;
            int b = bytes[1] & 255;
            int c = bytes[2] & 255;
            int d = bytes[3] & 255;
            // Global unicast only; exclude special-purpose, documentation and 6to4
            // prefixes.
            return (a & 0xe0) == 0x20 && !(a == 0x20 && b == 1 && (c < 2 || (c == 0x0d && d == 0xb8)))
                    && !(a == 0x20 && b == 2) && !(a == 0x3f && b == 0xff && c < 16);
        }
        int a = bytes[0] & 255;
        int b = bytes[1] & 255;
        int c = bytes[2] & 255;
        int d = bytes[3] & 255;
        // Azure's platform wire server is sensitive despite using a globally assigned
        // address.
        return !(a == 168 && b == 63 && c == 129 && d == 16) && a != 0 && a != 10 && a != 127 && a < 224
                && !(a == 100 && b >= 64 && b < 128) && !(a == 169 && b == 254) && !(a == 172 && b >= 16 && b < 32)
                && !(a == 192 && ((b == 0 && (c == 0 || c == 2)) || (b == 88 && c == 99) || b == 168))
                && !(a == 198 && (b == 18 || b == 19 || (b == 51 && c == 100))) && !(a == 203 && b == 0 && c == 113);
    }

    private static ResponseHead readHead(InputStream in) throws IOException {
        String statusLine = readLine(in, MAX_HEAD);
        if (!statusLine.matches("HTTP/1\\.[01] [1-5][0-9]{2}(?: .*)?")) {
            throw new IOException();
        }
        int status = Integer.parseInt(statusLine.substring(9, 12));
        int remaining = MAX_HEAD - statusLine.length() - 2;
        String length = null;
        List<String> encodings = new ArrayList<>();
        Map<String, List<String>> headers = new LinkedHashMap<>();
        while (true) {
            String line = readLine(in, remaining);
            remaining -= line.length() + 2;
            if (line.isEmpty()) {
                break;
            }
            int colon = line.indexOf(':');
            if (colon < 1 || !line.substring(0, colon).matches("[!#$%&'*+.^_`|~0-9A-Za-z-]+")) {
                throw new IOException();
            }
            String name = line.substring(0, colon);
            String value = line.substring(colon + 1).strip();
            headers.computeIfAbsent(name, ignored -> new ArrayList<>()).add(value);
            switch (line.substring(0, colon).toLowerCase(Locale.ROOT)) {
                case "content-length" -> {
                    if (length != null) {
                        throw new IOException();
                    }
                    length = value;
                }
                case "transfer-encoding" -> encodings.add(value);
                default -> {
                }
            }
        }
        boolean chunked = false;
        if (!encodings.isEmpty()) {
            if (length != null || encodings.size() != 1 || !"chunked".equalsIgnoreCase(encodings.getFirst())) {
                throw new IOException();
            }
            chunked = true;
        }
        Integer contentLength = length == null ? null : parseSize(length, 10);
        return new ResponseHead(status, Map.copyOf(headers), contentLength, chunked);
    }

    private record ResponseHead(int status, Map<String, List<String>> headers, Integer length, boolean chunked) {
    }

    static final class StreamResponse implements AutoCloseable {
        private final SSLSocket socket;
        private final InputStream input;
        private final int status;
        private final Map<String, List<String>> headers;
        private final Integer length;
        private final boolean chunked;
        private final Semaphore permits;
        private boolean closed;

        private StreamResponse(SSLSocket socket, InputStream input, int status, Map<String, List<String>> headers,
                Integer length, boolean chunked, Semaphore permits) {
            this.socket = socket;
            this.input = input;
            this.status = status;
            this.headers = headers;
            this.length = length;
            this.chunked = chunked;
            this.permits = permits;
        }

        int status() {
            return status;
        }
        Map<String, List<String>> headers() {
            return headers;
        }

        byte[] readBody(int max) throws IOException {
            var out = new ByteArrayOutputStream();
            byte[] buffer = new byte[8192];
            int count;
            InputStream body = bodyStream();
            while ((count = body.read(buffer)) != -1) {
                if (out.size() + count > max) {
                    throw new IOException("MCP response too large");
                }
                out.write(buffer, 0, count);
            }
            return out.toByteArray();
        }

        InputStream bodyStream() {
            if (chunked) {
                return new ChunkedInputStream(input);
            }
            if (length != null) {
                return new BoundedInputStream(input, length);
            }
            return input;
        }

        @Override
        public void close() throws IOException {
            if (!closed) {
                closed = true;
                try {
                    socket.close();
                } finally {
                    permits.release();
                }
            }
        }
    }

    private static final class BoundedInputStream extends InputStream {
        private final InputStream input;
        private long remaining;
        BoundedInputStream(InputStream input, long remaining) {
            this.input = input;
            this.remaining = remaining;
        }
        @Override
        public int read() throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int value = input.read();
            if (value < 0) {
                throw new IOException("Truncated HTTP response");
            }
            remaining--;
            return value;
        }
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (remaining == 0) {
                return -1;
            }
            int count = input.read(b, off, (int) Math.min(len, remaining));
            if (count < 0) {
                throw new IOException("Truncated HTTP response");
            }
            remaining -= count;
            return count;
        }
    }

    private static final class ChunkedInputStream extends InputStream {
        private final InputStream input;
        private int remaining;
        private boolean finished;
        ChunkedInputStream(InputStream input) {
            this.input = input;
        }
        private void next() throws IOException {
            if (remaining != 0 || finished) {
                return;
            }
            String line = readLine(input, MAX_CHUNK_OVERHEAD);
            remaining = parseSize(line.split(";", 2)[0], 16);
            if (remaining == 0) {
                while (!readLine(input, MAX_CHUNK_OVERHEAD).isEmpty()) {
                }
                finished = true;
            }
        }
        @Override
        public int read() throws IOException {
            next();
            if (finished) {
                return -1;
            }
            int value = input.read();
            if (value < 0) {
                throw new IOException("Truncated HTTP chunk");
            }
            if (--remaining == 0 && !readLine(input, 2).isEmpty()) {
                throw new IOException("Invalid HTTP chunk");
            }
            return value;
        }
        @Override
        public int read(byte[] b, int off, int len) throws IOException {
            if (len == 0) {
                return 0;
            }
            next();
            if (finished) {
                return -1;
            }
            int count = input.read(b, off, Math.min(len, remaining));
            if (count < 0) {
                throw new IOException("Truncated HTTP chunk");
            }
            remaining -= count;
            if (remaining == 0 && !readLine(input, 2).isEmpty()) {
                throw new IOException("Invalid HTTP chunk");
            }
            return count;
        }
    }

    private static byte[] readChunked(InputStream in) throws IOException {
        var body = new ByteArrayOutputStream();
        int remaining = MAX_CHUNK_OVERHEAD;
        while (true) {
            String line = readLine(in, remaining);
            remaining -= line.length() + 2;
            int count = parseSize(line.split(";", 2)[0], 16);
            if (count == 0) {
                while (!(line = readLine(in, remaining)).isEmpty()) {
                    remaining -= line.length() + 2;
                }
                return body.toByteArray();
            }
            if (count > MAX_BODY - body.size()) {
                throw new IOException();
            }
            body.writeBytes(readExact(in, count));
            if (!readLine(in, 2).isEmpty()) {
                throw new IOException();
            }
            remaining -= 2;
        }
    }

    private static int parseSize(String value, int radix) throws IOException {
        if (!value.matches(radix == 16 ? "[0-9A-Fa-f]{1,8}" : "[0-9]{1,10}")) {
            throw new IOException();
        }
        long length = Long.parseLong(value, radix);
        if (length > MAX_BODY) {
            throw new IOException();
        }
        return (int) length;
    }

    private static byte[] readExact(InputStream in, int length) throws IOException {
        byte[] bytes = in.readNBytes(length);
        if (bytes.length != length) {
            throw new IOException();
        }
        return bytes;
    }

    private static String readLine(InputStream in, int limit) throws IOException {
        var line = new StringBuilder();
        for (int i = 0; i + 1 < limit; i++) {
            int b = in.read();
            if (b == '\r' && in.read() == '\n') {
                return line.toString();
            }
            if (b < 0 || (b < 0x20 && b != '\t') || b == 0x7f) {
                break;
            }
            line.append((char) b);
        }
        throw new IOException();
    }
}
