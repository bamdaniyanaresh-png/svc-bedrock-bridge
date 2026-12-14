package dev.vcbridge;

import java.io.IOException;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetSocketAddress;
import java.net.SocketException;
import java.net.SocketTimeoutException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.logging.Logger;

/**
 * The voice server for the Android (Bedrock) mod, running inside the Java server.
 * It speaks the protocol of the mod over UDP:
 * <pre>
 *   mod -> server : [0][room key]  hello / keep alive        [1][opus]  voice
 *                   [2][text]      status text (logged)      [3][x y z floats LE][dimension]  position
 *   server -> mod : [4][id:2][members:1]  answer to a hello  [1][sender id:2][volume:1][opus]  voice
 * </pre>
 * Players of the same room hear each other (faded by distance when the mods send positions). A room can be
 * connected to a Simple Voice Chat group through a {@link Bridge}: then the Java players of the group are
 * members of the room too.
 */
final class Gateway {

    /** Implemented by a Bridge: receives the voice of the Bedrock players of its room. */
    interface BridgeHandler {
        void onBedrockVoice(int senderId, byte[] opus);
    }

    /** Sends a UDP packet to a Bedrock player (own socket, or the shared socket of Simple Voice Chat). */
    interface PacketSender {
        void send(byte[] data, int len, InetSocketAddress to) throws IOException;
    }

    private static final int PKT_HELLO = 0;
    private static final int PKT_VOICE = 1;
    private static final int PKT_DIAG = 2;
    private static final int PKT_POS = 3;
    private static final int PKT_ACK = 4;

    private static final int MAX_KEY_BYTES = 48;
    private static final int MAX_CLIENTS = 200;
    private static final long CLIENT_TIMEOUT_MS = 10_000;
    private static final long POS_TIMEOUT_MS = 2_000;
    private static final double NEAR = 4.0;

    private abstract static class Member {
        final int id;

        Member(int id) {
            this.id = id;
        }
    }

    private static final class BedrockClient extends Member {
        final InetSocketAddress address;
        final String roomKey;
        volatile long seenMs = System.currentTimeMillis();
        volatile long posMs = 0;
        volatile float x, y, z;
        volatile int dimension;

        BedrockClient(int id, InetSocketAddress address, String roomKey) {
            super(id);
            this.address = address;
            this.roomKey = roomKey;
        }

        boolean hasPosition(long now) {
            return posMs != 0 && now - posMs < POS_TIMEOUT_MS;
        }
    }

    private static final class JavaMember extends Member {
        final UUID uuid;

        JavaMember(int id, UUID uuid) {
            super(id);
            this.uuid = uuid;
        }
    }

    private static final class Room {
        final Map<Integer, Member> members = new ConcurrentHashMap<>();

        int freeId() { // call while holding the Gateway lock
            int id = 1;
            while (members.containsKey(id)) id++;
            return id;
        }
    }

    private final DatagramSocket socket; // null when the socket of Simple Voice Chat is shared
    private final PacketSender sender;
    private final Logger log;
    private final boolean debug;
    private final double range;
    private final boolean allowOtherRooms;

    private final Map<InetSocketAddress, BedrockClient> clients = new ConcurrentHashMap<>();
    private final Map<String, Room> rooms = new ConcurrentHashMap<>();
    private final Map<String, BridgeHandler> bridges = new ConcurrentHashMap<>();
    private final Map<String, Long> unknownRoomLog = new ConcurrentHashMap<>();
    private volatile boolean running = true;
    private long lastCleanupMs = 0;
    private volatile long lastErrorLogMs = 0;
    private Thread reader;

    /** Own UDP port. */
    Gateway(String bindHost, int port, double range, boolean allowOtherRooms, Logger log, boolean debug)
            throws SocketException {
        DatagramSocket own = (bindHost == null || bindHost.isBlank())
                ? new DatagramSocket(port)
                : new DatagramSocket(new InetSocketAddress(bindHost, port));
        own.setSoTimeout(500);
        this.socket = own;
        this.sender = (data, len, to) -> own.send(new DatagramPacket(data, len, to));
        this.range = Math.max(range, NEAR + 1);
        this.allowOtherRooms = allowOtherRooms;
        this.log = log;
        this.debug = debug;
    }

    /** Shares the UDP socket of Simple Voice Chat: packets arrive through {@link #receive}. */
    Gateway(PacketSender sender, double range, boolean allowOtherRooms, Logger log, boolean debug) {
        this.socket = null;
        this.sender = sender;
        this.range = Math.max(range, NEAR + 1);
        this.allowOtherRooms = allowOtherRooms;
        this.log = log;
        this.debug = debug;
    }

    boolean ownsSocket() {
        return socket != null;
    }

    /** A packet that is not a Simple Voice Chat packet arrived on the shared socket. */
    void receive(InetSocketAddress from, byte[] data, int n) {
        try {
            handle(from, data, n);
        } catch (RuntimeException e) {
            if (debug) log.warning("gateway packet error: " + e);
        }
    }

