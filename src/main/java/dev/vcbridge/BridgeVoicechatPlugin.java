package dev.vcbridge;

import de.maxhenkel.voicechat.api.VoicechatApi;
import de.maxhenkel.voicechat.api.VoicechatPlugin;
import de.maxhenkel.voicechat.api.VoicechatServerApi;
import de.maxhenkel.voicechat.api.events.EventRegistration;
import de.maxhenkel.voicechat.api.events.JoinGroupEvent;
import de.maxhenkel.voicechat.api.events.LeaveGroupEvent;
import de.maxhenkel.voicechat.api.events.MicrophonePacketEvent;
import de.maxhenkel.voicechat.api.events.PlayerDisconnectedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStartedEvent;
import de.maxhenkel.voicechat.api.events.VoicechatServerStoppedEvent;

/** The Simple Voice Chat addon part: it only forwards the events to the {@link BridgePlugin}. */
final class BridgeVoicechatPlugin implements VoicechatPlugin {

    private final BridgePlugin plugin;

    BridgeVoicechatPlugin(BridgePlugin plugin) {
        this.plugin = plugin;
    }

    @Override
    public String getPluginId() {
        return "vcbridge";
    }

    @Override
    public void initialize(VoicechatApi api) {
        if (api instanceof VoicechatServerApi serverApi) {
            plugin.onVoicechatApi(serverApi);
        }
    }

    @Override
    public void registerEvents(EventRegistration registration) {
        registration.registerEvent(VoicechatServerStartedEvent.class, event -> plugin.onVoicechatStarted());
        registration.registerEvent(VoicechatServerStoppedEvent.class, event -> plugin.onVoicechatStopped());
        registration.registerEvent(MicrophonePacketEvent.class, plugin::onMicrophone);
        registration.registerEvent(JoinGroupEvent.class, plugin::onJoinGroup);
        registration.registerEvent(LeaveGroupEvent.class, plugin::onLeaveGroup);
        registration.registerEvent(PlayerDisconnectedEvent.class, plugin::onPlayerDisconnected);
    }
}
