package dev.belink.net;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.BeLink;
import dev.belink.auth.model.BedrockKeyPair;
import io.netty.bootstrap.Bootstrap;
import io.netty.channel.ChannelFuture;
import io.netty.channel.ChannelOption;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioDatagramChannel;
import org.cloudburstmc.netty.channel.nethernet.NetherNetChannelFactory;
import org.cloudburstmc.netty.channel.nethernet.config.NetherChannelOption;
import org.cloudburstmc.netty.channel.nethernet.signaling.NetherNetHTTPClientSignaling;
import org.cloudburstmc.netty.channel.raknet.RakChannelFactory;
import org.cloudburstmc.netty.channel.raknet.config.RakChannelOption;
import org.cloudburstmc.netty.util.nethernet.OperatorIdentity;
import org.cloudburstmc.protocol.bedrock.BedrockClientSession;
import org.cloudburstmc.protocol.bedrock.BedrockSession;
import org.cloudburstmc.protocol.bedrock.codec.v2259.Bedrock_v2259;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockClientInitializer;
import org.cloudburstmc.protocol.bedrock.packet.BedrockPacket;
import org.cloudburstmc.protocol.bedrock.packet.BedrockPacketHandler;
import org.cloudburstmc.protocol.bedrock.packet.ClientCacheStatusPacket;
import org.cloudburstmc.protocol.bedrock.packet.ClientToServerHandshakePacket;
import org.cloudburstmc.protocol.bedrock.packet.ChunkRadiusUpdatedPacket;
import org.cloudburstmc.protocol.bedrock.packet.DisconnectPacket;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;
import org.cloudburstmc.protocol.bedrock.packet.NetworkSettingsPacket;
import org.cloudburstmc.protocol.bedrock.packet.LevelChunkPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayStatusPacket;
import org.cloudburstmc.protocol.bedrock.packet.RequestChunkRadiusPacket;
import org.cloudburstmc.protocol.bedrock.packet.RequestNetworkSettingsPacket;
import org.cloudburstmc.protocol.bedrock.packet.ResourcePackClientResponsePacket;
import org.cloudburstmc.protocol.bedrock.packet.ResourcePackStackPacket;
import org.cloudburstmc.protocol.bedrock.packet.ResourcePacksInfoPacket;
import org.cloudburstmc.protocol.bedrock.packet.ServerToClientHandshakePacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.cloudburstmc.protocol.bedrock.packet.ItemComponentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventoryContentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventorySlotPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobArmorEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerHotbarPacket;
import org.cloudburstmc.protocol.bedrock.packet.MovePlayerPacket;
import org.cloudburstmc.protocol.bedrock.packet.CorrectPlayerMovePredictionPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket;
import org.cloudburstmc.protocol.bedrock.packet.AddEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.AddItemEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.AddPlayerPacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityAbsolutePacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityDeltaPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityDataPacket;
import org.cloudburstmc.protocol.bedrock.packet.RemoveEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.AnimatePacket;
import org.cloudburstmc.protocol.bedrock.packet.EntityEventPacket;
import org.cloudburstmc.protocol.bedrock.packet.AvailableCommandsPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetHealthPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAttributesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAbilitiesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdatePlayerGameTypePacket;
import org.cloudburstmc.protocol.bedrock.packet.TextPacket;
import org.cloudburstmc.protocol.bedrock.packet.RespawnPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAdventureSettingsPacket;
import org.cloudburstmc.protocol.bedrock.data.EncodingSettings;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition;
import org.cloudburstmc.protocol.common.DefinitionRegistry;
import org.cloudburstmc.protocol.common.SimpleDefinitionRegistry;
import org.cloudburstmc.protocol.common.PacketSignal;