    void start() {
        if (socket == null) {
            log.info("Voice gateway shares the UDP port of Simple Voice Chat (waiting for it to start)");
            return;
        }
        reader = new Thread(this::readLoop, "vcbridge-gateway");
        reader.setDaemon(true);
        reader.start();
        log.info("Voice gateway listening on UDP " + socket.getLocalPort());
    }

    void stop() {
        running = false;
        if (socket != null) socket.close();
    }

    // ------------------------------------------------------------------ bridge side

    void registerBridge(String roomKey, BridgeHandler handler) {
        bridges.put(roomKey, handler);
    }

    void unregisterBridge(String roomKey) {
        bridges.remove(roomKey);
    }

    /** A Java player joined the bridged group: he becomes a member of the room. Returns his id. */
    synchronized int javaJoin(String roomKey, UUID uuid) {
        Room room = rooms.computeIfAbsent(roomKey, key -> new Room());
        for (Member m : room.members.values()) {
            if (m instanceof JavaMember j && j.uuid.equals(uuid)) return j.id;
        }
        int id = room.freeId();
        room.members.put(id, new JavaMember(id, uuid));
        return id;
    }

    synchronized void javaLeave(String roomKey, int id) {
        Room room = rooms.get(roomKey);
        if (room == null) return;
        Member m = room.members.get(id);
        if (m instanceof JavaMember) room.members.remove(id);
        dropIfEmpty(roomKey, room);
    }

    /** A Java player of the group spoke: send his Opus frame to every Bedrock player of the room. */
    int sendFromJava(String roomKey, int javaId, byte[] opus) {
        Room room = rooms.get(roomKey);
        if (room == null) return 0;
        int sent = 0;
        for (Member m : room.members.values()) {
            if (m instanceof BedrockClient c) {
                sendVoice(c.address, javaId, 255, opus);
                sent++;
            }
        }
        return sent;
    }

    int bedrockCount(String roomKey) {
        Room room = rooms.get(roomKey);
        if (room == null) return 0;
        int n = 0;
        for (Member m : room.members.values()) {
            if (m instanceof BedrockClient) n++;
        }
        return n;
    }

    // ------------------------------------------------------------------ network

    private void readLoop() {
        byte[] buf = new byte[1500];
        DatagramPacket packet = new DatagramPacket(buf, buf.length);
        while (running) {
            try {
                packet.setLength(buf.length);
                socket.receive(packet);
                handle((InetSocketAddress) packet.getSocketAddress(), buf, packet.getLength());
            } catch (SocketTimeoutException e) {
                // normal
            } catch (IOException e) {
                if (running && debug) log.warning("gateway receive error: " + e.getMessage());
            } catch (RuntimeException e) {
                long now = System.currentTimeMillis();
                if (now - lastErrorLogMs > 30_000) { // never hide errors, but do not flood the console
                    lastErrorLogMs = now;
                    log.log(java.util.logging.Level.WARNING, "gateway packet error", e);
                }
            }
        }
    }

    private void handle(InetSocketAddress from, byte[] data, int n) {
        if (n < 1) return;
        int kind = data[0] & 0xFF;
        switch (kind) {
            case PKT_DIAG -> log.info("[" + from.getAddress().getHostAddress() + ":" + from.getPort() + "] "
                    + new String(data, 1, Math.min(n - 1, 120), StandardCharsets.UTF_8));
            case PKT_HELLO -> handleHello(from, data, n);
            case PKT_POS -> handlePosition(from, data, n);
            case PKT_VOICE -> handleVoice(from, data, n);
            default -> { }
        }
    }

    private void handleHello(InetSocketAddress from, byte[] data, int n) {
        String key = new String(data, 1, Math.min(n - 1, MAX_KEY_BYTES), StandardCharsets.UTF_8).trim();
        if (key.isEmpty()) key = "default";
        if (!allowOtherRooms && !bridges.containsKey(key)) {
            // Not a configured room (for example "lobby", or a typo in Room/PIN): answer with id 0 so the
            // mod does not keep reconnecting, but do not let it join anything.
            logUnknownRoom(from, key);
            byte[] ack = {PKT_ACK, 0, 0, 0};
            send(from, ack, ack.length);
            return;
        }
        BedrockClient client = join(from, key);
        if (client == null) return;
        Room room = rooms.get(key);
        int members = room == null ? 1 : Math.min(room.members.size(), 255);
        byte[] ack = {PKT_ACK, (byte) (client.id >> 8), (byte) client.id, (byte) members};
        send(from, ack, ack.length);
    }

