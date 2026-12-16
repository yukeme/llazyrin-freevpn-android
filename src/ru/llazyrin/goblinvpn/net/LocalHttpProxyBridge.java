package ru.llazyrin.goblinvpn.net;

import java.io.ByteArrayOutputStream;
import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import ru.llazyrin.goblinvpn.service.AppLogger;

/**
 * Lightweight authenticated HTTP/1.1 CONNECT & HTTP proxy adapter on 127.0.0.1 that bridges
 * into Xray's local SOCKS5 inbound (127.0.0.1:10808) with proper Content-Length/Connection headers
 * on 407 responses so Android OkHttp (HttpURLConnection) and Chromium WebView authenticate cleanly.
 */
public final class LocalHttpProxyBridge {

    private static final String TAG = "LocalHttpProxyBridge";
    public static final int BRIDGE_PORT = 10810;
    private static final int SOCKS_PORT = 10808;

    public interface CredentialSupplier {
        String getUser();
        String getPass();
        String getAuthHeader();
    }

    private final CredentialSupplier creds;
    private final ExecutorService pool = Executors.newCachedThreadPool();
    private volatile ServerSocket serverSocket;
    private volatile boolean running = false;

    public LocalHttpProxyBridge(CredentialSupplier creds) {
        this.creds = creds;
    }

