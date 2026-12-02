package app.wasla.core;

import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.Closeable;
import java.io.DataInputStream;
import java.io.DataOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.Base64;
import java.util.Locale;

import javax.crypto.Cipher;
import javax.crypto.Mac;
import javax.crypto.SecretKeyFactory;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.PBEKeySpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypted, mutually authenticated message pipe between the SIM phone (server) and the
 * main phone (client). It runs over any byte stream: a Wi-Fi socket or a Bluetooth socket.
 *
 * <p>Both phones know the pairing code shown on the SIM phone. The handshake proves knowledge
 * of that code in both directions without ever sending it, then derives a fresh AES-256-GCM key
 * for the session. After the handshake every frame carries a strictly increasing counter, so a
 * frame can be neither altered nor replayed.
 *
 * <p>Wire format: each frame is a 4-byte big-endian length followed by the payload. Handshake
 * payloads are plain JSON; later payloads are an 8-byte counter followed by the GCM ciphertext
 * of a JSON object.
 */
public final class Channel implements Closeable {
    public static final int VERSION = 1;

    private static final int MAX_FRAME = 8 * 1024 * 1024;
    private static final int MAX_HANDSHAKE_FRAME = 4096;
    private static final int NONCE_LEN = 16;
    private static final int TAG_BITS = 128;
    private static final int HANDSHAKE_TIMEOUT_MS = 15_000;
    private static final int DIR_SERVER = 0x53525652; // "SRVR"
    private static final int DIR_CLIENT = 0x434c4e54; // "CLNT"
    private static final byte[] KDF_SALT = "wasla-pairing-v1".getBytes(StandardCharsets.UTF_8);
    private static final int KDF_ROUNDS = 20_000;
    private static final SecureRandom RNG = new SecureRandom();

    /** The other side does not know the pairing code, or sent something that is not genuine. */
    public static final class AuthException extends IOException {
        public AuthException(String message) {
            super(message);
        }
    }

    private final Closeable link;
    private final DataInputStream in;
    private final DataOutputStream out;
    private final SecretKeySpec key;
    private final int sendDir;
    private final int recvDir;
    private long sendCounter;
    private long lastRecvCounter = -1;

    private Channel(Closeable link, DataInputStream in, DataOutputStream out, byte[] sessionKey,
                    boolean server) {
        this.link = link;
        this.in = in;
        this.out = out;
        this.key = new SecretKeySpec(sessionKey, "AES");
        this.sendDir = server ? DIR_SERVER : DIR_CLIENT;
        this.recvDir = server ? DIR_CLIENT : DIR_SERVER;
    }

    // ---------------------------------------------------------------- pairing code

    /** A fresh random 8-digit pairing code. */
    public static String newPairingCode() {
        return String.format(Locale.US, "%08d", RNG.nextInt(100_000_000));
    }

    /** Keeps only the digits, turning Arabic-Indic digits (٠١٢…) into 0-9. */
    public static String normalizeCode(String code) {
        StringBuilder sb = new StringBuilder();
        if (code != null) {
            for (int i = 0; i < code.length(); i++) {
                int d = Character.digit(code.charAt(i), 10);
                if (d >= 0) sb.append((char) ('0' + d));
            }
        }
        return sb.toString();
    }

    /** Stretches the pairing code into the long-term key both phones share. */
    public static byte[] pairingKey(String code) {
        try {
            SecretKeyFactory f = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256");
            PBEKeySpec spec = new PBEKeySpec(normalizeCode(code).toCharArray(), KDF_SALT, KDF_ROUNDS, 256);
            return f.generateSecret(spec).getEncoded();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    /** A secret derived from the pairing key for another purpose, e.g. the Wi-Fi Direct password. */
    public static byte[] derive(byte[] pairingKey, String label) {
        return hmac(pairingKey, label, new byte[0], new byte[0]);
    }

    // ---------------------------------------------------------------- handshake

    /** Runs the SIM-phone side of the handshake on a freshly accepted Wi-Fi socket. */
    public static Channel serverHandshake(Socket s, byte[] pairingKey) throws IOException {
        s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        Channel c = serverHandshake(s.getInputStream(), s.getOutputStream(), s, pairingKey);
        s.setSoTimeout(0);
        return c;
    }

    /**
     * Runs the SIM-phone side of the handshake on any stream pair. Streams without a read
     * timeout (Bluetooth) need the caller to close {@code link} if the handshake stalls.
     */
    public static Channel serverHandshake(InputStream rawIn, OutputStream rawOut, Closeable link,
                                          byte[] pairingKey) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut));

        byte[] serverNonce = random(NONCE_LEN);
        writeJson(out, Json.of("hello", "v", VERSION, "n", b64(serverNonce)));

