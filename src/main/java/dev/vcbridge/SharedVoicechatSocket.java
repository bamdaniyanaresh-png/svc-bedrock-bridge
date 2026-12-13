package dev.vcbridge;

import de.maxhenkel.voicechat.api.RawUdpPacket;
import de.maxhenkel.voicechat.api.VoicechatSocket;

import java.io.IOException;
import java.net.BindException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ProtocolException;
import java.net.SocketAddress;
import java.util.Arrays;
import java.util.logging.Logger;

/**
 * Replaces the UDP socket of Simple Voice Chat so that the Bedrock mod can use the SAME port.
 * Simple Voice Chat prefixes every packet with the magic byte 0xFF. Packets with that byte go to Simple Voice
 * Chat, all other packets (the protocol of the Android mod starts with 0..4) go to the {@link Gateway}.
 * Only ONE addon can replace the socket of Simple Voice Chat.
 */
final class SharedVoicechatSocket implements VoicechatSocket {

    private static final int BUFFER_SIZE = 4096;
    private static final int MAGIC_BYTE = 0xFF; // first byte of every Simple Voice Chat packet

    private static final class Packet implements RawUdpPacket {
        private final byte[] data;
        private final SocketAddress address;
        private final long timestamp = System.currentTimeMillis();

        Packet(byte[] data, SocketAddress address) {
            this.data = data;
            this.address = address;
        }

        @Override
        public byte[] getData() {
            return data;
        }

        @Override
        public long getTimestamp() {
            return timestamp;
        }

        @Override
        public SocketAddress getSocketAddress() {
            return address;
        }
    }

    private final Gateway gateway;
    private final Logger log;
    private final byte[] buffer = new byte[BUFFER_SIZE];
    private volatile DatagramSocket socket;

    SharedVoicechatSocket(Gateway gateway, Logger log) {
        this.gateway = gateway;
        this.log = log;
    }

    @Override
    public void open(int port, String bindAddress) throws Exception {
        if (socket != null) {
            throw new IllegalStateException("Socket already opened");
        }
        InetAddress address = null;
        try {
            if (bindAddress != null && !bindAddress.isEmpty()) {
                address = InetAddress.getByName(bindAddress);
            }
        } catch (Exception e) {
            log.warning("Failed to parse bind IP address '" + bindAddress + "', using the wildcard address");
        }
        try {
            socket = new DatagramSocket(port, address);
        } catch (BindException e) {
            if (address == null || "0.0.0.0".equals(bindAddress)) throw e;
            socket = new DatagramSocket(port);
        }
        log.info("Bedrock voice gateway is sharing UDP port " + socket.getLocalPort() + " with Simple Voice Chat");
    }

    @Override
    public RawUdpPacket read() throws Exception {
        DatagramSocket s = socket;
        if (s == null) throw new IllegalStateException("Socket not opened yet");
        DatagramPacket packet = new DatagramPacket(buffer, buffer.length);
        while (true) {
            s.receive(packet);
            int n = packet.getLength();
            if (n >= buffer.length) {
                throw new ProtocolException("Packet from " + packet.getSocketAddress() + " is too large");
            }
            if (n > 0 && (buffer[0] & 0xFF) == MAGIC_BYTE) {
                return new Packet(Arrays.copyOfRange(buffer, 0, n), packet.getSocketAddress());
            }
            // not Simple Voice Chat: the Bedrock voice protocol
            if (n > 0 && packet.getSocketAddress() instanceof InetSocketAddress from) {
                gateway.receive(from, buffer, n);
            }
            packet.setLength(buffer.length);
        }
    }

    @Override
    public void send(byte[] data, SocketAddress address) throws Exception {
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        s.send(new DatagramPacket(data, data.length, address));
    }

    /** Used by the gateway to answer the Bedrock players. */
    void sendRaw(byte[] data, int len, InetSocketAddress to) throws IOException {
        DatagramSocket s = socket;
        if (s == null || s.isClosed()) return;
        s.send(new DatagramPacket(data, len, to));
    }

    @Override
    public int getLocalPort() {
        DatagramSocket s = socket;
        return s == null ? -1 : s.getLocalPort();
    }

    @Override
    public void close() {
        DatagramSocket s = socket;
        if (s != null) {
            try {
                s.close();
            } catch (Throwable ignored) {
                // some JDKs throw an Error when closing a datagram socket
            }
        }
    }

    @Override
    public boolean isClosed() {
        DatagramSocket s = socket;
        return s == null || s.isClosed();
    }
}
