package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BedrockConnectionManager;
import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;
import org.cloudburstmc.math.vector.Vector3f;
import org.cloudburstmc.protocol.bedrock.data.PlayerAuthInputData;
import org.cloudburstmc.protocol.bedrock.data.inventory.HandSlot;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.InventoryTransactionType;
import org.cloudburstmc.protocol.bedrock.data.inventory.transaction.ItemUseTransaction;
import org.cloudburstmc.protocol.bedrock.packet.AnimatePacket;
import org.cloudburstmc.protocol.bedrock.packet.InventoryTransactionPacket;
import org.cloudburstmc.protocol.bedrock.packet.PlayerAuthInputPacket;

import java.util.OptionalLong;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Supplier;

/**
 * Entity attacking: mirrors local attack swings to the Bedrock server.
 *
 * <p>Vanilla already attacks locally (against the discard connection) and
 * swings locally on the click edge; this bridge only reports the swing to
 * Bedrock. Upstream Cloudburst handling (checked in {@code PlayerPacketHandler}):
 * {@code InventoryTransactionPacket} type {@code ITEM_USE_ON_ENTITY} with
 * {@code actionType == 1} calls {@code player.attack(target)} server-side
 * (with reach/aliveness checks, using the server's own selected item);
 * {@code AnimatePacket} {@code SWING_ARM} is broadcast to viewers; auth-input
 * {@code MISSED_SWING} triggers server-side {@code swingAtAir}.</p>
 *
 * <p><b>Wiring (main agent):</b> construct in {@code WorldBridge.register}
 * next to {@link InteractionBridge} with the connection manager, a
 * local-runtime-id supplier (WorldBridge's {@code () -> runtimeEntityId})
 * and a selected-item supplier, then call {@link #appendTo} from
 * {@code WorldBridge.tickMovement} immediately after
 * {@code interactionBridge.appendTo(packet)} and before
 * {@code sendPacket(packet)}. {@code InteractionBridge} exposes no public
 * accessor for its cached server item descriptors, so unless the main agent
 * adds one, pass a supplier defaulting to {@link ItemData#AIR} (upstream
 * reads the server's own selected item for attacks anyway; only STAB
 * weapons special-case the item, via the server inventory).</p>
 *
 * <p><b>Threading:</b> {@link #appendTo} reads live Java client state and
 * must only be called on the render thread (per tick, while the auth-input
 * packet is being built). The {@code manager.sendPacket} calls it makes are
 * thread-safe.</p>
 *
 * <p><b>Detection:</b> a swing attempt occurs on the attack-key press edge,
 * and repeatedly while held once the attack strength is fully charged
 * ({@code getAttackStrengthScale(0f) >= 1.0f}). Vanilla only attacks on the
 * click edge and resets its attack ticker when it does, so a held-repeat
 * swing here is synthetic and would otherwise re-fire every tick while the
 * clamped scale stays at 1.0; repeats are therefore additionally gated by
 * the current item's attack delay. Swing detection is skipped while a
 * screen is open, while spectating, or while using an item (all cases
 * where vanilla does not attack).</p>
 */
public final class AttackBridge {
	/** Must match WorldBridge/InteractionBridge wire offset: Bedrock positions carry the eye offset. */
	private static final double BEDROCK_EYE_OFFSET = 1.62;

	private final BedrockConnectionManager manager;
	private final Supplier<Long> localRuntimeIdSupplier;
	private final Supplier<ItemData> selectedItemSupplier;
	private final Set<String> warned = ConcurrentHashMap.newKeySet();

	// Render-thread-only swing-detection state.
	private boolean attackWasDown;
	private int heldRepeatCooldownTicks;

	public AttackBridge(BedrockConnectionManager manager,
		Supplier<Long> localRuntimeIdSupplier,
		Supplier<ItemData> selectedItemSupplier) {
		this.manager = manager;
		this.localRuntimeIdSupplier = localRuntimeIdSupplier;
		this.selectedItemSupplier = selectedItemSupplier;
	}

