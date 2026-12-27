// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;

import java.io.BufferedInputStream;
import java.io.Closeable;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.security.GeneralSecurityException;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import org.json.JSONObject;

/** One bounded, bodyless HTTP/1.1 GET per connection. Never honor proxy headers or enable CORS. */
final class LocalMessageServer implements Closeable {
    static final int PORT = 17653;
    private final MessageApi api;
    private final RequestAuth auth;
    private final ServerSocket listener;
    private final Set<Socket> active = ConcurrentHashMap.newKeySet();
    private final ScheduledExecutorService timer = Executors.newSingleThreadScheduledExecutor();
    private final ThreadPoolExecutor workers = new ThreadPoolExecutor(0, 4, 30, TimeUnit.SECONDS, new SynchronousQueue<>());

    LocalMessageServer(int port, String key, MessageApi api) throws IOException {
        this.api = api;
        auth = new RequestAuth(key);
        listener = new ServerSocket(port, 8, InetAddress.getByName("127.0.0.1"));
        new Thread(this::accept, "QAuxv-MessageAPI").start();
    }

    int port() {
        return listener.getLocalPort();
    }

    boolean isRunning() {
        return !listener.isClosed();
    }

    private void accept() {
        try {
            while (isRunning()) {
                Socket client = listener.accept();
                active.add(client);
                try {
                    workers.execute(() -> serve(client));
                } catch (RejectedExecutionException busy) {
                    active.remove(client);
                    closeQuietly(client);
                }
            }
        } catch (IOException ignored) {
            // Includes explicit shutdown. Do not log request data in the host process.
        } finally {
            close();
        }
    }

    private void serve(Socket client) {
        try (Socket socket = client) {
            socket.setSoTimeout(3000);
            ScheduledFuture<?> timeout = timer.schedule(() -> closeQuietly(socket), 12, TimeUnit.SECONDS);
            try {
                respond(socket);
            } finally {
                timeout.cancel(false);
            }
        } catch (IOException | GeneralSecurityException | RejectedExecutionException ignored) {
            // Disconnect, deadline, crypto failure or shutdown. Never fall back to an unsigned result.
        } finally {
            active.remove(client);
        }
    }

    private void respond(Socket client) throws IOException, GeneralSecurityException {
        String nonce = null;
        int status;
        byte[] body;
        try {
            String[] lines = readHeaders(new BufferedInputStream(client.getInputStream()));
            String[] request = lines[0].split(" ", -1);
            if (request.length != 3 || !request[2].equals("HTTP/1.1")) {
                throw new MessageApi.Failure(400, "bad_request");
            }
            if (!request[0].equals("GET")) {
                throw new MessageApi.Failure(405, "get_only");
            }
            Map<String, String> headers = new HashMap<>();
            for (int i = 1; i < lines.length; i++) {
                int colon = lines[i].indexOf(':');
                if (colon < 1) {
                    throw new MessageApi.Failure(400, "bad_header");
                }
                String name = lines[i].substring(0, colon).toLowerCase(Locale.ROOT);
                if (!name.matches("[a-z0-9_-]+") || headers.put(name, lines[i].substring(colon + 1).trim()) != null) {
                    throw new MessageApi.Failure(400, "bad_header");
                }
            }
            if (!("127.0.0.1:" + port()).equals(headers.get("host")) || headers.containsKey("origin")
                    || headers.containsKey("transfer-encoding") || !"0".equals(headers.getOrDefault("content-length", "0"))) {
                throw new MessageApi.Failure(403, "forbidden");
            }
            nonce = auth.verify(request[1], headers.get("authorization"), System.currentTimeMillis() / 1000);
            body = api.get(request[1]).toString().getBytes(UTF_8);
            status = 200;
        } catch (MessageApi.Failure e) {
            status = e.status;
            body = ("{\"error\":" + JSONObject.quote(e.getMessage()) + "}").getBytes(UTF_8);
        } catch (TimeoutException e) {
            status = 504;
            body = "{\"error\":\"history_timeout\"}".getBytes(UTF_8);
        } catch (Exception | LinkageError e) {
            status = 503;
            body = "{\"error\":\"service_unavailable\"}".getBytes(UTF_8);
        }
        String signature = nonce == null ? "" : "X-QAux-Signature: " + auth.sign(nonce + "\n" + status + "\n", body) + "\r\n";
        String headers = "HTTP/1.1 " + status + (status == 200 ? " OK" : " Error") + "\r\n"
                + "Content-Type: application/json; charset=utf-8\r\nCache-Control: no-store\r\nConnection: close\r\n"
                + (status == 405 ? "Allow: GET\r\n" : "") + signature + "Content-Length: " + body.length + "\r\n\r\n";
        OutputStream out = client.getOutputStream();
        out.write(headers.getBytes(US_ASCII));
        out.write(body);
    }

    private static String[] readHeaders(InputStream in) throws IOException, MessageApi.Failure {
        byte[] buffer = new byte[8192];
        for (int i = 0; i < buffer.length; i++) {
            int ch = in.read();
            if (ch == -1 || ch > 126 || (ch < 32 && ch != '\r' && ch != '\n')) {
                throw new MessageApi.Failure(400, "bad_request");
            }
            buffer[i] = (byte) ch;
            if (i >= 3 && buffer[i - 3] == '\r' && buffer[i - 2] == '\n' && buffer[i - 1] == '\r' && ch == '\n') {
                return new String(buffer, 0, i - 3, US_ASCII).split("\r\n");
            }
        }
        throw new MessageApi.Failure(431, "headers_too_large");
    }

    @Override
    public void close() {
        closeQuietly(listener);
        workers.shutdownNow();
        active.forEach(LocalMessageServer::closeQuietly);
        timer.shutdownNow();
    }

    private static void closeQuietly(Closeable resource) {
        try {
            resource.close();
        } catch (IOException ignored) {
        }
    }
}
