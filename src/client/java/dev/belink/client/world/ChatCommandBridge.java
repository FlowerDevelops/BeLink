package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import org.cloudburstmc.protocol.bedrock.data.command.CommandOriginData;
import org.cloudburstmc.protocol.bedrock.data.command.CommandOriginType;
import org.cloudburstmc.protocol.bedrock.packet.CommandRequestPacket;
import org.cloudburstmc.protocol.bedrock.packet.TextPacket;

import java.util.List;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Outbound Java-chat -&gt; Bedrock bridge: turns a chat-screen message into a
 * Bedrock {@link CommandRequestPacket} (leading {@code '/'}) or a
 * {@link TextPacket} of type CHAT (everything else), so the player can type
 * chat and server commands (e.g. {@code /gamemode}, {@code /tp},
 * {@code /give} — whatever the server allows) from the Java chat screen
 * like a Bedrock player.
 *
 * <p><b>Wiring (main agent):</b> {@code WorldBridge.DiscardConnection.send}
 * currently drops every packet. Intercept there: {@code ServerboundChatPacket}
 * -&gt; {@code packet.message()}; {@code ServerboundChatCommandPacket} and
 * {@code ServerboundChatCommandSignedPacket} -&gt; {@code "/" + packet.command()}
 * (vanilla {@code ChatScreen.handleChatInput} strips the {@code '/'} before
 * {@code ClientPacketListener.sendCommand}, so the slash must be restored
 * here — this bridge expects it). Pass the signed-command packet through the
 * same path; its signature/salt/timestamp are Java-session artifacts the
 * Bedrock server does not use. See the class-level report for exact lines.</p>
 *
 * <p><b>Threading:</b> stateless and thread-safe. The only shared state is
 * the warn-once key set; every packet is built locally and handed to
 * {@link BedrockConnectionManager#sendPacket}, which is documented safe from
 * any thread. Safe to call from the render thread (where the fake
 * connection's {@code send} runs) or any other thread.</p>
 *
 * <p><b>Failure behaviour:</b> null/blank messages and a null manager drop
 * silently ({@code false}). Packet-construction failures are caught, warned
 * about once per failure kind, and reported as {@code false} — this bridge
 * never throws into the chat screen.</p>
 *
 * <p><b>Limitations (v1):</b> no command tab-completion suggestions
 * ({@code ServerboundCommandSuggestionPacket} still falls into the discard
 * connection; there is no {@code AvailableCommandsPacket} consumer), and the
 * chat {@code xuid} is left empty because this signature carries no XUID —
 * servers resolve the sender from the authenticated session, with
 * {@code sourceName} set to {@code playerName} as a best-effort mirror.</p>
 */
public final class ChatCommandBridge {
	/** Sender abstraction so packet construction is unit-testable without a live session. */
	public interface Sender {
		void send(org.cloudburstmc.protocol.bedrock.packet.BedrockPacket packet);
	}

	/** Builds and sends the Bedrock chat/command packet via the given sender. */
	public static boolean sendChat(Sender sender, long localRuntimeEntityId,
		java.util.UUID playerUuid, String playerName, String rawMessage) {
		if (sender == null || rawMessage == null || rawMessage.isBlank()) {
			return false;
		}
		try {
			if (rawMessage.startsWith("/")) {
				return sendCommand(sender, localRuntimeEntityId, playerUuid, rawMessage);
			}
			return sendPlainChat(sender, playerName, rawMessage);
		} catch (RuntimeException e) {
			warnOnce(rawMessage.startsWith("/") ? "command-send-failed" : "chat-send-failed",
				"Failed to build/send Bedrock {}: {}",
				rawMessage.startsWith("/") ? "command" : "chat", e.getMessage());
			return false;
		}
	}

	/**
	 * {@link CommandRequestPacket} version field value.
	 *
	 * <p>Verified against the bundled codec (3.0.0.Beta15-SNAPSHOT): the
	 * serializer active for this mod's protocol (v898, inherited by the
	 * v2259 session codec; there is no newer CommandRequest serializer)
	 * never writes {@code getVersion()} — {@code serialize} writes the
	 * command string, origin, internal flag, then the literal string
	 * {@code "latest"}, and {@code deserialize} reads that string, discards
	 * it, and sets the version to {@code 48}. (The pre-v898 v567 serializer
	 * did write the version as a VarInt.) Because the value never reaches
	 * the wire on current protocols and servers parse the command string
	 * itself, 48 is used to mirror the codec's own decode default.</p>
	 */
	private static final int COMMAND_REQUEST_VERSION = 48;

	/** Warn-once keys, mirroring InteractionBridge's pattern. Keys are static strings — never message contents. */
	private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

	private ChatCommandBridge() {
	}

	/**
	 * Sends one chat-screen message to the Bedrock server.
	 *
	 * <p>{@code rawMessage} is used exactly as passed (no trimming): if it
	 * starts with {@code '/'} it is sent as a command with the slash kept
	 * exactly as typed (the form the retail Bedrock client sends);
	 * otherwise it is sent as chat. Callers reconstructing the input from
	 * Java serverbound packets must therefore pass
	 * {@code "/" + commandPacket.command()} for commands and
	 * {@code chatPacket.message()} for chat.</p>
	 *
	 * @param manager               live Bedrock session owner; {@code null} drops the message
	 * @param localRuntimeEntityId  local player runtime entity id, sent as the command origin's player id
	 * @param playerUuid            player UUID for the command origin; required on the command path
	 *                              (a command with a null UUID is dropped), unused for chat
	 * @param playerName            gamertag used as the chat {@code sourceName}; {@code null} becomes empty
	 * @param rawMessage            message text; {@code null} or blank drops silently
	 * @return {@code true} if the message was handed to the Bedrock session (command or chat),
	 *         {@code false} to drop silently
	 */
	public static boolean sendChat(BedrockConnectionManager manager, long localRuntimeEntityId,
		UUID playerUuid, String playerName, String rawMessage) {
		if (manager == null) {
			warnOnce("no-manager",
				"ChatCommandBridge called with no BedrockConnectionManager; chat/command dropped");
			return false;
		}
		return sendChat((Sender) manager::sendPacket, localRuntimeEntityId, playerUuid, playerName, rawMessage);
	}

	private static boolean sendCommand(Sender sender, long localRuntimeEntityId,
		UUID playerUuid, String rawMessage) {
		if (playerUuid == null) {
			warnOnce("command-no-uuid",
				"No player UUID available; command dropped (chat is unaffected)");
			return false;
		}
		// CommandOriginData is immutable in this codec build: (origin, uuid, requestId, playerId).
		CommandOriginData origin = new CommandOriginData(
			CommandOriginType.PLAYER,
			playerUuid,
			UUID.randomUUID().toString(),
			localRuntimeEntityId);
		CommandRequestPacket packet = new CommandRequestPacket();
		packet.setCommand(rawMessage); // leading slash kept, exactly as typed (retail form)
		packet.setCommandOriginData(origin);
		packet.setInternal(false);
		packet.setVersion(COMMAND_REQUEST_VERSION);
		sender.send(packet);
		BeLink.LOGGER.debug("Sent Bedrock command: {}", truncate(rawMessage));
		return true;
	}

	private static boolean sendPlainChat(Sender sender, String playerName, String rawMessage) {
		TextPacket packet = new TextPacket();
		packet.setType(TextPacket.Type.CHAT);
		packet.setSourceName(playerName != null ? playerName : "");
		packet.setMessage(rawMessage);
		packet.setParameters(List.of());
		packet.setNeedsTranslation(false);
		// No XUID in this signature: servers key chat off the authenticated
		// session, so an empty xuid/platformChatId is the documented v1 value.
		packet.setXuid("");
		packet.setPlatformChatId("");
		packet.setFilteredMessage("");
		sender.send(packet);
		BeLink.LOGGER.debug("Sent Bedrock chat: {}", truncate(rawMessage));
		return true;
	}

	/** Debug-log preview only: at most ~80 chars of message content, ever. */
	private static String truncate(String message) {
		return message.length() <= 80 ? message : message.substring(0, 80) + "...";
	}

	private static void warnOnce(String key, String message, Object... args) {
		if (WARNED.add(key)) {
			BeLink.LOGGER.warn("ChatCommandBridge: " + message, args);
		}
	}
}
