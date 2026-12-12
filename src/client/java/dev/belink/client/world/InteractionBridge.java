package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import dev.belink.net.BlockPalette;
import dev.belink.net.BlockPalette.BedrockBlockState;
import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ClientLevel;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.BlockDestructionProgress;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.phys.BlockHitResult;
import net.minecraft.world.phys.HitResult;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.math.vector.Vector3i;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.protocol.bedrock.data.PlayerActionType;
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData;
import org.cloudburstmc.protocol.bedrock.data.PlayerBlockActionData;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerId;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerSlotType;
import org.cloudburstmc.protocol.bedrock.data.inventory.FullContainerName;
import org.cloudburstmc.protocol.bedrock.data.inventory.HandSlot;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryActionData;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventorySource;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryTransactionType;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.ItemUseTransaction;
import org.cloudburstmc.protocol.bedrock.packet.InventoryContentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventorySlotPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventoryTransactionPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobArmorEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.MobEquipmentPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerHotbarPacket;
import org.cloudburstmc.protocol.bedrock.packet.UpdateBlockPacket;

import java.util.Map;
import java.util.Set;
import java.util.SortedSet;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Function;
import java.util.function.Supplier;

/**
 * Block interaction + basic outbound inventory sync, and application of
 * server {@link UpdateBlockPacket}s.
 *
 * <p><b>Wiring (main agent):</b> construct with the connection manager and a
 * palette resolver {@code id -> state} (in hashed mode the id is a block
 * hash; {@code WorldBridge.resolve(palette, id)} already does the right
 * thing), register as a {@link BedrockConnectionManager.Listener} so
 * {@link #onUpdateBlock} (and the inventory-cache callbacks below) are
 * forwarded, then call {@link #appendTo(PlayerAuthInputPacket)} from
 * {@code WorldBridge.tickMovement} <em>before</em> {@code sendPacket}.
 * {@code appendTo} also performs hotbar-sync, drop detection and block
 * actions in that one call; {@link #syncSelectedSlotIfChanged()} is public
 * and idempotent if you prefer calling it separately.</p>
 *
 * <p><b>Threading:</b> {@code appendTo}/{@code syncSelectedSlotIfChanged}
 * read live Java client state and must only be called on the render thread
 * (per tick, after vanilla {@code handleKeybinds} has run — so
 * {@code mc.hitResult} still describes the block picked <em>before</em>
 * this tick's local prediction, which is exactly the target we need).
 * {@link #onUpdateBlock} may be called from Netty threads; it hops to the
 * render thread. The item-descriptor cache is mutated from Netty threads
 * by the inventory callbacks and read on the render thread.</p>
 *
 * <p><b>What is implemented vs approximated</b> (checked against upstream
 * Cloudburst {@code PlayerPacketHandler}):
 * <ul>
 *   <li>Block breaking via auth-input {@link PlayerBlockActionData}:
 *       START_BREAK on press/retarget, CONTINUE_BREAK every held tick,
 *       BLOCK_PREDICT_DESTROY once when the locally predicted block
 *       disappears, STOP_BREAK on release/retarget (upstream maps both
 *       STOP_BREAK and ABORT_BREAK to "clear session"). A ~5-tick cooldown
 *       after a predicted destroy mirrors vanilla's destroy delay. The
 *       crack overlay is normally driven by vanilla
 *       {@code MultiPlayerGameMode}; {@link #driveCrackIfVanillaSilent}
 *       only backfills it for sessions vanilla is not driving (see there).</li>
 *   <li>Block placement via auth-input {@link ItemUseTransaction}
 *       (action 0 = use-on-block, {@code PERFORM_ITEM_INTERACTION}) on
 *       use-key press edge, repeated after ~4 ticks while held only if the
 *       previous placement is actually present locally. Main hand only,
 *       block items only. Use-in-air (food/bow/…) is <em>not</em> sent:
 *       vanilla consumes those locally and the server inventory resync
 *       corrects the count.</li>
 *   <li>Hotbar selection via {@link MobEquipmentPacket}
 *       ({@code containerId == ContainerId.INVENTORY}, upstream reads only
 *       the slot; the item descriptor is best-effort).</li>
 *   <li>Item drop via legacy {@link InventoryTransactionPacket} NORMAL
 *       with the two actions upstream/BDS-style handlers expect (world
 *       DROP_ITEM + container slot). ItemStackRequest DROP is deliberately
 *       not used: it needs server stack-network-ids we only have via the
 *       descriptor cache, while the legacy path reads the server's own
 *       inventory slot.</li>
 *   <li>Item descriptors are reused verbatim from server inventory packets
 *       when forwarded to this class (see the {@code onInventory*} /
 *       {@code onMobEquipment} callbacks, or call
 *       {@link #rememberServerItem(int, ItemData)} from WorldBridge). A
 *       fabricated descriptor carries a guessed runtime id of 0, which
 *       decodes as air on the server — upstream then detects a desynced
 *       held item and rolls the placement back (fail-safe, no ghost), but
 *       placement will not work until descriptors are being cached.</li>
 *   <li>The clicked-block definition inside ItemUseTransaction is only
 *       written as a runtime id by the codec serializer. Without an
 *       optional {@link #setBlockDefinitionProvider} we fabricate one:
 *       correct for property-less blocks on hashed servers
 *       ({@code BlockPalette.hashBlockState(name, {})}) or by palette-index
 *       search on unhashed servers, junk (0) otherwise. Upstream ignores
 *       this field entirely; BDS may not.</li>
 * </ul>
 * Local prediction is entirely vanilla's (break/place/drop mutate the Java
 * level/inventory first, packets to the discard connection are dropped);
 * this class only mirrors the resulting actions to the Bedrock server, and
 * {@link #onUpdateBlock} applies authoritative corrections/rollbacks.
 */
