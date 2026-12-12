package dev.belink.client.world;

import dev.belink.BeLink;
import net.minecraft.ChatFormatting;
import net.minecraft.core.component.DataComponents;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.chat.Style;
import net.minecraft.resources.Identifier;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import org.cloudburstmc.protocol.bedrock.data.definitions.BlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.ItemDefinition;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;
import org.cloudburstmc.protocol.bedrock.data.inventory.ItemData;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Translates a Bedrock network item stack into a Java {@link ItemStack} for
 * display in the (client-side) player inventory. Inventory interaction is
 * not synced back yet (server-authoritative item-stack requests are a later
 * milestone); this covers identifiers, counts, durability damage, and the
 * legacy display name/lore NBT.
 */
public final class ItemTranslator {
	private static final Set<String> WARNED = new HashSet<>();

	/** Legacy Bedrock item/block ids whose Java counterparts differ. */
	private static final Map<String, String> RENAMES = Map.ofEntries(
		Map.entry("grass", "grass_block"),
		Map.entry("grass_path", "dirt_path"),
		Map.entry("snow_layer", "snow"),
		Map.entry("web", "cobweb"),
		Map.entry("tallgrass", "short_grass"),
		Map.entry("double_plant", "sunflower"),
		Map.entry("reeds", "sugar_cane"),
		Map.entry("deadbush", "dead_bush"),
		Map.entry("waterlily", "lily_pad"),
		Map.entry("melon_block", "melon"),
		Map.entry("lit_pumpkin", "jack_o_lantern"),
		Map.entry("stone_brick", "stone_bricks"),
		Map.entry("brick", "bricks"),
		Map.entry("flowing_water", "water"),
		Map.entry("still_water", "water"),
		Map.entry("flowing_lava", "lava"),
		Map.entry("still_lava", "lava"),
		Map.entry("lit_furnace", "furnace"),
		Map.entry("lit_redstone_torch", "redstone_torch"),
		Map.entry("unlit_redstone_torch", "redstone_torch"),
		Map.entry("monster_spawner", "spawner"),
		Map.entry("portal", "nether_portal"),
		Map.entry("wooden_door", "oak_door"),
		Map.entry("wooden_button", "oak_button"),
		Map.entry("wooden_pressure_plate", "oak_pressure_plate"),
		Map.entry("wooden_slab", "oak_slab"),
		Map.entry("wooden_stairs", "oak_stairs"),
		Map.entry("wooden_fence", "oak_fence"),
		Map.entry("wooden_fence_gate", "oak_fence_gate"),
		Map.entry("log", "oak_log"),
		Map.entry("log2", "acacia_log"),
		Map.entry("leaves", "oak_leaves"),
		Map.entry("leaves2", "acacia_leaves"),
		Map.entry("planks", "oak_planks"),
		Map.entry("cave_air", "air"),
		Map.entry("void_air", "air")
	);

	/** Legacy color-by-damage order for wool/carpet/glass/concrete families. */
	private static final String[] DAMAGE_COLORS = {
		"white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
		"light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black"
	};

	private static final Set<String> COLORABLE = Set.of(
		"wool", "carpet", "stained_glass", "stained_glass_pane", "concrete",
		"concrete_powder", "hardened_clay", "stained_hardened_clay", "glazed_terracotta",
		"terracotta", "glass", "glass_pane", "bed", "banner");

	private ItemTranslator() {
	}

