package org.colgram.core;

import android.util.Log;

import java.io.DataInputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.Socket;

/**
 * A datagram socket whose peers are reached through a SOCKS5 proxy UDP ASSOCIATE.
 *
 * <p>This exists for one measured situation. The WARP edge does not answer UDP from this network at
 * all - a QUIC Initial and a WireGuard handshake to it both get nothing, from every source address, on
 * every port the registration names - while TCP to the same addresses completes TLS and HTTP/3. A proxy
 * TCP egress sits on the far side of that block, so a datagram sent through its ASSOCIATE leaves from
 * somewhere the edge does answer.
 *
 * <p>Two things make this narrower than it looks, and both were measured rather than assumed:
 *
 * <ul>
 *   <li>UDP ASSOCIATE is a separate capability from CONNECT. The pool nodes that complete an MTProto
 *       handshake answer the SOCKS greeting with EOF when it is not MTProto, and the ones on the odd
 *       ports accept the association and then never reply to it. {@link #open} treats both as "cannot
 *       carry datagrams", returns null, and the caller falls back to a direct socket rather than
 *       reporting a session that will never move a packet.
 *   <li>The proxy BND.ADDR is frequently 0.0.0.0 or 127.0.0.1, which name the proxy own side and not
 *       ours. Sending there reaches nothing, so those are resolved against our own address, which is
 *       the only one of the two the proxy can deliver to.
 * </ul>
 */
final class SocksUdpRelay {
    private static final String TAG = "ColgramUdpRelay";
    private static final int GREETING_TIMEOUT_MS = 8000;
    private static final int ASSOCIATE_TIMEOUT_MS = 8000;

    private final DatagramSocket datagrams;
    private final DataInputStream in;
    private final OutputStream out;
    private final String bound;

    private SocksUdpRelay(Socket control, DatagramSocket datagrams,
                          DataInputStream in, OutputStream out, String bound) {
        this.datagrams = datagrams;
        this.in = in;
        this.out = out;
        this.bound = bound;
    }

    DatagramSocket socket() {
        return datagrams;
    }

    String boundAddress() {
        return bound;
    }

    /** Opens the association, or returns null when this proxy cannot carry datagrams. */
    static SocksUdpRelay open(String hostAndPort) {
        if (hostAndPort == null || hostAndPort.trim().isEmpty()) return null;
        String hp = hostAndPort.trim();
        int colon = hp.lastIndexOf(':');
        if (colon <= 0) return null;
        String host = hp.substring(0, colon);
        int port;
        try {
            port = Integer.parseInt(hp.substring(colon + 1));
        } catch (NumberFormatException e) {
            return null;
        }

        Socket ctrl = null;
        DatagramSocket dgram = null;
        try {
            ctrl = new Socket();
            android.net.VpnService sysVpn = ColgramDpiBypass.activeSystemDpiVpn();
            boolean protectSocket = sysVpn != null && !ColgramDohResolver.isLoopbackHost(host);
            if (protectSocket && !sysVpn.protect(ctrl)) {
                ctrl.close();
                return null;
            }
            // resolveOrSystem answers an array because that is what InetAddress takes; a proxy name
            // that the system resolver cannot answer is the case the DoH resolver exists for.
            java.net.InetAddress[] addrs = ColgramDohResolver.resolveOrSystem(host);
            java.net.InetAddress target1 = addrs != null && addrs.length > 0 ? addrs[0]
                    : java.net.InetAddress.getByAddress(new byte[]{0, 0, 0, 0});
            ctrl.connect(new InetSocketAddress(target1, port), GREETING_TIMEOUT_MS);
            ctrl.setTcpNoDelay(true);
            DataInputStream in = new DataInputStream(ctrl.getInputStream());
            OutputStream out = ctrl.getOutputStream();

            out.write(new byte[]{0x05, 0x01, 0x00});
            out.flush();
            int v = in.read();
            int m = in.read();
            if (v != 0x05 || m != 0x00) {
                Log.i(TAG, "relay " + hp + " answered method 0x" + Integer.toHexString(m)
                        + " to a SOCKS greeting; not a SOCKS proxy");
                ctrl.close();
                return null;
            }

            dgram = new DatagramSocket();
            if (protectSocket && !sysVpn.protect(dgram)) {
                dgram.close();
                ctrl.close();
                return null;
            }
            dgram.setSoTimeout(1);

            byte[] mine = dgram.getLocalAddress().getAddress();
            out.write(new byte[]{0x05, 0x03, 0x00, 0x01,
                    mine[0], mine[1], mine[2], mine[3],
                    (byte) (dgram.getLocalPort() >> 8), (byte) dgram.getLocalPort()});
            out.flush();

            ctrl.setSoTimeout(ASSOCIATE_TIMEOUT_MS);
            int rv = in.read();
            int rc = in.read();
            if (rv != 0x05 || rc != 0x00) {
                Log.i(TAG, "relay " + hp + " refused UDP ASSOCIATE with code " + rc);
                dgram.close();
                ctrl.close();
                return null;
            }
            in.read(); // RSV
            int atyp = in.read();
            String bHost = "0.0.0.0";
            if (atyp == 0x01) {
                byte[] a = new byte[4];
                in.readFully(a);
                bHost = (a[0] & 0xFF) + "." + (a[1] & 0xFF) + "." + (a[2] & 0xFF) + "." + (a[3] & 0xFF);
            } else if (atyp == 0x03) {
                int len = in.read();
                byte[] a = new byte[Math.max(0, len)];
                if (len > 0) in.readFully(a);
                bHost = new String(a);
            } else if (atyp == 0x04) {
                byte[] a = new byte[16];
                in.readFully(a);
            }
            int bPort = (in.read() << 8) | in.read();
            if (bPort == 0) {
                Log.i(TAG, "relay " + hp + " bound port 0; it has no address to send to");
                dgram.close();
                ctrl.close();
                return null;
            }
            String target = bHost;
            if ("0.0.0.0".equals(bHost) || "127.0.0.1".equals(bHost) || bHost.startsWith("::")) {
                InetAddress self = ColgramUdpTunnel.localIPv4();
                if (self != null) target = self.getHostAddress();
            }
            return new SocksUdpRelay(ctrl, dgram, in, out, target + ":" + bPort);
        } catch (Throwable t) {
            Log.i(TAG, "relay " + hp + " unusable: " + t.getClass().getSimpleName());
            try {
                if (dgram != null) dgram.close();
            } catch (Throwable ignored) {
            }
            try {
                if (ctrl != null) ctrl.close();
            } catch (Throwable ignored) {
            }
            return null;
        }
    }