import javax.crypto.KeyAgreement;
import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;
import java.net.InetSocketAddress;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Owns the (single) Bedrock connection: RakNet bootstrap, login, encryption
 * handshake, compression/resource-pack negotiation, up to {@code StartGame}.
 *
 * <p>Packet translation into a Java world is a later milestone; this class
 * establishes and maintains the Bedrock session and tracks its state for
 * the menu. All callbacks run on Netty threads and only touch volatile
 * state — callers (the GUI) poll {@link #getStatusText()} / {@link #getState()}.</p>
 */
public final class BedrockConnectionManager {
	/** Live-session callbacks, invoked on Netty threads; implementations must not block. */
	public interface Listener {
		default void onStartGame(StartGamePacket packet) {
		}

		default void onLevelChunk(LevelChunkPacket packet) {
		}

		default void onSubChunkPacket(org.cloudburstmc.protocol.bedrock.packet.SubChunkPacket packet) {
		}

		default void onMovePlayer(MovePlayerPacket packet) {
		}

		default void onCorrectPlayerMovePrediction(CorrectPlayerMovePredictionPacket packet) {
		}

		default void onSetEntityMotion(SetEntityMotionPacket packet) {
		}

		default void onInventoryContent(InventoryContentPacket packet) {
		}

		default void onInventorySlot(InventorySlotPacket packet) {
		}

		default void onMobEquipment(MobEquipmentPacket packet) {
		}

		default void onMobArmorEquipment(MobArmorEquipmentPacket packet) {
		}

		default void onPlayerHotbar(PlayerHotbarPacket packet) {
		}

		default void onAddEntity(AddEntityPacket packet) {
		}

		default void onAddPlayer(AddPlayerPacket packet) {
		}

		default void onAddItemEntity(AddItemEntityPacket packet) {
		}

		default void onMoveEntityAbsolute(MoveEntityAbsolutePacket packet) {
		}

		default void onMoveEntityDelta(MoveEntityDeltaPacket packet) {
		}

		default void onSetEntityData(SetEntityDataPacket packet) {
		}

		default void onRemoveEntity(RemoveEntityPacket packet) {
		}

		default void onAnimate(AnimatePacket packet) {
		}

		default void onEntityEvent(EntityEventPacket packet) {
		}

		default void onAvailableCommands(AvailableCommandsPacket packet) {
		}

		default void onSetHealth(SetHealthPacket packet) {
		}

		default void onUpdateBlock(UpdateBlockPacket packet) {
		}

		default void onUpdateAttributes(UpdateAttributesPacket packet) {
		}

		default void onUpdateAbilities(UpdateAbilitiesPacket packet) {
		}

		default void onUpdatePlayerGameType(UpdatePlayerGameTypePacket packet) {
		}

		default void onText(TextPacket packet) {
		}

		default void onRespawn(RespawnPacket packet) {
		}

		default void onUpdateAdventureSettings(UpdateAdventureSettingsPacket packet) {
		}

		default void onDisconnect(String reason) {
		}
	}

	private final List<Listener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();

	/**
	 * Replaces all registered listeners with the given one (legacy
	 * single-listener behavior: {@code WorldBridge.register} calls this).
	 */
	public void setListener(Listener listener) {
		listeners.clear();
		if (listener != null) {
			listeners.add(listener);
		}
	}

	/** Adds an additional listener; every registered listener receives every packet. */
	public void addListener(Listener listener) {
		if (listener != null && !listeners.contains(listener)) {
			listeners.add(listener);
		}
	}

	public void removeListener(Listener listener) {
		listeners.remove(listener);
	}

	/** Invokes {@code action} on every registered listener, isolating failures. */
	private void forEachListener(java.util.function.Consumer<Listener> action) {
		for (Listener l : listeners) {
			try {
				action.accept(l);
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("Listener failed: {}", e.getMessage());
			}
		}
	}

	public enum State {
		DISCONNECTED,
		CONNECTING,
		LOGGING_IN,
		HANDSHAKE,
		NEGOTIATING,
		IN_GAME
	}

	private volatile State state = State.DISCONNECTED;
	private volatile String statusText = "";
	private volatile String connectedAddress = "";
	private volatile int dimensionId = -1;
	private volatile int chunkRadius = -1;
	private final AtomicLong packetsReceived = new AtomicLong();
	private final AtomicLong levelChunksReceived = new AtomicLong();

	private volatile BedrockSession session;
	private NioEventLoopGroup eventLoopGroup;

	public State getState() {
		return state;
	}

	public String getStatusText() {
		return statusText;
	}

	public String getConnectedAddress() {
		return connectedAddress;
	}

	public int getDimensionId() {
		return dimensionId;
	}

	public int getChunkRadius() {
		return chunkRadius;
	}

	public long getPacketsReceived() {
		return packetsReceived.get();
	}

	public boolean isActive() {
		return state != State.DISCONNECTED;
	}

	public boolean isInGame() {
		return state == State.IN_GAME;
	}

	/** Sends a packet on the live session, if any. Safe from any thread. */
	public void sendPacket(org.cloudburstmc.protocol.bedrock.packet.BedrockPacket packet) {
		BedrockSession current = session;
		if (current != null && current.isConnected()) {
			try {
				current.sendPacket(packet);
			} catch (RuntimeException e) {
				BeLink.LOGGER.debug("Failed to send Bedrock packet {}: {}", packet.getClass().getSimpleName(), e.getMessage());
			}
		}
	}

	/**
	 * Connects and logs in. Blocks until RakNet connects (or times out);
	 * call from a background thread. The session then lives on Netty threads
	 * until {@link #disconnect()} or a remote disconnect.
	 */
	public void connect(ServerAddress address, List<String> fullLoginChain,
		BedrockKeyPair keyPair, String gamertag) {
		connect(address, fullLoginChain, null, null, keyPair, gamertag);
	}

	public void connect(ServerAddress address, List<String> fullLoginChain,
		String multiplayerToken, String playFabId,
		BedrockKeyPair keyPair, String gamertag) {
		// NOTE: do not hold the manager lock while awaiting the connect
		// future below — initSession (on the Netty event loop) needs it to
		// publish the session, and blocking the event loop would stall the
		// RakNet handshake itself.
		String target = address.toString();
		synchronized (this) {
			disconnectLocked("disconnect.disconnected");
			state = State.CONNECTING;
			connectedAddress = target;
			statusText = "Connecting to " + connectedAddress + "…";
			packetsReceived.set(0);
			dimensionId = -1;
			chunkRadius = -1;
			eventLoopGroup = new NioEventLoopGroup(1);
		}

		// Transport selection (no lock held): probe NetherNet HTTP signalling
		// first; servers that answer /v1/join (BDS/PNX 26.60+) are reached
		// over WebRTC, everything else falls back to RakNet UDP. The RakNet
		// ping below remains the diagnostic for the RakNet path.
		NetherNetProbe.Result nnProbe = NetherNetProbe.probe(address);
		boolean useNetherNet = nnProbe.supported();
		if (useNetherNet) {
			BeLink.LOGGER.info("NetherNet signalling at {}: name={} protocol={} version={} — using NetherNet transport",
				target, nnProbe.name(), nnProbe.protocol(), nnProbe.version());
			int ourProtocol = Bedrock_v2259.CODEC.getProtocolVersion();
			if (nnProbe.protocol() > 0 && nnProbe.protocol() != ourProtocol) {
				BeLink.LOGGER.warn("Server {} speaks Bedrock protocol {}; BeLink speaks {}. "
					+ "The server will likely reject login with a version error.", target, nnProbe.protocol(), ourProtocol);
				setStatus(State.CONNECTING, "Server protocol " + nnProbe.protocol() + " differs from BeLink's "
					+ ourProtocol + " — trying anyway…");
			}
		}

		String[] motd = useNetherNet ? new String[0] : rakNetPing(address);
		if (!useNetherNet && motd != null && motd.length > 0) {
			String protocol = motd.length > 2 ? motd[2] : "?";
			String version = motd.length > 3 ? motd[3] : "?";
			BeLink.LOGGER.info("RakNet ping {} -> edition={} motd={} protocol={} version={} players={}/{}",
				target, motd.length > 0 ? motd[0] : "?", motd.length > 1 ? motd[1] : "?",
				protocol, version, motd.length > 4 ? motd[4] : "?", motd.length > 5 ? motd[5] : "?");
			try {
				int serverProtocol = Integer.parseInt(protocol.trim());
				int ourProtocol = Bedrock_v2259.CODEC.getProtocolVersion();
				if (serverProtocol != ourProtocol) {
					BeLink.LOGGER.warn("Server {} speaks Bedrock protocol {}; BeLink speaks {}. "
						+ "The server will likely reject login with a version error.", target, serverProtocol, ourProtocol);
					setStatus(State.CONNECTING, "Server protocol " + serverProtocol + " differs from BeLink's "
						+ ourProtocol + " — trying anyway…");
				}
			} catch (NumberFormatException ignored) {
			}
		} else if (!useNetherNet) {
			BeLink.LOGGER.warn("No RakNet response from {} (server offline, wrong port, or UDP blocked?)", target);
		}

		LoginPacket loginPacket = BedrockLogin.createLoginPacket(fullLoginChain, multiplayerToken, playFabId, keyPair, gamertag, address.toString());
		SessionHandler handler = new SessionHandler(keyPair, loginPacket, address);
		java.util.concurrent.atomic.AtomicBoolean rakConnected = new java.util.concurrent.atomic.AtomicBoolean(false);
		BedrockClientInitializer initializer = useNetherNet
			? new NetherNetClientInitializer() {
				@Override
				protected void initSession(BedrockClientSession newSession) {
					initBedrockSession(newSession, handler, rakConnected);
				}
			}
			: new BedrockClientInitializer() {
				@Override
				protected void initSession(BedrockClientSession newSession) {
					initBedrockSession(newSession, handler, rakConnected);
				}
			};
		Bootstrap bootstrap = new Bootstrap().group(eventLoopGroup);
		if (useNetherNet) {
			bootstrap.channelFactory(NetherNetChannelFactory.client(NetherNetHTTPClientSignaling::new));
			bootstrap.option(ChannelOption.CONNECT_TIMEOUT_MILLIS, 15_000);
			bootstrap.option(NetherChannelOption.NETHER_CLIENT_HANDSHAKE_TIMEOUT_MS, 15_000);
			bootstrap.option(NetherChannelOption.NETHER_CLIENT_MAX_HANDSHAKE_ATTEMPTS, 1);
			OperatorIdentity identity = createClientIdentity(keyPair, multiplayerToken, gamertag, fullLoginChain);
			if (identity != null) {
				bootstrap.option(NetherChannelOption.NETHER_CLIENT_IDENTITY, identity);
			}
		} else {
			bootstrap.channelFactory(RakChannelFactory.client(NioDatagramChannel.class));
			bootstrap.option(RakChannelOption.RAK_PROTOCOL_VERSION, Bedrock_v2259.CODEC.getRaknetProtocolVersion());
		}
		bootstrap.handler(initializer);

		ChannelFuture future;
		try {
			future = bootstrap.connect(new InetSocketAddress(address.host(), address.port()));
		} catch (RuntimeException e) {
			fail("Could not connect to " + target + ": " + friendlyCause(e));
			return;
		}
		future.addListener(f -> {
			BeLink.LOGGER.info("{} connect future complete: success={} cause={}",
				useNetherNet ? "NetherNet" : "RakNet", f.isSuccess(), f.cause());
			if (f.isSuccess()) {
				rakConnected.set(true);
				handler.maybeSendRequestSettings(true);
			}
		});
		boolean connected = future.awaitUninterruptibly(15, TimeUnit.SECONDS) && future.isSuccess();
		if (connected) {
			rakConnected.set(true);
			handler.maybeSendRequestSettings(true);
		} else {
			Throwable cause = future.cause();
			future.cancel(true);
			boolean timedOut = cause == null
				|| cause.getClass().getSimpleName().toLowerCase(java.util.Locale.ROOT).contains("timeout")
				|| (cause.getMessage() != null
					&& cause.getMessage().toLowerCase(java.util.Locale.ROOT).contains("timeout"));
			if (timedOut && useNetherNet) {
				fail("Could not reach " + target + " — NetherNet signalling/WebRTC handshake timed out. "
					+ "Is the server online, and are TCP+UDP " + address.port() + " open in the firewall?");
			} else if (timedOut) {
				fail("Could not reach " + target + " — no answer on UDP port " + address.port()
					+ ". Is the server online, and is UDP open in the firewall? (Bedrock servers use UDP, default 19132.)");
			} else {
				String causeText = " (" + friendlyCause(cause) + ")";
				fail("Could not connect to " + target + causeText + ". Is the server online and the port correct? (Bedrock default port is 19132)");
			}
		}
	}

	/** Shared Bedrock session setup for both transports (Netty thread). */
	private void initBedrockSession(BedrockClientSession newSession, SessionHandler handler,
		java.util.concurrent.atomic.AtomicBoolean transportConnected) {
		BeLink.LOGGER.info("Bedrock session created for {} (transportConnected={})", connectedAddress, transportConnected.get());
		newSession.setCodec(BedrockProtocolInfo.loginCodec());
		newSession.setPacketHandler(handler);
		handler.bind(newSession);
		synchronized (this) {
			session = newSession;
		}
		// initSession fires at channel registration, possibly before the
		// transport handshake completes; the first packet is only sent
		// once connect() succeeds (below).
		handler.maybeSendRequestSettings(transportConnected.get());
	}

	/**
	 * Builds the NetherNet client identity (SDP offer assertion) for one
	 * connection. Prefers the retail multiplayer token issued for our login
	 * key pair; falls back to a freshly generated operator identity.
	 */
	private static OperatorIdentity createClientIdentity(BedrockKeyPair keyPair, String multiplayerToken,
		String gamertag, List<String> fullLoginChain) {
		try {
			if (multiplayerToken != null && !multiplayerToken.isBlank() && keyPair != null) {
				return OperatorIdentity.fromToken(
					new java.security.KeyPair(keyPair.publicKey(), keyPair.privateKey()),
					multiplayerToken,
					"https://authorization.franchise.minecraft-services.net/");
			}
			// No retail token: present a per-player operator assertion instead.
			// A bare generate() token has no exp claim and is rejected even by
			// TokenTrust.ANY servers; forPlayer adds expiry + xid/xname claims.
			String xuid = extractXuid(fullLoginChain);
			BeLink.LOGGER.warn("No multiplayer token for NetherNet identity; using generated per-player operator identity (validating servers may refuse)");
			return OperatorIdentity.generate("BeLink")
				.forPlayer(xuid.isBlank() ? gamertag : xuid, gamertag);
		} catch (Exception e) {
			BeLink.LOGGER.warn("Could not create NetherNet client identity: {}", e.getMessage());
			return null;
		}
	}

	/** Extracts extraData.XUID from the identity JWT in the login chain, or "" when absent. */
	private static String extractXuid(List<String> fullLoginChain) {
		if (fullLoginChain == null) {
			return "";
		}
		for (String jwt : fullLoginChain) {
			try {
				String[] parts = jwt.split("\\.");
				if (parts.length != 3) {
					continue;
				}
				JsonObject payload = JsonParser.parseString(new String(
					Base64.getUrlDecoder().decode(pad(parts[1])), java.nio.charset.StandardCharsets.UTF_8))
					.getAsJsonObject();
				if (payload.has("extraData") && payload.get("extraData").isJsonObject()) {
					JsonObject extra = payload.getAsJsonObject("extraData");
					if (extra.has("XUID") && extra.get("XUID").isJsonPrimitive()) {
						return extra.get("XUID").getAsString();
					}
				}
			} catch (RuntimeException ignored) {
			}
		}
		return "";
	}

	/** Disconnects (if connected) and releases the event loop. Safe to call repeatedly. */
	public synchronized void disconnect(String reason) {
		disconnectLocked(reason);
		state = State.DISCONNECTED;
		statusText = "";
		connectedAddress = "";
	}

	private synchronized void disconnectLocked(String reason) {
		BedrockSession current = session;
		session = null;
		if (current != null) {
			try {
				current.disconnect(reason);
			} catch (RuntimeException ignored) {
				try {
					current.close(reason);
				} catch (RuntimeException ignored2) {
				}
			}
		}
		if (eventLoopGroup != null) {
			try {
				eventLoopGroup.shutdownGracefully(0, 1, TimeUnit.SECONDS);
			} catch (RuntimeException ignored) {
			}
			eventLoopGroup = null;
		}
	}

	private void fail(String message) {
		BeLink.LOGGER.warn("Bedrock connection failed: {}", message);
		disconnectLocked("disconnect.disconnected");
		state = State.DISCONNECTED;
		statusText = message;
	}

	private void onRemoteDisconnect(CharSequence reason) {
		if (state == State.DISCONNECTED) {
			return;
		}
		String text = reason == null ? "" : reason.toString();
		String friendly = text.isBlank() || text.contains("disconnect.")
			? "Disconnected from " + connectedAddress + "."
			: "Disconnected from " + connectedAddress + ": " + text;
		if (text.toLowerCase().contains("timeout")) {
			friendly = "Connection to " + connectedAddress + " timed out. Is the server still online?";
		}
		BeLink.LOGGER.info("Disconnected from {}: {}", connectedAddress, text);
		disconnectLocked("disconnect.disconnected");
		state = State.DISCONNECTED;
		statusText = friendly;
		String disconnectReason = friendly;
		forEachListener(l -> l.onDisconnect(disconnectReason));
	}

	private void setStatus(State newState, String text) {
		state = newState;
		statusText = text;
	}

	private static InetSocketAddress target(ServerAddress address) {
		return new InetSocketAddress(address.host(), address.port());
	}

	private static String friendlyCause(Throwable e) {
		String msg = e.getMessage();
		return msg == null || msg.isBlank() ? e.getClass().getSimpleName() : msg;
	}

	/** Handles the Bedrock login/session packets until StartGame. */
	private final class SessionHandler implements BedrockPacketHandler {
		private final BedrockKeyPair keyPair;
		private final LoginPacket loginPacket;
		private final ServerAddress address;
		private BedrockSession boundSession;
		private boolean loginSent;
		private boolean requestSettingsSent;

		SessionHandler(BedrockKeyPair keyPair, LoginPacket loginPacket, ServerAddress address) {
			this.keyPair = keyPair;
			this.loginPacket = loginPacket;
			this.address = address;
		}

		void bind(BedrockSession session) {
			this.boundSession = session;
			// The codec helper defaults to a 1536-element list limit, which
			// drops ItemComponentPacket (2612 items) and CreativeContent on
			// big servers; without item definitions, inventory items can't
			// be resolved to identifiers. CLIENT settings allow 10240.
			try {
				session.getPeer().getCodecHelper().setEncodingSettings(EncodingSettings.CLIENT);
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("Could not raise codec list limit: {}", e.getMessage());
			}
			// Pre-install embedded block definitions so packets arriving in
			// the same batch as StartGame (e.g. InventoryContent) decode
			// instead of NPE-ing on a null registry before the StartGame
			// handler runs. Hashed keying matches all current servers
			// (BDS/PNX/CubeCraft); StartGame re-installs authoritatively.
			try {
				var helper = session.getPeer().getCodecHelper();
				if (helper.getBlockDefinitions() == null) {
					helper.setBlockDefinitions(SimpleDefinitionRegistry
						.<BlockDefinition>builder()
						.addAll(BlockPalette.embedded().toBlockDefinitions(true))
						.build());
				}
				if (helper.getItemDefinitions() == null) {
					helper.setItemDefinitions(
						SimpleDefinitionRegistry.<ItemDefinition>builder().build());
				}
			} catch (RuntimeException e) {
				BeLink.LOGGER.debug("Could not pre-install block definitions: {}", e.getMessage());
			}
		}

		/**
		 * Sends RequestNetworkSettings once both the session exists and the
		 * RakNet connect future has completed (initSession alone can fire
		 * before the handshake finishes, which would lose the packet).
		 */
		void maybeSendRequestSettings(boolean rakConnected) {
			if (!rakConnected || requestSettingsSent || boundSession == null) {
				return;
			}
			requestSettingsSent = true;
			setStatus(State.LOGGING_IN, "Requesting network settings from " + connectedAddress + "…");
			RequestNetworkSettingsPacket request = new RequestNetworkSettingsPacket();
			request.setProtocolVersion(Bedrock_v2259.CODEC.getProtocolVersion());
			boundSession.sendPacketImmediately(request);
			BeLink.LOGGER.info("Sent network-settings request to {} (protocol {})",
				connectedAddress, Bedrock_v2259.CODEC.getProtocolVersion());
		}

		private final java.util.Map<String, java.util.concurrent.atomic.AtomicInteger> inboundTypeCounts =
			new java.util.concurrent.ConcurrentHashMap<>();

		@Override
		public PacketSignal handlePacket(BedrockPacket packet) {
			packetsReceived.incrementAndGet();
			String type = packet.getClass().getSimpleName();
			int count = inboundTypeCounts
				.computeIfAbsent(type, t -> new java.util.concurrent.atomic.AtomicInteger())
				.incrementAndGet();
			if (count == 1 && state == State.IN_GAME) {
				String detail = "";
				if (!type.equals("LevelChunkPacket") && !type.equals("ItemComponentPacket")
					&& !type.equals("CreativeContentPacket") && !type.equals("AddPlayerPacket")) {
					String text = String.valueOf(packet);
					detail = " " + (text.length() > 240 ? text.substring(0, 240) + "..." : text);
				}
				BeLink.LOGGER.info("Inbound {} (first) {}", type, detail);
			}
			return BedrockPacketHandler.super.handlePacket(packet);
		}

		@Override
		public void onDisconnect(CharSequence reason) {
			onRemoteDisconnect(reason);
		}

		@Override
		public PacketSignal handle(ServerToClientHandshakePacket packet) {
			try {
				String jwt = packet.getJwt();
				String[] parts = jwt.split("\\.");
				if (parts.length != 3) {
					throw new IllegalArgumentException("malformed handshake JWT");
				}
				JsonObject header = JsonParser.parseString(
					new String(Base64.getUrlDecoder().decode(pad(parts[0])), java.nio.charset.StandardCharsets.UTF_8))
					.getAsJsonObject();
				JsonObject payload = JsonParser.parseString(
					new String(Base64.getUrlDecoder().decode(pad(parts[1])), java.nio.charset.StandardCharsets.UTF_8))
					.getAsJsonObject();
				String x5u = header.get("x5u").getAsString();
				byte[] salt = Base64.getDecoder().decode(payload.get("salt").getAsString());
				PublicKey serverPublicKey = KeyFactory.getInstance("EC")
					.generatePublic(new X509EncodedKeySpec(Base64.getDecoder().decode(x5u)));

				KeyAgreement agreement = KeyAgreement.getInstance("ECDH");
				agreement.init(keyPair.privateKey());
				agreement.doPhase(serverPublicKey, true);
				byte[] sharedSecret = agreement.generateSecret();
				MessageDigest digest = MessageDigest.getInstance("SHA-256");
				digest.update(salt);
				digest.update(sharedSecret);
				SecretKey secretKey = new SecretKeySpec(digest.digest(), "AES");

				boundSession.enableEncryption(secretKey);
				setStatus(State.HANDSHAKE, "Encryption established — logging in…");
				boundSession.sendPacketImmediately(new ClientToServerHandshakePacket());
			} catch (Exception e) {
				BeLink.LOGGER.warn("Bedrock encryption handshake failed: {}", e.getMessage());
				fail("Encryption handshake with " + connectedAddress + " failed. The server may not be a Bedrock (MCPE) server.");
				try {
					boundSession.close("disconnect.disconnected");
				} catch (RuntimeException ignored) {
				}
			}
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(PlayStatusPacket packet) {
			PlayStatusPacket.Status status = packet.getStatus();
			switch (status) {
				case LOGIN_SUCCESS -> setStatus(State.NEGOTIATING, "Logged in — negotiating session…");
				case PLAYER_SPAWN -> setStatus(State.IN_GAME, "In game on " + connectedAddress);
				case LOGIN_FAILED_CLIENT_OLD -> fail("Login failed: this server expects a different Bedrock version (BeLink speaks protocol "
					+ BedrockProtocolInfo.latestProtocolVersion() + " / Minecraft " + BedrockProtocolInfo.latestMinecraftVersion() + ").");
				case LOGIN_FAILED_SERVER_OLD -> fail("Login failed: the server is running an older Bedrock version than BeLink. Try a newer server.");
				case FAILED_SERVER_FULL_SUB_CLIENT -> fail("Login failed: the server is full.");
				case LOGIN_FAILED_INVALID_TENANT -> fail("Login failed: the server rejected the authentication tenant.");
				case LOGIN_FAILED_EDITION_MISMATCH_EDU_TO_VANILLA, LOGIN_FAILED_EDITION_MISMATCH_VANILLA_TO_EDU ->
					fail("Login failed: edition mismatch (Education/vanilla) with this server.");
				case EDITOR_TO_VANILLA_MISMATCH, VANILLA_TO_EDITOR_MISMATCH ->
					fail("Login failed: editor/vanilla mismatch with this server.");
				default -> fail("Login failed (" + status + ").");
			}
			if (state == State.DISCONNECTED) {
				try {
					boundSession.close("disconnect.disconnected");
				} catch (RuntimeException ignored) {
				}
			}
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(NetworkSettingsPacket packet) {
			// Pre-login packet: agrees compression, then we send Login.
			try {
				boundSession.setCompression(packet.getCompressionAlgorithm());
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("Could not set compression {}: {}", packet.getCompressionAlgorithm(), e.getMessage());
			}
			if (!loginSent) {
				loginSent = true;
				setStatus(State.LOGGING_IN, "Logging in (compression: " + packet.getCompressionAlgorithm() + ")…");
				boundSession.sendPacketImmediately(loginPacket);
				BeLink.LOGGER.info("Sent Bedrock login to {}", connectedAddress);
			}
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(ResourcePacksInfoPacket packet) {
			if (packet.isForcedToAccept() || !packet.getResourcePackInfos().isEmpty()) {
				setStatus(State.NEGOTIATING, "Server has resource packs (continuing without downloading them)…");
			}
			ResourcePackClientResponsePacket response = new ResourcePackClientResponsePacket();
			response.setStatus(ResourcePackClientResponsePacket.Status.HAVE_ALL_PACKS);
			boundSession.sendPacket(response);
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(ResourcePackStackPacket packet) {
			ResourcePackClientResponsePacket response = new ResourcePackClientResponsePacket();
			response.setStatus(ResourcePackClientResponsePacket.Status.COMPLETED);
			boundSession.sendPacket(response);
			// Real clients ask for chunks and decline the blob cache next.
			RequestChunkRadiusPacket radius = new RequestChunkRadiusPacket();
			radius.setRadius(8);
			radius.setMaxRadius(32);
			boundSession.sendPacket(radius);
			ClientCacheStatusPacket cacheStatus = new ClientCacheStatusPacket();
			cacheStatus.setSupported(false);
			boundSession.sendPacket(cacheStatus);
			setStatus(State.NEGOTIATING, "Resource packs done — waiting for world…");
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(StartGamePacket packet) {
			installBlockDefinitions(packet);
			dimensionId = packet.getDimensionId();
			setStatus(State.IN_GAME, "Connected to " + connectedAddress + " — world translation coming in a later milestone.");
			BeLink.LOGGER.info("StartGame from {}: dimension={}, gamemode={}, seed={}",
				connectedAddress, packet.getDimensionId(), packet.getPlayerGameType(), packet.getSeed());
			forEachListener(l -> l.onStartGame(packet));
			return PacketSignal.HANDLED;
		}

		/**
		 * Populates the codec helper's block definition registry from the
		 * session palette (embedded canonical palette, or the StartGame one
		 * when present). Without this, packets carrying block runtime ids
		 * (UpdateBlock, item descriptors, ...) fail to decode with NPEs.
		 */
		private void installBlockDefinitions(StartGamePacket packet) {
			try {
				if (boundSession == null) {
					return;
				}
				BlockPalette palette = BlockPalette.fromStartGame(packet.getBlockPalette());
				if (palette.size() == 0) {
					palette = BlockPalette.embedded();
				}
				boolean hashed = packet.isBlockNetworkIdsHashed();
				DefinitionRegistry<BlockDefinition> registry = SimpleDefinitionRegistry
					.<BlockDefinition>builder()
					.addAll(palette.toBlockDefinitions(hashed))
					.build();
				boundSession.getPeer().getCodecHelper().setBlockDefinitions(registry);
				// The codec NPEs on a null item registry (but tolerates missing
				// entries). Install an empty fallback now; the server's real item
				// registry arrives via ItemComponentPacket and replaces it when
				// that packet decodes. (On big servers the packet currently trips
				// the codec's built-in 1536-element array limit and is dropped.)
				if (boundSession.getPeer().getCodecHelper().getItemDefinitions() == null) {
					boundSession.getPeer().getCodecHelper().setItemDefinitions(
						SimpleDefinitionRegistry.<ItemDefinition>builder().build());
				}
				BeLink.LOGGER.info("Installed {} block definitions (hashed={})", palette.size(), hashed);
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("Could not install block definitions: {}", e.getMessage());
			}
		}

		@Override
		public PacketSignal handle(ItemComponentPacket packet) {
			// The server declares its item registry here; install it so
			// inventory/equipment/add-player packets decode afterwards.
			try {
				if (boundSession != null && packet.getItems() != null && !packet.getItems().isEmpty()) {
					DefinitionRegistry<ItemDefinition> registry = SimpleDefinitionRegistry
						.<ItemDefinition>builder()
						.addAll(packet.getItems())
						.build();
					boundSession.getPeer().getCodecHelper().setItemDefinitions(registry);
					BeLink.LOGGER.info("Installed {} item definitions from ItemComponentPacket", packet.getItems().size());
				}
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("Could not install item definitions: {}", e.getMessage());
			}
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(LevelChunkPacket packet) {
			long n = levelChunksReceived.incrementAndGet();
			if (n <= 3 || n % 50 == 0) {
				BeLink.LOGGER.info("LevelChunkPacket received ({}, {}) #{} requestSubChunks={} subChunkLimit={} subChunksLength={} dim={} cachingEnabled={} blobIds={} dataBytes={}",
					packet.getChunkX(), packet.getChunkZ(), n, packet.isRequestSubChunks(),
					packet.getSubChunkLimit(), packet.getSubChunksLength(), packet.getDimension(),
					packet.isCachingEnabled(), packet.getBlobIds() == null ? -1 : packet.getBlobIds().size(),
					packet.getData() == null ? -1 : packet.getData().readableBytes());
			}
			forEachListener(l -> l.onLevelChunk(packet));
			return PacketSignal.HANDLED;
		}

		private final java.util.concurrent.atomic.AtomicLong subChunkPacketsReceived = new java.util.concurrent.atomic.AtomicLong();

		@Override
		public PacketSignal handle(org.cloudburstmc.protocol.bedrock.packet.SubChunkPacket packet) {
			long n = subChunkPacketsReceived.incrementAndGet();
			if (n <= 3 || n % 50 == 0) {
				BeLink.LOGGER.info("SubChunkPacket received #{} center={} entries={} dim={} cache={}",
					n, packet.getCenterPosition(), packet.getSubChunks() == null ? -1 : packet.getSubChunks().size(),
					packet.getDimension(), packet.isCacheEnabled());
			}
			forEachListener(l -> l.onSubChunkPacket(packet));
			return PacketSignal.HANDLED;
		}

		private void notifyListener(java.util.function.Consumer<Listener> action) {
			forEachListener(action);
		}

		@Override
		public PacketSignal handle(MovePlayerPacket packet) {
			notifyListener(l -> l.onMovePlayer(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(CorrectPlayerMovePredictionPacket packet) {
			notifyListener(l -> l.onCorrectPlayerMovePrediction(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(SetEntityMotionPacket packet) {
			notifyListener(l -> l.onSetEntityMotion(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(InventoryContentPacket packet) {
			notifyListener(l -> l.onInventoryContent(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(InventorySlotPacket packet) {
			notifyListener(l -> l.onInventorySlot(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(MobEquipmentPacket packet) {
			notifyListener(l -> l.onMobEquipment(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(MobArmorEquipmentPacket packet) {
			notifyListener(l -> l.onMobArmorEquipment(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(PlayerHotbarPacket packet) {
			notifyListener(l -> l.onPlayerHotbar(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(AddEntityPacket packet) {
			notifyListener(l -> l.onAddEntity(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(AddPlayerPacket packet) {
			notifyListener(l -> l.onAddPlayer(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(AddItemEntityPacket packet) {
			notifyListener(l -> l.onAddItemEntity(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(MoveEntityAbsolutePacket packet) {
			notifyListener(l -> l.onMoveEntityAbsolute(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(MoveEntityDeltaPacket packet) {
			notifyListener(l -> l.onMoveEntityDelta(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(SetEntityDataPacket packet) {
			notifyListener(l -> l.onSetEntityData(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(RemoveEntityPacket packet) {
			notifyListener(l -> l.onRemoveEntity(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(AnimatePacket packet) {
			notifyListener(l -> l.onAnimate(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(EntityEventPacket packet) {
			notifyListener(l -> l.onEntityEvent(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(AvailableCommandsPacket packet) {
			notifyListener(l -> l.onAvailableCommands(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(SetHealthPacket packet) {
			notifyListener(l -> l.onSetHealth(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(UpdateBlockPacket packet) {
			notifyListener(l -> l.onUpdateBlock(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(UpdateAttributesPacket packet) {
			notifyListener(l -> l.onUpdateAttributes(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(UpdateAbilitiesPacket packet) {
			notifyListener(l -> l.onUpdateAbilities(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(UpdatePlayerGameTypePacket packet) {
			notifyListener(l -> l.onUpdatePlayerGameType(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(TextPacket packet) {
			notifyListener(l -> l.onText(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(RespawnPacket packet) {
			notifyListener(l -> l.onRespawn(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(UpdateAdventureSettingsPacket packet) {
			notifyListener(l -> l.onUpdateAdventureSettings(packet));
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(ChunkRadiusUpdatedPacket packet) {
			if (packet.getRadius() != chunkRadius) {
				chunkRadius = packet.getRadius();
				BeLink.LOGGER.info("Server granted chunk radius {}", chunkRadius);
			}
			return PacketSignal.HANDLED;
		}

		@Override
		public PacketSignal handle(DisconnectPacket packet) {
			String reason = packet.getKickMessage();
			String friendly = reason != null && !reason.isBlank()
				? "Disconnected by server: " + reason
				: "Disconnected by server (" + packet.getReason() + ").";
			fail(friendly);
			return PacketSignal.HANDLED;
		}
	}

	/** RakNet offline-ping magic, shared by unconnected ping/pong packets. */
	private static final byte[] RAKNET_MAGIC = {
		0x00, (byte) 0xFF, (byte) 0xFF, 0x00,
		(byte) 0xFE, (byte) 0xFE, (byte) 0xFE, (byte) 0xFE,
		(byte) 0xFD, (byte) 0xFD, (byte) 0xFD, (byte) 0xFD,
		0x12, 0x34, 0x56, 0x78
	};

	/**
	 * Sends RakNet unconnected pings (0x01) to the address and returns the
	 * MOTD fields from the pong (0x1c), or {@code null} when nothing
	 * answers. Runs synchronously; call only from background threads.
	 * MOTD layout: edition;motd;protocol;version;players;max;...
	 */
	static String[] rakNetPing(ServerAddress address) {
		try {
			java.net.InetAddress host = java.net.InetAddress.getByName(address.host());
			try (java.net.DatagramSocket socket = new java.net.DatagramSocket()) {
				socket.setSoTimeout(1800);
				for (int attempt = 0; attempt < 2; attempt++) {
					try {
						java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(33)
							.order(java.nio.ByteOrder.LITTLE_ENDIAN);
						buffer.put((byte) 0x01);
						buffer.putLong(System.currentTimeMillis());
						buffer.put(RAKNET_MAGIC);
						buffer.putLong(new java.util.Random().nextLong());
						byte[] payload = buffer.array();
						socket.send(new java.net.DatagramPacket(payload, payload.length, host, address.port()));
						byte[] response = new byte[4096];
						java.net.DatagramPacket packet = new java.net.DatagramPacket(response, response.length);
						socket.receive(packet);
						String[] motd = parsePongMotd(response, packet.getLength());
						if (motd != null) {
							return motd;
						}
					} catch (java.net.SocketTimeoutException e) {
						// fall through to the retry
					}
				}
			}
		} catch (Exception e) {
			BeLink.LOGGER.debug("RakNet ping to {} failed: {}", address, e.getMessage());
		}
		return null;
	}

	/** Parses an unconnected-pong MOTD string into ';'-separated fields, or null when malformed. */
	static String[] parsePongMotd(byte[] data, int length) {
		// id(1) + timestamp(8) + guid(8) + magic(16) = 33, then uint16 BE length.
		if (data == null || length < 35 || data[0] != 0x1c) {
			return null;
		}
		int motdLength = ((data[33] & 0xFF) << 8) | (data[34] & 0xFF);
		if (motdLength <= 0 || 35 + motdLength > length) {
			return null;
		}
		String motd = new String(data, 35, motdLength, java.nio.charset.StandardCharsets.UTF_8);
		return motd.split(";", -1);
	}

	private static String pad(String segment) {
		int remainder = segment.length() % 4;
		return remainder == 0 ? segment : segment + "=".repeat(4 - remainder);
	}
}
