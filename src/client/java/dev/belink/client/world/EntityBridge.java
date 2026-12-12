package dev.belink.client.world;

import com.mojang.authlib.GameProfile;
import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.PlayerInfo;
import net.minecraft.client.player.RemotePlayer;
import net.minecraft.client.resources.DefaultPlayerSkin;
import net.minecraft.core.particles.ParticleTypes;
import net.minecraft.network.chat.Component;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Entity.RemovalReason;
import net.minecraft.world.entity.EntitySpawnReason;
import net.minecraft.world.entity.EntitySpawnRequest;
import net.minecraft.world.entity.EquipmentSlot;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.Pose;
import net.minecraft.world.entity.ai.attributes.Attributes;
import net.minecraft.world.entity.player.PlayerSkin;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.SwingAnimation;
import net.minecraft.world.level.GameType;
import net.minecraft.world.phys.Vec3;
import org.cloudburstmc.math.vector.Vector2f;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.protocol.bedrock.data.AttributeData;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityDataMap;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityDataTypes;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityEventType;
import org.cloudburstmc.protocol.bedrock.data.entity.EntityFlag;
import org.cloudburstmc.protocol.bedrock.data.inventory.HandSlot;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.packet.AddEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.AddPlayerPacket;
import org.cloudburstmc.protocol.bedrock.packet.AnimatePacket;
import org.cloudburstmc.protocol.bedrock.packet.EntityEventPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobArmorEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityAbsolutePacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityDeltaPacket;
import org.cloudburstmc.protocol.bedrock.packet.RemoveEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.RespawnPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityDataPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.cloudburstmc.protocol.bedrock.packet.TextPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAbilitiesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAdventureSettingsPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateAttributesPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdatePlayerGameTypePacket;
import org.jspecify.annotations.Nullable;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridges Bedrock entities (mobs, NPCs, other players) into the Java client
 * world owned by {@link WorldBridge} (reached via {@code mc.level}; this
 * class deliberately does not depend on WorldBridge fields).
 *
 * <p>All callbacks run on Netty threads: packet fields are decoded/copied
 * there into per-entity {@link TrackedState} (volatile fields, updated under
 * the state lock), then applied on the render thread via
 * {@code Minecraft.execute}. A client-tick flush additionally spawns any
 * entity whose Add packet raced ahead of level creation. Hurt feedback
 * (entity events / animate crits / HURT_TICKS metadata) is sequenced into
 * {@link TrackedState} the same way and flashed on the render thread;
 * DEATH only zeroes health so the death fall plays until the authoritative
 * RemoveEntity arrives.</p>
 *
 * <p>Java entity ids are assigned locally from a counter starting at
 * 1_000_000 (Bedrock runtime ids overflow Java {@code int} and unique ids are
 * a different space); states are keyed by Bedrock runtime id with a
 * unique-id index for {@code RemoveEntityPacket}, which carries only the
 * unique id. The local player is never tracked here (the server does not
 * send Add packets for it), so self-targeted packets naturally miss.</p>
 *
 * <p>Remote players: in 26.4 {@code EntityType.PLAYER.create(...)} returns
 * {@code null} ({@code createNothing}), so a {@link RemotePlayer} is
 * constructed directly, exactly like vanilla's
 * {@code ClientPacketListener.createEntityFromPacket}. Rendering safety was
 * verified against the 26.4 sources: {@code AbstractClientPlayer.getSkin()}
 * falls back to {@code DefaultPlayerSkin} when no {@link PlayerInfo} exists,
 * but {@code gameMode()} then returns {@code null}, so a {@code PlayerInfo}
 * is installed into the fake listener's {@code playerInfoMap} (reflection)
 * with its {@code skinLookup} pinned to {@code DefaultPlayerSkin} — this
 * avoids Mojang session-service lookups for Bedrock UUIDs
 * ({@code SkinManager.get} would otherwise synchronously probe the session
 * server) while keeping {@code gameMode()}/{@code getTeam()} non-null.
 * If installation fails, rendering still works via the default-skin
 * fallback.</p>
 */
public final class EntityBridge implements BedrockConnectionManager.Listener {
	private static final EntitySpawnRequest SPAWN_REQUEST =
		new EntitySpawnRequest(EntitySpawnReason.LOAD, true);

	private final ConcurrentHashMap<Long, TrackedState> byRuntime = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, Long> uniqueToRuntime = new ConcurrentHashMap<>();
	/** Java entity id -> Bedrock runtime id, for attack targeting (see {@link #runtimeIdOf}). */
	private static final ConcurrentHashMap<Integer, Long> runtimeByJavaId = new ConcurrentHashMap<>();
	private final AtomicInteger nextJavaId = new AtomicInteger(1_000_000);
	private final ConcurrentHashMap<String, AtomicInteger> firstFireLogs = new ConcurrentHashMap<>();
	private final AtomicBoolean warnedNoConnection = new AtomicBoolean();
	private final AtomicBoolean warnedPlayerInfo = new AtomicBoolean();

	public void register(BedrockConnectionManager manager) {
		manager.addListener(this);
		ClientTickEvents.END_CLIENT_TICK.register(this::flushPending);
	}

	/** Bedrock runtime id for a spawned tracked entity, if known. Safe from any thread. */
	public static java.util.OptionalLong runtimeIdOf(Entity entity) {
		if (entity == null) {
			return java.util.OptionalLong.empty();
		}
		Long runtimeId = runtimeByJavaId.get(entity.getId());
		return runtimeId != null ? java.util.OptionalLong.of(runtimeId) : java.util.OptionalLong.empty();
	}

	// --- state -----------------------------------------------------------------

	private static final class TrackedState {
		final long runtimeId;
		volatile long uniqueId;
		volatile @Nullable String bedrockId;
		volatile boolean isPlayer;
		volatile @Nullable UUID uuid;
		volatile @Nullable String username;
		volatile boolean dead;
		volatile boolean removed;
		/** Netty-written: incremented (under state lock) for each hurt feedback event. */
		volatile int hurtSeq;
		/** Netty-written: EntityEvent DEATH seen; cleared on Add/Respawn. Not {@link #dead} (spawn-failure). */
		volatile boolean deathPending;