public final class InteractionBridge implements BedrockConnectionManager.Listener {
	/** Must match WorldBridge's wire offset: Bedrock positions carry the eye offset. */
	private static final double BEDROCK_EYE_OFFSET = 1.62;
	/** Ticks to wait after a predicted destroy before starting the next block (vanilla destroyDelay is 5). */
	private static final int BREAK_COOLDOWN_TICKS = 5;
	/** Ticks between repeat placement attempts while the use key is held (vanilla rightClickDelay is 4). */
	private static final int PLACE_REPEAT_TICKS = 4;
	/** Upper bound for the unhashed palette-index search in the fallback block definition. */
	private static final int MAX_PALETTE_PROBE = 70000;

	private final BedrockConnectionManager manager;
	private final Function<Integer, BedrockBlockState> blockResolver;
	private volatile Supplier<Long> runtimeIdSupplier;
	private volatile Function<BlockPos, BlockDefinition> blockDefinitionProvider;

	/** Server-sent Bedrock item descriptors by Java inventory slot (0..35 hotbar/main, 36..40 armor/offhand). */
	private final ConcurrentHashMap<Integer, ItemData> serverItems = new ConcurrentHashMap<>();
	/** Fabricated clicked-block definitions by Bedrock block name (fallback path only). */
	private final ConcurrentHashMap<String, BlockDefinition> fallbackBlockDefs = new ConcurrentHashMap<>();
	private final Set<String> warned = ConcurrentHashMap.newKeySet();
	private volatile Boolean hashedMode;

	// --- render-thread-only interaction state -----------------------------------
	private BlockPos breakPos;
	private int breakFace;
	/** Mirrors vanilla MultiPlayerGameMode's destroyProgress for the fallback crack drive. */
	private float crackProgress;
	private int breakCooldown;
	private boolean attackWasDown;
	private boolean useWasDown;
	private boolean dropWasDown;
	private int lastSentSelectedSlot = -1;
	private BlockPos repeatAdjacent;
	private int repeatCountdown = -1;
	private int prevSelectedSlot = -1;
	private Item prevSelectedItem;
	private int prevSelectedCount;

	public InteractionBridge(BedrockConnectionManager manager,
		Function<Integer, BedrockBlockState> blockResolver) {
		this(manager, blockResolver, null);
	}

	public InteractionBridge(BedrockConnectionManager manager,
		Function<Integer, BedrockBlockState> blockResolver,
		Supplier<Long> runtimeIdSupplier) {
		this.manager = manager;
		this.blockResolver = blockResolver;
		this.runtimeIdSupplier = runtimeIdSupplier;
	}

	/** Optional: exact local runtime entity id (e.g. {@code () -> worldBridgeRuntimeId}). */
	public void setRuntimeEntityIdSupplier(Supplier<Long> supplier) {
		this.runtimeIdSupplier = supplier;
	}

	/**
	 * Optional: exact clicked-block definition for placement transactions.
	 * WorldBridge can supply this from its palette (first palette entry that
	 * translates to the current Java state, runtime id = hash or index).
	 */
	public void setBlockDefinitionProvider(Function<BlockPos, BlockDefinition> provider) {
		this.blockDefinitionProvider = provider;
	}

	// --- inbound: server block updates (Netty thread -> render thread) ----------

	@Override
	public void onUpdateBlock(UpdateBlockPacket packet) {
		if (packet == null || packet.getBlockPosition() == null || packet.getDefinition() == null) {
			return;
		}
		BedrockBlockState bedrock = resolveBedrock(packet.getDefinition());
		if (bedrock == null || "minecraft:unknown".equals(bedrock.name())) {
			warnOnce("updateblock-unknown-" + packet.getDefinition().getRuntimeId(),
				"Skipping UpdateBlock with unresolvable definition runtime id {}", packet.getDefinition().getRuntimeId());
			return;
		}
		BlockState javaState;
		try {
			javaState = BlockTranslator.translate(bedrock);
		} catch (RuntimeException e) {
			javaState = Blocks.STONE.defaultBlockState();
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || !(mc.level instanceof ClientLevel level)) {
			return;
		}
		int x = packet.getBlockPosition().getX();
		int y = packet.getBlockPosition().getY();
		int z = packet.getBlockPosition().getZ();
		int dataLayer = packet.getDataLayer();
		BlockState finalState = javaState;
		mc.execute(() -> applyBlockUpdate(level, x, y, z, dataLayer, finalState));
	}

	private BedrockBlockState resolveBedrock(org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition definition) {
		BedrockBlockState resolved = null;
		if (blockResolver != null) {
			try {
				resolved = blockResolver.apply(definition.getRuntimeId());
			} catch (RuntimeException ignored) {
			}
		}
		if (resolved != null && !"minecraft:unknown".equals(resolved.name())) {
			return resolved;
		}
		// Codec decoded the definition itself (palette installed at StartGame);
		// fall back to its identifier/state when the resolver has no entry.
		if (definition instanceof SimpleBlockDefinition simple && simple.getIdentifier() != null) {
			return new BedrockBlockState(simple.getIdentifier(), stringifyState(simple.getState()));
		}
		return resolved;
	}

	private static Map<String, String> stringifyState(NbtMap state) {
		if (state == null || state.isEmpty()) {
			return Map.of();
		}
		java.util.LinkedHashMap<String, String> out = new java.util.LinkedHashMap<>();
		for (Map.Entry<String, Object> e : state.entrySet()) {
			Object v = e.getValue();
			String s = switch (v) {
				case Byte b -> b != 0 ? "true" : "false";
				case Boolean b -> b.toString();
				case null -> "null";
				default -> String.valueOf(v);
			};
			out.put(e.getKey(), s);
		}
		return out;
	}

