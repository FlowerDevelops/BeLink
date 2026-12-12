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
import net.minecraft.core.Holder;
import net.minecraft.core.Registry;
import net.minecraft.core.MappedRegistry;
import net.minecraft.core.RegistrationInfo;
import net.minecraft.core.RegistryAccess;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.Connection;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.Packet;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundLevelChunkPacketData;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.ServerLinks;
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
import org.cloudburstmc.protocol.bedrock.data.ClientPlayMode;
import org.cloudburstmc.protocol.bedrock.data.InputInteractionModel;
import org.cloudburstmc.protocol.bedrock.data.InputMode;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.protocol.bedrock.packet.LevelChunkPacket;
import org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket;
import org.cloudburstmc.protocol.bedrock.packet.StartGamePacket;
import org.jspecify.annotations.Nullable;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;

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

	// Chunk diagnostics (also used to spot spawn-area problems in user logs).
	private volatile int spawnChunkX = Integer.MIN_VALUE;
	private volatile int spawnChunkZ = Integer.MIN_VALUE;
	private final java.util.concurrent.atomic.AtomicInteger builtChunkLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicInteger installedChunkLogs = new java.util.concurrent.atomic.AtomicInteger();
	private final java.util.concurrent.atomic.AtomicBoolean loggedFirstDecoded = new java.util.concurrent.atomic.AtomicBoolean();
	private volatile boolean loggedMovementSent;
	private int lastPublisherChunkX = Integer.MIN_VALUE;
	private int lastPublisherChunkZ = Integer.MIN_VALUE;
	private int lastPublisherRadius = -1;
	private volatile long runtimeEntityId;
	private volatile boolean sentInitialized;

	private BedrockConnectionManager manager;

	public void register(BedrockConnectionManager manager) {
		this.manager = manager;
		manager.setListener(this);
		ClientTickEvents.END_CLIENT_TICK.register(client -> tickMovement(client));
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
		LevelChunk tempChunk;
		try {
			SubChunkDecoder.DecodedChunk decoded = supplier.get();
			if (loggedFirstDecoded.compareAndSet(false, true) && !decoded.subChunks().isEmpty()) {
				var subs = decoded.subChunks();
				BeLink.LOGGER.info("First chunk {} {}: {} subchunks sectionY {}..{} layers[0]={}",
					x, z, subs.size(), subs.get(0).sectionY(), subs.get(subs.size() - 1).sectionY(),
					subs.get(0).layers().size());
			}
			tempChunk = buildChunk(level, decoded);
		} catch (RuntimeException e) {
			BeLink.LOGGER.warn("Could not decode Bedrock chunk {} {}: {}", x, z, e.getMessage());
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		mc.execute(() -> installChunk(level, tempChunk, x, z));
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
		installedChunkLogs.set(0);
		loggedFirstDecoded.set(false);
		sentInitialized = false;
		lastPublisherChunkX = Integer.MIN_VALUE;
		lastPublisherChunkZ = Integer.MIN_VALUE;
		lastPublisherRadius = -1;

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

		DiscardConnection connection = new DiscardConnection();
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
		for (SubChunkDecoder.DecodedSubChunk sub : decoded.subChunks()) {
			int sectionBaseY = sub.sectionY() * 16;
			for (int cell = 0; cell < SubChunkDecoder.CELLS_PER_SUBCHUNK; cell++) {
				int localX = cell >> 8;
				int localZ = (cell >> 4) & 0xF;
				int localY = cell & 0xF;
				BlockPos pos = new BlockPos(baseX + localX, sectionBaseY + localY, baseZ + localZ);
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
						chunk.setBlockState(pos, BlockTranslator.translate(fluid), 0);
					}
					continue;
				}
				if (BlockTranslator.isAir(bedrock)) {
					continue;
				}
				BlockState javaState;
				try {
					javaState = BlockTranslator.translate(bedrock);
				} catch (RuntimeException e) {
					javaState = Blocks.STONE.defaultBlockState();
				}
				if (javaState != Blocks.AIR.defaultBlockState()) {
					chunk.setBlockState(pos, javaState, 0);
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

	// --- Movement reporting (render thread, per tick) ------------------------------

	private void tickMovement(Minecraft client) {
		LocalPlayer p = player;
		ClientLevel level = ownedLevel;
		if (p == null || level == null || client.level != level) {
			return;
		}
		PlayerAuthInputPacket packet = new PlayerAuthInputPacket();
		packet.setPosition(Vector3f.from((float) p.getX(), (float) p.getY(), (float) p.getZ()));
		packet.setRotation(Vector3f.from(p.getXRot(), p.getYRot(), 0.0f));
		var delta = p.getDeltaMovement();
		packet.setDelta(Vector3f.from((float) delta.x, (float) delta.y, (float) delta.z));
		packet.setMotion(Vector2f.from(0.0f, 0.0f));
		packet.setAnalogMoveVector(Vector2f.from(0.0f, 0.0f));
		packet.setRawMoveVector(Vector2f.from(0.0f, 0.0f));
		packet.setInteractRotation(Vector2f.from(0.0f, 0.0f));
		packet.setVehicleRotation(Vector2f.from(0.0f, 0.0f));
		packet.setCameraOrientation(Vector3f.from(p.getXRot(), p.getYRot(), 0.0f));
		packet.setVrGazeDirection(Vector3f.ZERO);
		packet.setInputMode(InputMode.MOUSE);
		packet.setPlayMode(ClientPlayMode.NORMAL);
		packet.setInputInteractionModel(InputInteractionModel.CLASSIC);
		packet.setPredictedVehicle(0L);
		packet.setTick(authTick++);
		BedrockConnectionManager mgr = manager;
		if (mgr != null) {
			mgr.sendPacket(packet);
			if (!sentInitialized) {
				// Tell the server the local player is initialized (vanilla
				// clients send this right after StartGame). Servers gate
				// chunk streaming on it, and publisher updates sent before
				// initialization get the connection dropped on CubeCraft.
				sentInitialized = true;
				org.cloudburstmc.protocol.bedrock.packet.SetLocalPlayerAsInitializedPacket initialized =
					new org.cloudburstmc.protocol.bedrock.packet.SetLocalPlayerAsInitializedPacket();
				initialized.setRuntimeEntityId(runtimeEntityId);
				mgr.sendPacket(initialized);
				BeLink.LOGGER.info("Sent SetLocalPlayerAsInitialized (runtimeId {})", runtimeEntityId);
			}
			// Modern Bedrock servers stream chunks around the client's
			// chunk-publisher position; without this update many servers
			// never send LevelChunkPackets at all. Send only on chunk change
			// (like the vanilla client), at the server-granted radius.
			int pubChunkX = p.blockPosition().getX() >> 4;
			int pubChunkZ = p.blockPosition().getZ() >> 4;
			// Publisher radius is in BLOCKS (servers send chunkRadius << 4);
			// a radius of a few blocks computes to a zero-chunk view on
			// some servers and gets the connection dropped. Also delay the
			// first publisher update ~1s: sending it in the very first tick
			// gets the connection dropped on CubeCraft.
			int pubRadius = (mgr.getChunkRadius() > 0 ? mgr.getChunkRadius() : 4) << 4;
			if (authTick > 20 && (pubChunkX != lastPublisherChunkX || pubChunkZ != lastPublisherChunkZ || pubRadius != lastPublisherRadius)) {
				lastPublisherChunkX = pubChunkX;
				lastPublisherChunkZ = pubChunkZ;
				lastPublisherRadius = pubRadius;
				NetworkChunkPublisherUpdatePacket publisher = new NetworkChunkPublisherUpdatePacket();
				publisher.setPosition(Vector3i.from(p.blockPosition().getX(), p.blockPosition().getY(), p.blockPosition().getZ()));
				publisher.setRadius(pubRadius);
				mgr.sendPacket(publisher);
				BeLink.LOGGER.info("Sent chunk publisher update at {} radius {}", publisher.getPosition(), pubRadius);
			}
			if (!loggedMovementSent) {
				loggedMovementSent = true;
				BeLink.LOGGER.info("Sending PlayerAuthInput + NetworkChunkPublisherUpdate to Bedrock server");
			}
		}
	}

	// --- Teardown -------------------------------------------------------------------

	private void teardownLevelOnly() {
		pendingChunks.clear();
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
	 * every tick; the bridge sends Bedrock auth-input separately).
	 */
	static final class DiscardConnection extends Connection {
		DiscardConnection() {
			super(PacketFlow.CLIENTBOUND);
		}

		@Override
		public void send(Packet<?> packet) {
			// dropped intentionally
		}

		@Override
		public void send(Packet<?> packet, @Nullable ChannelFutureListener listener, boolean flush) {
			// dropped intentionally
		}
	}
}
