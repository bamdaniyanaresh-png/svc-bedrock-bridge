package dev.vcbridge;

import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.audiochannel.StaticAudioChannel;

import java.nio.charset.StandardCharsets;
import java.util.Iterator;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.logging.Logger;

/**
 * One bridge = one Simple Voice Chat group  <->  one room of the {@link Gateway}.
 * <ul>
 *   <li>A Java player talks in the group  -> the Opus frame goes to the Bedrock players of the room.</li>
 *   <li>A Bedrock player talks in the room -> the Opus frame is played to every Java player of the group.</li>
 * </ul>
 */
final class Bridge implements Gateway.BridgeHandler {

    private static final class JavaPlayer {
        final VoicechatConnection connection;
        final int roomId;

        JavaPlayer(VoicechatConnection connection, int roomId) {
            this.connection = connection;
            this.roomId = roomId;
        }
    }

    private final String name;
    private final String password;
    private final String roomKey;
    private final Gateway gateway;
    private final Logger log;

    private volatile VoicechatServerApi api;
    private volatile Group group;

    private final Map<UUID, JavaPlayer> members = new ConcurrentHashMap<>();
    private final Map<String, StaticAudioChannel> channels = new ConcurrentHashMap<>(); // "senderId:listenerUuid"
    private final Map<Integer, Long> lastBedrockPacket = new ConcurrentHashMap<>();

    // counters for /vcbridge status
    private final AtomicLong micFrames = new AtomicLong();      // frames from Java players of the group
    private final AtomicLong sentToBedrock = new AtomicLong();  // ... delivered to Bedrock players
    private final AtomicLong bedrockFrames = new AtomicLong();  // frames from Bedrock players
    private final AtomicLong playedToJava = new AtomicLong();   // ... handed to Simple Voice Chat
    private final AtomicLong channelFails = new AtomicLong();   // ... could not be played (no channel)

    Bridge(String name, String password, String roomKey, Gateway gateway, Logger log) {
        this.name = name;
        this.password = password;
        this.roomKey = roomKey;
        this.gateway = gateway;
        this.log = log;
    }

    String name() {
        return name;
    }

    void start() {
        gateway.registerBridge(roomKey, this);
    }

    /** Called when the voice server of Simple Voice Chat is running: finds or creates the group. */
    @SuppressWarnings("deprecation")
    synchronized void attach(VoicechatServerApi serverApi) {
        this.api = serverApi;
        Group found = null;
        for (Group g : serverApi.getGroups()) {
            if (name.equals(g.getName())) {
                found = g;
                break;
            }
        }
        if (found == null) {
            found = serverApi.createGroup(name, password.isEmpty() ? null : password, true);
        }
        this.group = found;
        if (found == null) {
            log.warning("Could not create the voice group '" + name + "'");
        } else {
            log.info("Voice group '" + name + "' <-> room '" + roomKey + "'");
        }
    }

    synchronized void detach() {
        group = null;
        api = null;
        for (UUID id : members.keySet()) {
            onLeave(id);
        }
        channels.clear();
    }

    void stop() {
        detach();
        gateway.unregisterBridge(roomKey);
    }

    boolean isGroup(Group other) {
        Group current = group;
        return current != null && other != null && current.getId().equals(other.getId());
    }

    void onJoin(VoicechatConnection connection) {
        if (connection == null || connection.getPlayer() == null) return;
        UUID id = connection.getPlayer().getUuid();
        JavaPlayer existing = members.get(id);
        if (existing != null) {
            members.put(id, new JavaPlayer(connection, existing.roomId));
            return;
        }
        members.put(id, new JavaPlayer(connection, gateway.javaJoin(roomKey, id)));
    }

    void onLeave(UUID playerId) {
        JavaPlayer player = members.remove(playerId);
        if (player != null) gateway.javaLeave(roomKey, player.roomId);
        String suffix = ":" + playerId;
        channels.keySet().removeIf(key -> key.endsWith(suffix));
    }

    /** A Java player of the group spoke: forward the Opus frame to the Bedrock side. */
    void onMicrophone(UUID playerId, byte[] opus) {
        JavaPlayer player = members.get(playerId);
        if (player == null) return;
        long n = micFrames.incrementAndGet();
        int recipients = gateway.sendFromJava(roomKey, player.roomId, opus);
        sentToBedrock.addAndGet(recipients);
        if (n == 1) {
            log.info("[" + name + "] first microphone frame from a Java player of the group ("
                    + recipients + " Bedrock player(s) in the room)");
        }
    }

    /** A Bedrock player spoke: play the Opus frame to every Java player of the group. */
    @Override
    public void onBedrockVoice(int senderId, byte[] opus) {
        long n = bedrockFrames.incrementAndGet();
        if (n == 1) {
            log.info("[" + name + "] first voice frame from a Bedrock player (" + members.size()
                    + " Java player(s) in the group)");
        }
        if (members.isEmpty()) return;
        lastBedrockPacket.put(senderId, System.currentTimeMillis());
        for (JavaPlayer player : members.values()) {
            StaticAudioChannel channel = channelFor(senderId, player.connection);
            if (channel != null) {
                channel.send(opus);
                playedToJava.incrementAndGet();
            } else {
                channelFails.incrementAndGet();
            }
        }
    }

    @SuppressWarnings("deprecation")
    private StaticAudioChannel channelFor(int senderId, VoicechatConnection listener) {
        VoicechatServerApi serverApi = api;
        if (serverApi == null || listener.getPlayer() == null) return null;
        UUID listenerId = listener.getPlayer().getUuid();
        String key = senderId + ":" + listenerId;
        StaticAudioChannel channel = channels.get(key);
        if (channel == null || channel.isClosed()) {
            UUID channelId = UUID.nameUUIDFromBytes(
                    ("vcbridge:" + name + ":" + key).getBytes(StandardCharsets.UTF_8));
            channel = serverApi.createStaticAudioChannel(channelId, listener.getPlayer().getServerLevel(), listener);
            if (channel == null) return null;
            channels.put(key, channel);
        }
        return channel;
    }

    /** Every ~250 ms: flush the audio of Bedrock players who stopped talking. */
    void tick() {
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<Integer, Long>> it = lastBedrockPacket.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<Integer, Long> entry = it.next();
            if (now - entry.getValue() > 200) {
                String prefix = entry.getKey() + ":";
                for (Map.Entry<String, StaticAudioChannel> c : channels.entrySet()) {
                    if (c.getKey().startsWith(prefix)) {
                        try {
                            c.getValue().flush();
                        } catch (RuntimeException ignored) {
                            // channel closed meanwhile
                        }
                    }
                }
                it.remove();
            }
        }
    }

    String status() {
        return name + ": room '" + roomKey + "', Bedrock players: " + gateway.bedrockCount(roomKey)
                + ", Java players in group: " + members.size()
                + (group == null ? ", group: not created yet" : "")
                + " | Java->Bedrock frames: mic=" + micFrames.get() + " delivered=" + sentToBedrock.get()
                + " | Bedrock->Java frames: received=" + bedrockFrames.get() + " played=" + playedToJava.get()
                + " failed=" + channelFails.get();
    }
}