	public static ItemStack translate(ItemData data) {
		if (data == null || data.isNull() || data.getCount() <= 0) {
			return ItemStack.EMPTY;
		}
		String identifier = null;
		ItemDefinition definition = data.getDefinition();
		if (definition != null) {
			identifier = definition.getIdentifier();
		}
		BlockDefinition blockDefinition = data.getBlockDefinition();
		String blockIdentifier = null;
		Map<String, Object> blockState = Map.of();
		if (blockDefinition instanceof SimpleBlockDefinition simple) {
			blockIdentifier = simple.getIdentifier();
			if (simple.getState() != null) {
				@SuppressWarnings("unchecked")
				Map<String, Object> state = (Map<String, Object>) (Map<?, ?>) simple.getState();
				blockState = state;
			}
		} else if (blockDefinition != null) {
			blockIdentifier = blockDefinition.getClass().getSimpleName();
		}
		if (identifier == null || identifier.isBlank()) {
			identifier = blockIdentifier;
		}
		if (identifier == null || identifier.isBlank()) {
			warnOnce("<no-identifier>");
			ItemStack stack = new ItemStack(Items.STONE, data.getCount());
			applyDisplay(stack, data.getTag());
			applyFallbackStoneName(stack, data, identifier);
			return stack;
		}

		Item item = lookupItem(identifier, blockIdentifier, blockState, data.getDamage());
		if (item == null) {
			warnOnce(identifier);
			ItemStack stack = new ItemStack(Items.STONE, data.getCount());
			applyDisplay(stack, data.getTag());
			applyFallbackStoneName(stack, data, identifier);
			return stack;
		}
		ItemStack stack = new ItemStack(item, data.getCount());
		if (data.getDamage() > 0 && stack.isDamageableItem()) {
			try {
				stack.setDamageValue(Math.min(data.getDamage(), stack.getMaxDamage()));
			} catch (RuntimeException ignored) {
			}
		}
		applyDisplay(stack, data.getTag());
		return stack;
	}

	private static Item lookupItem(String identifier, String blockIdentifier,
		Map<String, Object> blockState, int damage) {
		String shortId = shortName(identifier);
		// Colored legacy families: minecraft:wool + damage/color state.
		if (COLORABLE.contains(shortId)) {
			String color = null;
			Object colorState = blockState.get("color");
			if (colorState != null) {
				color = String.valueOf(colorState);
			} else if (damage >= 0 && damage < DAMAGE_COLORS.length) {
				color = DAMAGE_COLORS[damage];
			}
			if (color != null) {
				String base = switch (shortId) {
					case "hardened_clay" -> "terracotta";
					case "stained_hardened_clay" -> "terracotta";
					case "stained_glass" -> "stained_glass";
					case "stained_glass_pane" -> "stained_glass_pane";
					default -> shortId;
				};
				Item colored = itemById("minecraft:" + color + "_" + base);
				if (colored != null) {
					return colored;
				}
			}
		}
		Item direct = itemById(identifier);
		if (direct != null) {
			return direct;
		}
		// Block-backed items (definition unresolved, block definition known).
		String blockShort = blockIdentifier != null ? shortName(blockIdentifier) : shortId;
		Item asBlockItem = blockItemById("minecraft:" + blockShort);
		if (asBlockItem != null) {
			return asBlockItem;
		}
		String renamed = RENAMES.get(shortId);
		if (renamed != null) {
			Item renamedItem = itemById("minecraft:" + renamed);
			if (renamedItem != null) {
				return renamedItem;
			}
			asBlockItem = blockItemById("minecraft:" + renamed);
			if (asBlockItem != null) {
				return asBlockItem;
			}
		}
		// Item id equals a block id with an item form.
		return blockItemById(identifier);
	}

	private static String shortName(String identifier) {
		int colon = identifier.indexOf(':');
		return colon >= 0 ? identifier.substring(colon + 1) : identifier;
	}

