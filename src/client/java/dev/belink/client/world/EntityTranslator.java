package dev.belink.client.world;

import dev.belink.BeLink;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.entity.EntityType;
import org.jspecify.annotations.Nullable;

import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Maps Bedrock entity identifiers (e.g. {@code minecraft:zombie}) to vanilla
 * {@link EntityType}s. Most Bedrock identifiers match their Java counterparts
 * exactly; a small rename table covers the obvious divergences. Unknown ids
 * resolve to {@code null} (callers skip the entity) — there is deliberately
 * no fallback entity.
 *
 * <p>{@code minecraft:player} is special: in 26.4 {@code EntityType.PLAYER}
 * is registered with {@code createNothing}, so {@code type.create(level)}
 * returns {@code null}. Callers must construct
 * {@code net.minecraft.client.player.RemotePlayer} directly (as vanilla's
 * {@code ClientPacketListener.createEntityFromPacket} does). This translator
 * still resolves {@code player} to {@link EntityType#PLAYER} so callers can
 * detect it.</p>
 */
public final class EntityTranslator {
	private static final Set<String> WARNED = ConcurrentHashMap.newKeySet();

	/** Bedrock short id -> Java short id, for ids that differ between editions. */
	private static final Map<String, String> RENAMES = Map.ofEntries(
		Map.entry("npc", "villager"),
		Map.entry("xp_orb", "experience_orb"),
		Map.entry("fireworks_rocket", "firework_rocket"),
		Map.entry("ender_crystal", "end_crystal"),
		Map.entry("evocation_illager", "evoker"),
		Map.entry("evocation_fang", "evoker_fangs"),
		Map.entry("thrown_exp_bottle", "experience_bottle"),
		Map.entry("boat", "oak_boat"),
		Map.entry("chest_boat", "oak_chest_boat"),
		Map.entry("dragon", "ender_dragon")
	);

	private EntityTranslator() {
	}

	/**
	 * Resolves a Bedrock entity identifier to a Java entity type, or
	 * {@code null} if there is no mapping (warned once per id).
	 */
	public static @Nullable EntityType<?> resolve(@Nullable String bedrockIdentifier) {
		if (bedrockIdentifier == null || bedrockIdentifier.isBlank()) {
			return null;
		}
		String shortId = shortName(bedrockIdentifier);
		EntityType<?> direct = byId(bedrockIdentifier);
		if (direct != null) {
			return direct;
		}
		direct = byId("minecraft:" + shortId);
		if (direct != null) {
			return direct;
		}
		String renamed = RENAMES.get(shortId);
		if (renamed != null) {
			EntityType<?> renamedType = byId("minecraft:" + renamed);
			if (renamedType != null) {
				return renamedType;
			}
		}
		if (WARNED.add(shortId.toLowerCase(Locale.ROOT))) {
			BeLink.LOGGER.warn("No Java entity mapping for Bedrock entity {} — skipping it", bedrockIdentifier);
		}
		return null;
	}

	private static String shortName(String identifier) {
		String lower = identifier.trim().toLowerCase(Locale.ROOT);
		int colon = lower.indexOf(':');
		return colon >= 0 ? lower.substring(colon + 1) : lower;
	}

	private static @Nullable EntityType<?> byId(String id) {
		try {
			Identifier identifier = Identifier.parse(id);
			if (!BuiltInRegistries.ENTITY_TYPE.containsKey(identifier)) {
				return null;
			}
			return BuiltInRegistries.ENTITY_TYPE.getValue(identifier);
		} catch (RuntimeException e) {
			return null;
		}
	}
}