    public synchronized boolean start() {
        if (running && serverSocket != null && !serverSocket.isClosed()) {
            return true;
        }
        try {
            ServerSocket ss = new ServerSocket();
            ss.setReuseAddress(true);
            ss.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), BRIDGE_PORT), 64);
            this.serverSocket = ss;
            this.running = true;
            Thread acceptThread = new Thread(new Runnable() {
                @Override
                public void run() {
                    acceptLoop(ss);
                }
            }, "GoblinHttpBridge-Accept");
            acceptThread.setDaemon(true);
            acceptThread.start();
            AppLogger.i(TAG, "LocalHttpProxyBridge listening on 127.0.0.1:" + BRIDGE_PORT);
            return true;
        } catch (Throwable t) {
            AppLogger.w(TAG, "Failed to bind LocalHttpProxyBridge: " + t.getMessage());
            stop();
            return false;
        }
    }

    public synchronized void stop() {
        running = false;
        ServerSocket ss = this.serverSocket;
        this.serverSocket = null;
        if (ss != null) {
            try { ss.close(); } catch (IOException ignored) {}
        }
    }

    public boolean isAlive() {
        ServerSocket ss = this.serverSocket;
        return running && ss != null && !ss.isClosed();
    }

    private void acceptLoop(ServerSocket ss) {
        while (running && !ss.isClosed()) {
            try {
                final Socket client = ss.accept();
                client.setSoTimeout(30000);
                client.setTcpNoDelay(true);
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        handleClient(client);
                    }
                });
            } catch (IOException e) {
                if (running) {
                    AppLogger.w(TAG, "Bridge accept error: " + e.getMessage());
                }
                break;
            }
        }
    }

    private void handleClient(Socket client) {
        Socket upstream = null;
        try {
            InputStream cin = client.getInputStream();
            OutputStream cout = client.getOutputStream();

            String method = null;
            String destHost = null;
            int destPort = -1;
            String forwardReqLine = null;
            StringBuilder forwardedHeaders = null;

            for (int authAttempt = 0; authAttempt < 2; authAttempt++) {
                String head = readHttpHeaderBlock(cin);
                if (head == null || head.isEmpty()) {
                    return;
                }

                String[] lines = head.split("\r\n");
                String[] reqParts = lines[0].split("\\s+", 3);
                if (reqParts.length < 2) {
                    return;
                }
                method = reqParts[0].toUpperCase(Locale.ROOT);
                String target = reqParts[1];

                String providedAuth = null;
                boolean clientKeepAlive = true;
                forwardedHeaders = new StringBuilder();
                for (int i = 1; i < lines.length; i++) {
                    String line = lines[i];
                    int colon = line.indexOf(':');
                    if (colon <= 0) continue;
                    String name = line.substring(0, colon).trim();
                    String value = line.substring(colon + 1).trim();
                    if ("Proxy-Authorization".equalsIgnoreCase(name)) {
                        providedAuth = value;
                    } else if ("Proxy-Connection".equalsIgnoreCase(name) || "Connection".equalsIgnoreCase(name)) {
                        if ("close".equalsIgnoreCase(value)) {
                            clientKeepAlive = false;
                        }
                    } else {
                        forwardedHeaders.append(name).append(": ").append(value).append("\r\n");
                    }
                }

                String expectedAuth = creds.getAuthHeader();
                if (expectedAuth == null || expectedAuth.isEmpty() || !constantTimeEquals(expectedAuth, providedAuth)) {
                    boolean canKeepAlive = (authAttempt == 0 && clientKeepAlive);
                    byte[] challenge = ("HTTP/1.1 407 Proxy Authentication Required\r\n"
                            + "Proxy-Authenticate: Basic realm=\"llazyrinVPN\"\r\n"
                            + "Content-Length: 0\r\n"
                            + (canKeepAlive
                                ? "Proxy-Connection: keep-alive\r\nConnection: keep-alive\r\n\r\n"
                                : "Connection: close\r\n\r\n")).getBytes(StandardCharsets.US_ASCII);
                    cout.write(challenge);
                    cout.flush();
                    if (!canKeepAlive) {
                        return;
                    }
                    client.setSoTimeout(5000);
                    continue;
                }

                if ("CONNECT".equals(method)) {
                    int lastColon = target.lastIndexOf(':');
                    if (lastColon <= 0) {
                        cout.write("HTTP/1.1 400 Bad Request\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                        cout.flush();
                        return;
                    }
                    destHost = target.substring(0, lastColon).trim();
                    if (destHost.startsWith("[") && destHost.endsWith("]")) {
                        destHost = destHost.substring(1, destHost.length() - 1);
                    }
                    destPort = Integer.parseInt(target.substring(lastColon + 1).trim());
                    forwardReqLine = null;
                } else {
                    java.net.URI u = java.net.URI.create(target);
                    destHost = u.getHost();
                    destPort = u.getPort() > 0 ? u.getPort() : ("https".equalsIgnoreCase(u.getScheme()) ? 443 : 80);
                    String path = u.getRawPath();
                    if (path == null || path.isEmpty()) path = "/";
                    if (u.getRawQuery() != null) path += "?" + u.getRawQuery();
                    String version = reqParts.length > 2 ? reqParts[2] : "HTTP/1.1";
                    forwardReqLine = method + " " + path + " " + version + "\r\n";
                }
                break;
            }

            if (destHost == null || destHost.isEmpty() || destPort <= 0 || destPort > 65535
                    || VpnSubscriptionClient.isDisallowedProxyHost(destHost)) {
                cout.write("HTTP/1.1 403 Forbidden\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                cout.flush();
                return;
            }

            try {
                upstream = openSocks5Tunnel(destHost, destPort);
            } catch (IOException socksErr) {
                cout.write("HTTP/1.1 502 Bad Gateway\r\nContent-Length: 0\r\nConnection: close\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                cout.flush();
                return;
            }
            upstream.setSoTimeout(30000);
            upstream.setTcpNoDelay(true);
            OutputStream uout = upstream.getOutputStream();

            if ("CONNECT".equals(method)) {
                cout.write("HTTP/1.1 200 Connection Established\r\n\r\n".getBytes(StandardCharsets.US_ASCII));
                cout.flush();
            } else {
                uout.write((forwardReqLine + forwardedHeaders + "\r\n").getBytes(StandardCharsets.ISO_8859_1));
                uout.flush();
            }

            client.setSoTimeout(0);
            upstream.setSoTimeout(0);
            final Socket fClient = client;
            final Socket fUp = upstream;
            Thread upToClient = new Thread(new Runnable() {
                @Override
                public void run() {
                    pump(fUp, fClient);
                }
            }, "GoblinHttpBridge-Pump");
            upToClient.setDaemon(true);
            upToClient.start();
            pump(client, upstream);
            try { upToClient.join(1500); } catch (InterruptedException ignored) {}
        } catch (Throwable t) {
            AppLogger.d(TAG, "Bridge session ended: " + t.getMessage());
        } finally {
            closeQuietly(upstream);
            closeQuietly(client);
        }
    }

    private Socket openSocks5Tunnel(String destHost, int destPort) throws IOException {
        Socket s = new Socket();
        s.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), SOCKS_PORT), 4000);
        s.setSoTimeout(6000);
        InputStream in = s.getInputStream();
        OutputStream out = s.getOutputStream();

        String user = creds.getUser();
        String pass = creds.getPass();
        boolean useAuth = user != null && !user.isEmpty() && pass != null && !pass.isEmpty();

        if (useAuth) {
            out.write(new byte[]{0x05, 0x01, 0x02});
        } else {
            out.write(new byte[]{0x05, 0x01, 0x00});
        }
        out.flush();

        byte[] greet = readExact(in, 2);
        if (greet[0] != 0x05) {
            s.close();
            throw new IOException("Invalid SOCKS5 version");
        }
        if (greet[1] == 0x02) {
            byte[] uBytes = (user != null ? user : "").getBytes(StandardCharsets.UTF_8);
            byte[] pBytes = (pass != null ? pass : "").getBytes(StandardCharsets.UTF_8);
            byte[] authReq = new byte[3 + uBytes.length + pBytes.length];
            authReq[0] = 0x01;
            authReq[1] = (byte) uBytes.length;
            System.arraycopy(uBytes, 0, authReq, 2, uBytes.length);
            authReq[2 + uBytes.length] = (byte) pBytes.length;
            System.arraycopy(pBytes, 0, authReq, 3 + uBytes.length, pBytes.length);
            out.write(authReq);
            out.flush();
            byte[] authResp = readExact(in, 2);
            if (authResp[1] != 0x00) {
                s.close();
                throw new IOException("SOCKS5 authentication failed");
            }
        } else if (greet[1] != 0x00) {
            s.close();
            throw new IOException("SOCKS5 unsupported auth method: " + (greet[1] & 0xFF));
        }

        byte[] hostBytes = destHost.getBytes(StandardCharsets.UTF_8);
        if (hostBytes.length > 255) {
            s.close();
            throw new IOException("Hostname too long");
        }
        byte[] req = new byte[7 + hostBytes.length];
        req[0] = 0x05;
        req[1] = 0x01; // CONNECT
        req[2] = 0x00; // RSV
        req[3] = 0x03; // DOMAINNAME (DNS resolved remotely by Xray)
        req[4] = (byte) hostBytes.length;
        System.arraycopy(hostBytes, 0, req, 5, hostBytes.length);
        req[5 + hostBytes.length] = (byte) ((destPort >> 8) & 0xFF);
        req[6 + hostBytes.length] = (byte) (destPort & 0xFF);
        out.write(req);
        out.flush();

        byte[] rep = readExact(in, 4);
        if (rep[1] != 0x00) {
            s.close();
            throw new IOException("SOCKS5 CONNECT failed code=" + (rep[1] & 0xFF));
        }
        int atyp = rep[3] & 0xFF;
        if (atyp == 0x01) {
            readExact(in, 6);
        } else if (atyp == 0x03) {
            int len = in.read();
            if (len < 0) throw new EOFException();
            readExact(in, len + 2);
        } else if (atyp == 0x04) {
            readExact(in, 18);
        }
        return s;
    }

    private static String readHttpHeaderBlock(InputStream in) throws IOException {
        ByteArrayOutputStream baos = new ByteArrayOutputStream(512);
        int matched = 0;
        int b;
        while (baos.size() < 16384 && (b = in.read()) != -1) {
            baos.write(b);
            if ((matched == 0 && b == '\r') || (matched == 2 && b == '\r')) {
                matched++;
            } else if ((matched == 1 && b == '\n') || (matched == 3 && b == '\n')) {
                matched++;
                if (matched == 4) {
                    return baos.toString("ISO-8859-1");
                }
            } else {
                matched = (b == '\r') ? 1 : 0;
            }
        }
        return null;
    }

    private static byte[] readExact(InputStream in, int n) throws IOException {
        byte[] buf = new byte[n];
        int off = 0;
        while (off < n) {
            int r = in.read(buf, off, n - off);
            if (r < 0) throw new EOFException("Unexpected EOF");
            off += r;
        }
        return buf;
    }

    private static void pump(Socket src, Socket dst) {
        byte[] buf = new byte[32768];
        try {
            InputStream in = src.getInputStream();
            OutputStream out = dst.getOutputStream();
            int n;
            while ((n = in.read(buf)) != -1) {
                out.write(buf, 0, n);
                out.flush();
            }
            try { dst.shutdownOutput(); } catch (IOException ignored) {}
        } catch (IOException ignored) {
            closeQuietly(src);
            closeQuietly(dst);
        }
    }

    private static boolean constantTimeEquals(String a, String b) {
        if (a == null || b == null) return false;
        return MessageDigest.isEqual(a.getBytes(StandardCharsets.UTF_8), b.getBytes(StandardCharsets.UTF_8));
    }

    private static void closeQuietly(Socket s) {
        if (s != null) {
            try { s.close(); } catch (IOException ignored) {}
        }
    }
}