		volatile boolean hasPosition;
		volatile double x;
		volatile double y;
		volatile double z;
		volatile float pitch;
		volatile float yaw;
		volatile float headYaw;
		volatile float bodyYaw;
		volatile boolean onGround;

		volatile float mx;
		volatile float my;
		volatile float mz;
		volatile boolean motionDirty;

		volatile @Nullable MetadataSnapshot metadata;
		volatile boolean metadataDirty;

		volatile @Nullable ItemStack handItem;
		volatile boolean handDirty;
		volatile @Nullable ItemStack helmetItem;
		volatile @Nullable ItemStack chestItem;
		volatile @Nullable ItemStack legsItem;
		volatile @Nullable ItemStack bootsItem;
		volatile boolean armorDirty;

		// Written on the render thread only.
		volatile @Nullable Entity entity;
		volatile @Nullable ClientLevel spawnedLevel;
		/** Render-thread only: last hurtSeq already flashed. */
		int appliedHurtSeq;
		/** Render-thread only: deathPending already applied as health 0. */
		boolean appliedDeath;

		TrackedState(long runtimeId) {
			this.runtimeId = runtimeId;
		}
	}

	/** Immutable, Netty-thread-safe copy of the metadata subset we apply. */
	private record MetadataSnapshot(
		EnumMap<EntityFlag, Boolean> flags,
		boolean namePresent,
		@Nullable String name,
		@Nullable Boolean nametagAlwaysShow,
		@Nullable Float scale,
		@Nullable Integer hurtTicks
	) {
		static final MetadataSnapshot EMPTY =
			new MetadataSnapshot(new EnumMap<>(EntityFlag.class), false, null, null, null, null);

		/**
		 * Layers {@code incoming} over {@code this}; present fields of incoming win.
		 * {@code hurtTicks} is the exception: it is a one-shot flash trigger
		 * (remaining hurt ticks on the wire), not sticky state, so a later packet
		 * without the key clears it instead of re-flashing on every metadata apply.
		 */
		MetadataSnapshot mergedWith(MetadataSnapshot incoming) {
			EnumMap<EntityFlag, Boolean> merged = new EnumMap<>(EntityFlag.class);
			merged.putAll(this.flags);
			merged.putAll(incoming.flags);
			return new MetadataSnapshot(
				merged,
				incoming.namePresent || this.namePresent,
				incoming.namePresent ? incoming.name : this.name,
				incoming.nametagAlwaysShow != null ? incoming.nametagAlwaysShow : this.nametagAlwaysShow,
				incoming.scale != null ? incoming.scale : this.scale,
				incoming.hurtTicks);
		}

		static MetadataSnapshot capture(@Nullable EntityDataMap map) {
			if (map == null) {
				return EMPTY;
			}
			try {
				EnumMap<EntityFlag, Boolean> flags = new EnumMap<>(EntityFlag.class);
				EnumMap<EntityFlag, Boolean> first = map.get(EntityDataTypes.FLAGS);
				if (first != null) {
					flags.putAll(first);
				}
				EnumMap<EntityFlag, Boolean> second = map.get(EntityDataTypes.FLAGS_2);
				if (second != null) {
					flags.putAll(second);
				}
				boolean namePresent = map.containsKey(EntityDataTypes.NAME);
				CharSequence name = namePresent ? map.get(EntityDataTypes.NAME) : null;
				Byte nametag = map.get(EntityDataTypes.NAMETAG_ALWAYS_SHOW);
				Float scale = map.get(EntityDataTypes.SCALE);
				Integer hurtTicks = map.get(EntityDataTypes.HURT_TICKS);
				return new MetadataSnapshot(flags, namePresent,
					name != null ? name.toString() : null, nametag != null ? nametag != 0 : null, scale, hurtTicks);
			} catch (RuntimeException e) {
				return EMPTY;
			}
		}
	}

	private TrackedState stateFor(long runtimeId) {
		return byRuntime.computeIfAbsent(runtimeId, TrackedState::new);
	}

	private boolean logFirst(String key) {
		return firstFireLogs.computeIfAbsent(key, k -> new AtomicInteger()).incrementAndGet() <= 3;
	}