        JSONObject auth = readJson(in);
        if (!"auth".equals(auth.optString("t"))) throw new IOException("unexpected handshake message");
        byte[] clientNonce = unb64(auth.optString("n"));
        byte[] proof = unb64(auth.optString("m"));
        if (clientNonce.length != NONCE_LEN
                || !MessageDigest.isEqual(proof, hmac(pairingKey, "C", serverNonce, clientNonce))) {
            writeJson(out, Json.of("denied"));
            throw new AuthException("wrong pairing code");
        }
        writeJson(out, Json.of("ok", "m", b64(hmac(pairingKey, "S", serverNonce, clientNonce))));
        return new Channel(link, in, out, hmac(pairingKey, "K", serverNonce, clientNonce), true);
    }

    /** Runs the main-phone side of the handshake on a freshly connected Wi-Fi socket. */
    public static Channel clientHandshake(Socket s, byte[] pairingKey) throws IOException {
        s.setSoTimeout(HANDSHAKE_TIMEOUT_MS);
        Channel c = clientHandshake(s.getInputStream(), s.getOutputStream(), s, pairingKey);
        s.setSoTimeout(0);
        return c;
    }

    /**
     * Runs the main-phone side of the handshake on any stream pair. Streams without a read
     * timeout (Bluetooth) need the caller to close {@code link} if the handshake stalls.
     */
    public static Channel clientHandshake(InputStream rawIn, OutputStream rawOut, Closeable link,
                                          byte[] pairingKey) throws IOException {
        DataInputStream in = new DataInputStream(new BufferedInputStream(rawIn));
        DataOutputStream out = new DataOutputStream(new BufferedOutputStream(rawOut));

        JSONObject hello = readJson(in);
        if (!"hello".equals(hello.optString("t"))) throw new IOException("not a Wasla phone");
        if (hello.optInt("v") != VERSION) throw new IOException("the two phones run different Wasla versions");
        byte[] serverNonce = unb64(hello.optString("n"));
        if (serverNonce.length != NONCE_LEN) throw new IOException("bad handshake");

        byte[] clientNonce = random(NONCE_LEN);
        writeJson(out, Json.of("auth", "n", b64(clientNonce),
                "m", b64(hmac(pairingKey, "C", serverNonce, clientNonce))));

        JSONObject reply = readJson(in);
        if ("denied".equals(reply.optString("t"))) throw new AuthException("wrong pairing code");
        if (!"ok".equals(reply.optString("t"))) throw new IOException("unexpected handshake message");
        if (!MessageDigest.isEqual(unb64(reply.optString("m")),
                hmac(pairingKey, "S", serverNonce, clientNonce))) {
            throw new AuthException("the other phone does not know the pairing code");
        }
        return new Channel(link, in, out, hmac(pairingKey, "K", serverNonce, clientNonce), false);
    }

    // ---------------------------------------------------------------- messages

    /** Encrypts and sends one message. Safe to call from several threads. */
    public synchronized void send(JSONObject message) throws IOException {
        byte[] plain = message.toString().getBytes(StandardCharsets.UTF_8);
        long counter = sendCounter++;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.ENCRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv(sendDir, counter)));
            byte[] sealed = c.doFinal(plain);
            ByteBuffer frame = ByteBuffer.allocate(8 + sealed.length);
            frame.putLong(counter).put(sealed);
            writeFrame(out, frame.array());
        } catch (GeneralSecurityException e) {
            throw new IOException("encryption failed", e);
        }
    }

    /**
     * Blocks until the next message arrives. Returns null when the other phone closes the
     * connection. Call it from one thread only.
     */
    public JSONObject receive() throws IOException {
        byte[] frame = readFrame(in, MAX_FRAME);
        if (frame == null) return null;
        if (frame.length < 8 + TAG_BITS / 8) throw new IOException("short frame");
        long counter = ByteBuffer.wrap(frame, 0, 8).getLong();
        if (counter <= lastRecvCounter) throw new AuthException("replayed frame");
        byte[] plain;
        try {
            Cipher c = Cipher.getInstance("AES/GCM/NoPadding");
            c.init(Cipher.DECRYPT_MODE, key, new GCMParameterSpec(TAG_BITS, iv(recvDir, counter)));
            plain = c.doFinal(frame, 8, frame.length - 8);
        } catch (GeneralSecurityException e) {
            throw new AuthException("frame failed authentication");
        }
        lastRecvCounter = counter;
        try {
            return new JSONObject(new String(plain, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("bad message", e);
        }
    }

    @Override
    public void close() {
        try {
            link.close();
        } catch (IOException ignored) {
            // already closed
        }
    }

    // ---------------------------------------------------------------- helpers

    private static byte[] iv(int direction, long counter) {
        return ByteBuffer.allocate(12).putInt(direction).putLong(counter).array();
    }

    private static byte[] hmac(byte[] key, String label, byte[] a, byte[] b) {
        try {
            Mac mac = Mac.getInstance("HmacSHA256");
            mac.init(new SecretKeySpec(key, "HmacSHA256"));
            mac.update(label.getBytes(StandardCharsets.UTF_8));
            mac.update(a);
            mac.update(b);
            return mac.doFinal();
        } catch (GeneralSecurityException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] random(int len) {
        byte[] b = new byte[len];
        RNG.nextBytes(b);
        return b;
    }

    private static String b64(byte[] b) {
        return Base64.getEncoder().encodeToString(b);
    }

    private static byte[] unb64(String s) {
        try {
            return Base64.getDecoder().decode(s);
        } catch (IllegalArgumentException e) {
            return new byte[0];
        }
    }

    private static void writeJson(DataOutputStream out, JSONObject o) throws IOException {
        writeFrame(out, o.toString().getBytes(StandardCharsets.UTF_8));
    }

    private static JSONObject readJson(DataInputStream in) throws IOException {
        byte[] frame = readFrame(in, MAX_HANDSHAKE_FRAME);
        if (frame == null) throw new EOFException("connection closed during handshake");
        try {
            return new JSONObject(new String(frame, StandardCharsets.UTF_8));
        } catch (JSONException e) {
            throw new IOException("bad handshake message", e);
        }
    }

    private static void writeFrame(DataOutputStream out, byte[] payload) throws IOException {
        out.writeInt(payload.length);
        out.write(payload);
        out.flush();
    }

    private static byte[] readFrame(DataInputStream in, int max) throws IOException {
        int len;
        try {
            len = in.readInt();
        } catch (EOFException e) {
            return null;
        }
        if (len < 0 || len > max) throw new IOException("frame too large");
        byte[] b = new byte[len];
        in.readFully(b);
        return b;
    }
}
