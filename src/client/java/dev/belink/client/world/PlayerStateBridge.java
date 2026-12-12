package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.DeathScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.network.chat.Component;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.protocol.bedrock.data.Ability;
import org.cloudburstmc.protocol.bedrock.data.AbilityLayer;
import org.cloudburstmc.protocol.bedrock.data.AttributeData;
import org.cloudburstmc.protocol.bedrock.data.PlayerPermission;
import org.cloudburstmc.protocol.bedrock.data.command.CommandPermission;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.protocol.bedrock.data.PlayerActionType;
import org.cloudburstmc.protocol.bedrock.packet.PlayerActionPacket;
import org.cloudburstmc.protocol.bedrock.packet.RespawnPacket;
import org.cloudburstmc.protocol.bedrock.packet.TextPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAbilitiesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAdventureSettingsPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAttributesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdatePlayerGameTypePacket;

import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Syncs Bedrock player state (attributes, abilities, game type, adventure
 * locks, chat text, respawn) onto the fake Java {@link LocalPlayer} owned by
 * {@link WorldBridge}, so the vanilla HUD (hearts, hunger, XP bar, creative
 * inventory) reflects the Bedrock server state.
 *
 * <p>Callbacks arrive on Netty threads: packet data is read and copied there,
 * then applied via {@code Minecraft.execute(...)} on the render thread. The
 * local player is reached through {@code Minecraft.getInstance().player};
 * {@code WorldBridge}'s private player field is deliberately not used.
 *
 * <p>{@code UpdateAttributesPacket}, {@code UpdateAbilitiesPacket} and
 * {@code UpdatePlayerGameTypePacket} are per-player packets in the Bedrock
 * protocol (sent to the affected player only), so they are applied to the
 * local player without id filtering. Filtering on the packet's entity id
 * would break for Bedrock runtime ids above {@code Integer.MAX_VALUE}, whose
 * Java entity id was clamped when the player was created. The ids are still
 * logged on first receipt for diagnosis.
 *
 * <p>There is no vanilla death screen in this bridge (the fake
 * {@code ClientPacketListener} never drives one), so when health reaches 0
 * this class auto-sends {@code RespawnPacket(CLIENT_READY)} upstream — what
 * a Bedrock client does when the player presses respawn — and applies the
 * server's {@code SERVER_READY} reply by teleporting to its (feet) position.
 */
public final class PlayerStateBridge implements BedrockConnectionManager.Listener {
	private final BedrockConnectionManager manager;
	private final java.util.function.Supplier<Long> runtimeIdSupplier;

	/** Warn-once keys for apply failures and unknown attribute names. */
	private final Set<String> warnedOnce = ConcurrentHashMap.newKeySet();
	private final Set<String> unknownAttributes = ConcurrentHashMap.newKeySet();
	private final Set<String> seenTextTypes = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean loggedFirstAttributes = new AtomicBoolean();
	private final AtomicBoolean loggedFirstAbilitiesApply = new AtomicBoolean();

	/** Latch so the death transition sends exactly one respawn request. Render-thread mutated. */
	private volatile boolean respawnRequested;
	private volatile long respawnRequestedAtMillis;
	private volatile PlayerPermission lastPlayerPermission;
	private volatile AdventureSnapshot lastAdventureSettings;

	private record AttributeSnapshot(String name, float value, float maximum) {
	}

	private record AbilitiesSnapshot(long uniqueEntityId, PlayerPermission playerPermission,
		CommandPermission commandPermission, boolean mayfly, boolean instabuild, boolean invulnerable) {
	}

	private record TextSnapshot(TextPacket.Type type, String sourceName, String message,
		List<String> parameters, boolean needsTranslation) {
	}

	private record AdventureSnapshot(boolean noPvM, boolean noMvP, boolean immutableWorld,
		boolean showNameTags, boolean autoJump) {
	}

	public PlayerStateBridge(BedrockConnectionManager manager) {
		this(manager, () -> 0L);
	}

	public PlayerStateBridge(BedrockConnectionManager manager, java.util.function.Supplier<Long> runtimeIdSupplier) {
		this.manager = manager;
		this.runtimeIdSupplier = runtimeIdSupplier != null ? runtimeIdSupplier : () -> 0L;
		// Retry hook: if a respawn request was lost (or health-0 arrived via
		// a path that missed the latch), re-send periodically while dead so
		// the player can never wedge on the death screen.
		net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents.END_CLIENT_TICK
			.register(client -> requestRespawnIfDead());
	}

