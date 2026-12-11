package com.canvashome;

import android.content.Context;
import android.util.Base64;

import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.math.BigInteger;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPrivateKey;
import java.security.interfaces.RSAPublicKey;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;

/**
 * Just enough of the ADB protocol to run shell commands on this TV through its own network
 * debugging port (127.0.0.1:5555), like `adb shell` from a computer. Canvas needs it for the one
 * thing an app can't otherwise do on Android 12: press remote keys in another app (Art Mode's
 * menus, for the automatic photo refresh, see {@link ArtModeRefresh}).
 *
 * The first connection makes the TV ask "Allow USB debugging?" for Canvas's key (generated here
 * and kept in the app's private files); with "Always allow" ticked it never asks again.
 *
 * The protocol: 24-byte little-endian headers (command, arg0, arg1, length, checksum, magic),
 * CNXN to connect, AUTH with a signed token or the public key, then OPEN "shell:..." and read
 * WRTE packets (each acknowledged with OKAY) until CLSE.
 */
final class AdbClient implements Closeable {
    private static final int CNXN = 0x4e584e43, AUTH = 0x48545541, OPEN = 0x4e45504f, OKAY = 0x59414b4f,
            CLSE = 0x45534c43, WRTE = 0x45545257;
    private static final int VERSION = 0x01000000, MAX_DATA = 4096;
    private static final int AUTH_TOKEN = 1, AUTH_SIGNATURE = 2, AUTH_RSAPUBLICKEY = 3;
    // DER prefix of a SHA-1 DigestInfo: adbd signs its 20-byte token as if it were a SHA-1 digest.
    private static final byte[] SHA1_PREFIX = {0x30, 0x21, 0x30, 0x09, 0x06, 0x05, 0x2b, 0x0e, 0x03, 0x02,
            0x1a, 0x05, 0x00, 0x04, 0x14};

    private final Socket socket;
    private final InputStream in;
    private final OutputStream out;
    private int nextId = 1;

    private AdbClient(Socket socket) throws IOException {
        this.socket = socket;
        in = socket.getInputStream();
        out = socket.getOutputStream();
    }

    /**
     * Connects and authenticates. {@code approveMs} is how long to wait for someone to accept the
     * TV's "Allow debugging?" prompt the first time; once approved it answers at once.
     */
    static AdbClient connect(Context c, String host, int port, int approveMs) throws IOException {
        KeyPair keys = keys(c);
        Socket s = new Socket();
        s.connect(new InetSocketAddress(host, port), 5000);
        // Long enough for a run of key presses; a dead connection still fails eventually.
        s.setSoTimeout(120_000);
        AdbClient a = new AdbClient(s);
        try {
            a.send(CNXN, VERSION, MAX_DATA, "host::\0".getBytes("UTF-8"));
            boolean signed = false;
            while (true) {
                Msg m = a.read();
                if (m.cmd == CNXN) return a;
                if (m.cmd != AUTH || m.arg0 != AUTH_TOKEN) throw new IOException("unexpected adb reply " + Integer.toHexString(m.cmd));
                if (!signed) {
                    a.send(AUTH, AUTH_SIGNATURE, 0, sign((RSAPrivateKey) keys.getPrivate(), m.data));
                    signed = true;
                } else {
                    // Not known yet: offer the key, which makes the TV ask, and wait for the answer.
                    a.send(AUTH, AUTH_RSAPUBLICKEY, 0, publicKey((RSAPublicKey) keys.getPublic()));
                    s.setSoTimeout(approveMs);
                    Msg reply = a.read();
                    s.setSoTimeout(120_000);
                    if (reply.cmd == CNXN) return a;
                    throw new IOException("the TV didn't accept Canvas's debugging key");
                }
            }
        } catch (IOException e) {
            a.close();
            throw e;
        }
    }

    /** Runs a shell command and returns what it printed. */
    String shell(String command) throws IOException {
        int local = nextId++;
        send(OPEN, local, 0, ("shell:" + command + "\0").getBytes("UTF-8"));
        ByteArrayOutputStream result = new ByteArrayOutputStream();
        int remote = 0;
        while (true) {
            Msg m = read();
            if (m.arg1 != local) continue; // another stream's packet
            if (m.cmd == OKAY) {
                remote = m.arg0;
            } else if (m.cmd == WRTE) {
                result.write(m.data);
                send(OKAY, local, m.arg0, new byte[0]);
            } else if (m.cmd == CLSE) {
                send(CLSE, local, remote == 0 ? m.arg0 : remote, new byte[0]);
                return result.toString("UTF-8");
            }
        }
    }

    @Override
    public void close() {
        try {
            socket.close();
        } catch (IOException ignored) {
            // closing anyway
        }
    }

