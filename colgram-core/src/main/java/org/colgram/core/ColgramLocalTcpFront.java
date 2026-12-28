package org.colgram.core;

import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Semaphore;

/** Byte-preserving local shaping in front of the exact selected proxy, not another relay. */
public final class ColgramLocalTcpFront implements AutoCloseable {
    @SuppressWarnings("unused")
    private static final int SOCKET_BUFFER_BYTES = 262144;
    static final int HIGH_SPEED_SOCKET_BUFFER_BYTES = 524288;
    private static final int STREAM_COPY_BUFFER_BYTES = 64 * 1024;
    private static final int IDLE_READ_TIMEOUT_MS = 300_000;
    private static final int HALF_CLOSE_TIMEOUT_MS = 15_000;
    private static final int MAX_POOLED_COPY_BUFFERS = 24;
    private static final java.util.concurrent.ConcurrentLinkedQueue<byte[]> COPY_BUFFER_POOL =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.concurrent.atomic.AtomicInteger COPY_BUFFER_POOL_COUNT =
            new java.util.concurrent.atomic.AtomicInteger(0);
    private static final Semaphore SLOTS = new Semaphore(64);

    private static byte[] borrowCopyBuffer() {
        byte[] buf = COPY_BUFFER_POOL.poll();
        if (buf != null) {
            COPY_BUFFER_POOL_COUNT.decrementAndGet();
            return buf;
        }
        return new byte[STREAM_COPY_BUFFER_BYTES];
    }

    private static void recycleCopyBuffer(byte[] buf) {
        if (buf == null || buf.length != STREAM_COPY_BUFFER_BYTES) return;
        if (COPY_BUFFER_POOL_COUNT.incrementAndGet() <= MAX_POOLED_COPY_BUFFERS) {
            COPY_BUFFER_POOL.offer(buf);
        } else {
            COPY_BUFFER_POOL_COUNT.decrementAndGet();
        }
    }
    private static final ExecutorService IO = new java.util.concurrent.ThreadPoolExecutor(
            0, 192, 30L, java.util.concurrent.TimeUnit.SECONDS,
            new java.util.concurrent.SynchronousQueue<>(),
            r -> {
                Thread t = new Thread(() -> {
                    ColgramDpiBypass.setThreadPriorityQuiet(android.os.Process.THREAD_PRIORITY_LESS_FAVORABLE);
                    r.run();
                }, "colgram-base-pipe");
                t.setDaemon(true);
                t.setUncaughtExceptionHandler((th, ex) -> {});
                return t;
            });
    private static final Set<Integer> ACTIVE_FRONT_PORTS = ConcurrentHashMap.newKeySet();
    private final ServerSocket listener;
    private final String host;
    private final int targetPort;
    private final boolean viaLocalBypass;
    private final Set<Socket> sockets = ConcurrentHashMap.newKeySet();
    private final java.util.concurrent.CountDownLatch acceptExited = new java.util.concurrent.CountDownLatch(1);
    private volatile Thread acceptThread;
    private volatile boolean closed;

    public static boolean isActiveFrontPort(int port) {
        return port > 0 && ACTIVE_FRONT_PORTS.contains(port);
    }

    public ColgramLocalTcpFront(String host, int port) throws IOException {
        this(host, port, false);
    }

