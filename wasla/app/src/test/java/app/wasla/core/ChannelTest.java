package app.wasla.core;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.IOException;
import java.io.PipedInputStream;
import java.io.PipedOutputStream;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

public class ChannelTest {
    private static final byte[] KEY = Channel.pairingKey("12345678");

    private ServerSocket listener;
    private ExecutorService pool;

    @Before
    public void setUp() throws IOException {
        listener = new ServerSocket(0);
        pool = Executors.newCachedThreadPool();
    }

    @After
    public void tearDown() throws IOException {
        listener.close();
        pool.shutdownNow();
    }

    private Future<Channel> acceptServer(byte[] key) {
        return pool.submit(() -> Channel.serverHandshake(listener.accept(), key));
    }

    private Socket dial(int port) throws IOException {
        return new Socket("127.0.0.1", port);
    }

    @Test
    public void messagesFlowBothWays() throws Exception {
        Future<Channel> server = acceptServer(KEY);
        Channel client = Channel.clientHandshake(dial(listener.getLocalPort()), KEY);
        Channel host = server.get(5, TimeUnit.SECONDS);

        client.send(Json.of("sendSms", "to", "01001234567", "body", "أهلاً يا عمر 123"));
        JSONObject got = host.receive();
        assertEquals("sendSms", got.getString("t"));
        assertEquals("أهلاً يا عمر 123", got.getString("body"));

        for (int i = 0; i < 5; i++) host.send(Json.of("status", "battery", 80 + i));
        for (int i = 0; i < 5; i++) assertEquals(80 + i, client.receive().getInt("battery"));

        client.close();
        assertNull("closing one side ends the other cleanly", host.receive());
    }

    @Test
    public void worksOverPlainStreamsLikeBluetooth() throws Exception {
        PipedInputStream serverIn = new PipedInputStream(1 << 16);
        PipedOutputStream clientOut = new PipedOutputStream(serverIn);
        PipedInputStream clientIn = new PipedInputStream(1 << 16);
        PipedOutputStream serverOut = new PipedOutputStream(clientIn);
        Closeable link = () -> { };

        Future<Channel> server = pool.submit(() -> Channel.serverHandshake(serverIn, serverOut, link, KEY));
        Channel client = Channel.clientHandshake(clientIn, clientOut, link, KEY);
        Channel host = server.get(5, TimeUnit.SECONDS);

        Future<JSONObject> got = pool.submit(host::receive);
        client.send(Json.of("sendSms", "to", "01001234567", "body", "رسالة بالبلوتوث"));
        assertEquals("رسالة بالبلوتوث", got.get(5, TimeUnit.SECONDS).getString("body"));
    }

    @Test
    public void wrongCodeIsRejectedOnBothSides() throws Exception {
        Future<Channel> server = acceptServer(KEY);
        assertThrows(Channel.AuthException.class,
                () -> Channel.clientHandshake(dial(listener.getLocalPort()), Channel.pairingKey("87654321")));
        try {
            server.get(5, TimeUnit.SECONDS);
            fail("server accepted a wrong code");
        } catch (ExecutionException e) {
            assertTrue(e.getCause() instanceof Channel.AuthException);
        }
    }

    @Test
    public void arabicDigitsAndSpacesGiveTheSameKey() {
        assertEquals("12345678", Channel.normalizeCode("١٢٣٤ ٥٦٧٨"));
        assertArrayEquals(KEY, Channel.pairingKey("1234 5678"));
        assertArrayEquals(KEY, Channel.pairingKey("١٢٣٤٥٦٧٨"));
    }

    @Test
    public void tamperedFrameIsRejected() throws Exception {
        Relay relay = new Relay(listener.getLocalPort(), Relay.Mode.FLIP_BYTE);
        Future<Channel> server = acceptServer(KEY);
        Channel client = Channel.clientHandshake(dial(relay.port()), KEY);
        Channel host = server.get(5, TimeUnit.SECONDS);
        client.send(Json.of("dial", "number", "0100"));
        assertThrows(Channel.AuthException.class, host::receive);
        relay.close();
    }

    @Test
    public void replayedFrameIsRejected() throws Exception {
        Relay relay = new Relay(listener.getLocalPort(), Relay.Mode.DUPLICATE);
        Future<Channel> server = acceptServer(KEY);
        Channel client = Channel.clientHandshake(dial(relay.port()), KEY);
        Channel host = server.get(5, TimeUnit.SECONDS);
        client.send(Json.of("dial", "number", "0100"));
        assertEquals("dial", host.receive().getString("t"));
        assertThrows(Channel.AuthException.class, host::receive);
        relay.close();
    }

    /**
     * Sits between client and server, forwards the handshake untouched and then corrupts or
     * duplicates the first encrypted client-to-server frame.
     */
    private final class Relay {
        enum Mode { FLIP_BYTE, DUPLICATE }

        private final ServerSocket front = new ServerSocket(0);

        Relay(int backendPort, Mode mode) throws IOException {
            pool.submit(() -> {
                try (Socket c = front.accept(); Socket s = new Socket("127.0.0.1", backendPort)) {
                    pool.submit(() -> pipe(s, c));
                    DataInputStream in = new DataInputStream(c.getInputStream());
                    DataOutputStream out = new DataOutputStream(s.getOutputStream());
                    int frameNo = 0;
                    while (true) {
                        int len = in.readInt();
                        byte[] b = new byte[len];
                        in.readFully(b);
                        frameNo++;
                        if (frameNo == 2 && mode == Mode.FLIP_BYTE) b[b.length - 1] ^= 1;
                        out.writeInt(len);
                        out.write(b);
                        if (frameNo == 2 && mode == Mode.DUPLICATE) {
                            out.writeInt(len);
                            out.write(b);
                        }
                        out.flush();
                    }
                } catch (IOException ignored) {
                    // connection ended
                }
                return null;
            });
        }

        int port() {
            return front.getLocalPort();
        }

        void close() throws IOException {
            front.close();
        }

        private Void pipe(Socket from, Socket to) {
            byte[] buf = new byte[4096];
            try {
                int n;
                while ((n = from.getInputStream().read(buf)) > 0) to.getOutputStream().write(buf, 0, n);
            } catch (IOException ignored) {
                // connection ended
            }
            return null;
        }
    }
}