    /** Tells the admin about a room that is not configured (usually a typo), at most once per 30 s per client. */
    private void logUnknownRoom(InetSocketAddress from, String key) {
        if ("lobby".equals(key)) return; // the mod says hello from "lobby" while its Room is 0
        long now = System.currentTimeMillis();
        String id = from.getAddress().getHostAddress() + ":" + from.getPort() + "/" + key;
        Long last = unknownRoomLog.get(id);
        if (last != null && now - last < 30_000) return;
        if (unknownRoomLog.size() > 500) unknownRoomLog.clear();
        unknownRoomLog.put(id, now);
        log.info("Ignored hello for room '" + key + "' from " + from.getAddress().getHostAddress() + ":"
                + from.getPort() + " (not in config.yml - check Room and PIN)");
    }

    private void handlePosition(InetSocketAddress from, byte[] data, int n) {
        BedrockClient c = clients.get(from);
        if (c == null || n < 14) return;
        ByteBuffer b = ByteBuffer.wrap(data, 1, 12).order(ByteOrder.LITTLE_ENDIAN);
        c.x = b.getFloat();
        c.y = b.getFloat();
        c.z = b.getFloat();
        c.dimension = data[13] & 0xFF;
        c.posMs = c.seenMs = System.currentTimeMillis();
    }

    private void handleVoice(InetSocketAddress from, byte[] data, int n) {
        BedrockClient c = clients.get(from);
        if (c == null || n < 2) return;
        long now = System.currentTimeMillis();
        c.seenMs = now;
        Room room = rooms.get(c.roomKey);
        if (room == null) return;
        byte[] opus = Arrays.copyOfRange(data, 1, n);
        for (Member m : room.members.values()) {
            if (m instanceof BedrockClient other && other != c) {
                int volume = volume(c, other, now);
                if (volume > 0) sendVoice(other.address, c.id, volume, opus);
            }
        }
        BridgeHandler bridge = bridges.get(c.roomKey);
        if (bridge != null) bridge.onBedrockVoice(c.id, opus);
    }

    /** 0..255 loudness of speaker a for listener b: full up to 4 blocks, silent at the range. */
    private int volume(BedrockClient a, BedrockClient b, long now) {
        if (!a.hasPosition(now) || !b.hasPosition(now)) return 255; // no positions: full volume
        if (a.dimension != b.dimension) return 0;
        double dx = a.x - b.x, dy = a.y - b.y, dz = a.z - b.z;
        double d = Math.sqrt(dx * dx + dy * dy + dz * dz);
        if (d >= range) return 0;
        if (d <= NEAR) return 255;
        double t = 1.0 - (d - NEAR) / (range - NEAR);
        return Math.max(1, (int) (255 * t * t));
    }

    private void sendVoice(InetSocketAddress to, int senderId, int volume, byte[] opus) {
        byte[] out = new byte[4 + opus.length];
        out[0] = PKT_VOICE;
        out[1] = (byte) (senderId >> 8);
        out[2] = (byte) senderId;
        out[3] = (byte) volume;
        System.arraycopy(opus, 0, out, 4, opus.length);
        send(to, out, out.length);
    }

    private void send(InetSocketAddress to, byte[] data, int len) {
        try {
            sender.send(data, len, to);
        } catch (IOException e) {
            if (debug) log.warning("gateway send error: " + e.getMessage());
        }
    }

    // ------------------------------------------------------------------ membership

    private synchronized BedrockClient join(InetSocketAddress address, String roomKey) {
        BedrockClient existing = clients.get(address);
        if (existing != null && existing.roomKey.equals(roomKey)) {
            existing.seenMs = System.currentTimeMillis();
            return existing;
        }
        if (existing != null) leave(address);
        if (clients.size() >= MAX_CLIENTS) return null;
        Room room = rooms.computeIfAbsent(roomKey, key -> new Room());
        BedrockClient created = new BedrockClient(room.freeId(), address, roomKey);
        room.members.put(created.id, created);
        clients.put(address, created);
        log.info("+ " + address.getAddress().getHostAddress() + ":" + address.getPort() + " joined room '"
                + roomKey + "' as player " + created.id);
        return created;
    }

    private synchronized void leave(InetSocketAddress address) {
        BedrockClient c = clients.remove(address);
        if (c == null) return;
        Room room = rooms.get(c.roomKey);
        if (room != null) {
            room.members.remove(c.id);
            dropIfEmpty(c.roomKey, room);
        }
        log.info("- " + address.getAddress().getHostAddress() + ":" + address.getPort() + " left room '"
                + c.roomKey + "'");
    }

    private void dropIfEmpty(String roomKey, Room room) {
        if (room.members.isEmpty()) rooms.remove(roomKey, room);
    }

    /** Called often; removes silent clients every few seconds. */
    synchronized void tick() {
        long now = System.currentTimeMillis();
        if (now - lastCleanupMs < 2000) return;
        lastCleanupMs = now;
        Iterator<BedrockClient> it = clients.values().iterator();
        while (it.hasNext()) {
            BedrockClient c = it.next();
            if (now - c.seenMs > CLIENT_TIMEOUT_MS) leave(c.address);
        }
    }
}