	private void runOnRender(Runnable task) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		ClientLevel captured = mc.level;
		mc.execute(() -> {
			// Level swapped between scheduling and execution: drop the task;
			// the tick flush reconciles spawns against the current level.
			if (captured != null && mc.level != captured) {
				return;
			}
			task.run();
		});
	}

	private static UUID generatedUuid(long runtimeId) {
		return UUID.nameUUIDFromBytes(("belink-bedrock-player-" + runtimeId).getBytes(StandardCharsets.UTF_8));
	}

	private static float normalizePitch(float pitch) {
		return Math.clamp(Mth.wrapDegrees(pitch), -90.0f, 90.0f);
	}

	// --- session callbacks (Netty threads: decode, store, schedule) ------------

	@Override
	public void onStartGame(StartGamePacket packet) {
		byRuntime.clear();
		uniqueToRuntime.clear();
		runtimeByJavaId.clear();
		if (logFirst("startGame")) {
			BeLink.LOGGER.info("EntityBridge: cleared tracked entities for new StartGame");
		}
	}

	@Override
	public void onAddEntity(AddEntityPacket packet) {
		long runtimeId = packet.getRuntimeEntityId();
		TrackedState state = stateFor(runtimeId);
		MetadataSnapshot snapshot = MetadataSnapshot.capture(packet.getMetadata());
		synchronized (state) {
			state.uniqueId = packet.getUniqueEntityId();
			state.bedrockId = packet.getIdentifier();
			state.isPlayer = false;
			state.dead = false;
			state.removed = false;
			state.deathPending = false;
			Vector3f pos = packet.getPosition();
			if (pos != null) {
				state.x = pos.getX();
				state.y = pos.getY();
				state.z = pos.getZ();
				state.hasPosition = true;
			}
			Vector2f rot = packet.getRotation();
			state.pitch = rot != null ? normalizePitch(rot.getX()) : 0.0f;
			state.yaw = rot != null ? Mth.wrapDegrees(rot.getY()) : 0.0f;
			state.headYaw = Mth.wrapDegrees(packet.getHeadRotation());
			state.bodyYaw = Mth.wrapDegrees(packet.getBodyRotation());
			Vector3f motion = packet.getMotion();
			if (motion != null) {
				state.mx = motion.getX();
				state.my = motion.getY();
				state.mz = motion.getZ();
				state.motionDirty = true;
			}
			state.metadata = (state.metadata == null ? snapshot : state.metadata.mergedWith(snapshot));
			state.metadataDirty = true;
		}
		if (state.uniqueId != 0) {
			uniqueToRuntime.put(state.uniqueId, runtimeId);
		}
		if (logFirst("addEntity")) {
			BeLink.LOGGER.info("AddEntity {} runtime={} unique={} pos={} tracked={}",
				packet.getIdentifier(), runtimeId, packet.getUniqueEntityId(), packet.getPosition(), byRuntime.size());
		}
		runOnRender(() -> applyState(state, true));
	}

	@Override
	public void onAddPlayer(AddPlayerPacket packet) {
		long runtimeId = packet.getRuntimeEntityId();
		TrackedState state = stateFor(runtimeId);
		MetadataSnapshot snapshot = MetadataSnapshot.capture(packet.getMetadata());
		ItemStack hand = translateQuietly(packet.getHand());
		synchronized (state) {
			state.uniqueId = packet.getUniqueEntityId();
			state.bedrockId = "minecraft:player";
			state.isPlayer = true;
			state.dead = false;
			state.removed = false;
			state.deathPending = false;
			state.uuid = packet.getUuid() != null ? packet.getUuid() : generatedUuid(runtimeId);
			String username = packet.getUsername();
			state.username = username != null && !username.isBlank() ? username : "Player";
			Vector3f pos = packet.getPosition();
			if (pos != null) {
				state.x = pos.getX();
				state.y = pos.getY();
				state.z = pos.getZ();
				state.hasPosition = true;
			}
			Vector3f rot = packet.getRotation();
			if (rot != null) {
				state.pitch = normalizePitch(rot.getX());
				state.yaw = Mth.wrapDegrees(rot.getY());
				state.headYaw = Mth.wrapDegrees(rot.getZ());
				state.bodyYaw = state.yaw;
			}
			Vector3f motion = packet.getMotion();
			if (motion != null) {
				state.mx = motion.getX();
				state.my = motion.getY();
				state.mz = motion.getZ();
				state.motionDirty = true;
			}
			state.metadata = (state.metadata == null ? snapshot : state.metadata.mergedWith(snapshot));
			state.metadataDirty = true;
			state.handItem = hand;
			state.handDirty = true;
		}
		if (state.uniqueId != 0) {
			uniqueToRuntime.put(state.uniqueId, runtimeId);
		}
		if (logFirst("addPlayer")) {
			BeLink.LOGGER.info("AddPlayer {} runtime={} unique={} pos={} tracked={}",
				packet.getUsername(), runtimeId, packet.getUniqueEntityId(), packet.getPosition(), byRuntime.size());
		}
		runOnRender(() -> applyState(state, true));
	}

	@Override
	public void onMoveEntityAbsolute(MoveEntityAbsolutePacket packet) {
		TrackedState state = stateFor(packet.getRuntimeEntityId());
		synchronized (state) {
			Vector3f pos = packet.getPosition();
			if (pos != null) {
				state.x = pos.getX();
				state.y = pos.getY();
				state.z = pos.getZ();
				state.hasPosition = true;
			}
			Vector3f rot = packet.getRotation();
			if (rot != null) {
				state.pitch = normalizePitch(rot.getX());
				state.yaw = Mth.wrapDegrees(rot.getY());
				state.headYaw = Mth.wrapDegrees(rot.getZ());
				state.bodyYaw = state.yaw;
			}
			state.onGround = packet.isOnGround();
		}
		if (state.bedrockId == null && !state.isPlayer && logFirst("moveUnknown")) {
			BeLink.LOGGER.info("MoveEntityAbsolute for unknown runtime id {} (buffered until Add arrives)",
				packet.getRuntimeEntityId());
		}
		boolean teleport = packet.isTeleported() || packet.isForceMove();
		runOnRender(() -> applyState(state, teleport));
	}

	@Override
	public void onMoveEntityDelta(MoveEntityDeltaPacket packet) {
		TrackedState state = stateFor(packet.getRuntimeEntityId());
		var flags = packet.getFlags();
		// Cloudburst v2168+ (our codec v2259 path): getX/Y/Z and pitch/yaw/headYaw
		// are ABSOLUTE components, present only when the matching HAS_* flag is
		// set (verified in MoveEntityDeltaSerializer_v2168 bytecode). The int
		// delta fields are the legacy encoding, used here only as a fallback.
		synchronized (state) {
			boolean positioned = false;
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_X)) {
				state.x = packet.getX();
				positioned = true;
			} else if (packet.getDeltaX() != 0) {
				state.x += packet.getDeltaX() / 256.0;
				positioned = true;
			}
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_Y)) {
				state.y = packet.getY();
				positioned = true;
			} else if (packet.getDeltaY() != 0) {
				state.y += packet.getDeltaY() / 256.0;
				positioned = true;
			}
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_Z)) {
				state.z = packet.getZ();
				positioned = true;
			} else if (packet.getDeltaZ() != 0) {
				state.z += packet.getDeltaZ() / 256.0;
				positioned = true;
			}
			if (positioned) {
				state.hasPosition = true;
			}
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_PITCH)) {
				state.pitch = normalizePitch(packet.getPitch());
			}
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_YAW)) {
				state.yaw = Mth.wrapDegrees(packet.getYaw());
				state.bodyYaw = state.yaw;
			}
			if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_HEAD_YAW)) {
				state.headYaw = Mth.wrapDegrees(packet.getHeadYaw());
			}
			state.onGround = packet.isOnGround();
		}
		boolean teleport = packet.isForceMove() || packet.isForceMoveLocalEntity()
			|| (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.TELEPORTING));
		runOnRender(() -> applyState(state, teleport));
	}

	@Override
	public void onSetEntityData(SetEntityDataPacket packet) {
		TrackedState state = stateFor(packet.getRuntimeEntityId());
		MetadataSnapshot snapshot = MetadataSnapshot.capture(packet.getMetadata());
		synchronized (state) {
			// SetEntityData carries only changed keys: merge, don't replace.
			state.metadata = (state.metadata == null ? snapshot : state.metadata.mergedWith(snapshot));
			state.metadataDirty = true;
		}
		runOnRender(() -> applyState(state, false));
	}

	@Override
	public void onSetEntityMotion(SetEntityMotionPacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			return; // local player: handled by WorldBridge
		}
		Vector3f motion = packet.getMotion();
		if (motion == null) {
			return;
		}
		synchronized (state) {
			state.mx = motion.getX();
			state.my = motion.getY();
			state.mz = motion.getZ();
			state.motionDirty = true;
		}
		runOnRender(() -> applyState(state, false));
	}

	@Override
	public void onRemoveEntity(RemoveEntityPacket packet) {
		long uniqueId = packet.getUniqueEntityId();
		Long runtimeId = uniqueToRuntime.get(uniqueId);
		TrackedState state = runtimeId != null ? byRuntime.get(runtimeId) : null;
		if (state == null && uniqueId != 0) {
			for (TrackedState candidate : byRuntime.values()) {
				if (candidate.uniqueId == uniqueId) {
					state = candidate;
					break;
				}
			}
		}
		if (state == null) {
			if (logFirst("removeUnknown")) {
				BeLink.LOGGER.warn("RemoveEntity for unknown unique id {}", uniqueId);
			}
			return;
		}
		synchronized (state) {
			state.removed = true;
		}
		byRuntime.remove(state.runtimeId, state);
		if (state.uniqueId != 0) {
			uniqueToRuntime.remove(state.uniqueId, state.runtimeId);
		}
		Entity entity = state.entity;
		if (entity != null) {
			runtimeByJavaId.remove(entity.getId(), state.runtimeId);
		}
		UUID uuid = state.uuid;
		boolean isPlayer = state.isPlayer;
		if (logFirst("removeEntity")) {
			BeLink.LOGGER.info("RemoveEntity unique={} runtime={} tracked={}", uniqueId, state.runtimeId, byRuntime.size());
		}
		runOnRender(() -> {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null) {
				return;
			}
			if (entity != null && mc.level != null && entity.level() == mc.level) {
				mc.level.removeEntity(entity.getId(), RemovalReason.DISCARDED);
			}
			if (isPlayer && uuid != null) {
				removePlayerInfo(mc.getConnection(), uuid);
			}
		});
	}

	@Override
	public void onAnimate(AnimatePacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			return;
		}
		AnimatePacket.Action action = packet.getAction();
		if (action == AnimatePacket.Action.SWING_ARM) {
			InteractionHand hand = packet.getHand() == HandSlot.OFFHAND
				? InteractionHand.OFF_HAND
				: InteractionHand.MAIN_HAND;
			runOnRender(() -> {
				Entity entity = state.entity;
				if (entity instanceof LivingEntity living) {
					living.swing(hand, SwingAnimation.DEFAULT, false);
				}
			});
		} else if (action == AnimatePacket.Action.CRITICAL_HIT
			|| action == AnimatePacket.Action.MAGIC_CRITICAL_HIT) {
			// NOTE: this codec's AnimatePacket.Action has no HURT value, and
			// CRITICAL_HIT is the ATTACKER's animation in Bedrock (Geyser
			// preserves the entity id Java<->Bedrock for crit animates):
			// spawn crit particles at the packet entity, but do NOT red-flash
			// it — the victim's hurt arrives via EntityEventPacket HURT and
			// HURT_TICKS metadata. (If a server turns out to target the
			// victim here, the particles still land on the victim; only a
			// hurtTime set would need adding.)
			runOnRender(() -> spawnCritParticles(state));
		} else if (logFirst("animateOther")) {
			BeLink.LOGGER.info("Ignoring Animate action {} for runtime {}", packet.getAction(), packet.getRuntimeEntityId());
		}
	}

	/**
	 * Hurt/death feedback from {@code EntityEventPacket} (Netty thread:
	 * sequenced into {@link TrackedState}, applied on the render thread).
	 *
	 * <p><b>Not yet wired:</b> {@code BedrockConnectionManager} currently has
	 * no {@code Listener.onEntityEvent} default method and no
	 * {@code SessionHandler.handle(EntityEventPacket)} dispatch, so this
	 * method is deliberately declared without {@code @Override} (adding it
	 * now would not compile) and will become the override as soon as the
	 * manager dispatch is added. Until then, hurt visuals still work via
	 * the HURT_TICKS metadata path in {@link #applyMetadata}.</p>
	 */
	public void onEntityEvent(EntityEventPacket packet) {
		if (packet == null) {
			return;
		}
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			return; // local player is never tracked; self hurt/health is owned elsewhere
		}
		EntityEventType type = packet.getType();
		if (type == EntityEventType.HURT || type == EntityEventType.HURT_WITHOUT_RECEIVING_DAMAGE) {
			synchronized (state) {
				state.hurtSeq++;
			}
			runOnRender(() -> applyPendingDamageVisuals(state));
		} else if (type == EntityEventType.DEATH) {
			synchronized (state) {
				state.deathPending = true;
				state.hurtSeq++;
			}
			if (logFirst("entityDeath")) {
				BeLink.LOGGER.info("EntityEvent DEATH for runtime {} (health zeroed; removal waits for RemoveEntity)",
					packet.getRuntimeEntityId());
			}
			runOnRender(() -> applyPendingDamageVisuals(state));
		} else if (logFirst("entityEventOther")) {
			BeLink.LOGGER.info("Ignoring EntityEvent {} for runtime {}", type, packet.getRuntimeEntityId());
		}
	}

	/** Crit particles around the tracked entity. Render thread only. */
	private void spawnCritParticles(TrackedState state) {
		Entity entity = state.entity;
		if (entity == null || entity.isRemoved() || entity.level() == null) {
			return;
		}
		try {
			for (int i = 0; i < 15; i++) {
				entity.level().addParticle(ParticleTypes.CRIT,
					entity.getRandomX(1.0), entity.getRandomY(), entity.getRandomZ(1.0),
					(Math.random() - 0.5) * 0.2, -Math.random() * 0.1 + 0.1, (Math.random() - 0.5) * 0.2);
			}
		} catch (RuntimeException e) {
			if (logFirst("critParticlesFail")) {
				BeLink.LOGGER.debug("Could not spawn crit particles: {}", e.getMessage());
			}
		}
	}

	/**
	 * Applies sequenced hurt/death visuals to the spawned entity. Render
	 * thread only; called from {@link #applyState}, the client-tick flush
	 * and explicitly scheduled from the hurt callbacks. LivingEntities only:
	 * vanilla's red flash is {@code hurtTime}/{@code hurtDuration} (both
	 * public, set to 10 by {@code LivingEntity.animateHurt}) and the death
	 * fall is driven by health 0 advancing {@code deathTime} on the client.
	 * {@code lastHurtByMobTimestamp} is private with no setter in 26.4 and is
	 * intentionally left alone.
	 */
	private void applyPendingDamageVisuals(TrackedState state) {
		Entity entity = state.entity;
		if (entity == null) {
			return; // not spawned yet; applyState re-checks after spawning
		}
		if (!(entity instanceof LivingEntity living)) {
			state.appliedHurtSeq = state.hurtSeq;
			return;
		}
		if (state.hurtSeq != state.appliedHurtSeq) {
			applyHurtFlash(living);
			state.appliedHurtSeq = state.hurtSeq;
		}
		if (state.deathPending && !state.appliedDeath) {
			try {
				// Death fall only; do not remove — RemoveEntityPacket is authoritative.
				living.setHealth(0.0f);
			} catch (RuntimeException e) {
				if (logFirst("deathApplyFail")) {
					BeLink.LOGGER.warn("Could not apply death to tracked entity: {}", e.getMessage());
				}
			}
			state.appliedDeath = true;
		} else if (!state.deathPending && state.appliedDeath) {
			// Revived/respawned (deathPending cleared on Add/Respawn/attributes):
			// stop the fall. Health is only restored when nothing else did.
			try {
				living.deathTime = 0;
				if (living.getHealth() <= 0.0f) {
					living.setHealth(living.getMaxHealth());
				}
			} catch (RuntimeException e) {
				if (logFirst("reviveApplyFail")) {
					BeLink.LOGGER.debug("Could not revive tracked entity health: {}", e.getMessage());
				}
			}
			state.appliedDeath = false;
		}
	}

	private static void applyHurtFlash(LivingEntity living) {
		living.hurtDuration = 10;
		living.hurtTime = living.hurtDuration;
	}

	@Override
	public void onMobEquipment(MobEquipmentPacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			return; // self: WorldBridge owns the local inventory/hand slot
		}
		ItemStack stack = translateQuietly(packet.getItem());
		synchronized (state) {
			state.handItem = stack;
			state.handDirty = true;
		}
		runOnRender(() -> applyState(state, false));
	}

	@Override
	public void onMobArmorEquipment(MobArmorEquipmentPacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			return;
		}
		ItemStack helmet = translateQuietly(packet.getHelmet());
		ItemStack chest = translateQuietly(packet.getChestplate());
		ItemStack legs = translateQuietly(packet.getLeggings());
		ItemStack boots = translateQuietly(packet.getBoots());
		synchronized (state) {
			state.helmetItem = helmet;
			state.chestItem = chest;
			state.legsItem = legs;
			state.bootsItem = boots;
			state.armorDirty = true;
		}
		runOnRender(() -> applyState(state, false));
	}

	@Override
	public void onUpdateAttributes(UpdateAttributesPacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null || packet.getAttributes() == null) {
			return;
		}
		float health = Float.NaN;
		for (AttributeData attribute : packet.getAttributes()) {
			if (attribute == null || attribute.getName() == null) {
				continue;
			}
			String name = attribute.getName().toLowerCase(Locale.ROOT);
			if (name.equals("health") || name.endsWith(":health")) {
				health = attribute.getValue();
			}
		}
		if (Float.isNaN(health)) {
			return;
		}
		float value = health;
		if (logFirst("attributes")) {
			BeLink.LOGGER.info("UpdateAttributes health={} for runtime {}", value, packet.getRuntimeEntityId());
		}
		synchronized (state) {
			// Keep death visuals in sync when health arrives without an
			// EntityEvent DEATH (and vice versa): health>0 revives, 0 kills.
			state.deathPending = value <= 0.0f;
		}
		runOnRender(() -> {
			Entity entity = state.entity;
			if (entity instanceof LivingEntity living) {
				try {
					living.setHealth(Math.clamp(value, 0.0f, living.getMaxHealth()));
				} catch (RuntimeException e) {
					if (logFirst("healthApplyFail")) {
						BeLink.LOGGER.warn("Could not apply health to tracked entity: {}", e.getMessage());
					}
				}
			}
		});
	}

	@Override
	public void onUpdatePlayerGameType(UpdatePlayerGameTypePacket packet) {
		TrackedState state = byRuntime.get(packet.getEntityId());
		if (state == null) {
			Long runtimeId = uniqueToRuntime.get(packet.getEntityId());
			if (runtimeId != null) {
				state = byRuntime.get(runtimeId);
			}
		}
		if (state == null || !state.isPlayer || packet.getGameType() == null) {
			return;
		}
		GameType javaType = switch (packet.getGameType()) {
			case CREATIVE, CREATIVE_VIEWER -> GameType.CREATIVE;
			case ADVENTURE -> GameType.ADVENTURE;
			case SPECTATOR -> GameType.SPECTATOR;
			default -> GameType.SURVIVAL;
		};
		UUID uuid = state.uuid;
		if (uuid == null) {
			return;
		}
		if (logFirst("playerGameType")) {
			BeLink.LOGGER.info("UpdatePlayerGameType {} -> {} for runtime {}", packet.getGameType(), javaType, packet.getEntityId());
		}
		runOnRender(() -> setPlayerInfoGameMode(uuid, javaType));
	}

	@Override
	public void onRespawn(RespawnPacket packet) {
		TrackedState state = byRuntime.get(packet.getRuntimeEntityId());
		if (state == null) {
			if (logFirst("respawnUntracked")) {
				BeLink.LOGGER.info("RespawnPacket state={} runtime={} (untracked; likely local player, handled elsewhere)",
					packet.getState(), packet.getRuntimeEntityId());
			}
			return;
		}
		Vector3f pos = packet.getPosition();
		synchronized (state) {
			// A respawn revives the entity: clear any pending death so
			// applyState restores health/deathTime via applyPendingDamageVisuals.
			state.deathPending = false;
			if (pos != null) {
				state.x = pos.getX();
				state.y = pos.getY();
				state.z = pos.getZ();
				state.hasPosition = true;
			}
		}
		runOnRender(() -> applyState(state, true));
	}

	@Override
	public void onText(TextPacket packet) {
		TextPacket.Type type = packet.getType();
		String source = packet.getSourceName();
		String message = packet.getMessage();
		List<String> params = packet.getParameters() == null ? List.of() : List.copyOf(packet.getParameters());
		boolean needsTranslation = packet.isNeedsTranslation();
		if (logFirst("text")) {
			BeLink.LOGGER.info("TextPacket type={} source={} message={}", type, source,
				message == null ? null : message.length() > 120 ? message.substring(0, 120) + "..." : message);
		}
		runOnRender(() -> applyText(type, source, message, params, needsTranslation));
	}

	@Override
	public void onUpdateBlock(UpdateBlockPacket packet) {
		// Block application stays with WorldBridge (it owns the block palette
		// this bridge must not depend on); this callback only observes.
		if (logFirst("updateBlock")) {
			BeLink.LOGGER.info("UpdateBlock at {} definition={} (not applied by EntityBridge)",
				packet.getBlockPosition(),
				packet.getDefinition() == null ? null : packet.getDefinition().getClass().getSimpleName());
		}
	}

	@Override
	public void onUpdateAbilities(UpdateAbilitiesPacket packet) {
		// Ability layers matter mainly for the local player; for tracked
		// players at most the flying flag would be cosmetic (FOV). Skipped.
		if (logFirst("updateAbilities")) {
			BeLink.LOGGER.info("UpdateAbilities unique={} permission={} (not applied by EntityBridge)",
				packet.getUniqueEntityId(), packet.getPlayerPermission());
		}
	}

	@Override
	public void onUpdateAdventureSettings(UpdateAdventureSettingsPacket packet) {
		// Self-only packet (no entity id); left to the local-player owner.
		if (logFirst("updateAdventureSettings")) {
			BeLink.LOGGER.info("UpdateAdventureSettings noPvM={} immutable={} showNameTags={} (not applied by EntityBridge)",
				packet.isNoPvM(), packet.isImmutableWorld(), packet.isShowNameTags());
		}
	}

	@Override
	public void onDisconnect(String reason) {
		List<TrackedState> old = new ArrayList<>(byRuntime.values());
		byRuntime.clear();
		uniqueToRuntime.clear();
		runtimeByJavaId.clear();
		Minecraft mc = Minecraft.getInstance();
		ClientPacketListener connection = mc != null ? mc.getConnection() : null;
		List<UUID> playerUuids = new ArrayList<>();
		for (TrackedState state : old) {
			if (state.isPlayer && state.uuid != null) {
				playerUuids.add(state.uuid);
			}
		}
		if (logFirst("disconnect")) {
			BeLink.LOGGER.info("EntityBridge: cleared {} tracked entities on disconnect ({})", old.size(), reason);
		}
		if (connection != null && !playerUuids.isEmpty()) {
			runOnRender(() -> {
				for (UUID uuid : playerUuids) {
					removePlayerInfo(connection, uuid);
				}
			});
		}
	}

	// --- render-thread application ----------------------------------------------

	private void flushPending(Minecraft client) {
		ClientLevel level = client.level;
		if (level == null) {
			return;
		}
		for (TrackedState state : byRuntime.values()) {
			if (state.removed || state.dead) {
				continue;
			}
			Entity entity = state.entity;
			if (entity == null) {
				applyState(state, true);
			} else if (entity.isRemoved()) {
				runtimeByJavaId.remove(entity.getId(), state.runtimeId);
				state.entity = null;
				state.dead = true;
			} else if (entity.level() != level) {
				if (state.spawnedLevel != null && state.spawnedLevel != level) {
					forgetState(state);
				} else {
					runtimeByJavaId.remove(entity.getId(), state.runtimeId);
					state.entity = null;
				}
			} else {
				// Backstop for hurt/death events that arrived without a
				// movement/metadata packet to piggyback on.
				applyPendingDamageVisuals(state);
			}
		}
	}

	private void forgetState(TrackedState state) {
		byRuntime.remove(state.runtimeId, state);
		if (state.uniqueId != 0) {
			uniqueToRuntime.remove(state.uniqueId, state.runtimeId);
		}
		Entity entity = state.entity;
		if (entity != null) {
			runtimeByJavaId.remove(entity.getId(), state.runtimeId);
		}
		state.entity = null;
	}

	/** Spawns (if needed) and moves/applies the latest tracked state. Render thread only. */
	private void applyState(TrackedState state, boolean teleport) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		ClientLevel level = mc.level;
		if (level == null || state.removed || state.dead) {
			return;
		}
		Entity entity = state.entity;
		if (entity != null && (entity.level() != level || entity.isRemoved())) {
			if (state.spawnedLevel != null && state.spawnedLevel != level) {
				forgetState(state);
				return;
			}
			runtimeByJavaId.remove(entity.getId(), state.runtimeId);
			state.entity = null;
			entity = null;
		}
		boolean spawned = false;
		if (entity == null) {
			entity = spawnInto(state, level);
			if (entity == null) {
				return;
			}
			spawned = true;
		}
		if (state.hasPosition) {
			if (spawned || teleport) {
				entity.snapTo(state.x, state.y, state.z, state.yaw, state.pitch);
			} else {
				entity.moveOrInterpolateTo(new Vec3(state.x, state.y, state.z), state.yaw, state.pitch);
			}
		}
		if (entity instanceof LivingEntity living) {
			living.yHeadRot = state.headYaw;
			living.yBodyRot = state.bodyYaw != 0.0f ? state.bodyYaw : state.yaw;
		}
		entity.setOnGround(state.onGround);
		if (state.motionDirty) {
			float mx = state.mx;
			float my = state.my;
			float mz = state.mz;
			entity.setDeltaMovement(mx, my, mz);
			if (state.mx == mx && state.my == my && state.mz == mz) {
				state.motionDirty = false;
			}
		}
		MetadataSnapshot snapshot = state.metadata;
		if (state.metadataDirty && snapshot != null) {
			applyMetadata(entity, snapshot);
			if (state.metadata == snapshot) {
				state.metadataDirty = false;
			}
		}
		applyPendingDamageVisuals(state);
		if (entity instanceof LivingEntity living) {
			if (state.handDirty) {
				ItemStack hand = state.handItem;
				living.setItemInHand(InteractionHand.MAIN_HAND, hand == null ? ItemStack.EMPTY : hand);
				if (state.handItem == hand) {
					state.handDirty = false;
				}
			}
			if (state.armorDirty) {
				living.setItemSlot(EquipmentSlot.HEAD, emptyIfNull(state.helmetItem));
				living.setItemSlot(EquipmentSlot.CHEST, emptyIfNull(state.chestItem));
				living.setItemSlot(EquipmentSlot.LEGS, emptyIfNull(state.legsItem));
				living.setItemSlot(EquipmentSlot.FEET, emptyIfNull(state.bootsItem));
				state.armorDirty = false;
			}
		}
	}

	private static ItemStack emptyIfNull(@Nullable ItemStack stack) {
		return stack == null ? ItemStack.EMPTY : stack;
	}

	private int nextJavaId(ClientLevel level) {
		Minecraft mc = Minecraft.getInstance();
		int localId = mc != null && mc.player != null ? mc.player.getId() : -1;
		int id = nextJavaId.getAndIncrement();
		while (id < 0 || id == localId || level.getEntity(id) != null) {
			id = nextJavaId.getAndIncrement();
			if (id < 0) {
				nextJavaId.set(1_000_000);
				id = nextJavaId.getAndIncrement();
			}
		}
		return id;
	}

	private @Nullable Entity spawnInto(TrackedState state, ClientLevel level) {
		try {
			return spawnInto0(state, level);
		} catch (RuntimeException e) {
			state.dead = true;
			if (logFirst("spawnFail")) {
				BeLink.LOGGER.warn("Could not spawn tracked entity {} (runtime {}): {}",
					state.bedrockId, state.runtimeId, e.toString());
			}
			return null;
		}
	}

	private @Nullable Entity spawnInto0(TrackedState state, ClientLevel level) {
		Entity entity;
		if (state.isPlayer) {
			entity = createRemotePlayer(state, level);
		} else {
			if (state.bedrockId == null) {
				return null; // placeholder from an early move/metadata; Add not seen yet
			}
			var type = EntityTranslator.resolve(state.bedrockId);
			if (type == null) {
				state.dead = true;
				return null;
			}
			if (type == net.minecraft.world.entity.EntityTypes.PLAYER) {
				// AddEntity carrying a player identifier: no uuid/username on
				// the wire, so fall back to a generated profile (name from
				// metadata when present).
				state.isPlayer = true;
				entity = createRemotePlayer(state, level);
			} else {
				entity = type.create(level, SPAWN_REQUEST);
				if (entity == null) {
					state.dead = true;
					if (logFirst("createNull")) {
						BeLink.LOGGER.warn("EntityType.create returned null for Bedrock entity {} (runtime {})",
							state.bedrockId, state.runtimeId);
					}
					return null;
				}
			}
		}
		entity.setId(nextJavaId(level));
		level.addEntity(entity);
		state.entity = entity;
		state.spawnedLevel = level;
		runtimeByJavaId.put(entity.getId(), state.runtimeId);
		return entity;
	}

	private Entity createRemotePlayer(TrackedState state, ClientLevel level) {
		UUID uuid = state.uuid != null ? state.uuid : generatedUuid(state.runtimeId);
		state.uuid = uuid;
		String name = state.username;
		if ((name == null || name.isBlank()) && state.metadata != null
			&& state.metadata.namePresent() && state.metadata.name() != null && !state.metadata.name().isBlank()) {
			name = state.metadata.name();
			state.username = name;
		}
		if (name == null || name.isBlank()) {
			name = "Player";
		}
		GameProfile profile;
		try {
			profile = new GameProfile(uuid, name);
		} catch (RuntimeException e) {
			// Newer authlib may validate profile names; fall back to a safe one.
			profile = new GameProfile(uuid, name.length() > 16 ? name.substring(0, 16) : "Player");
		}
		// Install PlayerInfo BEFORE the entity enters the level so the first
		// render-side getPlayerInfo() call resolves (and caches) ours.
		installPlayerInfo(profile);
		return new RemotePlayer(level, profile);
	}

	private void applyMetadata(Entity entity, MetadataSnapshot snapshot) {
		for (Map.Entry<EntityFlag, Boolean> entry : snapshot.flags().entrySet()) {
			boolean value = Boolean.TRUE.equals(entry.getValue());
			switch (entry.getKey()) {
				case ON_FIRE -> entity.setSharedFlagOnFire(value);
				case SNEAKING -> entity.setShiftKeyDown(value);
				case SPRINTING -> entity.setSprinting(value);
				case INVISIBLE -> entity.setInvisible(value);
				case SWIMMING -> entity.setSwimming(value);
				case SLEEPING -> {
					try {
						if (value) {
							entity.setPose(Pose.SLEEPING);
						} else if (entity.getPose() == Pose.SLEEPING) {
							entity.setPose(Pose.STANDING);
						}
					} catch (RuntimeException ignored) {
					}
				}
				case CAN_SHOW_NAME, ALWAYS_SHOW_NAME -> entity.setCustomNameVisible(value);
				// GLIDING has no public setter in 26.4 (setSharedFlag is
				// protected); BABY needs ageable conversion. Both skipped.
				default -> {
				}
			}
		}
		if (snapshot.namePresent()) {
			String name = snapshot.name();
			entity.setCustomName(name == null || name.isEmpty() ? null : Component.literal(name));
		}
		if (Boolean.TRUE.equals(snapshot.nametagAlwaysShow())) {
			entity.setCustomNameVisible(true);
		}
		// One-shot hurt trigger (see MetadataSnapshot.mergedWith): any positive
		// remaining-ticks value replays the full 10-tick flash. LivingEntities
		// only (boats/minecarts also carry this key but have no hurtTime).
		Integer hurtTicks = snapshot.hurtTicks();
		if (hurtTicks != null && hurtTicks > 0 && entity instanceof LivingEntity living) {
			applyHurtFlash(living);
		}
		Float scale = snapshot.scale();
		if (scale != null && scale > 0.0f && entity instanceof LivingEntity living) {
			try {
				var instance = living.getAttribute(Attributes.SCALE);
				if (instance != null) {
					instance.setBaseValue(scale.doubleValue());
				}
			} catch (RuntimeException e) {
				if (logFirst("scaleFail")) {
					BeLink.LOGGER.debug("Could not apply SCALE metadata: {}", e.getMessage());
				}
			}
		}
	}

	// --- PlayerInfo plumbing (render thread only; playerInfoMap is a plain HashMap) ---

	private void installPlayerInfo(GameProfile profile) {
		try {
			Minecraft mc = Minecraft.getInstance();
			ClientPacketListener connection = mc != null ? mc.getConnection() : null;
			if (connection == null) {
				if (warnedNoConnection.compareAndSet(false, true)) {
					BeLink.LOGGER.warn("No client connection available for PlayerInfo; remote player will use default skin fallback");
				}
				return;
			}
			@SuppressWarnings("unchecked")
			Map<UUID, PlayerInfo> map = (Map<UUID, PlayerInfo>) playerInfoMapField().get(connection);
			if (map.containsKey(profile.id())) {
				return;
			}
			PlayerInfo info = new PlayerInfo(profile, false);
			try {
				// Pin the skin lookup: the default supplier would probe the
				// Mojang session service for a Bedrock UUID.
				java.lang.reflect.Field skinLookup = PlayerInfo.class.getDeclaredField("skinLookup");
				skinLookup.setAccessible(true);
				skinLookup.set(info, (java.util.function.Supplier<PlayerSkin>) () -> DefaultPlayerSkin.get(profile));
			} catch (ReflectiveOperationException | RuntimeException e) {
				if (warnedPlayerInfo.compareAndSet(false, true)) {
					BeLink.LOGGER.debug("Could not pin PlayerInfo skin lookup (default lookup will be used): {}", e.getMessage());
				}
			}
			map.put(profile.id(), info);
		} catch (ReflectiveOperationException | RuntimeException e) {
			if (warnedPlayerInfo.compareAndSet(false, true)) {
				BeLink.LOGGER.warn("Could not install PlayerInfo for remote player {}: {}", profile.name(), e.getMessage());
			}
		}
	}

	private void removePlayerInfo(@Nullable ClientPacketListener connection, UUID uuid) {
		if (connection == null) {
			return;
		}
		try {
			@SuppressWarnings("unchecked")
			Map<UUID, PlayerInfo> map = (Map<UUID, PlayerInfo>) playerInfoMapField().get(connection);
			map.remove(uuid);
		} catch (ReflectiveOperationException | RuntimeException e) {
			if (warnedPlayerInfo.compareAndSet(false, true)) {
				BeLink.LOGGER.debug("Could not remove PlayerInfo {}: {}", uuid, e.getMessage());
			}
		}
	}

	private void setPlayerInfoGameMode(UUID uuid, GameType gameType) {
		try {
			Minecraft mc = Minecraft.getInstance();
			ClientPacketListener connection = mc != null ? mc.getConnection() : null;
			if (connection == null) {
				return;
			}
			@SuppressWarnings("unchecked")
			Map<UUID, PlayerInfo> map = (Map<UUID, PlayerInfo>) playerInfoMapField().get(connection);
			PlayerInfo info = map.get(uuid);
			if (info == null) {
				return;
			}
			var method = PlayerInfo.class.getDeclaredMethod("setGameMode", GameType.class);
			method.setAccessible(true);
			method.invoke(info, gameType);
		} catch (ReflectiveOperationException | RuntimeException e) {
			if (warnedPlayerInfo.compareAndSet(false, true)) {
				BeLink.LOGGER.debug("Could not set PlayerInfo game mode for {}: {}", uuid, e.getMessage());
			}
		}
	}

	private static java.lang.reflect.Field playerInfoMapField() throws NoSuchFieldException {
		java.lang.reflect.Field field = ClientPacketListener.class.getDeclaredField("playerInfoMap");
		field.setAccessible(true);
		return field;
	}

	// --- text -------------------------------------------------------------------

	private void applyText(TextPacket.@Nullable Type type, @Nullable String source, @Nullable String message,
		List<String> params, boolean needsTranslation) {
		try {
			Minecraft mc = Minecraft.getInstance();
			if (mc == null || mc.gui == null || mc.gui.hud == null) {
				return;
			}
			String raw = message == null ? "" : message;
			Component component;
			boolean overlay = type == TextPacket.Type.POPUP || type == TextPacket.Type.JUKEBOX_POPUP
				|| type == TextPacket.Type.TIP;
			// Regular chat is owned by PlayerStateBridge; this bridge only
			// surfaces overlay popups/tips so messages never display twice.
			if (!overlay) {
				return;
			}
			if (type == TextPacket.Type.TRANSLATION || needsTranslation) {
				try {
					component = Component.translatable(raw, params.toArray());
				} catch (RuntimeException e) {
					component = Component.literal(substitute(raw, params));
				}
			} else {
				String substituted = substitute(raw, params);
				component = switch (type == null ? TextPacket.Type.RAW : type) {
					case CHAT, WHISPER -> source != null && !source.isBlank()
						? Component.literal("<" + source + "> " + substituted)
						: Component.literal(substituted);
					default -> Component.literal(substituted);
				};
			}
			if (overlay) {
				mc.gui.hud.setOverlayMessage(component, false);
			} else {
				mc.gui.hud.getChat().addClientSystemMessage(component);
			}
		} catch (RuntimeException e) {
			if (logFirst("textApplyFail")) {
				BeLink.LOGGER.warn("Could not display Bedrock text packet: {}", e.getMessage());
			}
		}
	}

	private static String substitute(String message, List<String> params) {
		if (params.isEmpty() || !message.contains("%")) {
			return message;
		}
		try {
			String result = message;
			for (int i = 0; i < params.size(); i++) {
				result = result.replace("%" + (i + 1) + "$s", params.get(i));
			}
			int index = 0;
			while (index < params.size()) {
				int at = result.indexOf("%s");
				if (at < 0) {
					break;
				}
				result = result.substring(0, at) + params.get(index++) + result.substring(at + 2);
			}
			return result;
		} catch (RuntimeException e) {
			return message;
		}
	}

	private ItemStack translateQuietly(@Nullable ItemData data) {
		try {
			return ItemTranslator.translate(data);
		} catch (RuntimeException e) {
			return ItemStack.EMPTY;
		}
	}
}