	/** Render thread. Layer 0 always applies; layer 1 (fluid) only into air, mirroring WorldBridge.buildChunk. */
	private void applyBlockUpdate(ClientLevel level, int x, int y, int z, int dataLayer, BlockState javaState) {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.level != level) {
			return;
		}
		try {
			if (level.getChunkSource().getChunk(x >> 4, z >> 4, false) == null) {
				return; // Chunk not installed yet; its data will carry the right state.
			}
			BlockPos pos = new BlockPos(x, y, z);
			if (dataLayer == 1) {
				if (!level.getBlockState(pos).isAir()) {
					return;
				}
				Block b = javaState.getBlock();
				if (b != Blocks.WATER && b != Blocks.LAVA) {
					return;
				}
			} else if (dataLayer != 0) {
				return;
			}
			// Deliberately NOT ClientLevel.setServerVerifiedBlockState: that
			// defers application for predicted positions until a Java
			// block-changed ack arrives, which this bridge never receives —
			// rollbacks of predicted breaks/places would never apply.
			// UPDATE_CLIENTS alone: still re-renders and updates neighbour
			// shapes, but does not fire neighbour-changed cascades.
			level.setBlock(pos, javaState, Block.UPDATE_CLIENTS, Block.UPDATE_LIMIT);
		} catch (RuntimeException e) {
			warnOnce("apply-block-update", "Failed to apply server block update at {} {} {}: {}", x, y, z, e.getMessage());
		}
	}

	// --- inbound: cache server item descriptors (Netty threads) -----------------
	// These mirror WorldBridge's slot mapping. If the main agent's listener
	// fan-out only forwards onUpdateBlock, call rememberServerItem() from
	// WorldBridge's existing inventory handlers instead.

	/** Caches a server-sent descriptor for a Java inventory slot. Safe from any thread. */
	public void rememberServerItem(int javaSlot, ItemData data) {
		if (javaSlot < 0 || data == null) {
			return;
		}
		try {
			boolean empty = data.isNull() || data.getCount() <= 0
				|| data.getDefinition() == null
				|| "minecraft:air".equals(data.getDefinition().getIdentifier());
			if (empty) {
				serverItems.remove(javaSlot);
			} else {
				serverItems.put(javaSlot, data);
			}
		} catch (RuntimeException ignored) {
		}
	}

	@Override
	public void onInventoryContent(InventoryContentPacket packet) {
		java.util.List<ItemData> contents = packet.getContents();
		if (contents == null) {
			return;
		}
		int containerId = packet.getContainerId();
		FullContainerName containerName = packet.getContainerNameData();
		for (int slot = 0; slot < contents.size(); slot++) {
			int javaSlot = javaSlotFor(containerId, containerName, slot);
			if (javaSlot >= 0) {
				rememberServerItem(javaSlot, contents.get(slot));
			}
		}
	}

	@Override
	public void onInventorySlot(InventorySlotPacket packet) {
		int javaSlot = javaSlotFor(packet.getContainerId(), packet.getContainerNameData(), packet.getSlot());
		if (javaSlot >= 0) {
			rememberServerItem(javaSlot, packet.getItem());
		}
	}

	@Override
	public void onMobEquipment(MobEquipmentPacket packet) {
		int slot = packet.getHotbarSlot();
		if (slot >= 0 && slot <= 8) {
			rememberServerItem(slot, packet.getItem());
		}
	}

	@Override
	public void onMobArmorEquipment(MobArmorEquipmentPacket packet) {
		rememberServerItem(39, packet.getHelmet());
		rememberServerItem(38, packet.getChestplate());
		rememberServerItem(37, packet.getLeggings());
		rememberServerItem(36, packet.getBoots());
	}

	@Override
	public void onPlayerHotbar(PlayerHotbarPacket packet) {
		// No item data; selection polling handles outbound sync.
	}

	@Override
	public void onDisconnect(String reason) {
		serverItems.clear();
		fallbackBlockDefs.clear();
		hashedMode = null;
		Minecraft mc = Minecraft.getInstance();
		if (mc != null) {
			mc.execute(this::resetRenderState);
		} else {
			resetRenderState();
		}
	}

	/** Maps a Bedrock container+slot to a Java player-inventory slot, or -1. Kept in sync with WorldBridge. */
	private static int javaSlotFor(int containerId, FullContainerName containerName, int slot) {
		ContainerSlotType named = containerName != null ? containerName.getContainer() : null;
		if (named == ContainerSlotType.ARMOR || containerId == 120) {
			return switch (slot) {
				case 0 -> 39;
				case 1 -> 38;
				case 2 -> 37;
				case 3 -> 36;
				default -> -1;
			};
		}
		if (named == ContainerSlotType.OFFHAND || containerId == 119) {
			return slot == 0 ? 40 : -1;
		}
		if (named == ContainerSlotType.INVENTORY) {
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

	// --- outbound: per-tick hooks (render thread only) --------------------------

	/**
	 * Appends this tick's block actions / item-use transaction to the
	 * auth-input packet about to be sent, and performs hotbar sync and drop
	 * detection. Call from {@code WorldBridge.tickMovement} immediately
	 * before {@code packet.getInputData()} is finalized / the packet is sent
	 * — this method adds {@code PERFORM_BLOCK_ACTIONS} /
	 * {@code PERFORM_ITEM_INTERACTION} to {@code packet.getInputData()} as
	 * needed, so call it before the packet is serialized.
	 */
	public void appendTo(PlayerAuthInputPacket packet) {
		if (packet == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || !(mc.level instanceof ClientLevel level)) {
			resetRenderState();
			return;
		}
		LocalPlayer player = mc.player;
		try {
			syncSelectedSlotIfChanged(mc);
		} catch (RuntimeException e) {
			warnOnce("hotbar-sync", "Hotbar sync failed: {}", e.getMessage());
		}

		boolean attackDown = isDown(mc.options != null ? mc.options.keyAttack : null);
		boolean useDown = isDown(mc.options != null ? mc.options.keyUse : null);
		boolean dropDown = isDown(mc.options != null ? mc.options.keyDrop : null);
		boolean attackEdge = attackDown && !attackWasDown;
		boolean useEdge = useDown && !useWasDown;
		boolean dropEdge = dropDown && !dropWasDown;

		boolean screenOpen = false;
		try {
			screenOpen = mc.gui.screen() != null;
		} catch (RuntimeException ignored) {
		}
		boolean spectator = false;
		try {
			spectator = player.isSpectator() || (mc.gameMode != null && mc.gameMode.isSpectator());
		} catch (RuntimeException ignored) {
		}

		try {
			if (screenOpen || spectator) {
				if (breakPos != null && packet.getPlayerActions() != null) {
					addAction(packet.getPlayerActions(), PlayerActionType.STOP_BREAK, breakPos, breakFace);
					packet.getInputData().add(PlayerAuthInputData.PERFORM_BLOCK_ACTIONS);
				}
				clearCrackSession(level, player.getId(), breakPos);
				breakPos = null;
				repeatAdjacent = null;
				repeatCountdown = -1;
			} else {
				try {
					handleBlockActions(mc, level, packet, attackDown, attackEdge);
				} catch (RuntimeException e) {
					warnOnce("block-actions", "Block action collection failed: {}", e.getMessage());
					breakPos = null;
				}
				try {
					handlePlacement(mc, player, level, packet, useDown, useEdge);
				} catch (RuntimeException e) {
					warnOnce("placement", "Placement transaction failed: {}", e.getMessage());
				}
				try {
					handleDrop(mc, player, packet, dropEdge);
				} catch (RuntimeException e) {
					warnOnce("drop", "Drop transaction failed: {}", e.getMessage());
				}
			}
		} finally {
			attackWasDown = attackDown;
			useWasDown = useDown;
			dropWasDown = dropDown;
			snapshotSelected(player);
		}
	}

	/** Sends MobEquipmentPacket when the selected hotbar slot changed. Render thread only. */
	public void syncSelectedSlotIfChanged() {
		Minecraft mc = Minecraft.getInstance();
		if (mc == null) {
			return;
		}
		syncSelectedSlotIfChanged(mc);
	}

	private void syncSelectedSlotIfChanged(Minecraft mc) {
		if (mc.player == null || mc.level == null) {
			lastSentSelectedSlot = -1;
			return;
		}
		int slot = mc.player.getInventory().getSelectedSlot();
		if (slot < 0 || slot > 8 || slot == lastSentSelectedSlot) {
			return;
		}
		if (manager == null) {
			warnOnce("no-manager", "InteractionBridge has no BedrockConnectionManager; hotbar/drop packets are skipped");
			return;
		}
		long runtimeId = resolveRuntimeId(mc);
		if (runtimeId == 0) {
			warnOnce("no-runtime-id", "No local runtime entity id available; hotbar sync skipped until known");
			return;
		}
		lastSentSelectedSlot = slot;
		try {
			MobEquipmentPacket packet = new MobEquipmentPacket();
			packet.setRuntimeEntityId(runtimeId);
			packet.setItem(descriptorForSlot(slot, mc.player.getInventory().getItem(slot)));
			packet.setInventorySlot(slot);
			packet.setHotbarSlot(slot);
			packet.setContainerId(ContainerId.INVENTORY);
			manager.sendPacket(packet);
		} catch (RuntimeException e) {
			warnOnce("mob-equipment", "MobEquipmentPacket construction failed: {}", e.getMessage());
		}
	}

	private long resolveRuntimeId(Minecraft mc) {
		Supplier<Long> supplier = runtimeIdSupplier;
		if (supplier != null) {
			try {
				Long value = supplier.get();
				if (value != null && value != 0L) {
					return value;
				}
			} catch (RuntimeException ignored) {
			}
		}
		// WorldBridge sets the Java entity id from the Bedrock runtime id when it fits in an int.
		try {
			if (mc.player != null && mc.player.getId() != 0) {
				return mc.player.getId();
			}
		} catch (RuntimeException ignored) {
		}
		return 0L;
	}

	// --- outbound: block breaking ------------------------------------------------

	private void handleBlockActions(Minecraft mc, ClientLevel level, PlayerAuthInputPacket packet,
		boolean attackDown, boolean attackEdge) {
		java.util.List<PlayerBlockActionData> actions = packet.getPlayerActions();
		if (actions == null) {
			return;
		}
		boolean emitted = false;
		BlockHitResult hit = targetBlock(mc);
		BlockPos hitPos = hit != null ? copyPos(hit.getBlockPos()) : null;
		int hitFace = hit != null ? hit.getDirection().get3DDataValue() : 0;

		if (!attackDown) {
			if (breakPos != null) {
				boolean completed = level.getBlockState(breakPos).isAir() && !isDestroying(mc);
				addAction(actions, completed ? PlayerActionType.BLOCK_PREDICT_DESTROY : PlayerActionType.STOP_BREAK,
					breakPos, breakFace);
				clearCrackSession(level, mc.player.getId(), breakPos);
				if (completed) {
					breakCooldown = BREAK_COOLDOWN_TICKS;
				}
				emitted = true;
				breakPos = null;
			}
			if (emitted) {
				packet.getInputData().add(PlayerAuthInputData.PERFORM_BLOCK_ACTIONS);
			}
			return;
		}

		BlockPos completedPos = null;
		if (breakPos != null) {
			boolean samePos = hitPos != null && hitPos.equals(breakPos);
			boolean localAir = level.getBlockState(breakPos).isAir();
			boolean completed = localAir && (!samePos || !isDestroying(mc));
			if (completed) {
				addAction(actions, PlayerActionType.BLOCK_PREDICT_DESTROY, breakPos, breakFace);
				clearCrackSession(level, mc.player.getId(), breakPos);
				emitted = true;
				completedPos = breakPos;
				breakPos = null;
				breakCooldown = BREAK_COOLDOWN_TICKS;
			} else if (!samePos) {
				// Aim moved to another block (or off blocks) with the old block intact.
				addAction(actions, PlayerActionType.STOP_BREAK, breakPos, breakFace);
				clearCrackSession(level, mc.player.getId(), breakPos);
				emitted = true;
				breakPos = null;
			} else {
				breakFace = hitFace;
				addAction(actions, PlayerActionType.CONTINUE_BREAK, breakPos, breakFace);
				accumulateCrack(mc, level);
				driveCrackIfVanillaSilent(mc, level);
				packet.getInputData().add(PlayerAuthInputData.PERFORM_BLOCK_ACTIONS);
				return;
			}
		}

		if (breakPos == null && hitPos != null && !hitPos.equals(completedPos)) {
			if (!attackEdge && breakCooldown > 0) {
				breakCooldown--;
			} else {
				breakCooldown = 0;
				breakPos = hitPos;
				breakFace = hitFace;
				// Vanilla startDestroyBlock also leaves progress at 0 (stage -1,
				// no crack) until the first continue tick; mirror that.
				crackProgress = 0.0f;
				addAction(actions, PlayerActionType.START_BREAK, breakPos, breakFace);
				emitted = true;
			}
		}
		if (emitted) {
			packet.getInputData().add(PlayerAuthInputData.PERFORM_BLOCK_ACTIONS);
		}
	}

	private static boolean isDestroying(Minecraft mc) {
		try {
			return mc.gameMode != null && mc.gameMode.isDestroying();
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	// --- crack overlay (safety net for vanilla MultiPlayerGameMode) ------------
	// 26.4 source findings: vanilla already drives cracks in the normal
	// survival path — Minecraft.tick calls handleKeybinds (screen/overlay
	// null only), startAttack -> MultiPlayerGameMode.startDestroyBlock and
	// continueAttack -> continueDestroyBlock, which accumulate
	// BlockState.getDestroyProgress(player, level, pos) and call
	// ClientLevel.destroyBlockProgress(playerId, pos, getDestroyStage())
	// with stage = progress>0 ? (int)(progress*10) : -1. Creative
	// (instabuild) breaks instantly and never sets progress; chunk installs
	// do not clear the map (removeBlockBreakingProgress only drops entries
	// stale for >400 ticks); LevelExtractor draws whatever is in
	// ClientLevel.destructionProgress(). But our Bedrock break sessions
	// above are gated only on attack-key-down + no screen/spectator, while
	// vanilla additionally requires e.g. mouse grabbed, !isUsingItem(),
	// missTime==0, no piercing weapon, !isHandsBusy() and
	// !blockActionRestricted — windows where we send START/CONTINUE to the
	// Bedrock server but vanilla sets no crack at all. The helpers below
	// backfill exactly those windows and otherwise never touch vanilla's
	// entry: destroyBlockProgress with stage<0 removes by player id only
	// (pos ignored), so clearing unconditionally on retarget could delete
	// vanilla's fresh entry for the new target.

	/** Adds one vanilla tick of destroy progress to {@link #crackProgress}. Render thread only. */
	private void accumulateCrack(Minecraft mc, ClientLevel level) {
		if (breakPos == null || mc.player == null) {
			return;
		}
		try {
			if (mc.player.getAbilities().instabuild) {
				return; // creative: instant break, no crack progression (vanilla parity)
			}
			BlockState state = level.getBlockState(breakPos);
			if (state.isAir()) {
				return;
			}
			float increment = state.getDestroyProgress(mc.player, level, breakPos);
			if (increment > 0.0f && Float.isFinite(increment)) {
				crackProgress = Math.min(crackProgress + increment, 1.0f);
			}
		} catch (RuntimeException ignored) {
		}
	}

	/**
	 * Sets our estimated crack stage only when vanilla has no breaking-progress
	 * entry for the local player (any position). Never overwrites vanilla.
	 */
	private void driveCrackIfVanillaSilent(Minecraft mc, ClientLevel level) {
		if (breakPos == null || mc.player == null) {
			return;
		}
		try {
			if (mc.player.getAbilities().instabuild) {
				return;
			}
			if (mc.gameMode != null
				&& mc.player.blockActionRestricted(level, breakPos, mc.gameMode.getPlayerMode())) {
				return; // vanilla startDestroyBlock refuses here; show no crack either
			}
			if (!level.getWorldBorder().isWithinBounds(breakPos)) {
				return;
			}
			if (vanillaCrackPos(level, mc.player.getId()) != null) {
				return; // vanilla is driving (this tick or a previous one): leave it alone
			}
			int stage = crackProgress > 0.0f ? Math.clamp((int) (crackProgress * 10.0f), 0, 9) : -1;
			if (stage >= 0) {
				level.destroyBlockProgress(mc.player.getId(), breakPos, stage);
			}
		} catch (RuntimeException ignored) {
		}
	}

	/**
	 * Clears the fallback crack for a finished/retargeted session. No-op when
	 * vanilla has since moved its entry to a different block, because the
	 * stage &lt; 0 removal is keyed by player id only and would delete that entry.
	 */
	private void clearCrackSession(ClientLevel level, int playerId, BlockPos pos) {
		crackProgress = 0.0f;
		if (pos == null) {
			return;
		}
		try {
			BlockPos vanillaPos = vanillaCrackPos(level, playerId);
			if (vanillaPos != null && !vanillaPos.equals(pos)) {
				return;
			}
			level.destroyBlockProgress(playerId, pos, -1);
		} catch (RuntimeException ignored) {
		}
	}

	/** Position of the local player's vanilla breaking-progress entry, or null if none. */
	private static BlockPos vanillaCrackPos(ClientLevel level, int playerId) {
		try {
			for (SortedSet<BlockDestructionProgress> progresses : level.destructionProgress().values()) {
				if (progresses == null) {
					continue;
				}
				for (BlockDestructionProgress progress : progresses) {
					if (progress != null && progress.getId() == playerId) {
						return progress.getPos();
					}
				}
			}
		} catch (RuntimeException ignored) {
		}
		return null;
	}

	private static BlockPos copyPos(BlockPos pos) {
		return new BlockPos(pos.getX(), pos.getY(), pos.getZ());
	}

	private static BlockHitResult targetBlock(Minecraft mc) {
		try {
			if (mc.hitResult instanceof BlockHitResult blockHit && blockHit.getType() == HitResult.Type.BLOCK) {
				return blockHit;
			}
		} catch (RuntimeException ignored) {
		}
		return null;
	}

	private static void addAction(java.util.List<PlayerBlockActionData> actions,
		PlayerActionType type, BlockPos pos, int face) {
		PlayerBlockActionData data = new PlayerBlockActionData();
		data.setAction(type);
		data.setBlockPosition(Vector3i.from(pos.getX(), pos.getY(), pos.getZ()));
		// Bedrock face ids (down0 up1 north2 south3 west4 east5) match Java
		// Direction.get3DDataValue exactly. This is NOT the facing_direction
		// block-state property, which swaps north/south (see BlockTranslator).
		data.setFace(face);
		actions.add(data);
	}

	// --- outbound: block placement ----------------------------------------------

	private void handlePlacement(Minecraft mc, LocalPlayer player, ClientLevel level,
		PlayerAuthInputPacket packet, boolean useDown, boolean useEdge) {
		if (!useDown) {
			repeatAdjacent = null;
			repeatCountdown = -1;
			return;
		}
		boolean want = useEdge;
		if (!want && repeatCountdown > 0) {
			repeatCountdown--;
			if (repeatCountdown == 0) {
				// Vanilla placed a block last attempt and it is still there locally.
				want = repeatAdjacent != null && !level.getBlockState(repeatAdjacent).isAir();
				if (!want) {
					repeatAdjacent = null;
				}
			}
		}
		if (!want) {
			return;
		}
		BlockHitResult hit = targetBlock(mc);
		if (hit == null) {
			return;
		}
		int slot = player.getInventory().getSelectedSlot();
		ItemStack heldNow = player.getMainHandItem();
		ItemData itemInHand;
		if (heldNow != null && !heldNow.isEmpty() && heldNow.getItem() instanceof BlockItem) {
			itemInHand = descriptorForSlot(slot, heldNow);
		} else if (useEdge && prevSelectedSlot == slot && prevSelectedCount > 0
			&& prevSelectedItem instanceof BlockItem) {
			// Vanilla just placed the last block of the stack locally this tick.
			ItemData cached = serverItems.get(slot);
			itemInHand = cached != null ? cached : fabricatedDescriptor(new ItemStack(prevSelectedItem, prevSelectedCount));
		} else {
			return;
		}
		if (packet.getItemUseTransaction() != null) {
			warnOnce("placement-busy", "Auth packet already carries an ItemUseTransaction; placement skipped");
			return;
		}
		BlockPos hitPos = copyPos(hit.getBlockPos());
		Direction face = hit.getDirection();
		int faceId = face.get3DDataValue();
		var click = hit.getLocation();
		float clickX = click != null ? (float) (click.x - hitPos.getX()) : 0.5f;
		float clickY = click != null ? (float) (click.y - hitPos.getY()) : 0.5f;
		float clickZ = click != null ? (float) (click.z - hitPos.getZ()) : 0.5f;

		// The v2193/v2225 serializers dereference every field below
		// (trigger/prediction ordinals, positions, block definition runtime id).
		ItemUseTransaction tx = new ItemUseTransaction();
		tx.setActionType(0); // use on block
		tx.setTriggerType(ItemUseTransaction.TriggerType.PLAYER_INPUT);
		tx.setBlockPosition(Vector3i.from(hitPos.getX(), hitPos.getY(), hitPos.getZ()));
		tx.setBlockFace(faceId);
		tx.setHotbarSlot(slot);
		tx.setHand(HandSlot.MAINHAND);
		tx.setItemInHand(itemInHand);
		tx.setPlayerPosition(Vector3f.from((float) player.getX(),
			(float) (player.getY() + BEDROCK_EYE_OFFSET), (float) player.getZ()));
		tx.setClickPosition(Vector3f.from(clickX, clickY, clickZ));
		tx.setBlockDefinition(definitionForClickedBlock(hitPos, level.getBlockState(hitPos)));
		tx.setClientInteractPrediction(ItemUseTransaction.PredictedResult.SUCCESS);
		tx.setClientCooldownState(0);
		tx.setUsingNetIds(false);
		tx.setLegacyRequestId(0);
		packet.setItemUseTransaction(tx);
		packet.getInputData().add(PlayerAuthInputData.PERFORM_ITEM_INTERACTION);

		repeatAdjacent = hitPos.relative(face);
		repeatCountdown = PLACE_REPEAT_TICKS;
	}

	// --- outbound: item drop (legacy transaction) --------------------------------

	private void handleDrop(Minecraft mc, LocalPlayer player, PlayerAuthInputPacket packet, boolean dropEdge) {
		if (!dropEdge) {
			return;
		}
		if (manager == null) {
			warnOnce("no-manager", "InteractionBridge has no BedrockConnectionManager; hotbar/drop packets are skipped");
			return;
		}
		int slot = player.getInventory().getSelectedSlot();
		if (slot < 0 || slot > 8) {
			return;
		}
		ItemStack after = player.getInventory().getSelectedItem();
		boolean dropAll = false;
		try {
			dropAll = mc.hasControlDown();
		} catch (RuntimeException ignored) {
		}
		boolean snapshotValid = prevSelectedSlot == slot && prevSelectedItem != null && prevSelectedCount > 0
			&& (after == null || after.isEmpty() || after.getItem() == prevSelectedItem);
		ItemData cached = serverItems.get(slot);
		int beforeCount;
		if (snapshotValid) {
			beforeCount = prevSelectedCount;
		} else if (cached != null && cached.getCount() > 0) {
			beforeCount = cached.getCount();
		} else if (after != null && !after.isEmpty()) {
			beforeCount = after.getCount() + (dropAll ? 0 : 1);
		} else {
			warnOnce("drop-unknown", "Drop key pressed but held stack before the drop is unknown; skipping drop sync");
			return;
		}
		if (beforeCount <= 0) {
			return;
		}
		ItemData from;
		if (cached != null && cached.getCount() > 0) {
			from = cached; // server's own descriptor for this slot, pre-drop
		} else {
			Item item = snapshotValid ? prevSelectedItem : (after != null ? after.getItem() : null);
			if (item == null || item == net.minecraft.world.item.Items.AIR) {
				return;
			}
			from = fabricatedDescriptor(new ItemStack(item, beforeCount));
		}
		ItemData toContainer = (dropAll || beforeCount <= 1)
			? ItemData.AIR
			: withCount(from, beforeCount - 1);
		// Upstream decides drop-all from the world action's to-item count (>1).
		ItemData worldTo = withCount(from, dropAll ? Math.max(1, beforeCount) : 1);
		if (worldTo == null || toContainer == null) {
			return;
		}
		try {
			InventoryTransactionPacket tx = new InventoryTransactionPacket();
			tx.setTransactionType(InventoryTransactionType.NORMAL);
			tx.setLegacyRequestId(0);
			tx.getActions().add(new InventoryActionData(
				InventorySource.fromWorldInteraction(InventorySource.Flag.DROP_ITEM), 0, from, worldTo));
			tx.getActions().add(new InventoryActionData(
				InventorySource.fromContainerWindowId(ContainerId.INVENTORY), slot, from, toContainer));
			manager.sendPacket(tx);
		} catch (RuntimeException e) {
			warnOnce("drop-tx", "Drop InventoryTransactionPacket failed: {}", e.getMessage());
		}
	}

	private static ItemData withCount(ItemData data, int count) {
		if (data == null) {
			return null;
		}
		if (count <= 0) {
			return ItemData.AIR;
		}
		if (data.getCount() == count) {
			return data;
		}
		try {
			return data.toBuilder().count(count).build();
		} catch (RuntimeException ignored) {
			return data;
		}
	}

	// --- item descriptor helpers --------------------------------------------------

	/**
	 * Best descriptor for a Java stack in a slot: the verbatim server-sent
	 * descriptor when it still describes the same item (placement counts
	 * deliberately stay at the server's pre-use count, which is what the
	 * server compares against), otherwise a fabricated one. Never null.
	 */
	private ItemData descriptorForSlot(int javaSlot, ItemStack stack) {
		if (stack == null || stack.isEmpty()) {
			return ItemData.AIR;
		}
		ItemData cached = serverItems.get(javaSlot);
		if (cached != null && cached.getCount() > 0) {
			try {
				if (ItemTranslator.translate(cached).getItem() == stack.getItem()) {
					return cached;
				}
			} catch (RuntimeException ignored) {
			}
			warnOnce("descriptor-stale-" + javaSlot,
				"Cached server item descriptor for slot {} does not match held item {}; using a fabricated descriptor",
				javaSlot, stack.getItem());
		} else {
			Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
			warnOnce("descriptor-missing-" + (id != null ? id.toString() : "?"),
				"No cached server ItemData for slot {} item {}; outbound descriptor is best-effort only "
					+ "(forward inventory packets to InteractionBridge or call rememberServerItem)",
				javaSlot, stack.getItem());
		}
		return fabricatedDescriptor(stack);
	}

	/** Fabricated descriptor: correct shape/count/damage, but runtime id 0 decodes as air server-side. */
	private ItemData fabricatedDescriptor(ItemStack stack) {
		try {
			Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
			String bedrockId = reverseItemId(id != null ? id.toString() : "minecraft:stone");
			SimpleItemDefinition definition = new SimpleItemDefinition(bedrockId, 0, true);
			ItemData.Builder builder = ItemData.builder()
				.definition(definition)
				.count(Math.max(0, stack.getCount()))
				.damage(stack.isDamageableItem() ? stack.getDamageValue() : 0)
				.usingNetId(false);
			if (stack.getItem() instanceof BlockItem blockItem) {
				builder.blockDefinition(fallbackBlockDefinition(reverseBlockId(
					BuiltInRegistries.BLOCK.getKey(blockItem.getBlock()) != null
						? BuiltInRegistries.BLOCK.getKey(blockItem.getBlock()).toString()
						: "minecraft:stone")));
			}
			return builder.build();
		} catch (RuntimeException ignored) {
			return ItemData.AIR;
		}
	}

	// --- clicked-block definition fallback -----------------------------------------

	private BlockDefinition definitionForClickedBlock(BlockPos pos, BlockState state) {
		Function<BlockPos, BlockDefinition> provider = blockDefinitionProvider;
		if (provider != null) {
			try {
				BlockDefinition definition = provider.apply(pos);
				if (definition != null) {
					return definition;
				}
			} catch (RuntimeException ignored) {
			}
		}
		Identifier id = BuiltInRegistries.BLOCK.getKey(state.getBlock());
		String bedrockName = reverseBlockId(id != null ? id.toString() : "minecraft:stone");
		warnOnce("fallback-block-def",
			"Placement using fabricated clicked-block definition (no blockDefinitionProvider wired); "
				+ "exact only for property-less blocks, ignored by Cloudburst upstream");
		return fallbackBlockDefinition(bedrockName);
	}

	private BlockDefinition fallbackBlockDefinition(String bedrockName) {
		return fallbackBlockDefs.computeIfAbsent(bedrockName, name -> {
			int runtimeId = 0;
			try {
				if (blockResolver != null) {
					if (isHashedMode()) {
						runtimeId = BlockPalette.hashBlockState(name, Map.of());
					} else {
						for (int i = 0; i < MAX_PALETTE_PROBE; i++) {
							BedrockBlockState state = blockResolver.apply(i);
							if (state == null) {
								break;
							}
							if (name.equals(state.name()) && state.properties().isEmpty()) {
								runtimeId = i;
								break;
							}
						}
					}
				}
			} catch (RuntimeException ignored) {
				runtimeId = 0;
			}
			return new SimpleBlockDefinition(name, runtimeId, NbtMap.EMPTY);
		});
	}

	private boolean isHashedMode() {
		Boolean cached = hashedMode;
		if (cached != null) {
			return cached;
		}
		boolean hashed = true;
		if (blockResolver != null) {
			try {
				BedrockBlockState probe = blockResolver.apply(BlockPalette.hashBlockState("minecraft:stone", Map.of()));
				hashed = probe != null && "minecraft:stone".equals(probe.name());
			} catch (RuntimeException ignored) {
				hashed = true;
			}
		}
		hashedMode = hashed;
		return hashed;
	}

	/** Java item id -> Bedrock id (only where they differ; wire format sends runtime ids, names are for logs/fallbacks). */
	private static String reverseItemId(String javaId) {
		return switch (javaId) {
			case "minecraft:grass_block" -> "minecraft:grass";
			case "minecraft:dirt_path" -> "minecraft:grass_path";
			case "minecraft:cobweb" -> "minecraft:web";
			case "minecraft:short_grass" -> "minecraft:tallgrass";
			case "minecraft:sunflower" -> "minecraft:double_plant";
			case "minecraft:sugar_cane" -> "minecraft:reeds";
			case "minecraft:dead_bush" -> "minecraft:deadbush";
			case "minecraft:lily_pad" -> "minecraft:waterlily";
			case "minecraft:melon" -> "minecraft:melon_block";
			case "minecraft:jack_o_lantern" -> "minecraft:lit_pumpkin";
			case "minecraft:stone_bricks" -> "minecraft:stone_brick";
			case "minecraft:bricks" -> "minecraft:brick";
			case "minecraft:spawner" -> "minecraft:monster_spawner";
			case "minecraft:nether_portal" -> "minecraft:portal";
			case "minecraft:oak_door" -> "minecraft:wooden_door";
			case "minecraft:oak_planks" -> "minecraft:planks";
			default -> javaId;
		};
	}

	/** Java block id -> Bedrock block name (only where they differ). */
	private static String reverseBlockId(String javaId) {
		return switch (javaId) {
			case "minecraft:grass_block" -> "minecraft:grass";
			case "minecraft:dirt_path" -> "minecraft:grass_path";
			case "minecraft:cobweb" -> "minecraft:web";
			case "minecraft:short_grass" -> "minecraft:tallgrass";
			case "minecraft:sunflower" -> "minecraft:double_plant";
			case "minecraft:sugar_cane" -> "minecraft:reeds";
			case "minecraft:dead_bush" -> "minecraft:deadbush";
			case "minecraft:lily_pad" -> "minecraft:waterlily";
			case "minecraft:melon" -> "minecraft:melon_block";
			case "minecraft:jack_o_lantern" -> "minecraft:lit_pumpkin";
			case "minecraft:stone_bricks" -> "minecraft:stone_brick";
			case "minecraft:bricks" -> "minecraft:brick";
			case "minecraft:spawner" -> "minecraft:monster_spawner";
			case "minecraft:nether_portal" -> "minecraft:portal";
			case "minecraft:oak_door" -> "minecraft:wooden_door";
			case "minecraft:oak_button" -> "minecraft:wooden_button";
			case "minecraft:oak_pressure_plate" -> "minecraft:wooden_pressure_plate";
			case "minecraft:oak_slab" -> "minecraft:wooden_slab";
			case "minecraft:oak_stairs" -> "minecraft:wooden_stairs";
			case "minecraft:oak_fence" -> "minecraft:wooden_fence";
			case "minecraft:oak_fence_gate" -> "minecraft:wooden_fence_gate";
			case "minecraft:oak_log" -> "minecraft:log";
			case "minecraft:acacia_log" -> "minecraft:log2";
			case "minecraft:oak_leaves" -> "minecraft:leaves";
			case "minecraft:acacia_leaves" -> "minecraft:leaves2";
			case "minecraft:oak_planks" -> "minecraft:planks";
			case "minecraft:white_wool" -> "minecraft:wool";
			case "minecraft:white_carpet" -> "minecraft:carpet";
			case "minecraft:terracotta" -> "minecraft:hardened_clay";
			default -> javaId;
		};
	}

	// --- misc -----------------------------------------------------------------------

	private void snapshotSelected(LocalPlayer player) {
		try {
			ItemStack selected = player.getInventory().getSelectedItem();
			prevSelectedSlot = player.getInventory().getSelectedSlot();
			prevSelectedItem = selected != null ? selected.getItem() : null;
			prevSelectedCount = selected != null ? selected.getCount() : 0;
		} catch (RuntimeException ignored) {
			prevSelectedSlot = -1;
			prevSelectedItem = null;
			prevSelectedCount = 0;
		}
	}

	private void resetRenderState() {
		if (breakPos != null) {
			try {
				Minecraft mc = Minecraft.getInstance();
				if (mc != null && mc.player != null && mc.level instanceof ClientLevel level) {
					clearCrackSession(level, mc.player.getId(), breakPos);
				}
			} catch (RuntimeException ignored) {
			}
		}
		breakPos = null;
		crackProgress = 0.0f;
		breakFace = 0;
		breakCooldown = 0;
		attackWasDown = false;
		useWasDown = false;
		dropWasDown = false;
		lastSentSelectedSlot = -1;
		repeatAdjacent = null;
		repeatCountdown = -1;
		prevSelectedSlot = -1;
		prevSelectedItem = null;
		prevSelectedCount = 0;
	}

	private static boolean isDown(net.minecraft.client.KeyMapping key) {
		try {
			return key != null && key.isDown();
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private void warnOnce(String key, String message, Object... args) {
		if (warned.add(key)) {
			BeLink.LOGGER.warn("InteractionBridge: " + message, args);
		}
	}
}