    // ---------------------------------------------------------------- packets

    private static final class Msg {
        int cmd, arg0, arg1;
        byte[] data;
    }

    private void send(int cmd, int arg0, int arg1, byte[] data) throws IOException {
        int sum = 0;
        for (byte b : data) sum += b & 0xff;
        ByteBuffer h = ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN);
        h.putInt(cmd).putInt(arg0).putInt(arg1).putInt(data.length).putInt(sum).putInt(~cmd);
        out.write(h.array());
        out.write(data);
        out.flush();
    }

    private Msg read() throws IOException {
        ByteBuffer h = ByteBuffer.wrap(readFully(24)).order(ByteOrder.LITTLE_ENDIAN);
        Msg m = new Msg();
        m.cmd = h.getInt();
        m.arg0 = h.getInt();
        m.arg1 = h.getInt();
        int len = h.getInt();
        if (len < 0 || len > 1 << 20) throw new IOException("bad adb packet");
        m.data = readFully(len);
        return m;
    }

    private byte[] readFully(int n) throws IOException {
        byte[] b = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(b, off, n - off);
            if (r < 0) throw new IOException("adb connection closed");
            off += r;
        }
        return b;
    }

    // ---------------------------------------------------------------- keys

    /** Canvas's own RSA key, made once. */
    private static synchronized KeyPair keys(Context c) throws IOException {
        File priv = new File(c.getFilesDir(), "adbkey"), pub = new File(c.getFilesDir(), "adbkey.pub");
        try {
            KeyFactory kf = KeyFactory.getInstance("RSA");
            if (priv.exists() && pub.exists()) {
                return new KeyPair(kf.generatePublic(new X509EncodedKeySpec(readFile(pub))),
                        kf.generatePrivate(new PKCS8EncodedKeySpec(readFile(priv))));
            }
            KeyPairGenerator g = KeyPairGenerator.getInstance("RSA");
            g.initialize(2048);
            KeyPair k = g.generateKeyPair();
            writeFile(priv, k.getPrivate().getEncoded());
            writeFile(pub, k.getPublic().getEncoded());
            return k;
        } catch (java.security.GeneralSecurityException e) {
            throw new IOException("no RSA key: " + e.getMessage());
        }
    }

    /** PKCS#1 v1.5 signature of the token as a SHA-1 digest, done with plain BigIntegers. */
    private static byte[] sign(RSAPrivateKey key, byte[] token) {
        int k = (key.getModulus().bitLength() + 7) / 8;
        byte[] em = new byte[k];
        int t = SHA1_PREFIX.length + token.length;
        em[0] = 0;
        em[1] = 1;
        for (int i = 2; i < k - t - 1; i++) em[i] = (byte) 0xff;
        em[k - t - 1] = 0;
        System.arraycopy(SHA1_PREFIX, 0, em, k - t, SHA1_PREFIX.length);
        System.arraycopy(token, 0, em, k - token.length, token.length);
        byte[] s = new BigInteger(1, em).modPow(key.getPrivateExponent(), key.getModulus()).toByteArray();
        byte[] sig = new byte[k];
        int copy = Math.min(s.length, k);
        System.arraycopy(s, s.length - copy, sig, k - copy, copy);
        return sig;
    }

    /** The public key in adb's format: Android's RSAPublicKey struct, base64, then a name. */
    private static byte[] publicKey(RSAPublicKey key) throws IOException {
        BigInteger n = key.getModulus();
        int words = 64; // 2048 bits
        BigInteger r32 = BigInteger.ONE.shiftLeft(32);
        BigInteger n0inv = r32.subtract(n.mod(r32).modInverse(r32)).mod(r32);
        BigInteger rr = BigInteger.ONE.shiftLeft(words * 32).pow(2).mod(n);
        ByteBuffer b = ByteBuffer.allocate(4 + 4 + words * 4 * 2 + 4).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(words).putInt(n0inv.intValue());
        for (int i = 0; i < words; i++) b.putInt(n.shiftRight(32 * i).mod(r32).intValue());
        for (int i = 0; i < words; i++) b.putInt(rr.shiftRight(32 * i).mod(r32).intValue());
        b.putInt(key.getPublicExponent().intValue());
        String s = Base64.encodeToString(b.array(), Base64.NO_WRAP) + " canvas@" + android.os.Build.MODEL.replace(' ', '_') + "\0";
        return s.getBytes("UTF-8");
    }

    private static byte[] readFile(File f) throws IOException {
        return ArtStore.readAll(new FileInputStream(f));
    }

    private static void writeFile(File f, byte[] bytes) throws IOException {
        OutputStream o = new FileOutputStream(f);
        try {
            o.write(bytes);
        } finally {
            o.close();
        }
    }
}
