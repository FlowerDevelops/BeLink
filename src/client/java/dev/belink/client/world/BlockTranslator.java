package dev.belink.client.world;

import dev.belink.BeLink;
import dev.belink.net.BlockPalette.BedrockBlockState;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.Identifier;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.BlockStateProperties;
import net.minecraft.world.level.block.state.properties.EnumProperty;
import net.minecraft.world.level.block.state.properties.IntegerProperty;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;

import java.util.HashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * Translates a Bedrock block state (name + properties) into the closest Java
 * {@link BlockState}. Most names are shared between editions; the table below
 * covers the renames that matter for terrain/structures, and generic
 * property translation handles facing, slab/stair type, door halves, axes,
 * ages and booleans. Unknown blocks fall back to stone (warned once each).
 */
public final class BlockTranslator {
	private static final Set<String> WARNED = new HashSet<>();

	private static final Map<String, String> RENAMES = Map.ofEntries(
		Map.entry("grass", "grass_block"),
		Map.entry("grass_path", "dirt_path"),
		Map.entry("mycelium", "mycelium"),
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
		Map.entry("acacia_stairs", "acacia_stairs"),
		Map.entry("dark_oak_stairs", "dark_oak_stairs"),
		Map.entry("spruce_stairs", "spruce_stairs"),
		Map.entry("birch_stairs", "birch_stairs"),
		Map.entry("jungle_stairs", "jungle_stairs"),
		Map.entry("log", "oak_log"),
		Map.entry("log2", "acacia_log"),
		Map.entry("leaves", "oak_leaves"),
		Map.entry("leaves2", "acacia_leaves"),
		Map.entry("planks", "oak_planks"),
		Map.entry("wool", "white_wool"),
		Map.entry("carpet", "white_carpet"),
		Map.entry("glass", "glass"),
		Map.entry("stained_glass", "white_stained_glass"),
		Map.entry("hardened_clay", "terracotta"),
		Map.entry("stained_hardened_clay", "white_terracotta"),
		Map.entry("concrete", "white_concrete"),
		Map.entry("concrete_powder", "white_concrete_powder"),
		Map.entry("quartz_block", "quartz_block"),
		Map.entry("prismarine_bricks", "prismarine_bricks"),
		Map.entry("cave_air", "air"),
		Map.entry("void_air", "air")
	);

	private BlockTranslator() {
	}

	public static BlockState translate(BedrockBlockState bedrock) {
		String rawName = bedrock.name();
		String shortName = rawName.startsWith("minecraft:")
			? rawName.substring("minecraft:".length()) : rawName;

		String javaName = resolveJavaName(shortName, bedrock.properties());
		Identifier id = Identifier.fromNamespaceAndPath("minecraft", javaName);
		Block block = BuiltInRegistries.BLOCK.getValue(id);
		if (block == null || block == Blocks.AIR && !javaName.equals("air")) {
			warnOnce(rawName);
			return Blocks.STONE.defaultBlockState();
		}
		BlockState state = block.defaultBlockState();
		return applyProperties(state, bedrock.properties());
	}

	public static boolean isAir(BedrockBlockState bedrock) {
		String name = bedrock.name();
		return name.equals("minecraft:air") || name.equals("minecraft:cave_air") || name.equals("minecraft:void_air");
	}

	private static String resolveJavaName(String shortName, Map<String, String> properties) {
		String color = properties.getOrDefault("color", "white").toLowerCase(Locale.ROOT);
		return switch (shortName) {
			case "wool", "carpet", "stained_glass", "stained_hardened_clay", "concrete", "concrete_powder",
				"bed", "banner", "terracotta", "glazed_terracotta" -> {
				String renamed = RENAMES.getOrDefault(shortName, shortName);
				// e.g. wool + {color: red} -> red_wool; stained_glass -> red_stained_glass
				String base = renamed.startsWith("white_") ? renamed.substring("white_".length()) : renamed;
				yield color + "_" + base;
			}
			default -> RENAMES.getOrDefault(shortName, shortName);
		};
	}