    /** Build an RFC 1928 SOCKS5 UDP request datagram (RSV(2), FRAG(1), ATYP(1), ADDR, PORT(2), DATA). */
    static byte[] buildUdpPacket(byte[] payload, int payloadOffset, int len, InetAddress to, int toPort) {
        byte[] addr = to.getAddress();
        if (addr.length != 4 && addr.length != 16) {
            throw new IllegalArgumentException("Unsupported InetAddress length: " + addr.length);
        }
        int hdrLen = 6 + addr.length;
        byte[] pkt = new byte[hdrLen + len];
        pkt[0] = 0x00;
        pkt[1] = 0x00;
        pkt[2] = 0x00;
        pkt[3] = (byte) (addr.length == 4 ? 0x01 : 0x04);
        System.arraycopy(addr, 0, pkt, 4, addr.length);
        int p = 4 + addr.length;
        pkt[p++] = (byte) ((toPort >>> 8) & 0xFF);
        pkt[p++] = (byte) (toPort & 0xFF);
        if (len > 0) {
            System.arraycopy(payload, payloadOffset, pkt, p, len);
        }
        return pkt;
    }

    /** Wrap one datagram in the SOCKS5 UDP header and send it to the proxy. */
    void sendTo(byte[] payload, int payloadOffset, int len, InetAddress to, int toPort) throws IOException {
        byte[] pkt = buildUdpPacket(payload, payloadOffset, len, to, toPort);

        if (bound == null) {
            throw new IOException("Invalid SOCKS UDP relay bound address: null");
        }
        int c = bound.lastIndexOf(':');
        if (c <= 0 || c + 1 >= bound.length()) {
            throw new IOException("Invalid SOCKS UDP relay bound address: " + bound);
        }
        InetAddress bAddr = InetAddress.getByName(bound.substring(0, c));
        int bPort;
        try {
            bPort = Integer.parseInt(bound.substring(c + 1));
        } catch (NumberFormatException nfe) {
            throw new IOException("Invalid SOCKS UDP relay bound port: " + bound, nfe);
        }
        if (bPort < 1 || bPort > 65_535) {
            throw new IOException("SOCKS UDP relay bound port out of range: " + bPort);
        }
        datagrams.send(new DatagramPacket(pkt, pkt.length, bAddr, bPort));
    }
}
