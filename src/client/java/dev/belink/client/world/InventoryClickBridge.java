package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.client.gui.screens.inventory.InventoryScreen;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerId;
import org.cloudburstmc.protocol.bedrock.data.inventory.ContainerSlotType;
import org.cloudburstmc.protocol.bedrock.data.inventory.FullContainerName;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryActionData;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventorySource;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryTransactionType;
import org.cloudburstmc.protocol.bedrock.packet.InventoryContentPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventorySlotPacket;
import org.cloudburstmc.protocol.bedrock.packet.InventoryTransactionPacket;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Draggable/clickable player-inventory sync for legacy Bedrock servers:
 * diffs the local Java inventory (slots 0..40 plus the menu-carried stack)
 * against a snapshot of the last server-sent inventory each tick and sends
 * the difference as one legacy {@link InventoryTransactionPacket} NORMAL.
 *
 * <p><b>Wiring (main agent):</b></p>
 * <pre>{@code
 * // WorldBridge.register(BedrockConnectionManager), after the
 * // InteractionBridge/AttackBridge addListener calls:
 * InventoryClickBridge clicks = new InventoryClickBridge(manager);
 * this.inventoryClickBridge = clicks;
 * manager.addListener(clicks);
 *
 * // WorldBridge.tickMovement, after interactionBridge.appendTo(packet)
 * // and before mgr.sendPacket(packet):
 * InventoryClickBridge clicks2 = inventoryClickBridge;
 * if (clicks2 != null) {
 *     clicks2.tick(client); // never throws (RuntimeException caught inside)
 * }
 * }</pre>
 * Registration order matters only in that {@code WorldBridge} is already
 * the primary listener (set by {@code register}); this bridge's snapshot
 * converges when WorldBridge's queued {@code applyInventoryContent}/
 * {@code applyInventorySlot} tasks have run (see pending logic below).
 *
 * <p><b>Transaction format (source evidence).</b> Modern upstream
 * Cloudburst ({@code PlayerPacketHandler.handle(InventoryTransactionPacket)},
 * develop) only handles NORMAL as the exact 2-action drop pattern and
 * logs "Ignoring unsupported normal inventory transaction" otherwise;
 * current PowerNukkitX ({@code InventoryTransactionHandler} on beta) does
 * the same for NORMAL (drop only, container action first) and expects
 * clicks via ItemStackRequest. Both therefore ignore this bridge's click
 * packets. The legacy path implemented here targets the pre-auth
 * NukkitX-family servers (older PNX, CubeCraft-style forks) whose handler
 * (CloudburstMC/Nukkit {@code Player.handleDataPacket} ->
 * {@code NetworkInventoryAction.createInventoryAction} ->
 * {@code InventoryTransaction}) processes NORMAL by turning every
 * CONTAINER-source action into a {@code SlotChangeAction(window, slot,
 * oldItem, newItem)} and executing the batch only if
 * {@code matchItems()} is <em>balanced</em> (multiset of source items
 * equals multiset of target items) and every slot's current server item
 * equals the action's source item. Two consequences shape the format:</p>
 * <ul>
 *   <li>Every changed slot is one CONTAINER action
 *       {@code (fromItem = server snapshot descriptor, toItem = local
 *       descriptor)} -- pickup is {@code item -> AIR}, place is
 *       {@code AIR -> item}, swap/count-change is a single action.</li>
 *   <li>The cursor must participate or {@code matchItems()} rejects the
 *       batch (e.g. a lone pickup is unbalanced). Legacy clients address
 *       the cursor as the UI container (124) slot 0
 *       ({@code PlayerCursorInventory} sits at offset 0 of the
 *       {@code PlayerUIInventory} window; crafting grid is offset 28,
 *       big grid 32, created-output slot 50), so a carried-stack change
 *       adds one CONTAINER action
 *       {@code (window=124, slot=0, fromItem=oldCarried, toItem=newCarried)}.
 *       Slot-only actions without the cursor action would be rejected by
 *       exactly the servers this path targets.</li>
 * </ul>
 * <p>Armor uses container 120 slots 0..3 (helmet..boots on the wire),
 * offhand container 119 slot 0, main/hotbar container 0 slots 0..35 --
 * the same mapping WorldBridge/InteractionBridge use inbound. All items
 * are sent non-null ({@link ItemData#AIR} for empty), copied from
 * InteractionBridge's construction patterns
 * ({@code InventoryTransactionType.NORMAL}, legacy request id 0).</p>
 *
 * <p><b>Snapshot:</b> this bridge keeps its own per-slot
 * {@code (descriptor, translated stack)} copy (InteractionBridge's cache
 * has no accessor), fed by {@link #onInventoryContent}/
 * {@link #onInventorySlot} for containers 0 (slots 0..35), 120 (armor)
 * and 119 (offhand) using WorldBridge's {@code javaSlotFor} mapping.
 * {@code MobEquipment}/{@code MobArmorEquipment} are deliberately not
 * used: they are entity-wide packets (other players nearby would poison
 * the snapshot), while inventory content/slot packets are own-inventory
 * authoritative. Server-sent cursor (UI) slots are likewise ignored --
 * the cursor inventory is only ever mutated by our own transactions, and
 * WorldBridge does not apply UI slots to the Java menu either. A server
 * update first lands as <em>pending</em>: the slot joins diffing only
 * once the local stack equals the snapshot stack (i.e. WorldBridge's
 * queued apply has run), or after a 3s timeout adopts the local stack,
 * so the initial inventory blast cannot be mistaken for a local click.</p>
 *
 * <p><b>Diffing:</b> {@link #tick(Minecraft)} (render thread) compares
 * slots 0..40 and {@code player.inventoryMenu.getCarried()} to armed
 * snapshot entries with {@link ItemStack#matches} (count + item +
 * components). Unknown (never server-sent) slots are skipped, not
 * treated as empty. Ticks are skipped while dead/spectator, while a
 * non-inventory container menu/screen is open (chests etc. are out of
 * scope; the server resyncs those), and while not in-game. While the
 * inventory screen is open the batch is sent as computed; with no
 * screen open it is sent only if balanced -- unbalanced no-screen diffs
 * are the locally predicted side effects other subsystems already report
 * (count consumed by block placement/eating, Q-drop via InteractionBridge,
 * durability damage), and sending them would double-report or be rejected
 * anyway; the server slot updates those subsystems elicit converge the
 * snapshot instead. On send, snapshot entries for changed slots/carried
 * are optimistically replaced with the descriptors actually sent (server
 * InventorySlot/Content updates overwrite them authoritatively whenever
 * they arrive, pending-convergence applies).</p>
 *
 * <p><b>Descriptor strategy</b> for a local {@code toItem} stack, in order:</p>
 * <ol>
 *   <li>Verbatim snapshot descriptor whose translated stack matches the
 *       local stack exactly ({@code ItemStack.matches}).</li>
 *   <li>Snapshot descriptor from a stack with the same item+components
 *       ignoring count (same slot first, then old carried, then any slot),
 *       re-counted via {@code toBuilder()} -- this preserves tags,
 *       legacy damage-as-variant encodings (wool color etc.) and any
 *       block definition the server sent.</li>
 *   <li>Codec item-definition registry
 *       ({@code getItemDefinitions().getDefinition(bedrockId)}; the
 *       registry's by-name lookup is {@code SimpleDefinitionRegistry}).
 *       {@code BedrockConnectionManager} exposes no session accessor, so
 *       the private {@code session} field is reached reflectively
 *       (WorldBridge already uses reflection for client state), then
 *       {@code session.getPeer().getCodecHelper()}. The registry can be
 *       the empty StartGame fallback or incomplete when the server's
 *       ItemComponentPacket failed to decode, hence this is only a
 *       fallback; built descriptors carry no NBT tag.</li>
 * </ol>
 * <p>If no descriptor can be built for any changed slot/carried, the whole
 * tick's batch is aborted unsent (a partial batch would be unbalanced or
 * would move the cursor without its slot) and retried next tick;
 * warn-once per item. Fabricated runtime-id-0 definitions are deliberately
 * not used for clicks: they decode as air server-side and poison the
 * batch's balance check. Acceptable degradation: the local change stays a
 * ghost until the next server inventory update overwrites it.</p>
 *
 * <p><b>Limitations:</b> modern auth-inventory servers ignore this packet
 * type for clicks (see above); 2x2/3x3 crafting (grid/result slots are
 * UI-container slots 28+/50, not modeled -- crafting results proceed
 * unbalanced while the inventory screen is open and the server
 * rejects/resyncs), creative-mode item creation (SOURCE_CREATIVE actions
 * not implemented; the picker menu is also gated out), throwing the
 * carried stack out of the inventory screen (would need a WORLD
 * DROP_ITEM cursor pair), and any non-player container UI. Armor and
 * offhand <em>are</em> synced (containers 120/119) subject to the server's
 * own slot validation.</p>
 *
 * <p><b>Threading:</b> callbacks run on Netty threads and only touch the
 * concurrent snapshot map; {@link #tick(Minecraft)} runs on the render
 * thread and never throws into {@code tickMovement}.</p>
 */
public final class InventoryClickBridge implements BedrockConnectionManager.Listener {
	/** Java inventory indices covered by the diff (0..35 main/hotbar, 36..39 armor, 40 offhand). */
	private static final int SLOT_COUNT = 41;
	/** Bedrock wire slot for the cursor inside the UI container (PlayerCursorInventory offset 0). */
	private static final int CURSOR_UI_SLOT = 0;
	/** How long a server slot update may stay unapplied locally before the local stack is adopted. */
	private static final long PENDING_TIMEOUT_MILLIS = 3000;

	/** One snapshot slot: verbatim server descriptor plus its Java translation. */
	private record Snapshot(ItemData descriptor, ItemStack stack, boolean applied, long pendingSinceMillis) {
	}

	private static final Snapshot EMPTY_APPLIED = new Snapshot(ItemData.AIR, ItemStack.EMPTY, true, 0L);

	private final BedrockConnectionManager manager;
	/** Server-descriptor + translated-stack snapshot by Java inventory slot (0..40). */
	private final ConcurrentHashMap<Integer, Snapshot> snapshots = new ConcurrentHashMap<>();
	/** Cursor snapshot; starts empty and is only advanced by our own sent transactions. */
	private volatile Snapshot carriedSnapshot = EMPTY_APPLIED;
	private final Set<String> warned = ConcurrentHashMap.newKeySet();

	// Reflective session -> peer -> codec-helper accessors (BedrockConnectionManager
	// has no session accessor; see class javadoc). Resolved lazily, retried on failure.
	private volatile Field sessionField;
	private volatile Method getPeerMethod;
	private volatile Method getCodecHelperMethod;
	private volatile Method getItemDefinitionsMethod;
	private volatile Method getBlockDefinitionsMethod;
	private volatile Method getDefinitionByNameMethod;

	public InventoryClickBridge(BedrockConnectionManager manager) {
		this.manager = manager;
	}

	// --- inbound: server inventory snapshot (Netty threads) ---------------------

	@Override
	public void onInventoryContent(InventoryContentPacket packet) {
		if (packet == null || packet.getContents() == null) {
			return;
		}
		int containerId = packet.getContainerId();
		FullContainerName containerName = packet.getContainerNameData();
		List<ItemData> contents = packet.getContents();
		for (int slot = 0; slot < contents.size(); slot++) {
			int javaSlot = javaSlotFor(containerId, containerName, slot);
			if (javaSlot >= 0) {
				rememberServerItem(javaSlot, contents.get(slot));
			}
			// Cursor (named CURSOR / UI container) intentionally not snapshotted: see class javadoc.
		}
	}

	@Override
	public void onInventorySlot(InventorySlotPacket packet) {
		if (packet == null) {
			return;
		}
		int javaSlot = javaSlotFor(packet.getContainerId(), packet.getContainerNameData(), packet.getSlot());
		if (javaSlot >= 0) {
			rememberServerItem(javaSlot, packet.getItem());
		}
	}

	/**
	 * Caches a server-sent descriptor (and its translation) for a Java slot
	 * as pending-application state. Safe from any thread. Mirrors
	 * {@code InteractionBridge.rememberServerItem}, plus the translated
	 * stack this bridge diffs against.
	 */
	public void rememberServerItem(int javaSlot, ItemData data) {
		if (javaSlot < 0 || javaSlot >= SLOT_COUNT) {
			return;
		}
		try {
			if (isAir(data)) {
				snapshots.put(javaSlot, new Snapshot(ItemData.AIR, ItemStack.EMPTY, false,
					System.currentTimeMillis()));
				return;
			}
			ItemStack translated = ItemTranslator.translate(data);
			ItemStack stored = translated == null || translated.isEmpty() ? ItemStack.EMPTY : translated.copy();
			// A descriptor ItemTranslator could not map (stone fallback) is still a
			// truthful donor for its own item; keep it verbatim.
			snapshots.put(javaSlot, new Snapshot(data, stored, false, System.currentTimeMillis()));
		} catch (RuntimeException ignored) {
			// A malformed item must not wedge the snapshot; the slot stays unknown/pending.
		}
	}

	@Override
	public void onDisconnect(String reason) {
		snapshots.clear();
		carriedSnapshot = EMPTY_APPLIED;
	}

	/** Maps a Bedrock container+slot to a Java player-inventory slot, or -1. Kept in sync with WorldBridge. */
	private static int javaSlotFor(int containerId, FullContainerName containerName, int slot) {
		ContainerSlotType named = containerName != null ? containerName.getContainer() : null;
		if (named == ContainerSlotType.ARMOR || containerId == ContainerId.ARMOR) {
			return switch (slot) {
				case 0 -> 39; // helmet
				case 1 -> 38; // chestplate
				case 2 -> 37; // leggings
				case 3 -> 36; // boots
				default -> -1;
			};
		}
		if (named == ContainerSlotType.OFFHAND || containerId == ContainerId.OFFHAND) {
			return slot == 0 ? 40 : -1;
		}
		if (named == ContainerSlotType.INVENTORY) {
			// Named inventory UI container: main-grid slots only (Java 9..35).
			return slot >= 0 && slot <= 26 ? 9 + slot : -1;
		}
		if (named == ContainerSlotType.HOTBAR) {
			return slot >= 0 && slot <= 8 ? slot : -1;
		}
		if (named == ContainerSlotType.HOTBAR_AND_INVENTORY || containerId == ContainerId.INVENTORY) {
			return slot >= 0 && slot <= 35 ? slot : -1;
		}
		// CURSOR and every other container: -1 (not player-inventory slots).
		return -1;
	}

	/** Bedrock container id for a Java slot's click action. */
	private static int containerIdForSlot(int javaSlot) {
		if (javaSlot <= 35) {
			return ContainerId.INVENTORY;
		}
		return javaSlot == 40 ? ContainerId.OFFHAND : ContainerId.ARMOR;
	}

	/** Bedrock slot inside its container for a Java slot (armor wire order is helmet..boots). */
	private static int bedrockSlotForSlot(int javaSlot) {
		return switch (javaSlot) {
			case 36 -> 3; // boots
			case 37 -> 2; // leggings
			case 38 -> 1; // chestplate
			case 39 -> 0; // helmet
			default -> javaSlot; // 0..35 inventory, 40 offhand slot 0
		};
	}

	// --- outbound: per-tick diff (render thread) --------------------------------

	/** Convenience overload using the current client instance. */
	public void tick() {
		tick(Minecraft.getInstance());
	}

	/**
	 * Diffs the live Java inventory against the server snapshot and sends
	 * one legacy NORMAL transaction if anything changed. Call once per
	 * client tick on the render thread (from {@code WorldBridge.tickMovement}
	 * after {@code InteractionBridge.appendTo}, before the auth packet is
	 * sent). Never throws.
	 */
	public void tick(Minecraft mc) {
		try {
			tick0(mc);
		} catch (RuntimeException e) {
			warnOnce("tick", "Inventory click diff failed: {}", e.getMessage());
		}
	}

	private void tick0(Minecraft mc) {
		BedrockConnectionManager mgr = manager;
		if (mgr == null) {
			warnOnce("no-manager", "InventoryClickBridge has no BedrockConnectionManager; click sync disabled");
			return;
		}
		if (mc == null) {
			mc = Minecraft.getInstance();
		}
		if (mc == null || mc.player == null || mc.level == null || !mgr.isInGame()) {
			return;
		}
		LocalPlayer player = mc.player;
		if (player.isDeadOrDying() || player.isSpectator()) {
			return;
		}
		// A different container menu (chest, crafting table, creative picker, ...)
		// means inventory clicks belong to a UI this bridge does not model.
		try {
			if (player.containerMenu != player.inventoryMenu) {
				return;
			}
		} catch (RuntimeException ignored) {
		}
		Screen screen = null;
		try {
			screen = mc.gui != null ? mc.gui.screen() : null;
		} catch (RuntimeException ignored) {
		}
		boolean inInventoryScreen = screen instanceof InventoryScreen;
		if (screen instanceof AbstractContainerScreen && !inInventoryScreen) {
			return;
		}
		Inventory inventory = player.getInventory();
		if (inventory == null || player.inventoryMenu == null) {
			return;
		}

		// Local stacks, normalized (empty slots share ItemStack.EMPTY).
		ItemStack[] local = new ItemStack[SLOT_COUNT];
		for (int slot = 0; slot < SLOT_COUNT; slot++) {
			local[slot] = normalize(inventory.getItem(slot));
		}
		ItemStack carriedLocal = normalize(player.inventoryMenu.getCarried());

		// Snapshot view for this tick + pending convergence pass. A pending slot
		// becomes diffable once WorldBridge's queued apply made local == snapshot;
		// after the timeout the local stack is adopted so a missed apply cannot
		// wedge the slot forever (the next server update re-pends it anyway).
		Snapshot[] snap = new Snapshot[SLOT_COUNT];
		long now = System.currentTimeMillis();
		for (int slot = 0; slot < SLOT_COUNT; slot++) {
			Snapshot entry = snapshots.get(slot);
			if (entry == null) {
				continue;
			}
			if (!entry.applied()) {
				if (stacksEqual(local[slot], entry.stack())) {
					entry = new Snapshot(entry.descriptor(), entry.stack(), true, 0L);
					snapshots.put(slot, entry);
				} else if (now - entry.pendingSinceMillis() >= PENDING_TIMEOUT_MILLIS) {
					ItemData adopted = local[slot].isEmpty() ? ItemData.AIR
						: descriptorForLocal(local[slot], entry, carriedSnapshot);
					entry = new Snapshot(adopted != null ? adopted : entry.descriptor(),
						copyOf(local[slot]), true, 0L);
					snapshots.put(slot, entry);
					warnOnce("pending-timeout-" + slot,
						"Server slot {} never converged; adopting local stack as snapshot", slot);
				}
			}
			snap[slot] = entry;
		}
		Snapshot carriedSnap = carriedSnapshot;

		List<Integer> changed = new ArrayList<>();
		for (int slot = 0; slot < SLOT_COUNT; slot++) {
			Snapshot entry = snap[slot];
			if (entry == null || !entry.applied()) {
				continue;
			}
			if (!stacksEqual(local[slot], entry.stack())) {
				changed.add(slot);
			}
		}
		boolean carriedChanged = !stacksEqual(carriedLocal, carriedSnap.stack());
		if (changed.isEmpty() && !carriedChanged) {
			return;
		}

		// Build the batch: one CONTAINER action per changed slot, plus the
		// cursor (UI container slot 0) action when the carried stack changed.
		List<InventoryActionData> actions = new ArrayList<>(changed.size() + 1);
		Map<Integer, ItemData> sentToItem = new HashMap<>();
		String failedItem = null;
		int failedSlot = -1;
		for (int slot : changed) {
			Snapshot entry = snap[slot];
			if (!local[slot].isEmpty() && isAir(entry.descriptor()) && !entry.stack().isEmpty()) {
				// Server stack without a usable descriptor: cannot state fromItem truthfully.
				failedItem = itemIdOf(local[slot]);
				failedSlot = slot;
				break;
			}
			ItemData toItem = local[slot].isEmpty() ? ItemData.AIR
				: descriptorForLocal(local[slot], entry, carriedSnap);
			if (toItem == null) {
				failedItem = itemIdOf(local[slot]);
				failedSlot = slot;
				break;
			}
			actions.add(new InventoryActionData(
				InventorySource.fromContainerWindowId(containerIdForSlot(slot)),
				bedrockSlotForSlot(slot), entry.descriptor(), toItem));
			sentToItem.put(slot, toItem);
		}
		ItemData carriedToItem = null;
		if (failedItem == null && carriedChanged) {
			if (!carriedLocal.isEmpty() && isAir(carriedSnap.descriptor()) && !carriedSnap.stack().isEmpty()) {
				failedItem = itemIdOf(carriedLocal);
				failedSlot = -1;
			} else {
				carriedToItem = carriedLocal.isEmpty() ? ItemData.AIR
					: descriptorForLocal(carriedLocal, carriedSnap, null);
				if (carriedToItem == null) {
					failedItem = itemIdOf(carriedLocal);
					failedSlot = -1;
				} else {
					actions.add(new InventoryActionData(
						InventorySource.fromContainerWindowId(ContainerId.UI),
						CURSOR_UI_SLOT, carriedSnap.descriptor(), carriedToItem));
				}
			}
		}
		if (failedItem != null) {
			// Abort the whole batch (see class javadoc) and retry next tick.
			warnOnce("descriptor-" + failedItem,
				"No server/registry ItemData for {} (slot {}); inventory click sync for this change is skipped "
					+ "until a server descriptor or item definition is available (server resync remains authoritative)",
				failedItem, failedSlot);
			return;
		}
		if (actions.isEmpty()) {
			return;
		}
		if (!inInventoryScreen && !isBalanced(actions)) {
			// Locally predicted change another subsystem already reports
			// (placement/eat consumption, Q-drop, durability): stay silent and
			// let the resulting server slot update converge the snapshot.
			debugOnce("unbalanced-outside-inventory",
				"Suppressing unbalanced inventory diff outside the inventory screen; server resync will converge it");
			return;
		}

		try {
			InventoryTransactionPacket tx = new InventoryTransactionPacket();
			tx.setTransactionType(InventoryTransactionType.NORMAL);
			tx.setLegacyRequestId(0);
			tx.getActions().addAll(actions);
			mgr.sendPacket(tx);
		} catch (RuntimeException e) {
			warnOnce("tx-send", "Click InventoryTransactionPacket failed: {}", e.getMessage());
			return;
		}

		// Optimistic advance: snapshot becomes exactly what we sent.
		for (int slot : changed) {
			snapshots.put(slot, new Snapshot(sentToItem.get(slot), copyOf(local[slot]), true, 0L));
		}
		if (carriedChanged) {
			carriedSnapshot = new Snapshot(carriedToItem, copyOf(carriedLocal), true, 0L);
		}
	}

	// --- descriptor construction --------------------------------------------------

	/**
	 * Best descriptor describing a local stack: verbatim donor snapshot entry
	 * (exact match, then same item+components re-counted; same-slot snapshot
	 * and old carried are preferred donors), else a registry-built descriptor.
	 * Returns {@link ItemData#AIR} for empty stacks, {@code null} when no
	 * truthful descriptor is available. Never fabricates runtime id 0.
	 */
	private ItemData descriptorForLocal(ItemStack local, Snapshot preferred, Snapshot secondary) {
		if (local == null || local.isEmpty()) {
			return ItemData.AIR;
		}
		List<Snapshot> candidates = new ArrayList<>();
		if (preferred != null) {
			candidates.add(preferred);
		}
		if (secondary != null) {
			candidates.add(secondary);
		}
		for (int slot = 0; slot < SLOT_COUNT; slot++) {
			Snapshot donor = snapshots.get(slot);
			if (donor != null) {
				candidates.add(donor);
			}
		}
		for (Snapshot donor : candidates) {
			if (donor == null || isAir(donor.descriptor()) || donor.stack() == null || donor.stack().isEmpty()) {
				continue;
			}
			try {
				if (ItemStack.matches(donor.stack(), local)) {
					return donor.descriptor();
				}
			} catch (RuntimeException ignored) {
			}
		}
		for (Snapshot donor : candidates) {
			if (donor == null || isAir(donor.descriptor()) || donor.stack() == null || donor.stack().isEmpty()) {
				continue;
			}
			try {
				if (ItemStack.isSameItemSameComponents(donor.stack(), local)) {
					return withCount(donor.descriptor(), local.getCount());
				}
			} catch (RuntimeException ignored) {
			}
		}
		return descriptorFromRegistry(local);
	}

	/** Registry-built descriptor (count/damage only, no tag), or {@code null} when unregistered. */
	private ItemData descriptorFromRegistry(ItemStack local) {
		Identifier javaId = null;
		try {
			javaId = BuiltInRegistries.ITEM.getKey(local.getItem());
		} catch (RuntimeException ignored) {
		}
		if (javaId == null) {
			return null;
		}
		String bedrockId = reverseItemId(javaId.toString());
		ItemDefinition definition = null;
		for (String candidate : new String[]{bedrockId, javaId.toString()}) {
			Object found = definitionByName(true, candidate);
			if (found instanceof ItemDefinition itemDefinition) {
				definition = itemDefinition;
				break;
			}
		}
		if (definition == null) {
			return null;
		}
		try {
			ItemData.Builder builder = ItemData.builder()
				.definition(definition)
				.count(Math.max(0, local.getCount()))
				.damage(local.isDamageableItem() ? local.getDamageValue() : 0)
				.usingNetId(false);
			if (local.getItem() instanceof BlockItem blockItem) {
				Identifier blockId = BuiltInRegistries.BLOCK.getKey(blockItem.getBlock());
				String bedrockBlock = reverseBlockId(blockId != null ? blockId.toString() : "minecraft:stone");
				Object foundBlock = definitionByName(false, bedrockBlock);
				// Fallback mirrors InteractionBridge: runtime id 0 is junk for the
				// clicked-block field shape, but the item definition above is real.
				builder.blockDefinition(foundBlock instanceof BlockDefinition blockDefinition
					? blockDefinition
					: new SimpleBlockDefinition(bedrockBlock, 0, NbtMap.EMPTY));
			}
			return builder.build();
		} catch (RuntimeException ignored) {
			return null;
		}
	}

	/** Reflective {@code session.getPeer().getCodecHelper()} (no manager accessor exists). */
	private Object codecHelper() {
		BedrockConnectionManager mgr = manager;
		if (mgr == null) {
			return null;
		}
		try {
			Field field = sessionField;
			if (field == null) {
				field = BedrockConnectionManager.class.getDeclaredField("session");
				field.setAccessible(true);
				sessionField = field;
			}
			Object session = field.get(mgr);
			if (session == null) {
				return null;
			}
			Method getPeer = getPeerMethod;
			if (getPeer == null) {
				getPeer = session.getClass().getMethod("getPeer");
				getPeerMethod = getPeer;
			}
			Object peer = getPeer.invoke(session);
			if (peer == null) {
				return null;
			}
			Method getHelper = getCodecHelperMethod;
			if (getHelper == null) {
				getHelper = peer.getClass().getMethod("getCodecHelper");
				getCodecHelperMethod = getHelper;
			}
			return getHelper.invoke(peer);
		} catch (ReflectiveOperationException | RuntimeException e) {
			warnOnce("registry-reflect", "Item definition registry unavailable via reflection: {}", e.getMessage());
			return null;
		}
	}

	/** {@code DefinitionRegistry.getDefinition(String)} by identifier, or {@code null}. */
	private Object definitionByName(boolean items, String identifier) {
		Object helper = codecHelper();
		if (helper == null) {
			return null;
		}
		try {
			Method getRegistry = items ? getItemDefinitionsMethod : getBlockDefinitionsMethod;
			if (getRegistry == null) {
				getRegistry = helper.getClass().getMethod(items ? "getItemDefinitions" : "getBlockDefinitions");
				if (items) {
					getItemDefinitionsMethod = getRegistry;
				} else {
					getBlockDefinitionsMethod = getRegistry;
				}
			}
			Object registry = getRegistry.invoke(helper);
			if (registry == null) {
				return null;
			}
			Method getDefinition = getDefinitionByNameMethod;
			if (getDefinition == null) {
				getDefinition = registry.getClass().getMethod("getDefinition", String.class);
				getDefinitionByNameMethod = getDefinition;
			}
			return getDefinition.invoke(registry, identifier);
		} catch (ReflectiveOperationException | RuntimeException e) {
			// Includes the interface default getDefinition(String) throwing
			// UnsupportedOperationException on registries without by-name support.
			warnOnce("registry-reflect", "Item definition lookup failed: {}", e.getMessage());
			return null;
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

	// --- balance check (legacy matchItems approximation) ---------------------------

	/** Multiset of (identifier@runtimeId, damage) counts on the have side must equal the need side. */
	private static boolean isBalanced(List<InventoryActionData> actions) {
		Map<String, Integer> have = new HashMap<>();
		Map<String, Integer> need = new HashMap<>();
		for (InventoryActionData action : actions) {
			addToBucket(have, action.getFromItem());
			addToBucket(need, action.getToItem());
		}
		return have.equals(need);
	}

	private static void addToBucket(Map<String, Integer> bucket, ItemData data) {
		if (isAir(data)) {
			return;
		}
		String key;
		try {
			key = data.getDefinition().getIdentifier() + "@" + data.getDefinition().getRuntimeId()
				+ "#" + data.getDamage();
		} catch (RuntimeException ignored) {
			return;
		}
		bucket.merge(key, data.getCount(), Integer::sum);
	}

	// --- small helpers --------------------------------------------------------------

	private static ItemStack normalize(ItemStack stack) {
		return stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack;
	}

	private static ItemStack copyOf(ItemStack stack) {
		return stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack.copy();
	}

	private static boolean stacksEqual(ItemStack a, ItemStack b) {
		ItemStack left = normalize(a);
		ItemStack right = normalize(b);
		if (left == right) {
			return true;
		}
		if (left.isEmpty() || right.isEmpty()) {
			return left.isEmpty() && right.isEmpty();
		}
		try {
			return ItemStack.matches(left, right);
		} catch (RuntimeException ignored) {
			return left.getItem() == right.getItem() && left.getCount() == right.getCount();
		}
	}

	private static boolean isAir(ItemData data) {
		if (data == null) {
			return true;
		}
		try {
			return data.isNull() || data.getCount() <= 0
				|| data.getDefinition() == null
				|| "minecraft:air".equals(data.getDefinition().getIdentifier());
		} catch (RuntimeException ignored) {
			return true;
		}
	}

	private static String itemIdOf(ItemStack stack) {
		try {
			Identifier id = BuiltInRegistries.ITEM.getKey(stack.getItem());
			return id != null ? id.toString() : String.valueOf(stack.getItem());
		} catch (RuntimeException ignored) {
			return String.valueOf(stack.getItem());
		}
	}

	/** Java item id -> Bedrock id (only where they differ). Kept in sync with InteractionBridge.reverseItemId. */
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

	/** Java block id -> Bedrock block name (only where they differ). Kept in sync with InteractionBridge.reverseBlockId. */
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

	private void debugOnce(String key, String message, Object... args) {
		if (warned.add("debug-" + key)) {
			BeLink.LOGGER.debug("InventoryClickBridge: " + message, args);
		}
	}

	private void warnOnce(String key, String message, Object... args) {
		if (warned.add(key)) {
			BeLink.LOGGER.warn("InventoryClickBridge: " + message, args);
		}
	}
}
