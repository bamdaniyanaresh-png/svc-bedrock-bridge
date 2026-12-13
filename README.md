# Bedrock Voice Bridge (Paper plugin for Simple Voice Chat)

One server for everybody: this plugin runs inside the Java server (where Simple Voice Chat is installed) and is
**also the voice server for the Android (LeviLauncher) mod**. Java players talk with the normal Simple Voice Chat
mod, Bedrock players talk with the Android mod, and they hear each other. No second server (Termux, VPS) is needed.

```
Android mod (Bedrock)  --UDP-->  this plugin (Java server)  <-->  Simple Voice Chat group  <-->  Java players
```

* Bedrock <-> Bedrock: the plugin relays the voice inside a room (with distance fading when the mod sends positions).
* Java -> Bedrock: the Opus frames of the Java players in the SVC group (API `MicrophonePacketEvent`) are sent to the
  Bedrock players of the room.
* Bedrock -> Java: the Opus frames of the Bedrock players are played to the Java players of the group
  (`StaticAudioChannel`). Both sides use 48 kHz / 20 ms Opus frames, so nothing is re-encoded.

**Not included (yet):** distance between Java and Bedrock players (it is a voice room bridge) and names of Bedrock players.

## Requirements
* Paper (or Purpur/Spigot) 1.20+, Java 21+, Simple Voice Chat on the server
* **One free UDP port** on the machine of the Java server (default 24455), reachable from the internet.
  Open it in the firewall / hosting panel. It is NOT the port of Simple Voice Chat (24454).

## Build (GitHub, from a phone)
1. Create a repo and upload all files of this folder (keep the folder structure; "Add file -> Upload files").
2. Actions -> **Build plugin** -> Run workflow.
3. Download the artifact `BedrockVoiceBridge` -> `BedrockVoiceBridge-0.2.0.jar`.

If the build cannot find the Simple Voice Chat API, change `voicechatApiVersion` in `gradle.properties` (default 2.5.0, the oldest API that is enough; newer ones work too)
(existing versions: https://maven.maxhenkel.de/repository/public/de/maxhenkel/voicechat/voicechat-api/).

## Install
1. Put the jar into `plugins/`, start the server once, stop it.
2. Edit `plugins/BedrockVoiceBridge/config.yml`: `gateway.port`, and the bridge `name`, `room`, `pin` (hard PIN!).
3. Start the server (or `/vcbridge reload`). The console says `Voice gateway listening on UDP 24455`.
4. **Android mod:** build it (GitHub Actions of the mod repo) with the **address of the Java server** and the
   **gateway port** (for example `play.example.com` and `24455`) instead of the old Termux address.
   Then in the game: Mod Menu -> Voice Chat -> same **Room** and **PIN** as in the config.
5. **Java players:** Simple Voice Chat menu -> Groups -> join the group named like `name` in the config.

`/vcbridge status` shows the number of Bedrock players and Java players of each bridge.
`/vcbridge reload` reloads the config. The permission `vcbridge.admin` (default: op) is needed.

## Security
Anybody who knows the address can send packets to the port, but only players who know the Room **and PIN** of a
configured bridge are accepted (`allow-other-rooms: false`). Use a long PIN and do not share it publicly.
The voice is not encrypted.

## Troubleshooting
* The console says it cannot open the UDP port: the port is used by another program or not allowed on the host.
* Bedrock players do not join (no `joined room` line in the console): wrong address/port in the mod build, the UDP
  port is not open, or Room/PIN differ from `config.yml`.
* Java players hear nothing: they must be **in the group**; check `/vcbridge status`.

## License
MIT, see `LICENSE`. Written for the Simple Voice Chat API (not included, used as a compile dependency).
Idea of bridging an external voice system with SVC groups: voicechat-discord (MIT, amsam0). No code was copied.
