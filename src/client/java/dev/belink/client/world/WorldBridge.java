package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import dev.belink.net.BlockPalette;
import dev.belink.net.BlockPalette.BedrockBlockState;
import dev.belink.net.SubChunkDecoder;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.minecraft.client.ClientRecipeBook;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientChunkCache;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.multiplayer.ClientPacketListener;
import net.minecraft.client.multiplayer.CommonListenerCookie;
import net.minecraft.client.multiplayer.LevelLoadTracker;
import net.minecraft.client.player.KeyboardInput;
import net.minecraft.client.player.ItemActivation;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.ClientAsset;
import net.minecraft.core.Holder;
import net.minecraft.core.HolderLookup;
import net.minecraft.core.HolderOwner;
import net.minecraft.core.HolderSet;
import net.minecraft.core.Registry;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.component.BlockTransformer;
import net.minecraft.core.component.DataComponentMap;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.dispenser.DispenseBehaviorIds;
import net.minecraft.core.dispenser.DropItemDispenseBehavior;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.RegistryDataLoader;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.ServerLinks;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.tags.TagKey;
import net.minecraft.util.Util;
import net.minecraft.world.entity.animal.chicken.ChickenVariant;
import net.minecraft.world.entity.animal.chicken.ChickenVariants;
import net.minecraft.world.entity.variant.ModelAndTexture;
import net.minecraft.world.entity.variant.SpawnPrioritySelectors;
import net.minecraft.world.item.Instrument;
import net.minecraft.world.item.Instruments;
import net.minecraft.world.item.JukeboxSong;
import net.minecraft.world.item.JukeboxSongs;
import net.minecraft.world.item.component.BlockTransformers;
import net.minecraft.world.item.equipment.trim.TrimMaterial;
import net.minecraft.world.item.equipment.trim.TrimMaterials;
import net.minecraft.world.item.equipment.trim.TrimPattern;
import net.minecraft.world.item.equipment.trim.TrimPatterns;
import net.minecraft.world.level.block.entity.BannerPattern;
import net.minecraft.world.level.block.entity.BannerPatterns;
import net.minecraft.world.level.block.entity.DecoratedPotPattern;
import net.minecraft.world.level.block.entity.DecoratedPotPatterns;
import net.minecraft.stats.StatsCounter;
import net.minecraft.world.Difficulty;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.DataLayer;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.LevelChunkSection;
import net.minecraft.world.level.biome.Biome;
import net.minecraft.world.level.biome.BiomeGenerationSettings;
import net.minecraft.world.level.biome.BiomeSpecialEffects;
import net.minecraft.world.level.biome.Biomes;
import net.minecraft.world.damagesource.DamageEffects;
import net.minecraft.world.damagesource.DamageScaling;
import net.minecraft.world.damagesource.DamageType;
import net.minecraft.world.damagesource.DamageTypes;
import net.minecraft.world.damagesource.DeathMessageType;
import net.minecraft.world.level.dimension.BuiltinDimensionTypes;
import net.minecraft.world.level.dimension.DimensionType;
import net.minecraft.world.level.lighting.LevelLightEngine;
import net.minecraft.world.flag.FeatureFlags;
import io.netty.channel.ChannelFutureListener;
import org.cloudburstmc.math.vector.Vector2f;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.protocol.bedrock.data.ClientPlayMode;
import org.cloudburstmc.protocol.bedrock.data.InputInteractionModel;
import org.cloudburstmc.protocol.bedrock.data.InputMode;
import org.cloudburstmc.protocol.bedrock.data.SubChunkData;
import org.cloudburstmc.protocol.bedrock.data.SubChunkRequestResult;
import org.cloudburstmc.protocol.bedrock.packet.CorrectPlayerMovePredictionPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventoryContentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventorySlotPacket;
import org.cloudburstmc.protocol.bedrock.packet.LevelChunkPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobArmorEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MovePlayerPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerHotbarPacket;
import org.cloudburstmc.protocol.bedrock.packet.SetEntityMotionPacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.cloudburstmc.protocol.bedrock.packet.SubChunkPacket;
import org.cloudburstmc.protocol.bedrock.packet.SubChunkRequestPacket;
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerSlotType;
import org.cloudburstmc.protocol.bedrock.data.inventory.FullContainerName;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.jspecify.annotations.Nullable;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

/**
 * Bridges a joined Bedrock session into the Java client: creates a vanilla
 * {@link ClientLevel} + {@link LocalPlayer} (mirroring how
 * {@code ClientPacketListener.handleLogin} does it, but with a discard
 * connection instead of a Java server connection), installs translated
 * chunks, tears the level down on disconnect, and reports local movement
 * back to the Bedrock server each tick.
 *
 * <p>All Java-world mutation happens on the render thread; chunk decoding
 * and temp-chunk building happen on Netty threads before installation.</p>
 */
public final class WorldBridge implements BedrockConnectionManager.Listener {
	private volatile BlockPalette palette = new BlockPalette(java.util.List.of());
	/** True when the server sends FNV-1a block hashes instead of palette indices. */
	private volatile boolean hashedIds;
	private volatile ClientLevel ownedLevel;
	private volatile LocalPlayer player;
	private volatile ClientPacketListener listener;
	private long authTick;

	/** Chunks received between StartGame and level creation (render thread), replayed by createWorld. */
	private final java.util.Queue<PendingChunk> pendingChunks = new java.util.concurrent.ConcurrentLinkedQueue<>();

	private record PendingChunk(int x, int z, int dimension, int subChunksLength, byte[] data) {
	}

	/** Subchunk assembly state for one skeleton (request-mode) chunk column. */
	private record ChunkKey(int dimension, int x, int z) {
	}

	private static final class PartialChunk {
		private final int expected;
		private final Map<Integer, SubChunkDecoder.DecodedSubChunk> sections = new HashMap<>();
		private long createdMillis = System.currentTimeMillis();
		private int attempts = 1;
		private int terminal;

		PartialChunk(int expected) {
			this.expected = expected;
		}

		/** Records one terminal response (data section, all-air, or error); returns true when complete. */
		synchronized boolean add(int sectionY, SubChunkDecoder.@Nullable DecodedSubChunk section) {
			if (section != null) {
				sections.put(sectionY, section);
			}
			terminal++;
			return terminal >= expected;
		}

		synchronized SubChunkDecoder.DecodedChunk snapshot(int x, int z, int dimension) {
			java.util.List<SubChunkDecoder.DecodedSubChunk> list = new java.util.ArrayList<>(sections.values());
			list.sort(java.util.Comparator.comparingInt(SubChunkDecoder.DecodedSubChunk::sectionY));
			return new SubChunkDecoder.DecodedChunk(x, z, dimension, java.util.List.copyOf(list));
		}

		synchronized int sectionCount() {
			return sections.size();
		}
	}

	// Skeleton chunks (LevelChunkPacket in subchunk-request mode) carry no
	// block data: sections arrive one by one in SubChunkPackets after we
	// send SubChunkRequestPackets. Sections accumulate here (Netty threads)
	// and the assembled chunk is installed once complete.
	private final java.util.Map<ChunkKey, PartialChunk> partialChunks = new java.util.concurrent.ConcurrentHashMap<>();
	private final java.util.Set<ChunkKey> requestedShells = java.util.concurrent.ConcurrentHashMap.newKeySet();
	private final java.util.Map<ChunkKey, SubChunkDecoder.DecodedChunk> completedBeforeWorld =
		new java.util.concurrent.ConcurrentHashMap<>();
	private final java.util.concurrent.atomic.AtomicInteger shellRequestLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger shellCompleteLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger subChunkPacketLogs = new java.util.concurrent.atomic.AtomicInteger();

	// Chunk diagnostics (also used to spot spawn-area problems in user logs).
	private volatile int spawnChunkX = Integer.MIN_VALUE;
	private volatile int spawnChunkZ = Integer.MIN_VALUE;
	private final java.util.concurrent.atomic.AtomicInteger builtChunkLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger buildFailureLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger installedChunkLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicBoolean loggedFirstDecoded = new java.util.concurrent.atomic.AtomicBoolean();
	private volatile boolean loggedMovementSent;
	private volatile long runtimeEntityId;
	private volatile boolean sentInitialized;

	// Server movement authority: teleports must be acknowledged with
	// HANDLE_TELEPORT on subsequent auth-input packets or the server
	// ignores our movement entirely. Bedrock wire positions carry the
	// standing eye offset (+1.62) on top of feet; Java positions are
	// feet, so every wire<->Java conversion goes through this constant.
	// (StartGame/Respawn positions are feet already and are exempt.)
	private static final double BEDROCK_EYE_OFFSET = 1.62;
	/**
	 * Runtime-detected wire offset: 1.62 on upstream/BDS-style servers,
	 * 0 on legacy forks whose positions are plain feet (detected by
	 * comparing the first teleport Y with the StartGame Y at the same X/Z).
	 */
	private volatile double eyeOffset = BEDROCK_EYE_OFFSET;
	private volatile boolean eyeOffsetDetected;
	private volatile double[] startGamePos;
	private volatile int teleportAckPackets;
	private volatile double[] pendingTeleport;
	private boolean wasSprinting;
	private boolean wasSneaking;
	private boolean wasSwimming;
	private boolean wasJumping;
	private boolean wasFlying;
	/** True until the spawn chunk has installed; gravity is held meanwhile so the placeholder-spawn fall can't bury the player. */
	private boolean awaitingSpawnSettle;
	private final java.util.concurrent.atomic.AtomicInteger correctionLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger inventoryLogs = new java.util.concurrent.atomic.AtomicInteger();

	private BedrockConnectionManager manager;
	private volatile InteractionBridge interactionBridge;
	private volatile AttackBridge attackBridge;
	private volatile InventoryClickBridge inventoryClickBridge;
	private boolean interactionWarned;
	private boolean attackWarned;

	/** Bedrock runtime entity id of the local player (0 before StartGame). */
	public long getRuntimeEntityId() {
		return runtimeEntityId;
	}

	public void register(BedrockConnectionManager manager) {
		this.manager = manager;
		manager.setListener(this);
		// Block actions / inventory sync / server block updates. Registered
		// after setListener (which resets the listener list) so all bridges
		// receive packets.
		InteractionBridge bridge = new InteractionBridge(manager,
			id -> resolve(palette, id), () -> runtimeEntityId);
		bridge.setBlockDefinitionProvider(this::definitionForBlockPos);
		this.interactionBridge = bridge;
		manager.addListener(bridge);
		this.attackBridge = new AttackBridge(manager, () -> runtimeEntityId, () -> ItemData.AIR);
		InventoryClickBridge clicks = new InventoryClickBridge(manager);
		this.inventoryClickBridge = clicks;
		manager.addListener(clicks);
		ClientTickEvents.END_CLIENT_TICK.register(client -> tickMovement(client));
	}

	/** Cache of Java block state -> embedded palette index for placement definitions. */
	private final java.util.Map<BlockState, Integer> blockStatePaletteIndex =
		new java.util.concurrent.ConcurrentHashMap<>();

