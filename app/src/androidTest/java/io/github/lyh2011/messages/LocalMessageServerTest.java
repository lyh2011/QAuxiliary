// QAuxiliary - An Xposed module for QQ/TIM
// See LICENSE.md in the project root.

package io.github.lyh2011.messages;

import static java.nio.charset.StandardCharsets.US_ASCII;
import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.Assert.*;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Socket;
import java.util.Collections;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Test;

public class LocalMessageServerTest {
    private static final String TARGET = "/v1/messages?chat=private%3A10002&limit=1";
    private final String key = RequestAuth.generateKey();
    private final RequestAuth auth = new RequestAuth(key);
    private int reads;

    private final MessageApi api = new MessageApi(new MessageApi.Backend() {
        public String account() {
            return "10001";
        }

        public Map<String, Long> recentChats() {
            return Collections.emptyMap();
        }

        public MessageApi.History open(String chat) {
            return (anchor, count) -> {
                reads++;
                return Collections.singletonList(new MessageApi.Message(13, 7, 9, new JSONObject().put("text", "你好")));
            };
        }
    }, "10001");

    private String authorization(String nonce, long time) throws Exception {
        String mac = auth.sign("GET\n" + TARGET + "\n" + time + "\n" + nonce, new byte[0]);
        return "Authorization: QAUX " + time + ":" + nonce + ":" + mac + "\r\n";
    }

    private String request(int port, String method, String target, String headers) throws Exception {
        try (Socket client = new Socket("127.0.0.1", port)) {
            client.setSoTimeout(4000);
            String request = method + " " + target + " HTTP/1.1\r\nHost: 127.0.0.1:" + port + "\r\n" + headers + "\r\n";
            client.getOutputStream().write(request.getBytes(US_ASCII));
            InputStream in = client.getInputStream();
            ByteArrayOutputStream response = new ByteArrayOutputStream();
            byte[] buffer = new byte[512];
            int len;
            while ((len = in.read(buffer)) != -1) {
                response.write(buffer, 0, len);
            }
            return new String(response.toByteArray(), UTF_8);
        }
    }

    @Test
    public void rejectsBrowserReplayTamperingAndUnsignedRequests() throws Exception {
        try (LocalMessageServer server = new LocalMessageServer(0, key, api)) {
            int port = server.port();
            long now = System.currentTimeMillis() / 1000;
            String nonce = RequestAuth.generateKey().substring(0, 32);
            String header = authorization(nonce, now);
            assertTrue(request(port, "GET", TARGET, "").startsWith("HTTP/1.1 401"));
            assertTrue(request(port, "GET", TARGET, authorization(nonce, now - 60)).startsWith("HTTP/1.1 401"));
            assertTrue(request(port, "GET", TARGET + "0", header).startsWith("HTTP/1.1 401"));
            assertTrue(request(port, "GET", TARGET, header + "Origin: http://localhost\r\n").startsWith("HTTP/1.1 403"));
            assertTrue(request(port, "GET", TARGET, header + header).startsWith("HTTP/1.1 400"));
            assertTrue(request(port, "POST", TARGET, header).startsWith("HTTP/1.1 405"));
            assertEquals(0, reads);
            String response = request(port, "GET", TARGET, header);
            assertTrue(response.startsWith("HTTP/1.1 200"));
            assertTrue(response.contains("Cache-Control: no-store"));
            String body = response.split("\r\n\r\n", 2)[1];
            assertTrue(body.contains("你好"));
            assertTrue(response.contains("X-QAux-Signature: " + auth.sign(nonce + "\n200\n", body.getBytes(UTF_8))));
            assertTrue(request(port, "GET", TARGET, header).startsWith("HTTP/1.1 401"));
            assertEquals(1, reads);
        }
    }
}