	/**
	 * Render thread only, per tick: detects attack swings, sends the swing
	 * animation and (for tracked entity targets) the attack transaction via
	 * the manager, and adds {@code MISSED_SWING} to {@code packet} when
	 * swinging at air. Call immediately before the packet is sent.
	 */
	public void appendTo(PlayerAuthInputPacket packet) {
		if (packet == null) {
			return;
		}
		Minecraft mc = Minecraft.getInstance();
		if (mc == null || mc.player == null || mc.level == null) {
			attackWasDown = false;
			heldRepeatCooldownTicks = 0;
			return;
		}
		LocalPlayer player = mc.player;
		boolean attackDown = isDown(mc.options != null ? mc.options.keyAttack : null);
		boolean edge = attackDown && !attackWasDown;
		boolean swing = false;
		try {
			if (isScreenOpen(mc) || isSpectator(mc, player) || isUsingItem(player)) {
				heldRepeatCooldownTicks = 0;
			} else if (edge) {
				swing = true;
			} else if (attackDown) {
				if (heldRepeatCooldownTicks > 0) {
					heldRepeatCooldownTicks--;
				} else if (isFullyCharged(player)) {
					swing = true;
				}
			} else {
				heldRepeatCooldownTicks = 0;
			}
			if (swing) {
				try {
					handleSwing(mc, player, packet);
				} catch (RuntimeException e) {
					warnOnce("swing", "Attack swing handling failed: {}", e.getMessage());
				}
				heldRepeatCooldownTicks = attackDelayTicks(player);
			}
		} finally {
			attackWasDown = attackDown;
		}
	}

	private void handleSwing(Minecraft mc, LocalPlayer player, PlayerAuthInputPacket packet) {
		// Other players see our swing on any attack press, entity/block/air alike.
		if (manager == null) {
			warnOnce("no-manager", "AttackBridge has no BedrockConnectionManager; attack/animate packets are skipped");
		} else {
			long localRuntimeId = resolveLocalRuntimeId(player);
			if (localRuntimeId == 0) {
				warnOnce("no-runtime-id", "No local runtime entity id available; swing animation skipped until known");
			} else {
				sendSwingAnimation(localRuntimeId);
			}
		}

		EntityHitResult entityHit = null;
		Entity target = null;
		try {
			// 26.4 has no targetedEntity field: crosshairPickEntity is the
			// picked entity and hitResult (EntityHitResult) carries the hit
			// location; pick sets both together, crosshair is the fallback.
			if (mc.hitResult instanceof EntityHitResult hit) {
				entityHit = hit;
				target = hit.getEntity();
			} else if (mc.crosshairPickEntity != null) {
				target = mc.crosshairPickEntity;
			}
		} catch (RuntimeException e) {
			warnOnce("target-read", "Could not read crosshair entity target: {}", e.getMessage());
		}

		if (target != null) {
			if (target == player || !target.isAlive() || target.isRemoved()) {
				return; // swing animation only; never attack ourselves or dead entities
			}
			OptionalLong targetRuntimeId = EntityBridge.runtimeIdOf(target);
			if (targetRuntimeId.isEmpty()) {
				warnOnce("untracked-target",
					"Attack target java entity id {} has no Bedrock runtime id; sending swing animation only",
					target.getId());
				return;
			}
			sendAttackTransaction(player, target, targetRuntimeId.getAsLong(),
				entityHit != null ? entityHit.getLocation() : null);
			return;
		}

		if (isAirSwing(mc)) {
			try {
				Set<PlayerAuthInputData> inputData = packet.getInputData();
				if (inputData != null) {
					inputData.add(PlayerAuthInputData.MISSED_SWING);
				}
			} catch (RuntimeException e) {
				warnOnce("missed-swing", "Could not add MISSED_SWING to auth input: {}", e.getMessage());
			}
		}
		// Block hit: animation only. Block breaking is InteractionBridge's
		// auth-input block actions; no MISSED_SWING, no entity transaction.
	}

	private void sendSwingAnimation(long localRuntimeId) {
		try {
			AnimatePacket animate = new AnimatePacket();
			animate.setAction(AnimatePacket.Action.SWING_ARM);
			animate.setRuntimeEntityId(localRuntimeId);
			animate.setHand(HandSlot.MAINHAND);
			animate.setSwingSource(AnimatePacket.SwingSource.ATTACK);
			animate.setData(0.0f);
			manager.sendPacket(animate);
		} catch (RuntimeException e) {
			warnOnce("animate", "Swing AnimatePacket failed: {}", e.getMessage());
		}
	}