	// --- SetHealth (PNX/BDS also send health here, not only via attributes) -----

	@Override
	public void onSetHealth(org.cloudburstmc.protocol.bedrock.packet.SetHealthPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			int health = packet.getHealth();
			executeOnRender("setHealth", mc -> {
				LocalPlayer player = mc.player;
				if (player == null) {
					return;
				}
				float clamped = Math.max(0.0F, Math.min((float) health, player.getMaxHealth()));
				player.setHealth(clamped);
				if (clamped > 0.0F) {
					respawnRequested = false;
					resetDeathState(player);
					closeDeathScreen(mc);
				} else {
					requestRespawnAfterApply(player, 0L);
				}
			});
		} catch (RuntimeException e) {
			warnOnce("onSetHealth", e);
		}
	}

	// --- Attributes (health / hunger / saturation / XP / movement) ------------

	@Override
	public void onUpdateAttributes(UpdateAttributesPacket packet) {
		try {
			if (packet == null || packet.getAttributes() == null) {
				return;
			}
			long runtimeEntityId = packet.getRuntimeEntityId();
			long tick = packet.getTick();
			List<AttributeSnapshot> attributes = new ArrayList<>(packet.getAttributes().size());
			for (AttributeData data : packet.getAttributes()) {
				if (data != null) {
					attributes.add(new AttributeSnapshot(data.getName(), data.getValue(), data.getMaximum()));
				}
			}
			if (attributes.isEmpty()) {
				return;
			}
			if (loggedFirstAttributes.compareAndSet(false, true)) {
				StringBuilder names = new StringBuilder();
				for (AttributeSnapshot attribute : attributes) {
					if (names.length() > 0) {
						names.append(", ");
					}
					names.append(attribute.name()).append('=').append(attribute.value());
					if (names.length() > 200) {
						break;
					}
				}
				BeLink.LOGGER.info("First UpdateAttributesPacket: runtimeEntityId={} tick={} attributes=[{}]",
					runtimeEntityId, tick, names);
			}
			executeOnRender("attributes", mc -> applyAttributes(mc, attributes, runtimeEntityId));
		} catch (RuntimeException e) {
			warnOnce("onUpdateAttributes", e);
		}
	}

	private void applyAttributes(Minecraft mc, List<AttributeSnapshot> attributes, long runtimeEntityId) {
		LocalPlayer player = mc.player;
		if (player == null) {
			return;
		}
		for (AttributeSnapshot attribute : attributes) {
			String name = attribute.name();
			if (name == null || name.isBlank()) {
				continue;
			}
			String normalized = name.toLowerCase(Locale.ROOT);
			if (!normalized.contains(":")) {
				normalized = "minecraft:" + normalized;
			}
			float value = attribute.value();
			switch (normalized) {
				case "minecraft:health" -> {
					float max = Float.isFinite(attribute.maximum()) && attribute.maximum() > 0
						? attribute.maximum()
						: Math.max(1.0F, finiteOr(value, 20.0F));
					max = Math.max(1.0F, Math.min(max, 1024.0F));
					var maxHealth = player.getAttributes().getInstance(Attributes.MAX_HEALTH);
					if (maxHealth != null) {
						maxHealth.setBaseValue(max);
					}
					float health = Math.max(0.0F, Math.min(finiteOr(value, 0.0F), max));
					player.setHealth(health);
					if (health <= 0.0F) {
						requestRespawnAfterApply(player, runtimeEntityId);
					} else {
						respawnRequested = false;
						resetDeathState(player);
						closeDeathScreen(mc);
					}
				}
				case "minecraft:player.hunger" -> {
					int food = Math.round(finiteOr(value, player.getFoodData().getFoodLevel()));
					player.getFoodData().setFoodLevel(Math.max(0, Math.min(food, 20)));
				}
				case "minecraft:player.saturation" -> {
					float saturation = Math.max(0.0F, finiteOr(value, 0.0F));
					saturation = Math.min(saturation, Math.max(0, player.getFoodData().getFoodLevel()));
					player.getFoodData().setSaturation(saturation);
				}
				case "minecraft:player.exhaustion" -> {
					// Server-driven in Bedrock; the Java food tick only needs
					// the resulting hunger/saturation, which arrive separately.
				}
				case "minecraft:player.level" ->
					player.experienceLevel = Math.max(0, Math.round(finiteOr(value, player.experienceLevel)));
				case "minecraft:player.experience" ->
					player.experienceProgress = Math.max(0.0F, Math.min(finiteOr(value, player.experienceProgress), 1.0F));
				case "minecraft:movement", "minecraft:player.movement" -> {
					// Intentionally ignored: Bedrock syncs this attribute with
					// sprint already applied (0.13 while sprinting), while Java
					// applies its own sprint multiplier on top of the 0.1 base —
					// copying it made sprinting ~1.7x too fast. Java's default
					// base (0.1) matches Bedrock's walk speed as-is.
				}
				default -> {
					if (unknownAttributes.add(normalized)) {
						BeLink.LOGGER.warn("Ignoring unknown Bedrock attribute {} (value {}) for runtimeEntityId {}",
							normalized, value, runtimeEntityId);
					}
				}
			}
		}
	}

	// --- Abilities (fly / instabuild / invulnerable) -----------------------------

	@Override
	public void onUpdateAbilities(UpdateAbilitiesPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			long uniqueEntityId = packet.getUniqueEntityId();
			PlayerPermission playerPermission = packet.getPlayerPermission();
			CommandPermission commandPermission = packet.getCommandPermission();
			List<AbilityLayer> layers = packet.getAbilityLayers() == null
				? List.of() : new ArrayList<>(packet.getAbilityLayers());
			// Effective abilities come from the BASE and COMMANDS layers.
			// The SPECTATOR layer is ignored here: spectator flight/invuln
			// is granted by the game-type packet via setLocalMode. When a
			// server sends no BASE/COMMANDS layer, fall back to all layers.
			EnumSet<Ability> effective = EnumSet.noneOf(Ability.class);
			boolean foundPriorityLayer = false;
			for (AbilityLayer layer : layers) {
				if (layer != null && (layer.getLayerType() == AbilityLayer.Type.BASE
					|| layer.getLayerType() == AbilityLayer.Type.COMMANDS)) {
					foundPriorityLayer = true;
					addLayerAbilities(effective, layer);
				}
			}
			if (!foundPriorityLayer) {
				for (AbilityLayer layer : layers) {
					if (layer != null) {
						addLayerAbilities(effective, layer);
					}
				}
			}
			AbilitiesSnapshot snapshot = new AbilitiesSnapshot(uniqueEntityId, playerPermission, commandPermission,
				effective.contains(Ability.MAY_FLY) || effective.contains(Ability.FLYING),
				effective.contains(Ability.INSTABUILD),
				effective.contains(Ability.INVULNERABLE));
			if (playerPermission != lastPlayerPermission) {
				lastPlayerPermission = playerPermission;
				BeLink.LOGGER.info("Bedrock player permission {} (command {}, uniqueEntityId {}) abilities={}",
					playerPermission, commandPermission, uniqueEntityId, effective);
			}
			executeOnRender("abilities", mc -> applyAbilities(mc, snapshot));
		} catch (RuntimeException e) {
			warnOnce("onUpdateAbilities", e);
		}
	}

	private static void addLayerAbilities(EnumSet<Ability> effective, AbilityLayer layer) {
		// The codec exposes the wire bitset through both views; union them
		// so neither encoding path is missed. Fly/walk speeds carried by
		// the layer are ignored: walk speed is synced via the movement
		// attribute and Java fly speed has no Bedrock counterpart use here.
		if (layer.getAbilitiesSet() != null) {
			effective.addAll(layer.getAbilitiesSet());
		}
		if (layer.getAbilityValues() != null) {
			effective.addAll(layer.getAbilityValues());
		}
	}

	private void applyAbilities(Minecraft mc, AbilitiesSnapshot snapshot) {
		LocalPlayer player = mc.player;
		if (player == null) {
			return;
		}
		// The ability *set* in the packet enumerates capability types the
		// layer carries (lobbies send MAY_FLY/INSTABUILD for MEMBERs without
		// enabling them), so membership must not enable flight/build modes.
		// Vanilla semantics — and setLocalMode on game-type changes — derive
		// these flags from the game mode; re-assert that derivation here in
		// case an abilities packet lands after the game-type packet.
		GameType mode = mc.gameMode != null ? mc.gameMode.getPlayerMode() : GameType.SURVIVAL;
		var abilities = player.getAbilities();
		abilities.instabuild = mode == GameType.CREATIVE;
		abilities.mayfly = mode == GameType.CREATIVE || mode == GameType.SPECTATOR;
		abilities.invulnerable = mode == GameType.SPECTATOR;
		if (!abilities.mayfly && abilities.flying) {
			abilities.flying = false;
		}
		if (loggedFirstAbilitiesApply.compareAndSet(false, true)) {
			BeLink.LOGGER.info("Bedrock abilities packet (set flags mayfly={} instabuild={} invulnerable={}) ignored for privileges; using game mode {} (uniqueEntityId {})",
				snapshot.mayfly(), snapshot.instabuild(), snapshot.invulnerable(), mode, snapshot.uniqueEntityId());
		}
	}

	// --- Game type -----------------------------------------------------------------

	@Override
	public void onUpdatePlayerGameType(UpdatePlayerGameTypePacket packet) {
		try {
			if (packet == null) {
				return;
			}
			org.cloudburstmc.protocol.bedrock.data.GameType bedrockType = packet.getGameType();
			long entityId = packet.getEntityId();
			long tick = packet.getTick();
			if (warnedOnce.add("first-gametype:" + bedrockType)) {
				BeLink.LOGGER.info("Bedrock player game type {} (entityId={}, tick={})",
					bedrockType, entityId, tick);
			}
			GameType javaType = mapGameType(bedrockType);
			if (javaType == null) {
				return;
			}
			executeOnRender("gametype", mc -> applyGameType(mc, bedrockType, javaType, entityId, tick));
		} catch (RuntimeException e) {
			warnOnce("onUpdatePlayerGameType", e);
		}
	}

	private void applyGameType(Minecraft mc, org.cloudburstmc.protocol.bedrock.data.GameType bedrockType,
		GameType javaType, long entityId, long tick) {
		// setLocalMode dereferences mc.player, so it must not run before
		// the local player exists. It also calls updatePlayerAbilities,
		// which would clobber flags set by onUpdateAbilities — hence only
		// call it when the mode actually changed.
		if (mc.gameMode == null || mc.player == null) {
			return;
		}
		if (mc.gameMode.getPlayerMode() == javaType) {
			return;
		}
		mc.gameMode.setLocalMode(javaType);
		BeLink.LOGGER.info("Bedrock game type {} -> Java {} (entityId={}, tick={})",
			bedrockType, javaType, entityId, tick);
	}

	/** Maps a Bedrock game type to Java; {@code null} means "leave unchanged". */
	private static GameType mapGameType(org.cloudburstmc.protocol.bedrock.data.GameType bedrockType) {
		if (bedrockType == null) {
			return null;
		}
		return switch (bedrockType) {
			case SURVIVAL -> GameType.SURVIVAL;
			case CREATIVE -> GameType.CREATIVE;
			case ADVENTURE -> GameType.ADVENTURE;
			case SPECTATOR -> GameType.SPECTATOR;
			// Viewer modes are view-only (no block interaction), closest to
			// Java spectator.
			case SURVIVAL_VIEWER, CREATIVE_VIEWER -> GameType.SPECTATOR;
			// DEFAULT defers to the server default assigned at StartGame,
			// which WorldBridge already applied; changing nothing is safest.
			case DEFAULT -> null;
		};
	}

	// --- Adventure settings (logged only; enforcement is server-side) -----------

	@Override
	public void onUpdateAdventureSettings(UpdateAdventureSettingsPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			AdventureSnapshot snapshot = new AdventureSnapshot(packet.isNoPvM(), packet.isNoMvP(),
				packet.isImmutableWorld(), packet.isShowNameTags(), packet.isAutoJump());
			if (!snapshot.equals(lastAdventureSettings)) {
				lastAdventureSettings = snapshot;
				BeLink.LOGGER.info("Bedrock adventure settings: noPvM={} noMvP={} immutableWorld={} showNameTags={} autoJump={} (enforcement left to server)",
					snapshot.noPvM(), snapshot.noMvP(), snapshot.immutableWorld(),
					snapshot.showNameTags(), snapshot.autoJump());
			}
		} catch (RuntimeException e) {
			warnOnce("onUpdateAdventureSettings", e);
		}
	}

	// --- Chat text -------------------------------------------------------------------

	@Override
	public void onText(TextPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			TextPacket.Type type = packet.getType();
			String message = packet.getMessage();
			if ((message == null || message.isBlank()) && packet.getFilteredMessage() != null) {
				message = packet.getFilteredMessage();
			}
			TextSnapshot snapshot = new TextSnapshot(type, packet.getSourceName(),
				message == null ? "" : message,
				packet.getParameters() == null ? List.of() : new ArrayList<>(packet.getParameters()),
				packet.isNeedsTranslation());
			String typeName = type != null ? type.name() : "<null>";
			if (seenTextTypes.add(typeName)) {
				BeLink.LOGGER.info("First Bedrock TextPacket type={} source={} needsTranslation={} parameters={} message='{}'",
					typeName, snapshot.sourceName(), snapshot.needsTranslation(), snapshot.parameters(),
					truncate(snapshot.message(), 160));
			}
			executeOnRender("text", mc -> applyText(mc, snapshot));
		} catch (RuntimeException e) {
			warnOnce("onText", e);
		}
	}

	private void applyText(Minecraft mc, TextSnapshot snapshot) {
		if (mc.gui == null || mc.gui.hud == null) {
			return;
		}
		// Overlay popups/tips are shown on the actionbar by EntityBridge;
		// regular chat/SYSTEM messages are owned here. Never both.
		if (snapshot.type() == TextPacket.Type.POPUP || snapshot.type() == TextPacket.Type.JUKEBOX_POPUP
			|| snapshot.type() == TextPacket.Type.TIP) {
			return;
		}
		String substituted = substituteParameters(snapshot.message(), snapshot.parameters());
		if (substituted.isBlank() && !snapshot.needsTranslation()) {
			return;
		}
		Component body;
		boolean replaced = !substituted.equals(snapshot.message());
		if (!replaced && snapshot.needsTranslation() && snapshot.type() == TextPacket.Type.TRANSLATION
			&& !snapshot.parameters().isEmpty()) {
			// The message is a language key (e.g. join/leave notices) rather
			// than a format string; let Java's own translations resolve it
			// where the key exists, instead of showing the raw key text.
			body = Component.translatable(snapshot.message(), snapshot.parameters().toArray());
		} else {
			body = ItemTranslator.legacyText(substituted);
		}
		Component component = body;
		boolean playerChat = snapshot.type() == TextPacket.Type.CHAT
			|| snapshot.type() == TextPacket.Type.WHISPER
			|| snapshot.type() == TextPacket.Type.WHISPER_JSON;
		if (playerChat && snapshot.sourceName() != null && !snapshot.sourceName().isBlank()) {
			String authorTag = "<" + snapshot.sourceName() + ">";
			if (!substituted.stripLeading().startsWith(authorTag)) {
				component = Component.literal(authorTag + " ").append(body);
			}
		}
		var chat = mc.gui.hud.getChat();
		if (playerChat) {
			chat.addPlayerMessage(component, null, null);
		} else {
			// SYSTEM/ANNOUNCEMENT/TRANSLATION and, for v1 visibility, the
			// overlay types (POPUP/TIP/JUKEBOX_POPUP/JSON variants) all land
			// in regular chat instead of the title/actionbar overlay.
			chat.addServerSystemMessage(component);
		}
	}

	/** Substitutes {@code %1$s}..{@code %n$s} placeholders, then any remaining sequential {@code %s}. */
	private static String substituteParameters(String message, List<String> parameters) {
		if (message == null || parameters == null || parameters.isEmpty()) {
			return message == null ? "" : message;
		}
		String result = message;
		for (int i = 0; i < parameters.size(); i++) {
			String parameter = parameters.get(i) == null ? "" : parameters.get(i);
			result = result.replace("%" + (i + 1) + "$s", parameter);
		}
		if (result.contains("%s")) {
			StringBuilder builder = new StringBuilder(result.length());
			int parameterIndex = 0;
			for (int i = 0; i < result.length(); i++) {
				char c = result.charAt(i);
				if (c == '%' && i + 1 < result.length() && result.charAt(i + 1) == 's'
					&& parameterIndex < parameters.size()) {
					String parameter = parameters.get(parameterIndex++);
					builder.append(parameter == null ? "" : parameter);
					i++;
				} else {
					builder.append(c);
				}
			}
			result = builder.toString();
		}
		return result;
	}

	// --- Respawn -----------------------------------------------------------------------

	@Override
	public void onRespawn(RespawnPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			RespawnPacket.State state = packet.getState();
			Vector3f position = packet.getPosition();
			long runtimeEntityId = packet.getRuntimeEntityId();
			boolean hasPosition = position != null
				&& Float.isFinite(position.getX()) && Float.isFinite(position.getY()) && Float.isFinite(position.getZ());
			float x = hasPosition ? position.getX() : 0.0F;
			float y = hasPosition ? position.getY() : 0.0F;
			float z = hasPosition ? position.getZ() : 0.0F;
			if (state == RespawnPacket.State.SERVER_SEARCHING) {
				BeLink.LOGGER.info("Bedrock server is searching for a respawn position (runtimeEntityId={})",
					runtimeEntityId);
				return;
			}
			if (state != RespawnPacket.State.SERVER_READY) {
				if (state == RespawnPacket.State.CLIENT_READY) {
					BeLink.LOGGER.warn("Unexpected inbound RespawnPacket CLIENT_READY (runtimeEntityId={}); ignoring",
						runtimeEntityId);
				}
				return;
			}
			executeOnRender("respawn", mc -> applyRespawnReady(mc, x, y, z, hasPosition, runtimeEntityId));
		} catch (RuntimeException e) {
			warnOnce("onRespawn", e);
		}
	}

	private void applyRespawnReady(Minecraft mc, float x, float y, float z, boolean hasPosition, long runtimeEntityId) {
		LocalPlayer player = mc.player;
		if (player == null) {
			warnOnce("respawn-no-player", new IllegalStateException("SERVER_READY received with no local player"));
			return;
		}
		boolean wasDead = player.getHealth() <= 0.0F || player.isDeadOrDying();
		// Position is intentionally NOT applied here: the following
		// MovePlayerPacket (mode RESPAWN) carries the authoritative target
		// and WorldBridge applies it with the wire eye-offset conversion
		// plus the HANDLE_TELEPORT acknowledgement the server waits for.
		// Teleporting here as well would fight that path.
		player.setDeltaMovement(Vec3.ZERO);
		player.fallDistance = 0;
		player.setSprinting(false);
		var abilities = player.getAbilities();
		if (abilities.flying) {
			abilities.flying = false;
		}
		if (wasDead) {
			// Attributes/SetHealth will re-send full health shortly; this
			// only clears the local dead state so the death handling and
			// HUD do not stay stuck at zero in the meantime.
			player.setHealth(player.getMaxHealth());
			resetDeathState(player);
		}
		player.resetPos();
		respawnRequested = false;
		// Vanilla closes the death screen in its respawn packet handler;
		// our fake listener never does, so close it here or the player
		// stays stuck on it (input blocked) after a successful respawn.
		closeDeathScreen(mc);
		sendRespawnComplete();
		BeLink.LOGGER.info("Bedrock respawn ready (position {} {} {} applied via MovePlayer RESPAWN) wasDead={} (runtimeEntityId={})",
			x, y, z, wasDead, runtimeEntityId);
	}

	/**
	 * Completes the server respawn handshake: retail clients answer
	 * SERVER_READY (and the following MovePlayer RESPAWN) with a
	 * PlayerActionPacket(RESPAWN); until then servers keep the player in
	 * the not-alive/not-spawned state and ignore movement, block actions,
	 * drops and commands.
	 */
	private void sendRespawnComplete() {
		try {
			PlayerActionPacket packet = new PlayerActionPacket();
			packet.setAction(PlayerActionType.RESPAWN);
			packet.setRuntimeEntityId(runtimeIdSupplier.get());
			packet.setBlockPosition(Vector3i.ZERO);
			packet.setResultPosition(Vector3i.ZERO);
			packet.setFace(0);
			if (manager != null) {
				manager.sendPacket(packet);
			}
		} catch (RuntimeException e) {
			warnOnce("respawn-complete", e);
		}
	}

	/**
	 * Sends {@code RespawnPacket(CLIENT_READY)} upstream when the local
	 * player is dead. Automatic on the health-0 transition; this is the
	 * same request, exposed for explicit callers (e.g. a future death UI).
	 * Safe to call from any thread; the death check runs on the render
	 * thread. Does nothing while a request is already pending.
	 */
	public void requestRespawnIfDead() {
		executeOnRender("requestRespawn", mc -> {
			LocalPlayer player = mc.player;
			if (player == null || player.getHealth() > 0.0F) {
				return;
			}
			long now = System.currentTimeMillis();
			// Retry every 5s while dead: a lost first request must not wedge.
			if (respawnRequested && now - respawnRequestedAtMillis < 5000) {
				return;
			}
			respawnRequested = true;
			respawnRequestedAtMillis = now;
			sendClientReadyRespawn(player);
		});
	}

	private void requestRespawnAfterApply(LocalPlayer player, long runtimeEntityId) {
		long now = System.currentTimeMillis();
		if (respawnRequested && now - respawnRequestedAtMillis < 5000) {
			return;
		}
		respawnRequested = true;
		respawnRequestedAtMillis = now;
		BeLink.LOGGER.warn("Local player health reached 0 (runtimeEntityId={}); requesting Bedrock respawn (auto-respawn v1, no death screen in bridge)",
			runtimeEntityId);
		sendClientReadyRespawn(player);
	}

	private void sendClientReadyRespawn(LocalPlayer player) {
		BedrockConnectionManager current = manager;
		if (current == null) {
			warnOnce("respawn-no-manager", new IllegalStateException("no BedrockConnectionManager to send RespawnPacket"));
			return;
		}
		RespawnPacket packet = new RespawnPacket();
		packet.setState(RespawnPacket.State.CLIENT_READY);
		packet.setRuntimeEntityId(0);
		if (player != null) {
			packet.setPosition(Vector3f.from((float) player.getX(), (float) player.getY(), (float) player.getZ()));
		}
		current.sendPacket(packet);
	}

	/**
	 * Clears the local dead state on heal. Vanilla replaces the whole
	 * player entity on respawn, but we heal the same instance: {@code die()}
	 * may have set the protected {@code dead} flag (and deathTime advanced),
	 * and {@code isDeadOrDying()} stays true on the flag alone — which makes
	 * Gui.setScreen(null) immediately substitute a fresh DeathScreen.
	 */
	private static void resetDeathState(LocalPlayer player) {
		player.deathTime = 0;
		Class<?> cls = player.getClass();
		while (cls != null) {
			try {
				var field = cls.getDeclaredField("dead");
				field.setAccessible(true);
				field.setBoolean(player, false);
				return;
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (ReflectiveOperationException e) {
				BeLink.LOGGER.warn("Could not reset dead flag: {}", e.getMessage());
				return;
			}
		}
	}

	/** Closes the vanilla death screen if open (see applyRespawnReady). */
	private static void closeDeathScreen(Minecraft mc) {
		if (mc.gui != null && mc.gui.screen() instanceof DeathScreen) {
			mc.gui.setScreen(null);
		}
	}

	// --- Helpers -------------------------------------------------------------------------

	private interface RenderAction {
		void run(Minecraft mc);
	}

	private void executeOnRender(String operation, RenderAction action) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		mc.execute(() -> {
			try {
				action.run(mc);
			} catch (RuntimeException e) {
				warnOnce("apply-" + operation, e);
			}
		});
	}

	private void warnOnce(String operation, RuntimeException e) {
		if (warnedOnce.add(operation)) {
			BeLink.LOGGER.warn("PlayerStateBridge " + operation + " failed: " + e.getMessage(), e);
		}
	}

	private static float finiteOr(float value, float fallback) {
		return Float.isFinite(value) ? value : fallback;
	}

	private static String truncate(String text, int maxLength) {
		if (text == null) {
			return "";
		}
		return text.length() <= maxLength ? text : text.substring(0, maxLength) + "...";
	}
}
