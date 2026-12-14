package dev.vcbridge;

import de.maxhenkel.voicechat.api.BukkitVoicechatService;
import de.maxhenkel.voicechat.api.Group;
import de.maxhenkel.voicechat.api.VoicechatConnection;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.JoinGroupEvent;
import de.maxhenkel.voicechat.api.events.LeaveGroupEvent;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.PlayerDisconnectedEvent;
import org.bukkit.Bukkit;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

/**
 * Bridges Simple Voice Chat groups with rooms of the Bedrock voice relay (the Android LeviLauncher mod).
 * Needs Simple Voice Chat on the same server.
 */
public final class BridgePlugin extends JavaPlugin {

    private final List<Bridge> bridges = new CopyOnWriteArrayList<>();
    private volatile Gateway gateway;
    private volatile VoicechatServerApi voicechatApi;
    private volatile boolean voicechatRunning;
    private ScheduledExecutorService scheduler;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        BukkitVoicechatService service = getServer().getServicesManager().load(BukkitVoicechatService.class);
        if (service == null) {
            getLogger().severe("Simple Voice Chat was not found. Install it on this server first.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        service.registerPlugin(new BridgeVoicechatPlugin(this));

        if (!loadBridges()) {
            getServer().getPluginManager().disablePlugin(this);
            return;
        }

        scheduler = Executors.newSingleThreadScheduledExecutor(runnable -> {
            Thread thread = new Thread(runnable, "vcbridge-scheduler");
            thread.setDaemon(true);
            return thread;
        });
        scheduler.scheduleWithFixedDelay(this::tick, 250, 250, TimeUnit.MILLISECONDS);
    }

    @Override
    public void onDisable() {
        if (scheduler != null) scheduler.shutdownNow();
        stopAll();
    }

    private void stopAll() {
        for (Bridge bridge : bridges) bridge.stop();
        bridges.clear();
        Gateway g = gateway;
        gateway = null;
        if (g != null) g.stop();
    }

    private void tick() {
        try {
            Gateway g = gateway;
            if (g != null) g.tick();
            for (Bridge bridge : bridges) bridge.tick();
        } catch (RuntimeException e) {
            getLogger().warning("tick error: " + e);
        }
    }

    // ------------------------------------------------------------------ config

    /** Starts the voice gateway and the bridges from config.yml. Returns false if the gateway cannot start. */
    private boolean loadBridges() {
        reloadConfig();
        FileConfiguration config = getConfig();
        boolean debug = config.getBoolean("debug", false);
        int port = config.getInt("gateway.port", 24455);
        try {
            gateway = new Gateway(config.getString("gateway.bind", ""), port,
                    config.getDouble("gateway.range", 48.0),
                    config.getBoolean("gateway.allow-other-rooms", false), getLogger(), debug);
        } catch (java.net.SocketException e) {
            getLogger().severe("Cannot open UDP port " + port + " for the voice gateway: " + e.getMessage());
            return false;
        }
        gateway.start();

        for (Map<?, ?> entry : config.getMapList("bridges")) {
            String name = text(entry.get("name"), "Bedrock Bridge");
            String password = text(entry.get("password"), "");
            int room = number(entry.get("room"), 1);
            String pin = sanitizePin(text(entry.get("pin"), ""));
            String roomKey = "r" + room + "-" + pin; // same key the Android mod builds from Room + PIN
            Bridge bridge = new Bridge(name, password, roomKey, gateway, getLogger());
            bridges.add(bridge);
            bridge.start();
        }
        if (bridges.isEmpty()) {
            getLogger().warning("No bridge is configured. Edit plugins/BedrockVoiceBridge/config.yml");
        }
        if (voicechatRunning && voicechatApi != null) attachAll();
        return true;
    }

    private void attachAll() {
        for (Bridge bridge : bridges) bridge.attach(voicechatApi);
        // players that are already in a bridge group (after /vcbridge reload)
        for (Player player : Bukkit.getOnlinePlayers()) {
            VoicechatConnection connection = voicechatApi.getConnectionOf(player.getUniqueId());
            if (connection == null) continue;
            Group group = connection.getGroup();
            Bridge bridge = bridgeFor(group);
            if (bridge != null) bridge.onJoin(connection);
        }
    }

    private static String text(Object value, String fallback) {
        return value == null ? fallback : String.valueOf(value);
    }

    private static int number(Object value, int fallback) {
        if (value instanceof Number n) return n.intValue();
        try {
            return value == null ? fallback : Integer.parseInt(String.valueOf(value).trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** Same rule as the Android mod: letters, digits and "_", lower case, max 16. */
    static String sanitizePin(String pin) {
        StringBuilder out = new StringBuilder();
        for (char c : pin.toCharArray()) {
            if (Character.isLetterOrDigit(c) && c < 128 || c == '_') {
                out.append(Character.toLowerCase(c));
            }
            if (out.length() >= 16) break;
        }
        return out.toString();
    }

    private Bridge bridgeFor(Group group) {
        for (Bridge bridge : bridges) {
            if (bridge.isGroup(group)) return bridge;
        }
        return null;
    }

    // ------------------------------------------------------------------ Simple Voice Chat events

    void onVoicechatApi(VoicechatServerApi api) {
        this.voicechatApi = api;
    }

    void onVoicechatStarted() {
        voicechatRunning = true;
        if (voicechatApi != null) attachAll();
    }

    void onVoicechatStopped() {
        voicechatRunning = false;
        for (Bridge bridge : bridges) bridge.detach();
    }

    void onMicrophone(MicrophonePacketEvent event) {
        VoicechatConnection sender = event.getSenderConnection();
        if (sender == null || sender.getPlayer() == null) return;
        Bridge bridge = bridgeFor(sender.getGroup());
        if (bridge == null) {
            hintNotInBridge(sender);
            return;
        }
        byte[] opus = event.getPacket().getOpusEncodedData();
        if (opus == null || opus.length == 0) return;
        bridge.onMicrophone(sender.getPlayer().getUuid(), opus);
    }

    private final java.util.Map<UUID, Long> lastHint = new java.util.concurrent.ConcurrentHashMap<>();

    /** A player speaks but is not in a bridge group: say so in the console (at most every 60 s per player). */
    private void hintNotInBridge(VoicechatConnection sender) {
        UUID id = sender.getPlayer().getUuid();
        long now = System.currentTimeMillis();
        Long last = lastHint.get(id);
        if (last != null && now - last < 60_000) return;
        lastHint.put(id, now);
        Group group = sender.getGroup();
        getLogger().info("A player is speaking but is not in a bridge group (group: "
                + (group == null ? "none" : "'" + group.getName() + "'")
                + "). Join the group named in config.yml to be heard by the Bedrock players.");
    }

    void onJoinGroup(JoinGroupEvent event) {
        Bridge bridge = bridgeFor(event.getGroup());
        if (bridge != null) bridge.onJoin(event.getConnection());
    }

    void onLeaveGroup(LeaveGroupEvent event) {
        VoicechatConnection connection = event.getConnection();
        if (connection == null || connection.getPlayer() == null) return;
        UUID id = connection.getPlayer().getUuid();
        for (Bridge bridge : bridges) bridge.onLeave(id);
    }

    void onPlayerDisconnected(PlayerDisconnectedEvent event) {
        for (Bridge bridge : bridges) bridge.onLeave(event.getPlayerUuid());
    }

    // ------------------------------------------------------------------ commands

    @Override
    public boolean onCommand(CommandSender sender, Command command, String label, String[] args) {
        String sub = args.length == 0 ? "status" : args[0].toLowerCase(Locale.ROOT);
        switch (sub) {
            case "status" -> {
                sender.sendMessage("Bedrock Voice Bridge: Simple Voice Chat is "
                        + (voicechatRunning ? "running" : "NOT running"));
                for (Bridge bridge : bridges) sender.sendMessage(" - " + bridge.status());
            }
            case "reload" -> {
                stopAll();
                boolean ok = loadBridges();
                sender.sendMessage(ok
                        ? "Bedrock Voice Bridge reloaded (" + bridges.size() + " bridge(s))."
                        : "Reload failed: the UDP port of the gateway could not be opened (see console).");
            }
            default -> sender.sendMessage("Usage: /vcbridge <status|reload>");
        }
        return true;
    }
}
