package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Entity.RemovalReason;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.packet.AddItemEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityAbsolutePacket;
import org.cloudburstmc.protocol.bedrock.packet.MoveEntityDeltaPacket;
import org.cloudburstmc.protocol.bedrock.packet.RemoveEntityPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.jspecify.annotations.Nullable;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Bridges Bedrock dropped items ({@code AddItemEntityPacket}) into the Java
 * client world as vanilla {@link ItemEntity}s, so server-spawned drops
 * (block-break loot, death loot, other players' Q-drops) are visible and
 * have normal item rendering (spin/bob from age) instead of being invisible.
 *
 * <p><b>Wiring (main agent):</b> {@code BedrockConnectionManager.Listener}
 * currently has no {@code onAddItemEntity} dispatch; add the default method
 * and the {@code SessionHandler.handle(AddItemEntityPacket)} handler (exact
 * lines in the accompanying report), then register this bridge like
 * {@code EntityBridge} ({@code new DroppedItemBridge().register(manager)}).
 * The {@link #onAddItemEntity(AddItemEntityPacket)} method below therefore
 * deliberately has no {@code @Override} yet — when the interface method
 * lands it overrides it by signature alone. The other five callbacks
 * ({@code onMoveEntityAbsolute}/{@code onMoveEntityDelta}/
 * {@code onRemoveEntity}/{@code onSetEntityMotion}/{@code onDisconnect},
 * plus {@code onStartGame}) already exist on the listener.</p>
 *
 * <p><b>Threading:</b> callbacks run on Netty threads; packet fields are
 * copied into a {@link TrackedItem} (volatile fields, updated under the
 * per-item lock) and the stack is translated there via
 * {@link ItemTranslator#translate(ItemData)} (read-only registries), then
 * spawn/move/remove is applied on the render thread via
 * {@code Minecraft.execute} with a level-identity check (captured
 * {@code mc.level} must still be current, else the task is dropped and the
 * client-tick flush reconciles). This mirrors {@code EntityBridge}.</p>
 *
 * <p><b>Filtering:</b> move/motion/remove callbacks use {@code get} (never
 * {@code computeIfAbsent}) against this bridge's own maps, so packets for
 * mobs/players (owned by {@code EntityBridge}) and for the local player are
 * ignored here. Only {@code AddItemEntityPacket} creates tracked state.</p>
 *
 * <p><b>Packet fields (verified against the cached codec jar):</b>
 * {@code uniqueEntityId}, {@code runtimeEntityId}, {@code itemInHand}
 * ({@code getItemInHand()} — there is no {@code getItem()} on this packet),
 * {@code position}, {@code motion}, {@code metadata} and {@code fromFishing}.
 * There is <i>no</i> pickup-delay or age field on the packet or in
 * {@code EntityDataTypes} (the closest, {@code DATA_LIFETIME_TICKS}, is an
 * entity-lifetime key, not a pickup delay); item damage arrives inside
 * {@code ItemData} and is applied by {@link ItemTranslator}. Fresh spawns
 * therefore get vanilla's {@link ItemEntity#setDefaultPickUpDelay()}; an
 * adopted local drop keeps its existing pickup delay. {@code metadata} and
 * {@code fromFishing} are inspected and ignored (flags/fishing origin have
 * no client-side use for a rendered drop).</p>
 *
 * <p><b>Ids:</b> fresh entities get locally allocated Java ids from a
 * counter starting at {@code 3_000_000}, disjoint from {@code EntityBridge}'s
 * {@code 1_000_000} range and from vanilla ids, skipping any id already
 * present in the level ({@code level.getEntity(id)}), the local player's id,
 * and wrapping back to {@code 3_000_000} on overflow.</p>
 */
public final class DroppedItemBridge implements BedrockConnectionManager.Listener {
	/** First locally allocated Java entity id (EntityBridge uses 1_000_000). */
	private static final int FIRST_JAVA_ID = 3_000_000;
	/** Local-drop dedupe window: a vanilla local drop echoing a server Add is only this old. */
	private static final int ADOPT_MAX_AGE_TICKS = 200;
	/** Local-drop dedupe search radius around the packet spawn position. */
	private static final double ADOPT_RADIUS = 1.0;

	private final ConcurrentHashMap<Long, TrackedItem> byRuntime = new ConcurrentHashMap<>();
	private final ConcurrentHashMap<Long, Long> uniqueToRuntime = new ConcurrentHashMap<>();
	/** Java entity id -> Bedrock runtime id, for dedupe exclusion and cleanup. */
	private final ConcurrentHashMap<Integer, Long> javaIdToRuntime = new ConcurrentHashMap<>();
	private final AtomicInteger nextJavaId = new AtomicInteger(FIRST_JAVA_ID);
	private final Set<String> warned = ConcurrentHashMap.newKeySet();
	private final AtomicBoolean loggedFirstSpawn = new AtomicBoolean();

	public void register(BedrockConnectionManager manager) {
		manager.addListener(this);
		ClientTickEvents.END_CLIENT_TICK.register(this::flushPending);
	}

	// --- state -----------------------------------------------------------------

	private static final class TrackedItem {
		final long runtimeId;
		volatile long uniqueId;
		volatile boolean removed;
		volatile boolean dead;

		volatile boolean hasPosition;
		volatile double x;
		volatile double y;
		volatile double z;
		volatile float yaw;
		volatile float pitch;
		volatile boolean onGround;

		volatile float mx;
		volatile float my;
		volatile float mz;
		volatile boolean hasMotion;
		volatile boolean motionDirty;

		volatile @Nullable ItemStack stack;
		volatile boolean stackDirty;

		// Written on the render thread only.
		volatile @Nullable ItemEntity entity;
		volatile @Nullable ClientLevel spawnedLevel;

		TrackedItem(long runtimeId) {
			this.runtimeId = runtimeId;
		}
	}

	private void warnOnce(String key, String message, Object... args) {
		if (warned.add(key)) {
			BeLink.LOGGER.warn("DroppedItemBridge: " + message, args);
		}
	}

	private static float normalizePitch(float pitch) {
		return Math.clamp(Mth.wrapDegrees(pitch), -90.0f, 90.0f);
	}

	private static ItemStack translateQuietly(@Nullable ItemData data) {
		try {
			return ItemTranslator.translate(data);
		} catch (RuntimeException e) {
			return ItemStack.EMPTY;
		}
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
			try {
				task.run();
			} catch (RuntimeException e) {
				warnOnce("run-fail", "render-thread apply failed: {}", e.getMessage());
			}
		});
	}

	// --- session callbacks (Netty threads: decode, store, schedule) ------------
	// No @Override on onAddItemEntity yet: Listener has no such method until the
	// main agent adds it (see class javadoc). Signature must match exactly.

	public void onAddItemEntity(AddItemEntityPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			long runtimeId = packet.getRuntimeEntityId();
			long uniqueId = packet.getUniqueEntityId();
			ItemStack stack = translateQuietly(packet.getItemInHand());
			if (stack == null || stack.isEmpty()) {
				warnOnce("add-empty-stack",
					"Skipping AddItemEntity with empty/untranslatable stack runtime={} unique={}",
					runtimeId, uniqueId);
				return;
			}
			Vector3f pos = packet.getPosition();
			Vector3f motion = packet.getMotion();
			// packet.getMetadata() / packet.isFromFishing(): no pickup-delay,
			// age or lifetime field exists there for item entities; ignored.
			TrackedItem state = byRuntime.computeIfAbsent(runtimeId, TrackedItem::new);
			synchronized (state) {
				state.uniqueId = uniqueId;
				state.removed = false;
				state.dead = false;
				if (pos != null) {
					state.x = pos.getX();
					state.y = pos.getY();
					state.z = pos.getZ();
					state.hasPosition = true;
				}
				if (motion != null) {
					state.mx = motion.getX();
					state.my = motion.getY();
					state.mz = motion.getZ();
					state.hasMotion = true;
					state.motionDirty = true;
				}
				state.stack = stack;
				state.stackDirty = true;
			}
			if (uniqueId != 0) {
				uniqueToRuntime.put(uniqueId, runtimeId);
			}
			runOnRender(() -> applyState(state, true));
		} catch (RuntimeException e) {
			warnOnce("add-fail", "onAddItemEntity failed: {}", e.getMessage());
		}
	}

	@Override
	public void onMoveEntityAbsolute(MoveEntityAbsolutePacket packet) {
		try {
			if (packet == null) {
				return;
			}
			TrackedItem state = byRuntime.get(packet.getRuntimeEntityId());
			if (state == null) {
				return; // not a tracked dropped item (EntityBridge / local player)
			}
			synchronized (state) {
				if (state.removed) {
					return;
				}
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
					// rot.z is head yaw on the wire; ItemEntity rendering spins
					// by age and ignores yaw/head-yaw, kept only for snapTo.
				}
				state.onGround = packet.isOnGround();
			}
			boolean teleport = packet.isTeleported() || packet.isForceMove();
			runOnRender(() -> applyState(state, teleport));
		} catch (RuntimeException e) {
			warnOnce("move-absolute-fail", "onMoveEntityAbsolute failed: {}", e.getMessage());
		}
	}

	@Override
	public void onMoveEntityDelta(MoveEntityDeltaPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			TrackedItem state = byRuntime.get(packet.getRuntimeEntityId());
			if (state == null) {
				return; // filtered: not one of our tracked items
			}
			var flags = packet.getFlags();
			// Mirror EntityBridge: getX/Y/Z are ABSOLUTE components present only
			// when the matching HAS_* flag is set; the int delta fields are the
			// legacy encoding (delta / 256), applied only if we already have an
			// absolute position to add to.
			synchronized (state) {
				if (state.removed) {
					return;
				}
				boolean positioned = false;
				if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_X)) {
					state.x = packet.getX();
					positioned = true;
				} else if (packet.getDeltaX() != 0 && state.hasPosition) {
					state.x += packet.getDeltaX() / 256.0;
					positioned = true;
				}
				if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_Y)) {
					state.y = packet.getY();
					positioned = true;
				} else if (packet.getDeltaY() != 0 && state.hasPosition) {
					state.y += packet.getDeltaY() / 256.0;
					positioned = true;
				}
				if (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.HAS_Z)) {
					state.z = packet.getZ();
					positioned = true;
				} else if (packet.getDeltaZ() != 0 && state.hasPosition) {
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
				}
				// HAS_HEAD_YAW: ignored, ItemEntity spin is age-driven.
				state.onGround = packet.isOnGround();
			}
			boolean teleport = packet.isForceMove() || packet.isForceMoveLocalEntity()
				|| (flags != null && flags.contains(MoveEntityDeltaPacket.Flag.TELEPORTING));
			runOnRender(() -> applyState(state, teleport));
		} catch (RuntimeException e) {
			warnOnce("move-delta-fail", "onMoveEntityDelta failed: {}", e.getMessage());
		}
	}

	@Override
	public void onSetEntityMotion(SetEntityMotionPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			TrackedItem state = byRuntime.get(packet.getRuntimeEntityId());
			if (state == null) {
				return; // filtered: local player / EntityBridge entity
			}
			Vector3f motion = packet.getMotion();
			if (motion == null) {
				return;
			}
			synchronized (state) {
				if (state.removed) {
					return;
				}
				state.mx = motion.getX();
				state.my = motion.getY();
				state.mz = motion.getZ();
				state.hasMotion = true;
				state.motionDirty = true;
			}
			runOnRender(() -> applyState(state, false));
		} catch (RuntimeException e) {
			warnOnce("motion-fail", "onSetEntityMotion failed: {}", e.getMessage());
		}
	}

	@Override
	public void onRemoveEntity(RemoveEntityPacket packet) {
		try {
			if (packet == null) {
				return;
			}
			long uniqueId = packet.getUniqueEntityId();
			TrackedItem state = null;
			if (uniqueId != 0) {
				Long runtimeId = uniqueToRuntime.get(uniqueId);
				if (runtimeId != null) {
					state = byRuntime.get(runtimeId);
				}
				if (state == null) {
					// Index raced the Add-side put; fall back to a scan, as EntityBridge does.
					for (TrackedItem candidate : byRuntime.values()) {
						if (candidate.uniqueId == uniqueId) {
							state = candidate;
							break;
						}
					}
				}
			}
			if (state == null) {
				return; // filtered: some other bridge's entity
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
				javaIdToRuntime.remove(entity.getId(), state.runtimeId);
			}
			final TrackedItem trackedState = state;
			runOnRender(() -> {
				Minecraft mc = Minecraft.getInstance();
				if (mc == null || mc.level == null) {
					return;
				}
				// Re-read on the render thread: the Add task queued just before
				// this one may only have spawned/adopted the entity by now.
				Entity current = trackedState.entity;
				if (current != null && current.level() == mc.level) {
					mc.level.removeEntity(current.getId(), RemovalReason.DISCARDED);
					javaIdToRuntime.remove(current.getId(), trackedState.runtimeId);
				}
			});
		} catch (RuntimeException e) {
			warnOnce("remove-fail", "onRemoveEntity failed: {}", e.getMessage());
		}
	}

	@Override
	public void onStartGame(StartGamePacket packet) {
		clearTracked("StartGame");
	}

	@Override
	public void onDisconnect(String reason) {
		clearTracked("disconnect (" + reason + ")");
	}

	private void clearTracked(String why) {
		try {
			List<TrackedItem> old = new ArrayList<>(byRuntime.values());
			byRuntime.clear();
			uniqueToRuntime.clear();
			javaIdToRuntime.clear();
			for (TrackedItem state : old) {
				synchronized (state) {
					state.removed = true; // queued spawn tasks must not resurrect
				}
			}
			if (old.isEmpty()) {
				return;
			}
			BeLink.LOGGER.info("DroppedItemBridge: cleared {} tracked dropped items on {}", old.size(), why);
			Minecraft mc = Minecraft.getInstance();
			if (mc == null) {
				return;
			}
			ClientLevel captured = mc.level;
			if (captured == null) {
				return; // level teardown owns removal
			}
			mc.execute(() -> {
				if (mc.level != captured) {
					return;
				}
				for (TrackedItem state : old) {
					Entity entity = state.entity;
					if (entity != null && entity.level() == captured) {
						captured.removeEntity(entity.getId(), RemovalReason.DISCARDED);
					}
				}
			});
		} catch (RuntimeException e) {
			warnOnce("disconnect-fail", "clearing tracked items on {} failed: {}", why, e.getMessage());
		}
	}

	// --- render-thread application ----------------------------------------------

	private void flushPending(Minecraft client) {
		try {
			ClientLevel level = client.level;
			if (level == null) {
				return;
			}
			for (TrackedItem state : byRuntime.values()) {
				if (state.removed || state.dead) {
					continue;
				}
				try {
					ItemEntity entity = state.entity;
					if (entity == null) {
						applyState(state, true);
					} else if (entity.level() != level) {
						if (state.spawnedLevel != null && state.spawnedLevel != level) {
							forgetState(state);
						} else {
							javaIdToRuntime.remove(entity.getId(), state.runtimeId);
							state.entity = null;
						}
					} else if (entity.isRemoved()) {
						// Vanilla discarded it (e.g. empty stack): do not respawn a ghost.
						javaIdToRuntime.remove(entity.getId(), state.runtimeId);
						state.entity = null;
						state.dead = true;
					}
				} catch (RuntimeException e) {
					warnOnce("flush-fail", "flushPending failed for runtime {}: {}", state.runtimeId, e.getMessage());
				}
			}
		} catch (RuntimeException e) {
			warnOnce("flush-fail", "flushPending failed: {}", e.getMessage());
		}
	}

	private void forgetState(TrackedItem state) {
		byRuntime.remove(state.runtimeId, state);
		if (state.uniqueId != 0) {
			uniqueToRuntime.remove(state.uniqueId, state.runtimeId);
		}
		Entity entity = state.entity;
		if (entity != null) {
			javaIdToRuntime.remove(entity.getId(), state.runtimeId);
		}
		state.entity = null;
	}

	/** Spawns/adopts (if needed) and moves/applies the latest tracked state. Render thread only. */
	private void applyState(TrackedItem state, boolean teleport) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		ClientLevel level = mc.level;
		if (level == null || state.removed || state.dead) {
			return;
		}
		ItemEntity entity = state.entity;
		if (entity != null && entity.level() != level) {
			if (state.spawnedLevel != null && state.spawnedLevel != level) {
				forgetState(state);
				return;
			}
			javaIdToRuntime.remove(entity.getId(), state.runtimeId);
			state.entity = null;
			entity = null;
		} else if (entity != null && entity.isRemoved()) {
			javaIdToRuntime.remove(entity.getId(), state.runtimeId);
			state.entity = null;
			state.dead = true;
			return;
		}
		boolean spawned = false;
		if (entity == null) {
			entity = spawnOrAdopt(state, level);
			if (entity == null) {
				return;
			}
			spawned = true;
		}
		if (state.hasPosition) {
			// Mirror EntityBridge: snap on spawn/teleport, interpolate otherwise.
			// ItemEntity has no interpolation handler, so moveOrInterpolateTo
			// falls back to setPos; client-side gravity/physics then runs
			// between (sparse) server moves.
			if (spawned || teleport) {
				entity.snapTo(state.x, state.y, state.z, state.yaw, state.pitch);
			} else {
				entity.moveOrInterpolateTo(new Vec3(state.x, state.y, state.z), state.yaw, state.pitch);
			}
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
		ItemStack wanted = state.stack;
		if (state.stackDirty && wanted != null && !wanted.isEmpty()) {
			// Refresh for adopted entities and duplicate Adds; a fresh spawn
			// already received a copy in its constructor, this is a no-op swap.
			entity.setItem(wanted.copy());
			if (state.stack == wanted) {
				state.stackDirty = false;
			}
		}
	}

	private int nextJavaId(ClientLevel level) {
		Minecraft mc = Minecraft.getInstance();
		int localId = mc != null && mc.player != null ? mc.player.getId() : -1;
		int id = nextJavaId.getAndIncrement();
		while (id < 0 || id == localId || level.getEntity(id) != null) {
			id = nextJavaId.getAndIncrement();
			if (id < 0) {
				nextJavaId.set(FIRST_JAVA_ID);
				id = nextJavaId.getAndIncrement();
			}
		}
		return id;
	}

	private @Nullable ItemEntity spawnOrAdopt(TrackedItem state, ClientLevel level) {
		try {
			return spawnOrAdopt0(state, level);
		} catch (RuntimeException e) {
			state.dead = true;
			warnOnce("spawn-fail", "Could not spawn dropped item runtime={}: {}", state.runtimeId, e.getMessage());
			return null;
		}
	}

	private @Nullable ItemEntity spawnOrAdopt0(TrackedItem state, ClientLevel level) {
		if (!state.hasPosition) {
			return null; // Add carried no position (should not happen); tick flush retries
		}
		ItemStack wanted = state.stack;
		if (wanted == null || wanted.isEmpty()) {
			return null;
		}
		ItemEntity adopted = findLocalDrop(level, state, wanted);
		if (adopted != null) {
			state.entity = adopted;
			state.spawnedLevel = level;
			javaIdToRuntime.put(adopted.getId(), state.runtimeId);
			logFirstSpawn(state, adopted, true);
			return adopted;
		}
		ItemStack stackCopy = wanted.copy();
		ItemEntity entity;
		if (state.hasMotion) {
			entity = new ItemEntity(level, state.x, state.y, state.z, stackCopy, state.mx, state.my, state.mz);
		} else {
			entity = new ItemEntity(level, state.x, state.y, state.z, stackCopy);
		}
		entity.setId(nextJavaId(level));
		// No pickup-delay field exists on AddItemEntityPacket (see class
		// javadoc); vanilla's default for spawned drops is 10 ticks. Adopted
		// entities keep whatever delay the local drop already has.
		entity.setDefaultPickUpDelay();
		level.addEntity(entity);
		state.entity = entity;
		state.spawnedLevel = level;
		javaIdToRuntime.put(entity.getId(), state.runtimeId);
		logFirstSpawn(state, entity, false);
		return entity;
	}

	/**
	 * Own-drop echo dedupe: if the player pressed Q, a matching vanilla
	 * {@link ItemEntity} may already exist locally (matching stack via
	 * {@link ItemStack#matches}, small age, within ~1 block of the packet
	 * spawn position). The nearest such entity is adopted — its stack and
	 * position are then refreshed from the packet by {@link #applyState} —
	 * instead of spawning a duplicate. Entities already tracked by this
	 * bridge or by {@code EntityBridge} are excluded. If the local drop has
	 * already despawned/been picked up, this simply finds nothing and the
	 * caller spawns fresh (server truth). Render thread only.
	 */
	private @Nullable ItemEntity findLocalDrop(ClientLevel level, TrackedItem state, ItemStack wanted) {
		try {
			AABB box = new AABB(
				state.x - ADOPT_RADIUS, state.y - ADOPT_RADIUS, state.z - ADOPT_RADIUS,
				state.x + ADOPT_RADIUS, state.y + ADOPT_RADIUS, state.z + ADOPT_RADIUS);
			List<ItemEntity> candidates = level.getEntitiesOfClass(ItemEntity.class, box, candidate -> true);
			ItemEntity best = null;
			double bestDistSqr = Double.MAX_VALUE;
			for (ItemEntity candidate : candidates) {
				if (candidate == null || candidate.isRemoved() || candidate.level() != level) {
					continue;
				}
				if (candidate.getAge() >= ADOPT_MAX_AGE_TICKS) {
					continue;
				}
				ItemStack existing = candidate.getItem();
				if (existing == null || existing.isEmpty() || !ItemStack.matches(existing, wanted)) {
					continue;
				}
				if (javaIdToRuntime.containsKey(candidate.getId())) {
					continue; // already mapped to a Bedrock runtime id (ours)
				}
				try {
					if (EntityBridge.runtimeIdOf(candidate).isPresent()) {
						continue; // spawned by EntityBridge from an AddEntityPacket
					}
				} catch (RuntimeException ignored) {
					// runtimeIdOf is a plain map read; never let it break dedupe
				}
				double distSqr = candidate.distanceToSqr(state.x, state.y, state.z);
				if (distSqr < bestDistSqr) {
					bestDistSqr = distSqr;
					best = candidate;
				}
			}
			return best;
		} catch (RuntimeException e) {
			warnOnce("adopt-search-fail", "local-drop search failed: {}", e.getMessage());
			return null;
		}
	}

	private void logFirstSpawn(TrackedItem state, ItemEntity entity, boolean adoptedExisting) {
		if (loggedFirstSpawn.compareAndSet(false, true)) {
			BeLink.LOGGER.info("DroppedItemBridge: spawned item {}x{} at ({}, {}, {}) runtime={} unique={} adoptedExisting={} tracked={}",
				entity.getItem().getCount(), entity.getItem().getItem(),
				state.x, state.y, state.z, state.runtimeId, state.uniqueId, adoptedExisting, byRuntime.size());
		}
	}
}