	private static BlockState applyProperties(BlockState state, Map<String, String> properties) {
		for (Property<?> property : state.getProperties()) {
			String name = property.getName();
			try {
				state = applyProperty(state, property, name, properties);
			} catch (RuntimeException ignored) {
				// A property we can't convert keeps its default — acceptable for v1.
			}
		}
		return state;
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static BlockState applyProperty(BlockState state, Property property, String javaName,
		Map<String, String> properties) {
		String value = switch (javaName) {
			case "facing" -> facingValue(properties.get("facing_direction"));
			case "type" -> slabTypeValue(properties);
			case "half" -> halfValue(properties);
			case "hinge" -> boolValue(properties.get("door_hinge_bit")) ? "right" : "left";
			case "open" -> properties.get("open_bit");
			case "powered" -> firstNonNull(properties.get("powered_bit"), properties.get("output_bit"));
			case "triggered" -> firstNonNull(properties.get("triggered_bit"), properties.get("output_bit"));
			case "inverted" -> properties.get("inverted_bit");
			case "age" -> firstNonNull(properties.get("age"), properties.get("growth"));
			case "level" -> firstNonNull(properties.get("liquid_depth"), properties.get("level"));
			case "delay" -> properties.get("repeat_delay");
			case "axis" -> properties.get("pillar_axis");
			case "waterlogged" -> null;
			default -> properties.get(javaName);
		};
		if (value == null) {
			return state;
		}
		if (property instanceof EnumProperty enumProperty) {
			var optional = enumProperty.getValue(value.toLowerCase(Locale.ROOT));
			if (optional.isPresent()) {
				@SuppressWarnings({"unchecked", "rawtypes"})
				BlockState updated = state.setValue((Property) enumProperty, (Comparable) optional.get());
				return updated;
			}
			return state;
		}
		if (property instanceof IntegerProperty intProperty) {
			try {
				int parsed = parseInt(value);
				if (intProperty.getPossibleValues().contains(parsed)) {
					return state.setValue(intProperty, parsed);
				}
			} catch (NumberFormatException ignored) {
			}
			return state;
		}
		// Boolean property (and anything else with a String-convertible value)
		OptionalBooleanValue: {
			if (value.equalsIgnoreCase("true") || value.equals("1")) {
				return state.setValue(property, Boolean.TRUE);
			}
			if (value.equalsIgnoreCase("false") || value.equals("0")) {
				return state.setValue(property, Boolean.FALSE);
			}
		}
		return state;
	}

	@SuppressWarnings({"unchecked", "rawtypes"})
	private static Object getEnumOrDefault(EnumProperty property, String value) {
		return property.getValue(value.toLowerCase(Locale.ROOT)).orElse(property.getPossibleValues().iterator().next());
	}

	private static String facingValue(String bedrockFacing) {
		if (bedrockFacing == null) {
			return null;
		}
		// Bedrock facing_direction: 0=down, 1=up, 2=south, 3=north, 4=west, 5=east.
		// (If a string slips through, pass it on.)
		return switch (bedrockFacing) {
			case "0" -> Direction.DOWN.getName();
			case "1" -> Direction.UP.getName();
			case "2" -> Direction.SOUTH.getName();
			case "3" -> Direction.NORTH.getName();
			case "4" -> Direction.WEST.getName();
			case "5" -> Direction.EAST.getName();
			default -> bedrockFacing.toLowerCase(Locale.ROOT);
		};
	}

	private static String slabTypeValue(Map<String, String> properties) {
		// Slabs use upside_down_bit; stairs use the same bit for top/bottom type.
		return boolValue(properties.get("upside_down_bit"))
			? SlabType.TOP.getSerializedName() : SlabType.BOTTOM.getSerializedName();
	}

	private static String halfValue(Map<String, String> properties) {
		// Doors/beds: Bedrock upper_block_bit / head_piece_bit indicates the upper half.
		String upper = firstNonNull(properties.get("upper_block_bit"), properties.get("head_piece_bit"));
		return boolValue(upper) ? "upper" : "lower";
	}

	private static boolean boolValue(String value) {
		return value != null && (value.equalsIgnoreCase("true") || value.equals("1"));
	}

	private static String firstNonNull(String a, String b) {
		return a != null ? a : b;
	}

	private static int parseInt(String value) {
		if (value.equalsIgnoreCase("true")) {
			return 1;
		}
		if (value.equalsIgnoreCase("false")) {
			return 0;
		}
		return Integer.parseInt(value);
	}

	private static void warnOnce(String bedrockName) {
		if (WARNED.add(bedrockName)) {
			BeLink.LOGGER.warn("No Java block mapping for Bedrock block {} — using stone", bedrockName);
		}
	}
}