	private void sendAttackTransaction(LocalPlayer player, Entity target, long targetRuntimeId,
		Vec3 hitLocation) {
		if (manager == null) {
			return; // already warned by the caller
		}
		int hotbarSlot;
		try {
			hotbarSlot = player.getInventory().getSelectedSlot();
		} catch (RuntimeException e) {
			warnOnce("hotbar-slot", "Could not read selected hotbar slot: {}", e.getMessage());
			return;
		}
		if (hotbarSlot < 0 || hotbarSlot > 8) {
			warnOnce("hotbar-slot-range", "Selected hotbar slot {} out of range; attack transaction skipped", hotbarSlot);
			return;
		}
		Vector3f clickPosition = hitLocation != null
			? Vector3f.from((float) (hitLocation.x - target.getX()),
				(float) (hitLocation.y - target.getY()),
				(float) (hitLocation.z - target.getZ()))
			: Vector3f.from(0.0f, 0.0f, 0.0f);
		try {
			// The v2225 serializer (used by v2259) writes legacyRequestId,
			// transactionType, actions and, for ITEM_USE_ON_ENTITY:
			// runtimeEntityId, actionType, hotbarSlot, hand, itemInHand,
			// playerPosition, clickPosition. Trigger/prediction/cooldown
			// are not written for this type, but are set to the real-client
			// values anyway (harmless, and correct if a codec writes them).
			InventoryTransactionPacket tx = new InventoryTransactionPacket();
			tx.setTransactionType(InventoryTransactionType.ITEM_USE_ON_ENTITY);
			tx.setActionType(1); // attack entity (0 = interact with entity)
			tx.setRuntimeEntityId(targetRuntimeId);
			tx.setHotbarSlot(hotbarSlot);
			tx.setItemInHand(selectedItem());
			tx.setClickPosition(clickPosition);
			tx.setPlayerPosition(Vector3f.from((float) player.getX(),
				(float) (player.getY() + BEDROCK_EYE_OFFSET), (float) player.getZ()));
			tx.setHand(HandSlot.MAINHAND);
			tx.setTriggerType(ItemUseTransaction.TriggerType.SIMULATION_TICK);
			tx.setClientInteractPrediction(ItemUseTransaction.PredictedResult.SUCCESS);
			tx.setClientCooldownState(0);
			tx.setLegacyRequestId(0);
			tx.setUsingNetIds(false);
			manager.sendPacket(tx);
		} catch (RuntimeException e) {
			warnOnce("attack-tx", "Attack InventoryTransactionPacket failed: {}", e.getMessage());
		}
	}

	/** Never null: the supplier's descriptor, or {@link ItemData#AIR}. */
	private ItemData selectedItem() {
		Supplier<ItemData> supplier = selectedItemSupplier;
		if (supplier != null) {
			try {
				ItemData data = supplier.get();
				if (data != null) {
					return data;
				}
			} catch (RuntimeException e) {
				warnOnce("selected-item", "Selected-item supplier failed: {}", e.getMessage());
			}
		}
		return ItemData.AIR;
	}

	private long resolveLocalRuntimeId(LocalPlayer player) {
		Supplier<Long> supplier = localRuntimeIdSupplier;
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
			if (player != null && player.getId() != 0) {
				return player.getId();
			}
		} catch (RuntimeException ignored) {
		}
		return 0L;
	}

	private static boolean isScreenOpen(Minecraft mc) {
		try {
			return mc.gui != null && mc.gui.screen() != null;
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private static boolean isSpectator(Minecraft mc, LocalPlayer player) {
		try {
			return player.isSpectator() || (mc.gameMode != null && mc.gameMode.isSpectator());
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private static boolean isUsingItem(LocalPlayer player) {
		try {
			return player.isUsingItem();
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private static boolean isAirSwing(Minecraft mc) {
		try {
			return mc.hitResult == null || mc.hitResult.getType() == HitResult.Type.MISS;
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private static boolean isFullyCharged(LocalPlayer player) {
		try {
			return player.getAttackStrengthScale(0.0f) >= 1.0f;
		} catch (RuntimeException ignored) {
			return false;
		}
	}

	private static int attackDelayTicks(LocalPlayer player) {
		try {
			return Math.max(1, (int) Math.ceil(player.getCurrentItemAttackStrengthDelay()));
		} catch (RuntimeException ignored) {
			return 12;
		}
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
			BeLink.LOGGER.warn("AttackBridge: " + message, args);
		}
	}
}