    public ColgramLocalTcpFront(String host, int port, boolean viaLocalBypass) throws IOException {
        if (host == null || host.isEmpty() || port < 1 || port > 65535)
            throw new IllegalArgumentException("Invalid base destination");
        this.host = host.trim();
        this.targetPort = port;
        this.viaLocalBypass = viaLocalBypass;
        listener = new ServerSocket();
        listener.setReuseAddress(true);
        listener.bind(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), 0), 64);
        ACTIVE_FRONT_PORTS.add(listener.getLocalPort());
        try {
            IO.execute(this::accept);
        } catch (RuntimeException rejected) {
            acceptExited.countDown();
            close();
            throw new IOException("Local TCP front executor rejected accept loop", rejected);
        } catch (Error error) {
            acceptExited.countDown();
            close();
            throw error;
        }
    }

    public boolean isViaLocalBypass() { return viaLocalBypass; }

    public String targetHost() { return host; }

    public int targetPort() { return targetPort; }

    public int port() { return closed ? 0 : listener.getLocalPort(); }

    private void accept() {
        acceptThread = Thread.currentThread();
        try {
            while (!closed) {
                Socket client = listener.accept();
                if (closed || !SLOTS.tryAcquire()) { closeSocket(client); continue; }
                sockets.add(client);
                try {
                    IO.execute(() -> relay(client));
                } catch (Throwable rejected) {
                    sockets.remove(client);
                    closeSocket(client);
                    SLOTS.release();
                }
            }
        } catch (IOException ignored) {
        } finally {
            close();
            acceptExited.countDown();
        }
    }

    private static boolean connectViaLocalBypass(Socket target, String host, int targetPort, int listenerPort)
            throws IOException {
        int bypassPort = ColgramDpiBypass.activePort();
        if (!ColgramDpiBypass.isBound() || bypassPort <= 0 || bypassPort == targetPort
                || targetPort == listenerPort || ColgramDohResolver.isLoopbackHost(host)
                || isActiveFrontPort(targetPort)) {
            return false;
        }
        target.connect(new InetSocketAddress("127.0.0.1", bypassPort), 4500);
        target.setSoTimeout(6000);
        OutputStream tOut = target.getOutputStream();
        InputStream tIn = target.getInputStream();
        tOut.write(new byte[]{0x05, 0x02, ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD, 0x00});
        tOut.flush();
        int ver = tIn.read();
        int method = tIn.read();
        if (ver != 5 || ((byte) method != ColgramDpiBypass.PROXY_HOP_BYPASS_METHOD && method != 0)) {
            throw new IOException("Unexpected SOCKS5 bypass method " + ver + ":" + method);
        }
        String cleanHost = host.trim();
        if (cleanHost.startsWith("[") && cleanHost.endsWith("]") && cleanHost.length() > 2) {
            cleanHost = cleanHost.substring(1, cleanHost.length() - 1);
        }
        boolean connected;
        if (ColgramDohResolver.isIpLiteral(cleanHost)) {
            byte[] ipBytes = InetAddress.getByName(cleanHost).getAddress();
            connected = ColgramSocks5Codec.requestConnect(tOut, tIn::read, ipBytes, targetPort);
        } else {
            connected = ColgramSocks5Codec.requestDomainConnectAfterAuth(tOut, tIn, cleanHost, targetPort);
        }
        if (!connected) {
            throw new IOException("Local DPI bypass CONNECT failed for " + host + ":" + targetPort);
        }
        target.setSoTimeout(IDLE_READ_TIMEOUT_MS);
        return true;
    }

    private void relay(Socket client) {
        Socket target = new Socket(java.net.Proxy.NO_PROXY);
        sockets.add(target);
        try {
            if (closed) return;
            boolean useBypass = viaLocalBypass
                    && ColgramDpiBypass.isBound()
                    && !ColgramDohResolver.isLoopbackHost(host)
                    && targetPort != ColgramDpiBypass.activePort()
                    && targetPort != listener.getLocalPort()
                    && !isActiveFrontPort(targetPort);
            if (!useBypass) {
                android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
                if (sysVpn != null && !ColgramDohResolver.isLoopbackHost(host) && !sysVpn.protect(target)) {
                    android.util.Log.w("ColgramLocalTcpFront",
                            "VpnService.protect returned false on self-excluded socket; continuing unprotected");
                }
            }
            tuneSocketBuffers(client);
            tuneSocketBuffers(target);
            if (useBypass) {
                if (!connectViaLocalBypass(target, host, targetPort, listener.getLocalPort())) {
                    return;
                }
            } else {
                String cleanHost = host.trim();
                if (cleanHost.startsWith("[") && cleanHost.endsWith("]") && cleanHost.length() > 2) {
                    cleanHost = cleanHost.substring(1, cleanHost.length() - 1);
                }
                String dialHost = cleanHost;
                if (!ColgramDohResolver.isIpLiteral(cleanHost) && !ColgramDohResolver.isLoopbackHost(cleanHost)) {
                    try {
                        InetAddress doh = ColgramDohResolver.resolveOrNull(cleanHost);
                        if (doh != null && doh.getHostAddress() != null && !doh.getHostAddress().isEmpty()) {
                            dialHost = doh.getHostAddress();
                        }
                    } catch (Throwable ignored) {}
                }
                target.connect(new InetSocketAddress(dialHost, targetPort), 4500);
            }
            if (closed) return;
            try {
                client.setSoTimeout(IDLE_READ_TIMEOUT_MS);
                target.setSoTimeout(IDLE_READ_TIMEOUT_MS);
            } catch (Throwable ignored) {}
            java.util.concurrent.CountDownLatch downstream = new java.util.concurrent.CountDownLatch(1);
            try {
                IO.execute(() -> {
                    try { copy(target.getInputStream(), client.getOutputStream(), false); }
                    catch (Throwable ignored) {}
                    finally {
                        try { client.shutdownOutput(); } catch (IOException ignored) {}
                        try { client.setSoTimeout(HALF_CLOSE_TIMEOUT_MS); } catch (Throwable ignored) {}
                        downstream.countDown();
                    }
                });
            } catch (Throwable rejected) {
                downstream.countDown();
                return;
            }
            // When useBypass is true, runReplayableProxyHopSession() performs multi-stage native
            // kernel desync on SOCKS5 greeting, SOCKS5 CONNECT, and the first post-CONNECT payload
            // (or direct FakeTLS/MTProto hello), so keep the loopback stream unsplit here to avoid
            // slicing frames before the bypass proxy sees the full record.
            copy(client.getInputStream(), target.getOutputStream(), !useBypass);
            target.shutdownOutput();
            try { target.setSoTimeout(HALF_CLOSE_TIMEOUT_MS); } catch (Throwable ignored) {}
            // Preserve downstream after the caller's FIN (TLS close_notify / final response),
            // but bound the wait so half-open dead peers never pin threads or SLOTS forever.
            downstream.await(HALF_CLOSE_TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
        } catch (IOException ignored) {
        } catch (InterruptedException interrupted) { Thread.currentThread().interrupt();
        } catch (Throwable ignored) {
        } finally {
            closeSocket(client); closeSocket(target);
            sockets.remove(client); sockets.remove(target); SLOTS.release();
        }
    }

    private static void copy(InputStream in, OutputStream out, boolean shape) throws IOException {
        byte[] buffer = borrowCopyBuffer();
        try {
            int count, shaped = 0;
            while ((count = in.read(buffer)) != -1) {
                // Shape SOCKS5 CONNECT requests (10-byte IPv4 / 22-byte IPv6 / domain) with a
                // minimal split so carrier DPI never sees `05 01 00 01 149.154.*` or
                // `kws*.web.telegram.org` in one TCP segment, without a 2-byte sleep(6ms) storm.
                boolean socksConnect = count >= 8 && count <= 262
                        && buffer[0] == 5 && buffer[1] == 1 && buffer[2] == 0
                        && (buffer[3] == 1 || buffer[3] == 3 || buffer[3] == 4);
                if (shape && socksConnect && shaped < 4) {
                    int cut = (buffer[3] == 3 && count > 7) ? Math.min(count - 2, 5 + ((count - 7) / 2)) : 2;
                    if (cut > 0 && cut < count) {
                        out.write(buffer, 0, cut);
                        out.flush();
                        sleepQuiet(1);
                        out.write(buffer, cut, count - cut);
                        out.flush();
                    } else {
                        out.write(buffer, 0, count);
                        out.flush();
                    }
                    shaped++;
                    continue;
                }
                // Shape only the beginning and an actual TLS/FakeTLS ClientHello after SOCKS negotiation.
                // 100% byte-preserving: no injected bytes, no TLS rewriting, no HMAC breakage — slices
                // directly at byte 1 + SNI midpoint so TSPU cannot extract the full FakeTLS/TLS SNI.
                boolean hello = count > 11 && buffer[0] == 22 && buffer[1] == 3 && buffer[5] == 1;
                if (shape && count > 16 && (shaped == 0 || (hello && shaped < 4))) {
                    int[] sni = hello ? ColgramTlsMimic.findTlsSniSpan(buffer, count) : null;
                    if (sni != null) {
                        int sniMid = sni[0] + Math.max(1, (sni[1] - sni[0]) / 2);
                        if (sniMid > 1 && sniMid < count) {
                            out.write(buffer, 0, 1); out.flush();
                            sleepQuiet(1);
                            out.write(buffer, 1, sniMid - 1); out.flush();
                            sleepQuiet(2);
                            out.write(buffer, sniMid, count - sniMid); out.flush();
                            shaped++;
                            continue;
                        }
                    }
                    int cut = hello ? 1 : Math.min(32, count / 2);
                    out.write(buffer, 0, cut); out.flush();
                    sleepQuiet(2);
                    out.write(buffer, cut, count - cut); shaped++;
                } else {
                    out.write(buffer, 0, count);
                }
                flushIfDrained(in, out);
            }
            out.flush();
        } finally {
            recycleCopyBuffer(buffer);
        }
    }

    private static void tuneSocketBuffers(Socket socket) {
        if (socket == null) return;
        try { socket.setTcpNoDelay(true); } catch (Throwable ignored) {}
        try { socket.setKeepAlive(true); } catch (Throwable ignored) {}
        try { socket.setReceiveBufferSize(HIGH_SPEED_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
        try { socket.setSendBufferSize(HIGH_SPEED_SOCKET_BUFFER_BYTES); } catch (Throwable ignored) {}
    }

    private static void flushIfDrained(InputStream in, OutputStream out) throws IOException {
        // CG64.4: Avoid per-read in.available() (ioctl FIONREAD) syscall; SocketOutputStream.flush() is a no-op.
        out.flush();
    }

    private static void sleepQuiet(long ms) throws IOException {
        try { Thread.sleep(ms); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); throw new IOException(e); }
    }

    private static void closeSocket(Socket socket) {
        try { socket.close(); } catch (IOException ignored) {}
    }

    @Override public void close() {
        closed = true;
        ACTIVE_FRONT_PORTS.remove(listener.getLocalPort());
        try { listener.close(); } catch (IOException ignored) {}
        if (Thread.currentThread() != acceptThread) {
            try { acceptExited.await(1500, java.util.concurrent.TimeUnit.MILLISECONDS); }
            catch (InterruptedException ie) { Thread.currentThread().interrupt(); }
        }
        for (Socket socket : sockets) closeSocket(socket);
        sockets.clear();
    }
}