	private BlockDefinition definitionForBlockPos(BlockPos pos) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level == null) {
			return null;
		}
		BlockState wanted = mc.level.getBlockState(pos);
		BlockPalette pal = palette;
		if (pal.size() == 0) {
			return null;
		}
		Integer index = blockStatePaletteIndex.computeIfAbsent(wanted, ws -> {
			for (int i = 0; i < pal.size(); i++) {
				if (safeTranslate(pal.states().get(i)) == ws) {
					return i;
				}
			}
			return -1;
		});
		if (index == null || index < 0) {
			return null;
		}
		BedrockBlockState bs = pal.states().get(index);
		int runtimeId = hashedIds ? pal.hashOf(index) : index;
		return new SimpleBlockDefinition(bs.name(), runtimeId, org.cloudburstmc.nbt.NbtMap.EMPTY);
	}

	// --- Bedrock session callbacks (Netty threads) ------------------------------

	@Override
	public void onStartGame(StartGamePacket packet) {
		// Modern StartGame packets no longer carry the palette; runtime ids
		// index the canonical per-protocol palette embedded with the mod.
		BlockPalette fromPacket = BlockPalette.fromStartGame(packet.getBlockPalette());
		BlockPalette newPalette = fromPacket.size() > 0 ? fromPacket : BlockPalette.embedded();
		this.palette = newPalette;
		int dimensionId = packet.getDimensionId();
		GameType gameType = switch (packet.getPlayerGameType()) {
			case CREATIVE -> GameType.CREATIVE;
			case ADVENTURE -> GameType.ADVENTURE;
			default -> GameType.SURVIVAL;
		};
		Vector3f pos = packet.getPlayerPosition();
		startGamePos = new double[]{pos.getX(), pos.getY(), pos.getZ()};
		eyeOffset = BEDROCK_EYE_OFFSET;
		eyeOffsetDetected = false;
		Vector2f rot = packet.getRotation();
		long runtimeId = packet.getRuntimeEntityId();
		this.runtimeEntityId = runtimeId;
		boolean hashed = packet.isBlockNetworkIdsHashed();
		this.hashedIds = hashed;
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> createWorld(newPalette, dimensionId, gameType,
			pos.getX(), pos.getY(), pos.getZ(), rot.getX(), rot.getY(), runtimeId, hashed));
	}

	@Override
	public void onLevelChunk(LevelChunkPacket packet) {
		if (packet.isRequestSubChunks()) {
			// Skeleton chunk: payload is biomes only; the block sections
			// must be requested explicitly (see handleShellChunk).
			handleShellChunk(packet.getChunkX(), packet.getChunkZ(), packet.getDimension(),
				packet.getSubChunkLimit());
			return;
		}
		ClientLevel level = ownedLevel;
		if (level == null) {
			// StartGame and the first chunk blast race the render thread
			// creating the level; buffer (copying the payload bytes) and
			// replay once the level exists instead of dropping chunks.
			if (pendingChunks.size() < 1024) {
				io.netty.buffer.ByteBuf buf = packet.getData();
				byte[] copy = new byte[buf.readableBytes()];
				buf.getBytes(buf.readerIndex(), copy);
				pendingChunks.add(new PendingChunk(packet.getChunkX(), packet.getChunkZ(),
					packet.getDimension(), packet.getSubChunksLength(), copy));
			}
			return;
		}
		processLevelChunk(level, packet.getChunkX(), packet.getChunkZ(),
			() -> SubChunkDecoder.decode(packet));
	}

	private void processLevelChunk(ClientLevel level, int x, int z,
		java.util.function.Supplier<SubChunkDecoder.DecodedChunk> supplier) {
		SubChunkDecoder.DecodedChunk decoded;
		try {
			decoded = supplier.get();
		} catch (RuntimeException e) {
			BeLink.LOGGER.warn("Could not decode Bedrock chunk {} {}: {}", x, z, e.getMessage());
			return;
		}
		installDecoded(level, decoded);
	}

	/** Builds a temp chunk off-thread and installs it on the render thread. */
	private void installDecoded(ClientLevel level, SubChunkDecoder.DecodedChunk decoded) {
		int x = decoded.chunkX();
		int z = decoded.chunkZ();
		if (loggedFirstDecoded.compareAndSet(false, true) && !decoded.subChunks().isEmpty()) {
			var subs = decoded.subChunks();
			BeLink.LOGGER.info("First chunk {} {}: {} subchunks sectionY {}..{} layers[0]={}",
				x, z, subs.size(), subs.get(0).sectionY(), subs.get(subs.size() - 1).sectionY(),
				subs.get(0).layers().size());
		}
		LevelChunk tempChunk;
		try {
			tempChunk = buildChunk(level, decoded);
		} catch (RuntimeException e) {
			if (buildFailureLogs.incrementAndGet() <= 3) {
				BeLink.LOGGER.warn("Could not build Bedrock chunk {} {}", x, z, e);
			} else {
				BeLink.LOGGER.warn("Could not build Bedrock chunk {} {}: {}", x, z, e.getMessage());
			}
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		mc.execute(() -> installChunk(level, tempChunk, x, z));
	}

	// --- Subchunk-request mode (skeleton LevelChunks) ---------------------------

	private static int sectionCountFor(int dimension) {
		return dimension == 0 ? 24 : 16;
	}

	/**
	 * Registers a skeleton chunk and asks the server for every section of
	 * the column. The server answers with SubChunkPackets; sections are
	 * accumulated in {@link #partialChunks} until the column is complete.
	 * Requests go out immediately, even before the Java level exists —
	 * decoded sections are level-independent.
	 */
	private void handleShellChunk(int chunkX, int chunkZ, int dimension, int subChunkLimit) {
		ChunkKey key = new ChunkKey(dimension, chunkX, chunkZ);
		if (requestedShells.contains(key)) {
			return;
		}
		if (partialChunks.size() > 4096) {
			BeLink.LOGGER.warn("Too many pending skeleton chunks; ignoring chunk {} {}", chunkX, chunkZ);
			return;
		}
		int sectionCount = sectionCountFor(dimension);
		partialChunks.putIfAbsent(key, new PartialChunk(sectionCount));
		if (!requestedShells.add(key)) {
			return;
		}
		sendSubChunkRequest(key, subChunkLimit, true);
	}

	/** Sends one SubChunkRequestPacket for every section of the column. */
	private void sendSubChunkRequest(ChunkKey key, int subChunkLimit, boolean logRequest) {
		BedrockConnectionManager mgr = manager;
		if (mgr == null) {
			return;
		}
		int sectionCount = sectionCountFor(key.dimension());
		int minSectionY = SubChunkDecoder.minSectionY(key.dimension());
		java.util.List<Vector3i> offsets = new java.util.ArrayList<>(sectionCount);
		for (int i = 0; i < sectionCount; i++) {
			offsets.add(Vector3i.from(0, i, 0));
		}
		SubChunkRequestPacket request = new SubChunkRequestPacket();
		request.setDimension(key.dimension());
		request.setSubChunkPosition(Vector3i.from(key.x(), minSectionY, key.z()));
		request.setPositionOffsets(offsets);
		mgr.sendPacket(request);
		if (logRequest && (shellRequestLogs.incrementAndGet() <= 3
			|| (key.x() == spawnChunkX && key.z() == spawnChunkZ))) {
			BeLink.LOGGER.info("Requested {} subchunks for skeleton chunk {} {} (limit={}, dim={})",
				sectionCount, key.x(), key.z(), subChunkLimit, key.dimension());
		}
	}

	@Override
	public void onSubChunkPacket(SubChunkPacket packet) {
		Vector3i center = packet.getCenterPosition();
		if (center == null || packet.getSubChunks() == null) {
			return;
		}
		int dimension = packet.getDimension();
		if (subChunkPacketLogs.incrementAndGet() <= 3) {
			java.util.EnumMap<SubChunkRequestResult, Integer> histogram =
				new java.util.EnumMap<>(SubChunkRequestResult.class);
			for (SubChunkData entry : packet.getSubChunks()) {
				histogram.merge(entry.getResult(), 1, Integer::sum);
			}
			BeLink.LOGGER.info("Handling SubChunkPacket: center={} entries={} dim={} cacheEnabled={} results={}",
				center, packet.getSubChunks().size(), dimension, packet.isCacheEnabled(), histogram);
		}
		java.util.List<ChunkKey> completed = new java.util.ArrayList<>();
		for (SubChunkData entry : packet.getSubChunks()) {
			Vector3i offset = entry.getPosition();
			if (offset == null) {
				continue;
			}
			int chunkX = center.getX() + offset.getX();
			int chunkZ = center.getZ() + offset.getZ();
			int sectionY = center.getY() + offset.getY();
			ChunkKey key = new ChunkKey(dimension, chunkX, chunkZ);
			PartialChunk partial = partialChunks.get(key);
			if (partial == null) {
				// Late response for a chunk already flushed as incomplete
				// (slow/throttled servers): start a fresh assembly so the
				// fuller column replaces the partial install when done.
				if (!requestedShells.contains(key)) {
					continue;
				}
				partial = partialChunks.computeIfAbsent(key,
					k -> new PartialChunk(sectionCountFor(dimension)));
			}
			SubChunkDecoder.DecodedSubChunk decoded = null;
			SubChunkRequestResult result = entry.getResult();
			if (result == SubChunkRequestResult.SUCCESS) {
				io.netty.buffer.ByteBuf data = entry.getData();
				if (data != null && data.isReadable()) {
					try {
						decoded = SubChunkDecoder.decodeSingle(data, dimension, sectionY);
					} catch (RuntimeException e) {
						if (shellCompleteLogs.get() < 5) {
							BeLink.LOGGER.warn("Could not decode subchunk {} {} {}: {}",
								chunkX, sectionY, chunkZ, e.getMessage());
						}
					}
				} else if (shellCompleteLogs.get() < 5) {
					BeLink.LOGGER.warn("SUCCESS subchunk without data for chunk {} {} section {}",
						chunkX, chunkZ, sectionY);
				}
			} else if (result != SubChunkRequestResult.SUCCESS_ALL_AIR && shellCompleteLogs.get() < 5) {
				BeLink.LOGGER.warn("Subchunk {} {} {} result={}", chunkX, sectionY, chunkZ, result);
			}
			if (partial.add(sectionY, decoded)) {
				completed.add(key);
			}
		}
		for (ChunkKey key : completed) {
			PartialChunk partial = partialChunks.remove(key);
			requestedShells.remove(key);
			if (partial == null) {
				continue;
			}
			SubChunkDecoder.DecodedChunk decoded = partial.snapshot(key.x(), key.z(), key.dimension());
			if (shellCompleteLogs.incrementAndGet() <= 3
				|| (key.x() == spawnChunkX && key.z() == spawnChunkZ)) {
				BeLink.LOGGER.info("Assembled skeleton chunk {} {}: {} data sections (dim={})",
					key.x(), key.z(), partial.sectionCount(), key.dimension());
			}
			finishDecoded(key, decoded);
		}
	}

	private void finishDecoded(ChunkKey key, SubChunkDecoder.DecodedChunk decoded) {
		ClientLevel level = ownedLevel;
		if (level == null) {
			completedBeforeWorld.put(key, decoded);
			return;
		}
		installDecoded(level, decoded);
	}

	/**
	 * Handles skeleton chunks whose sections never (fully) arrived.
	 * Empty partials are re-requested up to 3 attempts (slow/throttled
	 * servers like BDS may answer late or drop the first request);
	 * partials with data are flushed as-is but stay in requestedShells so
	 * late sections can still complete and replace them.
	 */
	private void flushStalePartials() {
		long now = System.currentTimeMillis();
		for (java.util.Map.Entry<ChunkKey, PartialChunk> entry : partialChunks.entrySet()) {
			PartialChunk partial = entry.getValue();
			if (now - partial.createdMillis <= 2500) {
				continue;
			}
			ChunkKey key = entry.getKey();
			if (partial.sectionCount() == 0 && partial.attempts < 3) {
				partial.attempts++;
				partial.createdMillis = now;
				if (shellCompleteLogs.incrementAndGet() <= 5) {
					BeLink.LOGGER.info("Re-requesting subchunks for silent skeleton chunk {} {} (attempt {})",
						key.x(), key.z(), partial.attempts);
				}
				sendSubChunkRequest(key, -1, false);
				continue;
			}
			if (!partialChunks.remove(entry.getKey(), partial)) {
				continue;
			}
			if (partial.sectionCount() == 0) {
				requestedShells.remove(key);
				if (shellCompleteLogs.incrementAndGet() <= 5) {
					BeLink.LOGGER.warn("Giving up on skeleton chunk {} {} after {} attempts (no sections received)",
						key.x(), key.z(), partial.attempts);
				}
				continue;
			}
			if (shellCompleteLogs.incrementAndGet() <= 5) {
				BeLink.LOGGER.info("Flushing incomplete skeleton chunk {} {} after timeout ({} data sections)",
					key.x(), key.z(), partial.sectionCount());
			}
			finishDecoded(key, partial.snapshot(key.x(), key.z(), key.dimension()));
		}
	}

	// --- Movement authority (Netty threads; applied on render thread) ----------

	@Override
	public void onMovePlayer(MovePlayerPacket packet) {
		if (packet.getRuntimeEntityId() != runtimeEntityId || packet.getPosition() == null) {
			return;
		}
		Vector3f pos = packet.getPosition();
		Vector3f rot = packet.getRotation();
		float pitch = rot != null ? rot.getX() : 0.0f;
		float yaw = rot != null ? rot.getY() : 0.0f;
		// RESPAWN moves carry the same acknowledgement contract as
		// TELEPORT: servers (e.g. PNX after its spawn search placeholder at
		// Y=32768) ignore movement until HANDLE_TELEPORT acks the target.
		boolean teleport = packet.getMode() == MovePlayerPacket.Mode.TELEPORT
			|| packet.getMode() == MovePlayerPacket.Mode.RESPAWN;
		if (teleport && !eyeOffsetDetected && startGamePos != null
			&& Math.abs(pos.getX() - startGamePos[0]) < 0.01
			&& Math.abs(pos.getZ() - startGamePos[2]) < 0.01) {
			double dy = pos.getY() - startGamePos[1];
			if (Math.abs(dy) < 0.05) {
				eyeOffset = 0.0;
				eyeOffsetDetected = true;
				BeLink.LOGGER.info("Wire positions are plain feet (teleportY == StartGameY); eye offset disabled");
			} else if (Math.abs(dy - BEDROCK_EYE_OFFSET) < 0.05) {
				eyeOffset = BEDROCK_EYE_OFFSET;
				eyeOffsetDetected = true;
				BeLink.LOGGER.info("Wire positions carry the +1.62 eye offset (teleportY == StartGameY + 1.62)");
			}
		}
		double feetY = pos.getY() - eyeOffset;
		if (teleport) {
			pendingTeleport = new double[]{pos.getX(), feetY, pos.getZ(), yaw, pitch};
			teleportAckPackets = 20;
			if (correctionLogs.incrementAndGet() <= 5) {
				BeLink.LOGGER.info("Server teleport to ({}, {}, {}) (feet {}) yaw={} pitch={} tick={}",
					pos.getX(), pos.getY(), pos.getZ(), feetY, yaw, pitch, packet.getTick());
			}
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		double x = pos.getX(), y = feetY, z = pos.getZ();
		mc.execute(() -> applyServerMove(x, y, z, yaw, pitch, teleport));
	}

	private void applyServerMove(double x, double y, double z, float yaw, float pitch, boolean teleport) {
		LocalPlayer p = player;
		if (p == null || ownedLevel == null) {
			return;
		}
		if (teleport) {
			p.teleportTo(x, y, z);
			p.setYRot(yaw);
			p.setXRot(pitch);
			p.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
			p.resetPos();
			return;
		}
		// Normal-mode self moves are only corrections worth applying when
		// local prediction has drifted well away from the authoritative
		// position; otherwise they'd fight every tick of local physics.
		double dx = p.getX() - x, dy = p.getY() - y, dz = p.getZ() - z;
		if (dx * dx + dy * dy + dz * dz > 1.0) {
			p.teleportTo(x, y, z);
			p.setYRot(yaw);
			p.setXRot(pitch);
			p.resetPos();
		}
	}

	@Override
	public void onCorrectPlayerMovePrediction(CorrectPlayerMovePredictionPacket packet) {
		Vector3f pos = packet.getPosition();
		if (pos == null) {
			return;
		}
		Vector3f delta = packet.getDelta();
		// Correction positions are wire positions (feet + eye offset).
		double x = pos.getX(), y = pos.getY() - eyeOffset, z = pos.getZ();
		float dx = delta != null ? delta.getX() : 0.0f;
		float dy = delta != null ? delta.getY() : 0.0f;
		float dz = delta != null ? delta.getZ() : 0.0f;
		boolean onGround = packet.isOnGround();
		long tick = packet.getTick();
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		mc.execute(() -> {
			LocalPlayer p = player;
			if (p == null || ownedLevel == null) {
				return;
			}
			double dist = p.position().distanceTo(new net.minecraft.world.phys.Vec3(x, y, z));
			if (correctionLogs.incrementAndGet() <= 5) {
				BeLink.LOGGER.info("Movement correction to ({}, {}, {}) tick={} drift={}",
					x, y, z, tick, dist);
			}
			p.teleportTo(x, y, z);
			p.setDeltaMovement(dx, dy, dz);
			p.setOnGround(onGround);
			p.resetPos();
		});
	}

	@Override
	public void onSetEntityMotion(SetEntityMotionPacket packet) {
		if (packet.getRuntimeEntityId() != runtimeEntityId || packet.getMotion() == null) {
			return;
		}
		Vector3f motion = packet.getMotion();
		float mx = motion.getX(), my = motion.getY(), mz = motion.getZ();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				LocalPlayer p = player;
				if (p != null && ownedLevel != null) {
					p.setDeltaMovement(mx, my, mz);
				}
			});
		}
	}

	// --- Inventory (Netty threads translate; render thread applies) ------------

	@Override
	public void onInventoryContent(InventoryContentPacket packet) {
		java.util.List<ItemData> contents = packet.getContents();
		if (contents == null) {
			return;
		}
		java.util.List<net.minecraft.world.item.ItemStack> stacks = new java.util.ArrayList<>(contents.size());
		int nonEmpty = 0;
		for (ItemData data : contents) {
			net.minecraft.world.item.ItemStack stack = ItemTranslator.translate(data);
			stacks.add(stack);
			if (!stack.isEmpty()) {
				nonEmpty++;
			}
		}
		if (inventoryLogs.incrementAndGet() <= 5) {
			StringBuilder sample = new StringBuilder();
			for (int i = 0; i < stacks.size() && sample.length() < 160; i++) {
				if (!stacks.get(i).isEmpty()) {
					sample.append(i).append(':').append(stacks.get(i).getItem()).append(" x").append(stacks.get(i).getCount()).append(' ');
				}
			}
			BeLink.LOGGER.info("InventoryContent container={} name={} slots={} nonEmpty={} {}",
				packet.getContainerId(), packet.getContainerNameData(), stacks.size(), nonEmpty, sample);
		}
		int containerId = packet.getContainerId();
		FullContainerName containerName = packet.getContainerNameData();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> applyInventoryContent(containerId, containerName, stacks));
		}
	}

	@Override
	public void onInventorySlot(InventorySlotPacket packet) {
		net.minecraft.world.item.ItemStack stack = ItemTranslator.translate(packet.getItem());
		int containerId = packet.getContainerId();
		int slot = packet.getSlot();
		FullContainerName containerName = packet.getContainerNameData();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> applyInventorySlot(containerId, containerName, slot, stack));
		}
	}

	@Override
	public void onMobEquipment(MobEquipmentPacket packet) {
		if (packet.getRuntimeEntityId() != runtimeEntityId) {
			return;
		}
		int hotbarSlot = packet.getHotbarSlot();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && hotbarSlot >= 0 && hotbarSlot <= 8) {
			mc.execute(() -> {
				LocalPlayer p = player;
				if (p != null && ownedLevel != null) {
					p.getInventory().setSelectedSlot(hotbarSlot);
				}
			});
		}
	}

	@Override
	public void onPlayerHotbar(PlayerHotbarPacket packet) {
		if (!packet.isSelectHotbarSlot()) {
			return;
		}
		int selected = packet.getSelectedHotbarSlot();
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && selected >= 0 && selected <= 8) {
			mc.execute(() -> {
				LocalPlayer p = player;
				if (p != null && ownedLevel != null) {
					p.getInventory().setSelectedSlot(selected);
				}
			});
		}
	}

	@Override
	public void onMobArmorEquipment(MobArmorEquipmentPacket packet) {
		if (packet.getRuntimeEntityId() != runtimeEntityId) {
			return;
		}
		net.minecraft.world.item.ItemStack helmet = ItemTranslator.translate(packet.getHelmet());
		net.minecraft.world.item.ItemStack chest = ItemTranslator.translate(packet.getChestplate());
		net.minecraft.world.item.ItemStack legs = ItemTranslator.translate(packet.getLeggings());
		net.minecraft.world.item.ItemStack boots = ItemTranslator.translate(packet.getBoots());
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> {
				LocalPlayer p = player;
				if (p == null || ownedLevel == null) {
					return;
				}
				var inventory = p.getInventory();
				inventory.setItem(39, helmet);
				inventory.setItem(38, chest);
				inventory.setItem(37, legs);
				inventory.setItem(36, boots);
			});
		}
	}

	/** Maps a Bedrock container+slot to a Java player-inventory slot, or -1. */
	private static int javaSlotFor(int containerId, FullContainerName containerName, int slot) {
		ContainerSlotType named = containerName != null ? containerName.getContainer() : null;
		if (named == ContainerSlotType.ARMOR || containerId == 120) {
			return switch (slot) {
				case 0 -> 39; // helmet
				case 1 -> 38; // chestplate
				case 2 -> 37; // leggings
				case 3 -> 36; // boots
				default -> -1;
			};
		}
		if (named == ContainerSlotType.OFFHAND || containerId == 119) {
			return slot == 0 ? 40 : -1;
		}
		if (named == ContainerSlotType.INVENTORY) {
			// Named inventory UI container: main-grid slots only (Java 9..35).
			return slot >= 0 && slot <= 26 ? 9 + slot : -1;
		}
		if (named == ContainerSlotType.HOTBAR) {
			return slot >= 0 && slot <= 8 ? slot : -1;
		}
		if (named == ContainerSlotType.HOTBAR_AND_INVENTORY || containerId == 0) {
			return slot >= 0 && slot <= 35 ? slot : -1;
		}
		return -1;
	}

	private void applyInventoryContent(int containerId, FullContainerName containerName,
		java.util.List<net.minecraft.world.item.ItemStack> stacks) {
		LocalPlayer p = player;
		if (p == null || ownedLevel == null) {
			return;
		}
		var inventory = p.getInventory();
		for (int slot = 0; slot < stacks.size(); slot++) {
			int javaSlot = javaSlotFor(containerId, containerName, slot);
			if (javaSlot >= 0) {
				inventory.setItem(javaSlot, stacks.get(slot));
			}
		}
	}

	private void applyInventorySlot(int containerId, FullContainerName containerName, int slot,
		net.minecraft.world.item.ItemStack stack) {
		LocalPlayer p = player;
		if (p == null || ownedLevel == null) {
			return;
		}
		int javaSlot = javaSlotFor(containerId, containerName, slot);
		if (javaSlot >= 0) {
			p.getInventory().setItem(javaSlot, stack);
		}
	}

	@Override
	public void onDisconnect(String reason) {
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(() -> teardown());
		}
	}

	// --- World creation (render thread) ------------------------------------------

	private void createWorld(BlockPalette palette, int dimensionId, GameType gameType,
		float posX, float posY, float posZ, float rotX, float rotY, long runtimeId, boolean hashedIds) {
		try {
			createWorld0(palette, dimensionId, gameType, posX, posY, posZ, rotX, rotY, runtimeId, hashedIds);
		} catch (RuntimeException e) {
			// A half-created level with no player crashes the renderer;
			// tear down instead and stay in the menu.
			BeLink.LOGGER.error("Failed to create Java world for Bedrock session; staying in menu", e);
			teardownLevelOnly();
		}
	}

	private void createWorld0(BlockPalette palette, int dimensionId, GameType gameType,
		float posX, float posY, float posZ, float rotX, float rotY, long runtimeId, boolean hashedIds) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		if (hashedIds) {
			BeLink.LOGGER.info("Server uses hashed block network ids; resolving blocks via FNV-1a hash palette");
		}
		teardownLevelOnly();
		builtChunkLogs.set(0);
		buildFailureLogs.set(0);
		installedChunkLogs.set(0);
		loggedFirstDecoded.set(false);
		sentInitialized = false;

		ResourceKey<Level> dimensionKey = switch (dimensionId) {
			case 1 -> Level.NETHER;
			case 2 -> Level.END;
			default -> Level.OVERWORLD;
		};
		// The client-side registry access has no minecraft:dimension_type
		// registry (those are server-synced datapack registries), so supply
		// the vanilla dimension types directly.
		Holder<DimensionType> dimensionType = vanillaDimensionType(dimensionId);
		var registries = bridgeRegistryAccess();
		// Vanilla binds item data components during registry sync on login;
		// without this, ItemStack creation (e.g. opening the inventory)
		// crashes with "Components not bound yet".
		bindDataComponents(registries);

		DiscardConnection connection = new DiscardConnection(manager, () -> runtimeEntityId,
			mc.getUser().getProfileId(), mc.getUser().getName());
		var cookie = new CommonListenerCookie(
			new LevelLoadTracker(),
			new com.mojang.authlib.GameProfile(mc.getUser().getProfileId(), mc.getUser().getName()),
			mc.getTelemetryManager().createWorldSessionManager(false, null, null, UUID.randomUUID()),
			registries,
			FeatureFlags.DEFAULT_FLAGS,
			null,
			null,
			null,
			java.util.Map.of(),
			null,
			Map.of(),
			ServerLinks.EMPTY,
			new HashMap<>(),
			false,
			net.minecraft.commands.SuggestionBox.EMPTY);
		// Chunk cache radius/simulation distance are fixed for this bridge.
		ClientPacketListener newListener = new ClientPacketListener(mc, connection, cookie);
		initListenerBrand(newListener);
		initListenerLoaded(newListener);
		CommandsBridge.installEmptySuggestions(newListener);
		mc.gameMode = new net.minecraft.client.multiplayer.MultiPlayerGameMode(mc, newListener);
		ClientLevel.ClientLevelData levelData = new ClientLevel.ClientLevelData(Difficulty.NORMAL, false, false);
		ClientLevel newLevel = new ClientLevel(newListener, levelData, dimensionKey, dimensionType, 8, 8, mc.levelExtractor, 63);
		this.listener = newListener;
		this.ownedLevel = newLevel;
		mc.setLevel(newLevel);

		LocalPlayer newPlayer = mc.gameMode.createPlayer(newLevel, new StatsCounter(), new ClientRecipeBook(), new ItemActivation());
		// Vanilla's handleLogin assigns the player before adjustPlayer /
		// setLocalMode (both dereference Minecraft.player); mirror that.
		mc.player = newPlayer;
		int entityId = runtimeId > 0 && runtimeId <= Integer.MAX_VALUE ? (int) runtimeId : 1;
		newPlayer.setId(entityId);
		newLevel.addEntity(newPlayer);
		newPlayer.input = new KeyboardInput(mc.options);
		mc.gameMode.adjustPlayer(newPlayer);
		mc.setCameraEntity(newPlayer);
		newPlayer.resetPos();
		newPlayer.setPos(posX, posY, posZ);
		// StartGame rotation is (pitch, yaw).
		newPlayer.setXRot(rotX);
		newPlayer.setYRot(rotY);
		// A server teleport may have arrived before the player existed;
		// it supersedes the StartGame spawn position.
		double[] teleportTarget = pendingTeleport;
		if (teleportTarget != null) {
			newPlayer.teleportTo(teleportTarget[0], teleportTarget[1], teleportTarget[2]);
			newPlayer.setYRot((float) teleportTarget[3]);
			newPlayer.setXRot((float) teleportTarget[4]);
			newPlayer.setDeltaMovement(net.minecraft.world.phys.Vec3.ZERO);
			newPlayer.resetPos();
		}
		// Players always tick once added, but make sure the entity section
		// is ticking even if the spawn chunk installs before/after us.
		newLevel.onChunkLoaded(newPlayer.chunkPosition());
		// Hold gravity until the spawn chunk installs: servers send a
		// placeholder position (e.g. Y=32768 during spawn search) before
		// the real spawn, and falling through the not-yet-streamed terrain
		// leaves the player embedded underground when the chunk lands.
		newPlayer.setNoGravity(true);
		awaitingSpawnSettle = true;
		mc.gameMode.setLocalMode(gameType, null);
		mc.options.setServerRenderDistance(8);
		this.player = newPlayer;
		this.authTick = 0;
		this.spawnChunkX = newPlayer.blockPosition().getX() >> 4;
		this.spawnChunkZ = newPlayer.blockPosition().getZ() >> 4;
		// Vanilla's login sets the chunk cache view center/radius from the
		// spawn position (SetChunkCacheCenter/Radius packets); without this
		// the cache stays centered on (0,0) and spawn chunks fall outside
		// the tracked view range.
		newLevel.getChunkSource().updateViewRadius(8);
		newLevel.getChunkSource().updateViewCenter(this.spawnChunkX, this.spawnChunkZ);

		// Replay chunks that arrived before the level existed.
		PendingChunk pending;
		int replayed = 0;
		while ((pending = pendingChunks.poll()) != null) {
			PendingChunk chunk = pending;
			processLevelChunk(newLevel, chunk.x(), chunk.z(), () -> SubChunkDecoder.decode(
				io.netty.buffer.Unpooled.wrappedBuffer(chunk.data()),
				chunk.x(), chunk.z(), chunk.dimension(), chunk.subChunksLength()));
			replayed++;
		}
		if (replayed > 0) {
			BeLink.LOGGER.info("Replayed {} chunks received before world creation", replayed);
		}

		// Install skeleton chunks that finished assembling before the
		// level existed; incomplete ones stay in partialChunks.
		int completed = 0;
		for (java.util.Map.Entry<ChunkKey, SubChunkDecoder.DecodedChunk> entry
			: completedBeforeWorld.entrySet()) {
			if (completedBeforeWorld.remove(entry.getKey(), entry.getValue())) {
				installDecoded(newLevel, entry.getValue());
				completed++;
			}
		}
		if (completed > 0) {
			BeLink.LOGGER.info("Installed {} skeleton chunks assembled before world creation", completed);
		}

		// Leave the BeLink menu and show the world as chunks stream in.
		mc.gui.setScreen(null);
		BeLink.LOGGER.info("Created Java world for Bedrock session (dimension {}, {} palette blocks)",
			dimensionKey.identifier(), palette.size());
	}

	private static Holder<DimensionType> vanillaDimensionType(int dimensionId) {
		return Holder.direct(vanillaDimensionTypeInstance(dimensionId));
	}

	private static DimensionType vanillaDimensionTypeInstance(int dimensionId) {
		Holder<net.minecraft.world.level.block.Block> fire =
			BuiltInRegistries.BLOCK.wrapAsHolder(Blocks.FIRE);
		net.minecraft.core.HolderSet<net.minecraft.world.level.block.Block> infiniburn =
			net.minecraft.core.HolderSet.direct(fire);
		return switch (dimensionId) {
			case 1 -> new DimensionType(
				true, false, true, false, 8.0, 0, 256, 256, infiniburn, 0.0f,
				new DimensionType.MonsterSettings(
					net.minecraft.util.valueproviders.UniformInt.of(7, 7), 0),
				DimensionType.Skybox.NONE, net.minecraft.world.level.CardinalLighting.Type.NETHER,
				net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY,
				net.minecraft.core.HolderSet.empty(), java.util.Optional.empty());
			case 2 -> new DimensionType(
				true, false, false, true, 1.0, 0, 256, 256, infiniburn, 0.0f,
				new DimensionType.MonsterSettings(
					net.minecraft.util.valueproviders.UniformInt.of(0, 7), 0),
				DimensionType.Skybox.END, net.minecraft.world.level.CardinalLighting.Type.DEFAULT,
				net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY,
				net.minecraft.core.HolderSet.empty(), java.util.Optional.empty());
			default -> new DimensionType(
				false, true, false, false, 1.0, -64, 384, 384, infiniburn, 0.0f,
				new DimensionType.MonsterSettings(
					net.minecraft.util.valueproviders.UniformInt.of(0, 7), 0),
				DimensionType.Skybox.OVERWORLD, net.minecraft.world.level.CardinalLighting.Type.DEFAULT,
				net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY,
				net.minecraft.core.HolderSet.empty(), java.util.Optional.empty());
		};
	}

	private static volatile RegistryAccess.Frozen bridgeRegistriesCache;

	/**
	 * Registry access for the fake listener/level: the client's composite
	 * access plus fallback {@code minecraft:dimension_type} and
	 * {@code minecraft:worldgen/biome} registries. Those two are
	 * server-synced datapack registries that don't exist client-side before
	 * a Java login, but {@code ClientLevel}/{@code PalettedContainerFactory}
	 * look them up unconditionally (dimension type for the level, the plains
	 * biome as the chunk default).
	 */
	private static RegistryAccess.Frozen bridgeRegistryAccess() {
		RegistryAccess.Frozen cached = bridgeRegistriesCache;
		if (cached != null) {
			return cached;
		}
		synchronized (WorldBridge.class) {
			if (bridgeRegistriesCache != null) {
				return bridgeRegistriesCache;
			}
			RegistryAccess.Frozen base =
				net.minecraft.client.multiplayer.ClientRegistryLayer.createRegistryAccess().compositeAccess();

			MappedRegistry<Biome> biomes = new MappedRegistry<>(Registries.BIOME, com.mojang.serialization.Lifecycle.stable());
			biomes.register(Biomes.PLAINS, plainsBiome(), RegistrationInfo.BUILT_IN);

			MappedRegistry<DimensionType> dimTypes =
				new MappedRegistry<>(Registries.DIMENSION_TYPE, com.mojang.serialization.Lifecycle.stable());
			dimTypes.register(BuiltinDimensionTypes.OVERWORLD, vanillaDimensionTypeInstance(0), RegistrationInfo.BUILT_IN);
			dimTypes.register(BuiltinDimensionTypes.NETHER, vanillaDimensionTypeInstance(1), RegistrationInfo.BUILT_IN);
			dimTypes.register(BuiltinDimensionTypes.END, vanillaDimensionTypeInstance(2), RegistrationInfo.BUILT_IN);

			// Level.<init> also builds DamageSources from this access, which
			// resolves every vanilla damage type holder.
			MappedRegistry<DamageType> damageTypes =
				new MappedRegistry<>(Registries.DAMAGE_TYPE, com.mojang.serialization.Lifecycle.stable());
			for (var field : DamageTypes.class.getFields()) {
				if (!ResourceKey.class.isAssignableFrom(field.getType())) {
					continue;
				}
				try {
					@SuppressWarnings("unchecked")
					ResourceKey<DamageType> key = (ResourceKey<DamageType>) field.get(null);
					damageTypes.register(key, new DamageType(
						key.identifier().getPath(), DamageScaling.NEVER, 0.0f,
						DamageEffects.HURT, DeathMessageType.DEFAULT), RegistrationInfo.BUILT_IN);
				} catch (ReflectiveOperationException e) {
					throw new IllegalStateException("Could not register fallback damage type from " + field.getName(), e);
				}
			}

			// PauseScreen looks up the dialog registry + pause_screen_additions tag.
			MappedRegistry<net.minecraft.server.dialog.Dialog> dialogs =
				new MappedRegistry<>(Registries.DIALOG, com.mojang.serialization.Lifecycle.stable());
			dialogs.bindTags(java.util.Map.of(
				net.minecraft.tags.DialogTags.PAUSE_SCREEN_ADDITIONS, java.util.List.of(),
				net.minecraft.tags.DialogTags.QUICK_ACTIONS, java.util.List.of()));
			dialogs.freeze();

			java.util.Map<ResourceKey<? extends Registry<?>>, Registry<?>> fallbacks = java.util.Map.of(
				Registries.BIOME, biomes,
				Registries.DIMENSION_TYPE, dimTypes,
				Registries.DAMAGE_TYPE, damageTypes,
				Registries.DIALOG, dialogs);

			RegistryAccess.Frozen frozen = new RegistryAccess.Frozen() {
				@Override
				@SuppressWarnings("unchecked")
				public <E> java.util.Optional<Registry<E>> lookup(
					ResourceKey<? extends Registry<? extends E>> key) {
					Registry<?> fallback = fallbacks.get(key);
					if (fallback != null) {
						return java.util.Optional.of((Registry<E>) fallback);
					}
					return base.lookup(key);
				}

				@Override
				public java.util.stream.Stream<RegistryAccess.RegistryEntry<?>> registries() {
					return base.registries();
				}
			};
			bridgeRegistriesCache = frozen;
			return frozen;
		}
	}

	/** A vanilla-plains biome for the fallback biome registry. {@code Biome}'s constructors are private, hence reflection. */
	private static Biome plainsBiome() {
		try {
			Class<?> climateClass = Class.forName("net.minecraft.world.level.biome.Biome$ClimateSettings");
			var climateCtor = climateClass.getDeclaredConstructor(
				boolean.class, float.class, Biome.TemperatureModifier.class, float.class);
			climateCtor.setAccessible(true);
			Object climate = climateCtor.newInstance(true, 0.8f, Biome.TemperatureModifier.NONE, 0.4f);
			var biomeCtor = Biome.class.getDeclaredConstructor(
				climateClass, net.minecraft.world.attribute.EnvironmentAttributeMap.class,
				BiomeSpecialEffects.class, BiomeGenerationSettings.class);
			biomeCtor.setAccessible(true);
			BiomeSpecialEffects effects = new BiomeSpecialEffects.Builder().waterColor(0x3F76E4).build();
			return biomeCtor.newInstance(
				climate, net.minecraft.world.attribute.EnvironmentAttributeMap.EMPTY,
				effects, BiomeGenerationSettings.EMPTY);
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("Could not construct fallback plains biome", e);
		}
	}

	private static volatile boolean dataComponentsBound;

	/**
	 * Binds vanilla data components (item defaults etc.) onto the builtin
	 * registry holders, mirroring {@code RegistryDataCollector} on a real
	 * Java login. Idempotent; safe to re-run.
	 *
	 * <p>Root cause of missing inventory textures/names: every item's
	 * {@code finalizeInitializer} sets {@code ITEM_NAME} and
	 * {@code ITEM_MODEL}, and {@code ItemModelResolver} renders nothing when
	 * {@code ITEM_MODEL} is null. Binding {@code DataComponentMap.EMPTY}
	 * (the previous fallback) therefore made items invisible/unnamed and
	 * also lost {@code MAX_STACK_SIZE}/{@code MAX_DAMAGE}/rarity/food/etc.
	 * The full initializer pass needs server-synced datapack registries
	 * (dispense behaviors, jukebox songs, ...) and bound tags
	 * ({@code DamageTypeTags.IS_FIRE}, item/block/entity tags, ...) that
	 * the bare client context lacks, so {@link DataComponentBindingContext}
	 * supplies dummy registries/elements/tags for exactly those lookups.
	 * The EMPTY binding in {@link #ensureItemComponentsBound()} remains
	 * only as a last resort if the real build still fails.</p>
	 */
	private static void bindDataComponents(RegistryAccess.Frozen registries) {
		if (dataComponentsBound) {
			return;
		}
		try {
			// Mirror vanilla's multiplayer login: apply components for
			// server-synced registries, plus items (whose holders are what
			// ItemStack dereferences).
			DataComponentBindingContext context = new DataComponentBindingContext(registries);
			java.util.concurrent.atomic.AtomicInteger applied = new java.util.concurrent.atomic.AtomicInteger();
			BuiltInRegistries.DATA_COMPONENT_INITIALIZERS.build(context).forEach(pending -> {
				if (pending.key().equals(Registries.ITEM)
					|| net.minecraft.core.RegistrySynchronization.isNetworkable(pending.key())) {
					pending.apply();
					applied.incrementAndGet();
				}
			});
			var stone = BuiltInRegistries.ITEM.get(Identifier.withDefaultNamespace("stone")).orElse(null);
			if (stone == null || !stone.areComponentsBound()
				|| stone.components().get(DataComponents.ITEM_MODEL) == null) {
				throw new IllegalStateException("ITEM_MODEL still missing after data-component binding");
			}
			dataComponentsBound = true;
			BeLink.LOGGER.info("Bound vanilla data components for Bedrock world ({} registries, dummy registries: {})",
				applied.get(), context.describeDummies());
			return;
		} catch (RuntimeException e) {
			// A dummy/tag lookup was still missing something unanticipated.
			// Fall back to binding an empty component map on every
			// still-unbound item holder so that ItemStack construction
			// (inventory, recipe book) works; items bound above keep their
			// real components (ensure... only fills null holders), and a
			// later real Java login rebinds proper components.
			BeLink.LOGGER.warn("Full data-component binding unavailable ({}); binding empty item components", e.getMessage());
		}
		ensureItemComponentsBound();
	}

	/**
	 * Fallback {@link HolderLookup.Provider} wrapping the bridge registries
	 * for the data-component initializer pass. Registries/keys/tags that
	 * item initializers touch but the bare client lacks (the
	 * server-synced datapack registries in
	 * {@link RegistryDataLoader#SYNCHRONIZED_REGISTRIES} that item code
	 * references, plus unbound tags on builtin registries) are answered
	 * with benign dummy elements/tags built via the real public record
	 * constructors. {@code listRegistryKeys()} stays close to the base
	 * access (plus synchronized registries that are present in the base
	 * or have a dummy factory) so {@code build()} only materializes
	 * {@code PendingComponents} for registries we can actually look up.
	 */
	private static final class DataComponentBindingContext implements HolderLookup.Provider {
		private final HolderLookup.Provider base;
		private final Map<ResourceKey<? extends Registry<?>>, HolderLookup.RegistryLookup<?>> wrappers = new HashMap<>();
		private final Map<ResourceKey<? extends Registry<?>>, HolderLookup.RegistryLookup<?>> dummies = new HashMap<>();
		private final Set<String> warnedUnknown = new java.util.HashSet<>();

		DataComponentBindingContext(HolderLookup.Provider base) {
			this.base = base;
		}

		@Override
		public Stream<ResourceKey<? extends Registry<?>>> listRegistryKeys() {
			LinkedHashSet<ResourceKey<? extends Registry<?>>> keys =
				new LinkedHashSet<>(base.listRegistryKeys().toList());
			for (RegistryDataLoader.RegistryData<?> synced : RegistryDataLoader.SYNCHRONIZED_REGISTRIES) {
				@SuppressWarnings("unchecked")
				ResourceKey<? extends Registry<?>> key =
					(ResourceKey<? extends Registry<?>>) (ResourceKey<?>) synced.key();
				if (keys.contains(key)) {
					continue;
				}
				boolean present;
				try {
					present = base.lookup(key).isPresent();
				} catch (RuntimeException e) {
					present = false;
				}
				if (present || dummyOwnerClass(key) != null) {
					keys.add(key);
				}
			}
			return keys.stream();
		}

		@Override
		public <T> Optional<HolderLookup.RegistryLookup<T>> lookup(
			ResourceKey<? extends Registry<? extends T>> key) {
			HolderLookup.RegistryLookup<?> cached = wrappers.get(key);
			if (cached != null) {
				@SuppressWarnings("unchecked")
				HolderLookup.RegistryLookup<T> hit = (HolderLookup.RegistryLookup<T>) cached;
				return Optional.of(hit);
			}
			Optional<? extends HolderLookup.RegistryLookup<T>> primary;
			try {
				primary = base.lookup(key);
			} catch (RuntimeException e) {
				primary = Optional.empty();
			}
			HolderLookup.RegistryLookup<T> result;
			if (primary.isPresent()) {
				HolderLookup.RegistryLookup<T> delegate = primary.get();
				freezeIfPossible(delegate);
				result = new SynthesizingLookup<>(delegate);
			} else {
				result = dummyRegistry(key);
			}
			wrappers.put(key, result);
			return Optional.of(result);
		}

		String describeDummies() {
			List<String> names = dummies.keySet().stream()
				.map(k -> k.identifier().toString()).sorted().toList();
			return names.toString();
		}

		private <T> HolderLookup.RegistryLookup<T> dummyRegistry(
			ResourceKey<? extends Registry<? extends T>> key) {
			@SuppressWarnings("unchecked")
			ResourceKey<? extends Registry<T>> registryKey =
				(ResourceKey<? extends Registry<T>>) (ResourceKey<?>) key;
			MappedRegistry<T> registry = new MappedRegistry<>(registryKey,
				com.mojang.serialization.Lifecycle.stable());
			Class<?> owner = dummyOwnerClass(key);
			int registered = 0;
			if (owner != null) {
				for (ResourceKey<?> elementKey : resourceKeyFields(owner)) {
					Object value = dummyElementValue(key, elementKey);
					if (value == null) {
						continue;
					}
					@SuppressWarnings("unchecked")
					ResourceKey<T> typedKey = (ResourceKey<T>) elementKey;
					registry.register(typedKey, (T) value, RegistrationInfo.BUILT_IN);
					registered++;
				}
			}
			registry.freeze();
			registry.listElements().forEach(holder -> holder.bindComponents(DataComponentMap.EMPTY));
			SynthesizingLookup<T> lookup = new SynthesizingLookup<>(registry);
			dummies.put(key, lookup);
			if (registered == 0 && warnedUnknown.add(key.identifier().toString())) {
				BeLink.LOGGER.warn("No dummy elements known for registry {}; created empty fallback registry",
					key.identifier());
			}
			return lookup;
		}

		private static void freezeIfPossible(HolderLookup.RegistryLookup<?> lookup) {
			if (lookup instanceof MappedRegistry<?> mapped) {
				try {
					// Bridge fallback registries (damage types, biomes, ...)
					// are handed out unfrozen; freezing binds holder values
					// and empty tag sets, matching a real login's Frozen
					// access. Already-frozen builtin registries no-op.
					mapped.freeze();
				} catch (RuntimeException e) {
					BeLink.LOGGER.warn("Could not freeze registry {} for data-component binding: {}",
						mapped.key().identifier(), e.getMessage());
				}
			}
		}
	}

	/** Holder-class whose {@code ResourceKey} static fields enumerate a dummy registry's vanilla keys. */
	private static Class<?> dummyOwnerClass(ResourceKey<?> registryKey) {
		if (registryKey.equals(Registries.DISPENSE_BEHAVIOR)) {
			return DispenseBehaviorIds.class;
		}
		if (registryKey.equals(Registries.JUKEBOX_SONG)) {
			return JukeboxSongs.class;
		}
		if (registryKey.equals(Registries.DECORATED_POT_PATTERN)) {
			return DecoratedPotPatterns.class;
		}
		if (registryKey.equals(Registries.TRIM_MATERIAL)) {
			return TrimMaterials.class;
		}
		if (registryKey.equals(Registries.TRIM_PATTERN)) {
			return TrimPatterns.class;
		}
		if (registryKey.equals(Registries.BLOCK_TRANSFORMER)) {
			return BlockTransformers.class;
		}
		if (registryKey.equals(Registries.INSTRUMENT)) {
			return Instruments.class;
		}
		if (registryKey.equals(Registries.CHICKEN_VARIANT)) {
			return ChickenVariants.class;
		}
		if (registryKey.equals(Registries.BANNER_PATTERN)) {
			return BannerPatterns.class;
		}
		if (registryKey.equals(Registries.DAMAGE_TYPE)) {
			return DamageTypes.class;
		}
		return null;
	}

	/**
	 * Benign dummy element for {@code elementKey} in a datapack registry,
	 * via the element type's real public constructor; {@code null} when
	 * the registry type is not one item initializers need. A fresh
	 * instance is built per key (registries reject duplicate values).
	 */
	private static Object dummyElementValue(ResourceKey<?> registryKey, ResourceKey<?> elementKey) {
		Identifier id = elementKey.identifier();
		if (registryKey.equals(Registries.DISPENSE_BEHAVIOR)) {
			// Element type is List<DispenseBehavior>; a fresh list each
			// time (List.of() singletons would trip duplicate-value).
			return new ArrayList<>(List.of(DropItemDispenseBehavior.INSTANCE));
		}
		if (registryKey.equals(Registries.JUKEBOX_SONG)) {
			return new JukeboxSong(SoundEvents.MUSIC_DISC_13,
				Component.translatable(Util.makeDescriptionId("jukebox_song", id)), 60.0F, 1);
		}
		if (registryKey.equals(Registries.DECORATED_POT_PATTERN)) {
			return new DecoratedPotPattern(id.withSuffix("_pottery_pattern"));
		}
		if (registryKey.equals(Registries.TRIM_MATERIAL)) {
			return new TrimMaterial(Identifier.withDefaultNamespace("trim/" + id.getPath()),
				Component.translatable(Util.makeDescriptionId("trim_material", id)));
		}
		if (registryKey.equals(Registries.TRIM_PATTERN)) {
			return new TrimPattern(id,
				Component.translatable(Util.makeDescriptionId("trim_pattern", id)), false);
		}
		if (registryKey.equals(Registries.BLOCK_TRANSFORMER)) {
			return new BlockTransformer(List.of());
		}
		if (registryKey.equals(Registries.INSTRUMENT)) {
			return new Instrument(SoundEvents.GOAT_HORN_SOUND_VARIANTS.get(0), 7.0F, 256.0F, 0,
				Component.translatable(Util.makeDescriptionId("instrument", id)));
		}
		if (registryKey.equals(Registries.CHICKEN_VARIANT)) {
			String path = id.getPath();
			Identifier texture = Identifier.withDefaultNamespace("entity/chicken/" + path);
			return new ChickenVariant(
				new ModelAndTexture<>(ChickenVariant.ModelType.NORMAL, texture),
				new ClientAsset.ResourceTexture(
					Identifier.withDefaultNamespace("entity/chicken/" + path + "_baby")),
				SpawnPrioritySelectors.EMPTY);
		}
		if (registryKey.equals(Registries.BANNER_PATTERN)) {
			return new BannerPattern(id, "block.minecraft.banner." + id.toShortLanguageKey());
		}
		if (registryKey.equals(Registries.DAMAGE_TYPE)) {
			// Mirrors the bridgeRegistryAccess fallback damage types.
			return new DamageType(id.getPath(), DamageScaling.NEVER, 0.0F,
				DamageEffects.HURT, DeathMessageType.DEFAULT);
		}
		return null;
	}

	@SuppressWarnings("unchecked")
	private static List<ResourceKey<?>> resourceKeyFields(Class<?> owner) {
		Map<String, ResourceKey<?>> byIdentifier = new LinkedHashMap<>();
		for (Field field : owner.getFields()) {
			if (!ResourceKey.class.isAssignableFrom(field.getType())) {
				continue;
			}
			try {
				ResourceKey<?> value = (ResourceKey<?>) field.get(null);
				if (value != null) {
					// Dedup aliases (e.g. ChickenVariants.DEFAULT == TEMPERATE).
					byIdentifier.putIfAbsent(value.identifier().toString(), value);
				}
			} catch (ReflectiveOperationException e) {
				BeLink.LOGGER.warn("Could not read resource key field {} of {}: {}",
					field.getName(), owner.getSimpleName(), e.getMessage());
			}
		}
		return List.copyOf(byIdentifier.values());
	}

	/**
	 * RegistryLookup wrapper that synthesizes unbound tags and (for
	 * registries with a dummy factory) missing elements. Tag synthesis
	 * builds a real bound {@link HolderSet.Named} via reflection — its
	 * constructor and {@code bind} are package-private — containing a
	 * best-effort holder (preferred element for known tags such as
	 * {@code is_fire}/{@code pattern_item/flower}, else the last tag path
	 * segment as an element key, else the first non-air element), so
	 * consumers like {@code DamageResistant}/{@code Repairable}/
	 * {@code Tool.Rule} can iterate it safely. Semantics are display-only
	 * in this bridge (gameplay is Bedrock-server-authoritative).
	 */
	private static final class SynthesizingLookup<T> implements HolderLookup.RegistryLookup.Delegate<T> {
		private final HolderLookup.RegistryLookup<T> parent;
		private final Map<TagKey<T>, HolderSet.Named<T>> syntheticTags = new HashMap<>();
		private final Map<ResourceKey<T>, Holder.Reference<T>> syntheticElements = new HashMap<>();

		SynthesizingLookup(HolderLookup.RegistryLookup<T> parent) {
			this.parent = parent;
		}

		@Override
		public HolderLookup.RegistryLookup<T> parent() {
			return parent;
		}

		@Override
		public Optional<Holder.Reference<T>> get(ResourceKey<T> id) {
			Optional<Holder.Reference<T>> found;
			try {
				found = parent.get(id);
			} catch (RuntimeException e) {
				found = Optional.empty();
			}
			if (found.isPresent()) {
				return found;
			}
			Holder.Reference<T> cached = syntheticElements.get(id);
			if (cached != null) {
				return Optional.of(cached);
			}
			Object dummy = dummyElementValue(key(), id);
			if (dummy == null) {
				return Optional.empty();
			}
			Holder.Reference<T> reference = Holder.Reference.createStandAlone(parent, id);
			bindValue(reference, dummy);
			bindNoTags(reference);
			reference.bindComponents(DataComponentMap.EMPTY);
			syntheticElements.put(id, reference);
			return Optional.of(reference);
		}

		@Override
		public Optional<HolderSet.Named<T>> get(TagKey<T> id) {
			Optional<HolderSet.Named<T>> found;
			try {
				found = parent.get(id);
			} catch (RuntimeException e) {
				// Unfrozen registries throw "Tags not bound" here.
				found = Optional.empty();
			}
			if (found.isPresent()) {
				return found;
			}
			return Optional.of(syntheticTag(id));
		}

		@Override
		public Stream<Holder.Reference<T>> listElements() {
			Stream<Holder.Reference<T>> elements;
			try {
				elements = parent.listElements();
			} catch (RuntimeException e) {
				elements = Stream.empty();
			}
			if (syntheticElements.isEmpty()) {
				return elements;
			}
			return Stream.concat(elements, new ArrayList<>(syntheticElements.values()).stream());
		}

		@Override
		public Stream<HolderSet.Named<T>> listTags() {
			Stream<HolderSet.Named<T>> tags;
			try {
				tags = parent.listTags();
			} catch (RuntimeException e) {
				tags = Stream.empty();
			}
			if (syntheticTags.isEmpty()) {
				return tags;
			}
			return Stream.concat(tags, new ArrayList<>(syntheticTags.values()).stream());
		}

		private HolderSet.Named<T> syntheticTag(TagKey<T> tag) {
			HolderSet.Named<T> cached = syntheticTags.get(tag);
			if (cached != null) {
				return cached;
			}
			HolderSet.Named<T> named = createNamed(parent, tag, tagContents(tag));
			syntheticTags.put(tag, named);
			return named;
		}

		private List<Holder<T>> tagContents(TagKey<T> tag) {
			List<Holder<T>> contents = new ArrayList<>();
			for (String candidate : candidateElementPaths(tag.location().getPath())) {
				ResourceKey<T> candidateKey =
					ResourceKey.create(tag.registry(), Identifier.withDefaultNamespace(candidate));
				this.get(candidateKey).ifPresent(holder -> {
					if (!contents.contains(holder)) {
						contents.add(holder);
					}
				});
				if (!contents.isEmpty()) {
					return contents;
				}
			}
			try {
				Holder.Reference<T> first = null;
				for (var holder : parent.listElements().toList()) {
					if (first == null) {
						first = (Holder.Reference<T>) holder;
					}
					if (!"air".equals(holder.key().identifier().getPath())) {
						contents.add(holder);
						return contents;
					}
				}
				if (first != null) {
					contents.add(first);
				}
			} catch (RuntimeException ignored) {
				// Empty contents: consumers iterate an empty set safely.
			}
			return contents;
		}

		private static List<String> candidateElementPaths(String tagPath) {
			return switch (tagPath) {
				case "is_fire" -> List.of("in_fire", "on_fire");
				case "is_explosion" -> List.of("explosion", "player_explosion");
				default -> {
					int slash = tagPath.lastIndexOf('/');
					yield slash >= 0 ? List.of(tagPath.substring(slash + 1)) : List.of();
				}
			};
		}

		private static <E> HolderSet.Named<E> createNamed(HolderOwner<E> owner, TagKey<E> tag,
			List<Holder<E>> contents) {
			try {
				var ctor = HolderSet.Named.class.getDeclaredConstructor(HolderOwner.class, TagKey.class);
				ctor.setAccessible(true);
				@SuppressWarnings("unchecked")
				HolderSet.Named<E> named = (HolderSet.Named<E>) ctor.newInstance(owner, tag);
				var bind = HolderSet.Named.class.getDeclaredMethod("bind", List.class);
				bind.setAccessible(true);
				bind.invoke(named, List.copyOf(contents));
				return named;
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException("Could not create synthetic tag " + tag, e);
			}
		}

		private static void bindValue(Holder.Reference<?> reference, Object value) {
			try {
				var method = Holder.Reference.class.getDeclaredMethod("bindValue", Object.class);
				method.setAccessible(true);
				method.invoke(reference, value);
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException("Could not bind dummy element value", e);
			}
		}

		private static void bindNoTags(Holder.Reference<?> reference) {
			try {
				var method = Holder.Reference.class.getDeclaredMethod("bindTags", Collection.class);
				method.setAccessible(true);
				method.invoke(reference, List.of());
			} catch (ReflectiveOperationException e) {
				throw new IllegalStateException("Could not bind dummy element tags", e);
			}
		}
	}

	private static void ensureItemComponentsBound() {
		try {
			var field = Holder.Reference.class.getDeclaredField("components");
			field.setAccessible(true);
			java.util.concurrent.atomic.AtomicInteger bound = new java.util.concurrent.atomic.AtomicInteger();
			BuiltInRegistries.ITEM.listElements().forEach(ref -> {
				try {
					if (field.get(ref) == null) {
						field.set(ref, net.minecraft.core.component.DataComponentMap.EMPTY);
						bound.incrementAndGet();
					}
				} catch (ReflectiveOperationException ignored) {
				}
			});
			dataComponentsBound = true;
			BeLink.LOGGER.info("Bound empty data components on {} item holders", bound.get());
		} catch (ReflectiveOperationException e) {
			BeLink.LOGGER.warn("Could not bind item data components (inventory may fail): {}", e.getMessage());
		}
	}

	/**
	 * Vanilla sets {@code clientLoaded} after the level-load tracker
	 * reports ready following login. {@code LocalPlayer.tick()} gates
	 * <em>all</em> local input/physics on it, so without this the player
	 * never ticks (no gravity, no movement keys) in the fake world.
	 */
	private static void initListenerLoaded(ClientPacketListener listener) {
		Class<?> cls = listener.getClass();
		while (cls != null) {
			try {
				var field = cls.getDeclaredField("clientLoaded");
				field.setAccessible(true);
				field.setBoolean(listener, true);
				return;
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (ReflectiveOperationException e) {
				BeLink.LOGGER.warn("Could not mark fake listener client-loaded (player will not tick): {}", e.getMessage());
				return;
			}
		}
		BeLink.LOGGER.warn("clientLoaded field not found on fake listener (player will not tick)");
	}

	/**
	 * The fake listener never receives a brand packet, leaving serverBrand
	 * null — which the F3 debug overlay dereferences (DebugEntryTps).
	 */
	private static void initListenerBrand(ClientPacketListener listener) {
		Class<?> cls = listener.getClass();
		while (cls != null) {
			try {
				var field = cls.getDeclaredField("serverBrand");
				field.setAccessible(true);
				field.set(listener, "BeLink");
				return;
			} catch (NoSuchFieldException e) {
				cls = cls.getSuperclass();
			} catch (ReflectiveOperationException e) {
				BeLink.LOGGER.warn("Could not set server brand on fake listener: {}", e.getMessage());
				return;
			}
		}
	}

	private void installChunk(ClientLevel level, LevelChunk tempChunk, int x, int z) {
		if (ownedLevel != level) {
			return;
		}
		ClientChunkCache chunkSource = level.getChunkSource();
		var packetData = new ClientboundLevelChunkPacketData(tempChunk);
		LevelChunk installed = chunkSource.replaceWithPacketData(x, z, packetData);
		level.setSectionRangeDirty(x << 4, level.getMinY(), z << 4, (x << 4) + 15, level.getMaxY(), (z << 4) + 15);
		if (installedChunkLogs.incrementAndGet() <= 3 || (x == spawnChunkX && z == spawnChunkZ)) {
			int nonEmpty = 0;
			if (installed != null) {
				for (LevelChunkSection section : installed.getSections()) {
					if (!section.hasOnlyAir()) {
						nonEmpty++;
					}
				}
			}
			BeLink.LOGGER.info("Installed chunk {} {}: {} non-empty sections (result {})",
				x, z, nonEmpty, installed != null ? "ok" : "null (out of view range?)");
		}
		level.queueLightUpdate(() -> applyFullbrightLight(level, x, z));
	}

	private void applyFullbrightLight(ClientLevel level, int x, int z) {
		LevelChunk chunk = level.getChunkSource().getChunk(x, z, false);
		if (chunk == null) {
			return;
		}
		LevelLightEngine lightEngine = level.getChunkSource().getLightEngine();
		byte[] fullBright = new byte[2048];
		Arrays.fill(fullBright, (byte) 0xFF);
		LevelChunkSection[] sections = chunk.getSections();
		ChunkPos chunkPos = chunk.getPos();
		for (int sectionIndex = 0; sectionIndex < sections.length; sectionIndex++) {
			int sectionY = level.getSectionYFromSectionIndex(sectionIndex);
			net.minecraft.core.SectionPos sectionPos = net.minecraft.core.SectionPos.of(chunkPos, sectionY);
			lightEngine.queueSectionData(LightLayer.SKY, sectionPos, new DataLayer(Arrays.copyOf(fullBright, fullBright.length)));
			lightEngine.queueSectionData(LightLayer.BLOCK, sectionPos, null);
			lightEngine.updateSectionStatus(sectionPos, sections[sectionIndex].hasOnlyAir());
		}
		lightEngine.setLightEnabled(chunkPos, true);
		level.setSectionRangeDirty(x - 1, level.getMinSectionY(), z - 1, x + 1, level.getMaxSectionY(), z + 1);
	}

	// --- Chunk building (Netty thread, chunk not yet published) -------------------

	private BedrockBlockState resolve(BlockPalette pal, int runtimeId) {
		return hashedIds ? pal.getByHash(runtimeId) : pal.get(runtimeId);
	}

	private LevelChunk buildChunk(ClientLevel level, SubChunkDecoder.DecodedChunk decoded) {
		LevelChunk chunk = new LevelChunk(level, new ChunkPos(decoded.chunkX(), decoded.chunkZ()));
		BlockPalette pal = palette;
		int baseX = decoded.chunkX() * 16;
		int baseZ = decoded.chunkZ() * 16;
		int nonAir = 0;
		int unknown = 0;
		int minSectionY = level.getMinSectionY();
		int maxSectionY = level.getMaxSectionY();
		for (SubChunkDecoder.DecodedSubChunk sub : decoded.subChunks()) {
			if (sub.sectionY() < minSectionY || sub.sectionY() > maxSectionY) {
				continue;
			}
			int sectionBaseY = sub.sectionY() * 16;
			for (int cell = 0; cell < SubChunkDecoder.CELLS_PER_SUBCHUNK; cell++) {
				int localX = cell >> 8;
				int localZ = (cell >> 4) & 0xF;
				int localY = cell & 0xF;
				int runtimeId = sub.layers().get(0)[cell];
				BedrockBlockState bedrock = resolve(pal, runtimeId);
				if ("minecraft:unknown".equals(bedrock.name())) {
					unknown++;
				}
				if (sub.layers().size() > 1 && BlockTranslator.isAir(bedrock)) {
					// Waterlogged/fluid layer only: surface the fluid block.
					BedrockBlockState fluid = resolve(pal, sub.layers().get(1)[cell]);
					String fluidJava = fluid.name().toLowerCase(java.util.Locale.ROOT);
					if (fluidJava.contains("lava") || fluidJava.contains("water")) {
						setTempBlock(chunk, baseX + localX, sectionBaseY + localY, baseZ + localZ,
							safeTranslate(fluid));
					}
					continue;
				}
				if (BlockTranslator.isAir(bedrock)) {
					continue;
				}
				BlockState javaState = safeTranslate(bedrock);
				if (javaState != Blocks.AIR.defaultBlockState()) {
					setTempBlock(chunk, baseX + localX, sectionBaseY + localY, baseZ + localZ, javaState);
					nonAir++;
				}
			}
		}
		if (builtChunkLogs.incrementAndGet() <= 3
			|| (decoded.chunkX() == spawnChunkX && decoded.chunkZ() == spawnChunkZ)) {
			BeLink.LOGGER.info("Built chunk {} {}: nonAirBlocks={} unknownStates={}",
				decoded.chunkX(), decoded.chunkZ(), nonAir, unknown);
		}
		return chunk;
	}

	private static BlockState safeTranslate(BedrockBlockState bedrock) {
		try {
			return BlockTranslator.translate(bedrock);
		} catch (RuntimeException e) {
			return Blocks.STONE.defaultBlockState();
		}
	}

	/**
	 * Sets a block on the unpublished temp chunk. This deliberately avoids
	 * {@link LevelChunk#setBlockState}: that also pokes the live level's
	 * light engine and chunk source, which races the render thread when
	 * called from Netty threads (corrupted light sets / index errors).
	 * Section-level writes maintain the section block counts, and the
	 * temp chunk's own heightmaps are updated so the installed chunk
	 * inherits sensible values through the packet-data copy.
	 */
	private static void setTempBlock(LevelChunk chunk, int x, int y, int z, BlockState state) {
		int sectionIndex = chunk.getSectionIndex(y);
		LevelChunkSection[] sections = chunk.getSections();
		if (sectionIndex < 0 || sectionIndex >= sections.length) {
			return;
		}
		int localX = x & 15;
		int localY = y & 15;
		int localZ = z & 15;
		sections[sectionIndex].setBlockState(localX, localY, localZ, state, false);
		net.minecraft.world.level.levelgen.Heightmap.Types[] types = {
			net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING,
			net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING_NO_LEAVES,
			net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR,
			net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE
		};
		for (var type : types) {
			var heightmap = chunk.getHeightmap(type);
			if (heightmap != null) {
				heightmap.update(localX, y, localZ, state);
			}
		}
	}

	// --- Movement reporting (render thread, per tick) ------------------------------

	private void tickMovement(Minecraft client) {
		LocalPlayer p = player;
		ClientLevel level = ownedLevel;
		if (p == null || level == null || client.level != level) {
			return;
		}
		flushStalePartials();
		if (awaitingSpawnSettle) {
			var chunkPos = p.chunkPosition();
			boolean chunkReady = level.getChunkSource().getChunk(chunkPos.x(), chunkPos.z(), false) != null;
			if (chunkReady || authTick > 200) {
				p.setNoGravity(false);
				awaitingSpawnSettle = false;
				BeLink.LOGGER.info("Spawn settle complete (chunkReady={} tick={} posY={})",
					chunkReady, authTick, p.getY());
			}
		}
		// Belt-and-braces: never leave a stale death screen up once alive.
		if (client.gui != null && client.gui.screen() instanceof net.minecraft.client.gui.screens.DeathScreen
			&& p.getHealth() > 0.0F) {
			client.gui.setScreen(null);
		}
		if (authTick % 100 == 0) {
			var currentDelta = p.getDeltaMovement();
			BeLink.LOGGER.info("Movement diag tick={} pos=({},{},{}) delta=({},{},{}) onGround={} ticking={} sprint={} teleportAck={} eyeOffset={}",
				authTick, p.getX(), p.getY(), p.getZ(), currentDelta.x, currentDelta.y, currentDelta.z,
				p.onGround(), level.isTickingEntity(p), p.isSprinting(), teleportAckPackets, eyeOffset);
		}
		PlayerAuthInputPacket packet = new PlayerAuthInputPacket();
		// Bedrock wire position = Java feet position + detected eye offset.
		packet.setPosition(Vector3f.from((float) p.getX(), (float) (p.getY() + eyeOffset), (float) p.getZ()));
		// Rotation is (pitch, yaw, headYaw).
		packet.setRotation(Vector3f.from(p.getXRot(), p.getYRot(), p.getYRot()));
		var delta = p.getDeltaMovement();
		packet.setDelta(Vector3f.from((float) delta.x, (float) delta.y, (float) delta.z));

		// Input flags/vectors from the live Java input state. Bedrock
		// convention: raw move X is positive for left, Y positive forward.
		var keys = p.input != null ? p.input.keyPresses : null;
		boolean forward = keys != null && keys.forward();
		boolean backward = keys != null && keys.backward();
		boolean left = keys != null && keys.left();
		boolean right = keys != null && keys.right();
		boolean jump = keys != null && keys.jump();
		boolean sneak = keys != null && keys.shift();
		float strafe = (left ? 1.0f : 0.0f) - (right ? 1.0f : 0.0f);
		float forwardMove = (forward ? 1.0f : 0.0f) - (backward ? 1.0f : 0.0f);
		packet.setMotion(Vector2f.from(strafe, forwardMove));
		packet.setAnalogMoveVector(Vector2f.from(0.0f, 0.0f));
		packet.setRawMoveVector(Vector2f.from(strafe, forwardMove));
		packet.setInteractRotation(Vector2f.from(p.getXRot(), p.getYRot()));
		packet.setVehicleRotation(Vector2f.from(0.0f, 0.0f));
		var look = p.getLookAngle();
		packet.setCameraOrientation(Vector3f.from((float) look.x, (float) look.y, (float) look.z));
		packet.setVrGazeDirection(Vector3f.ZERO);

		java.util.Set<PlayerAuthInputData> inputData = java.util.EnumSet.noneOf(PlayerAuthInputData.class);
		if (forward && left) {
			inputData.add(PlayerAuthInputData.UP_LEFT);
		} else if (forward && right) {
			inputData.add(PlayerAuthInputData.UP_RIGHT);
		} else if (backward && left) {
			inputData.add(PlayerAuthInputData.DOWN_LEFT);
		} else if (backward && right) {
			inputData.add(PlayerAuthInputData.DOWN_RIGHT);
		} else {
			if (forward) inputData.add(PlayerAuthInputData.UP);
			if (backward) inputData.add(PlayerAuthInputData.DOWN);
			if (left) inputData.add(PlayerAuthInputData.LEFT);
			if (right) inputData.add(PlayerAuthInputData.RIGHT);
		}
		if (jump) {
			inputData.add(PlayerAuthInputData.JUMPING);
		}
		boolean sprinting = p.isSprinting();
		if (sprinting) {
			inputData.add(PlayerAuthInputData.SPRINTING);
		}
		if (sprinting && !wasSprinting) {
			inputData.add(PlayerAuthInputData.START_SPRINTING);
		}
		if (!sprinting && wasSprinting) {
			inputData.add(PlayerAuthInputData.STOP_SPRINTING);
		}
		wasSprinting = sprinting;
		if (sneak) {
			inputData.add(PlayerAuthInputData.SNEAKING);
		}
		if (sneak && !wasSneaking) {
			inputData.add(PlayerAuthInputData.START_SNEAKING);
		}
		if (!sneak && wasSneaking) {
			inputData.add(PlayerAuthInputData.STOP_SNEAKING);
		}
		wasSneaking = sneak;
		boolean swimming = p.isSwimming();
		if (swimming && !wasSwimming) {
			inputData.add(PlayerAuthInputData.START_SWIMMING);
		}
		if (!swimming && wasSwimming) {
			inputData.add(PlayerAuthInputData.STOP_SWIMMING);
		}
		wasSwimming = swimming;
		// Jump-initiated event (server fires jump/exhaustion handling) and
		// vertical intent while swimming or flying.
		if (jump && !wasJumping && p.onGround()) {
			inputData.add(PlayerAuthInputData.START_JUMPING);
		}
		wasJumping = jump;
		boolean flying = p.getAbilities().flying;
		boolean inWater = p.isInWater();
		if (jump && (swimming || flying || inWater)) {
			inputData.add(PlayerAuthInputData.WANT_UP);
		}
		if (sneak && (swimming || flying || inWater)) {
			inputData.add(PlayerAuthInputData.WANT_DOWN);
		}
		if (flying && !wasFlying) {
			inputData.add(PlayerAuthInputData.START_FLYING);
		}
		if (!flying && wasFlying) {
			inputData.add(PlayerAuthInputData.STOP_FLYING);
		}
		wasFlying = flying;
		if (teleportAckPackets > 0) {
			inputData.add(PlayerAuthInputData.HANDLE_TELEPORT);
			teleportAckPackets--;
		}
		// PlayerAuthInputData flags live in the packet's mutable set.
		packet.getInputData().addAll(inputData);
		packet.setInputMode(InputMode.MOUSE);
		packet.setPlayMode(ClientPlayMode.NORMAL);
		packet.setInputInteractionModel(InputInteractionModel.CLASSIC);
		packet.setPredictedVehicle(0L);
		packet.setTick(authTick++);
		BedrockConnectionManager mgr = manager;
		if (mgr != null) {
			// Block break/place actions, hotbar sync and drop detection
			// piggyback on this auth-input packet (render thread).
			InteractionBridge bridge = interactionBridge;
			if (bridge != null) {
				try {
					bridge.appendTo(packet);
				} catch (RuntimeException e) {
					if (!interactionWarned) {
						interactionWarned = true;
						BeLink.LOGGER.warn("InteractionBridge failed: {}", e.getMessage());
					}
				}
			}
			// Inventory click/drag sync (legacy transactions vs server snapshot).
			InventoryClickBridge clickBridge = inventoryClickBridge;
			if (clickBridge != null) {
				clickBridge.tick(client);
			}
			// Entity attacks (swing animations + ITEM_USE_ON_ENTITY transactions).
			AttackBridge attacks = attackBridge;
			if (attacks != null) {
				try {
					attacks.appendTo(packet);
				} catch (RuntimeException e) {
					if (!attackWarned) {
						attackWarned = true;
						BeLink.LOGGER.warn("AttackBridge failed: {}", e.getMessage());
					}
				}
			}
			mgr.sendPacket(packet);
			if (!sentInitialized) {
				// Vanilla clients send these right after StartGame: the
				// initialized handshake, then a chunk-radius request.
				// (The pre-StartGame radius request we send during resource
				// packs is ignored by servers whose gameplay handler is
				// only installed after login, hence no ChunkRadiusUpdated
				// and no chunk streaming until now.)
				sentInitialized = true;
				org.cloudburstmc.protocol.bedrock.packet.SetLocalPlayerAsInitializedPacket initialized =
					new org.cloudburstmc.protocol.bedrock.packet.SetLocalPlayerAsInitializedPacket();
				initialized.setRuntimeEntityId(runtimeEntityId);
				mgr.sendPacket(initialized);
				org.cloudburstmc.protocol.bedrock.packet.RequestChunkRadiusPacket radius =
					new org.cloudburstmc.protocol.bedrock.packet.RequestChunkRadiusPacket();
				radius.setRadius(8);
				radius.setMaxRadius(32);
				mgr.sendPacket(radius);
				BeLink.LOGGER.info("Sent SetLocalPlayerAsInitialized (runtimeId {}) + chunk radius request", runtimeEntityId);
			}
			// NOTE: NetworkChunkPublisherUpdatePacket is server->client only
			// (recipient=CLIENT in the codec); sending it client->server
			// gets the connection dropped with a DecoderException on
			// Cloudburst-family servers. Chunk streaming is driven by the
			// server from our auth-input positions instead.
			if (!loggedMovementSent) {
				loggedMovementSent = true;
				BeLink.LOGGER.info("Sending PlayerAuthInput to Bedrock server");
			}
		}
	}

	// --- Teardown -------------------------------------------------------------------

	private void teardownLevelOnly() {
		// NOTE: pending/partial/completed chunk state is deliberately kept:
		// createWorld0 calls this before replaying chunks that arrived
		// before the level existed. Full cleanup happens in teardown().
		ClientLevel old = ownedLevel;
		ownedLevel = null;
		player = null;
		listener = null;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null && old != null && mc.level == old) {
			mc.setLevel(null);
		}
	}

	private void teardown() {
		pendingChunks.clear();
		partialChunks.clear();
		requestedShells.clear();
		completedBeforeWorld.clear();
		teleportAckPackets = 0;
		pendingTeleport = null;
		wasSprinting = false;
		wasSneaking = false;
		wasSwimming = false;
		wasJumping = false;
		wasFlying = false;
		awaitingSpawnSettle = false;
		if (ownedLevel == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		ClientLevel old = ownedLevel;
		ownedLevel = null;
		player = null;
		listener = null;
		if (mc != null && mc.level == old) {
			mc.disconnectFromWorld(Component.translatable("disconnect.disconnected"));
		}
	}

	/**
	 * A Java-protocol connection that goes nowhere: the fake packet listener
	 * requires a Connection, but all real traffic goes over the Bedrock
	 * session. Sends are dropped (LocalPlayer sends movement packets here
	 * every tick; the bridge sends Bedrock auth-input separately) — except
	 * chat/command packets, which are bridged to Bedrock chat/command
	 * packets so the player can talk and run server commands.
	 */
	static final class DiscardConnection extends Connection {
		private final BedrockConnectionManager manager;
		private final java.util.function.LongSupplier runtimeEntityId;
		private final java.util.UUID playerUuid;
		private final String playerName;

		DiscardConnection(BedrockConnectionManager manager, java.util.function.LongSupplier runtimeEntityId,
			java.util.UUID playerUuid, String playerName) {
			super(PacketFlow.CLIENTBOUND);
			this.manager = manager;
			this.runtimeEntityId = runtimeEntityId;
			this.playerUuid = playerUuid;
			this.playerName = playerName;
		}

		private void bridgeChat(Packet<?> packet) {
			long runtimeId = runtimeEntityId.getAsLong();
			if (packet instanceof net.minecraft.network.protocol.game.ServerboundChatPacket chat) {
				ChatCommandBridge.sendChat(manager, runtimeId, playerUuid, playerName, chat.message());
			} else if (packet instanceof net.minecraft.network.protocol.game.ServerboundChatCommandPacket cmd) {
				// ChatScreen strips the leading slash before sending; Bedrock wants it back.
				ChatCommandBridge.sendChat(manager, runtimeId, playerUuid, playerName, "/" + cmd.command());
			} else if (packet instanceof net.minecraft.network.protocol.game.ServerboundChatCommandSignedPacket signed) {
				ChatCommandBridge.sendChat(manager, runtimeId, playerUuid, playerName, "/" + signed.command());
			}
			// everything else: dropped, as before
		}

		@Override
		public void send(Packet<?> packet) {
			bridgeChat(packet);
		}

		@Override
		public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
			bridgeChat(packet);
		}
	}
}