	private static Item itemById(String id) {
		try {
			Identifier identifier = Identifier.parse(id);
			if (!BuiltInRegistries.ITEM.containsKey(identifier)) {
				return null;
			}
			return BuiltInRegistries.ITEM.getValue(identifier);
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static Item blockItemById(String id) {
		try {
			Identifier identifier = Identifier.parse(id);
			if (!BuiltInRegistries.BLOCK.containsKey(identifier)) {
				return null;
			}
			net.minecraft.world.level.block.Block block = BuiltInRegistries.BLOCK.getValue(identifier);
			if (block == null) {
				return null;
			}
			Item item = block.asItem();
			return item == Items.AIR ? null : item;
		} catch (RuntimeException e) {
			return null;
		}
	}

	private static void applyDisplay(ItemStack stack, org.cloudburstmc.nbt.NbtMap tag) {
		if (tag == null) {
			return;
		}
		try {
			org.cloudburstmc.nbt.NbtMap display = tag.getCompound("display");
			if (display == null) {
				return;
			}
			String name = display.getString("Name");
			if (name != null && !name.isBlank()) {
				stack.set(DataComponents.CUSTOM_NAME, legacyText(name));
			}
			List<String> lore = display.getList("Lore", org.cloudburstmc.nbt.NbtType.STRING);
			if (lore != null && !lore.isEmpty()) {
				List<Component> lines = new ArrayList<>(lore.size());
				for (String line : lore) {
					lines.add(legacyText(line == null ? "" : line));
				}
				stack.set(DataComponents.LORE, new ItemLore(lines));
			}
		} catch (RuntimeException ignored) {
			// Malformed display NBT keeps the plain stack.
		}
	}

	/**
	 * Names a stack that fell back to stone because no Java item mapping
	 * exists (unknown/custom, usually {@code DATA_DRIVEN}, Bedrock items).
	 * Priority: a tag {@code display.Name} already applied by
	 * {@link #applyDisplay} (kept as-is), then a display name from the
	 * item definition's component data, then a prettified identifier —
	 * instead of every such item reading "Stone" in the inventory.
	 * Only called on the stone-fallback paths; block-definition items
	 * that map normally keep their vanilla {@code ITEM_NAME}.
	 */
	private static void applyFallbackStoneName(ItemStack stack, ItemData data, String identifier) {
		try {
			if (stack.has(DataComponents.CUSTOM_NAME)) {
				return;
			}
			String componentName = displayNameFromComponentData(
				data != null ? data.getDefinition() : null);
			if (componentName != null && !componentName.isBlank()) {
				stack.set(DataComponents.CUSTOM_NAME, legacyText(componentName));
				return;
			}
			if (identifier != null && !identifier.isBlank()) {
				String prettified = prettifyIdentifier(identifier);
				if (!prettified.isBlank()) {
					stack.set(DataComponents.CUSTOM_NAME, Component.literal(prettified));
				}
			}
		} catch (RuntimeException ignored) {
			// Malformed component data keeps the plain stone stack.
		}
	}

	/**
	 * Extracts a display name from a component-based item definition's
	 * component data ({@code ItemDefinition.getComponentData()}), e.g.
	 * Bedrock's {@code minecraft:display_name} component
	 * ({@code {"value": "Custom Name"}}), searching nested maps/lists a
	 * few levels deep. Returns {@code null} when none is present.
	 */
	private static String displayNameFromComponentData(ItemDefinition definition) {
		if (definition == null) {
			return null;
		}
		org.cloudburstmc.nbt.NbtMap componentData;
		try {
			componentData = definition.getComponentData();
		} catch (RuntimeException e) {
			return null;
		}
		if (componentData == null || componentData.isEmpty()) {
			return null;
		}
		return findDisplayName(componentData, 0);
	}

	private static final String[] DISPLAY_NAME_KEYS = {
		"minecraft:display_name", "display_name",
		"minecraft:custom_name", "custom_name",
		"minecraft:name", "displayName", "name", "Name"
	};

	private static String findDisplayName(Object node, int depth) {
		if (node == null || depth > 6) {
			return null;
		}
		if (node instanceof Map<?, ?> map) {
			for (String key : DISPLAY_NAME_KEYS) {
				if (map.containsKey(key)) {
					String text = extractDisplayValue(map.get(key), depth + 1);
					if (text != null && !text.isBlank()) {
						return text;
					}
				}
			}
			// Any namespaced variant, e.g. "custom:display_name".
			for (Map.Entry<?, ?> entry : map.entrySet()) {
				String key = String.valueOf(entry.getKey()).toLowerCase(Locale.ROOT);
				if (key.endsWith("display_name") || key.endsWith("custom_name")) {
					String text = extractDisplayValue(entry.getValue(), depth + 1);
					if (text != null && !text.isBlank()) {
						return text;
					}
				}
			}
			for (Object value : map.values()) {
				String text = findDisplayName(value, depth + 1);
				if (text != null && !text.isBlank()) {
					return text;
				}
			}
			return null;
		}
		if (node instanceof Iterable<?> iterable) {
			for (Object element : iterable) {
				String text = findDisplayName(element, depth + 1);
				if (text != null && !text.isBlank()) {
					return text;
				}
			}
		}
		return null;
	}

	private static String extractDisplayValue(Object value, int depth) {
		if (value == null || depth > 6) {
			return null;
		}
		if (value instanceof String text) {
			return text.isBlank() ? null : text;
		}
		if (value instanceof Map<?, ?> map) {
			for (String key : new String[]{"value", "text", "name", "Name", "title"}) {
				if (map.containsKey(key)) {
					String text = extractDisplayValue(map.get(key), depth + 1);
					if (text != null && !text.isBlank()) {
						return text;
					}
				}
			}
			return findDisplayName(map, depth + 1);
		}
		if (value instanceof Iterable<?> iterable) {
			for (Object element : iterable) {
				String text = extractDisplayValue(element, depth + 1);
				if (text != null && !text.isBlank()) {
					return text;
				}
			}
		}
		return null;
	}

	/** {@code cubecraft:my_epic_sword} -&gt; {@code "My Epic Sword"}. */
	private static String prettifyIdentifier(String identifier) {
		String shortId = shortName(identifier);
		int slash = shortId.lastIndexOf('/');
		if (slash >= 0) {
			shortId = shortId.substring(slash + 1);
		}
		// Legacy ids are lowercase; a PascalCase token here is the
		// SimpleBlockDefinition class-name placeholder, not an item id.
		if (shortId.isEmpty() || Character.isUpperCase(shortId.charAt(0))) {
			return "";
		}
		StringBuilder result = new StringBuilder();
		for (String token : shortId.split("[^A-Za-z0-9]+")) {
			if (token.isEmpty()) {
				continue;
			}
			if (!result.isEmpty()) {
				result.append(' ');
			}
			result.append(Character.toUpperCase(token.charAt(0)));
			if (token.length() > 1) {
				result.append(token.substring(1).toLowerCase(Locale.ROOT));
			}
		}
		return result.toString();
	}

	/**
	 * Converts Bedrock legacy text ({@code §} codes, optionally a rawtext
	 * JSON object) into a styled Java component.
	 */
	public static Component legacyText(String text) {
		String plain = text == null ? "" : text;
		String trimmed = plain.trim();
		if (trimmed.startsWith("{")) {
			try {
				var json = com.google.gson.JsonParser.parseString(trimmed).getAsJsonObject();
				if (json.has("text")) {
					plain = json.get("text").getAsString();
				} else if (json.has("rawtext") && json.get("rawtext").isJsonArray()
					&& json.getAsJsonArray("rawtext").size() > 0) {
					var first = json.getAsJsonArray("rawtext").get(0).getAsJsonObject();
					if (first.has("text")) {
						plain = first.get("text").getAsString();
					}
				}
			} catch (RuntimeException ignored) {
			}
		}
		MutableComponent result = Component.empty();
		Style style = Style.EMPTY;
		StringBuilder segment = new StringBuilder();
		for (int i = 0; i < plain.length(); i++) {
			char c = plain.charAt(i);
			if (c == '§' && i + 1 < plain.length()) {
				char code = Character.toLowerCase(plain.charAt(i + 1));
				Style next = applyCode(style, code);
				if (next != null) {
					if (!segment.isEmpty()) {
						result.append(Component.literal(segment.toString()).withStyle(style));
						segment.setLength(0);
					}
					style = next;
					i++;
					continue;
				}
			}
			segment.append(c);
		}
		if (!segment.isEmpty()) {
			result.append(Component.literal(segment.toString()).withStyle(style));
		}
		return result;
	}

	private static Style applyCode(Style style, char code) {
		ChatFormatting formatting = ChatFormatting.getByCode(code);
		if (formatting == null) {
			return code == 'r' ? Style.EMPTY : null;
		}
		return switch (formatting) {
			case OBFUSCATED -> style.withObfuscated(true);
			case BOLD -> style.withBold(true);
			case STRIKETHROUGH -> style.withStrikethrough(true);
			case UNDERLINE -> style.withUnderlined(true);
			case ITALIC -> style.withItalic(true);
			case RESET -> Style.EMPTY;
			default -> style.withColor(formatting);
		};
	}

	private static void warnOnce(String identifier) {
		if (WARNED.add(identifier.toLowerCase(Locale.ROOT))) {
			BeLink.LOGGER.warn("No Java item mapping for Bedrock item {} — using stone", identifier);
		}
	}
}
