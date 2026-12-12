package dev.belink.net;

import org.cloudburstmc.nbt.NbtList;
import org.cloudburstmc.nbt.NbtMap;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The block palette from {@code StartGamePacket}: an ordered list of Bedrock
 * block states (name + properties). In unhashed mode, chunk palette entries
 * are indices into this list.
 */
public final class BlockPalette {
	/** One palette entry: a Bedrock block name and its properties (stringified). */
	public record BedrockBlockState(String name, Map<String, String> properties) {
		public BedrockBlockState {
			name = name == null ? "minecraft:air" : name;
			properties = properties == null ? Map.of() : Map.copyOf(properties);
		}

		public String property(String key, String fallback) {
			return properties.getOrDefault(key, fallback);
		}
	}

	private final List<BedrockBlockState> states;

	public BlockPalette(List<BedrockBlockState> states) {
		this.states = List.copyOf(states);
	}

	private static volatile BlockPalette embeddedCache;

	/**
	 * The canonical runtime-id palette for the negotiated protocol, embedded
	 * as a resource (modern StartGame packets no longer carry the palette —
	 * runtime ids index this per-version list). Derived from minecraft-data
	 * Bedrock 1.26.60 block states (protocol 2225); ids existing in both
	 * versions are stable, newer 1.26.70 additions fall back gracefully.
	 */
	public static BlockPalette embedded() {
		BlockPalette cached = embeddedCache;
		if (cached != null) {
			return cached;
		}
		synchronized (BlockPalette.class) {
			if (embeddedCache != null) {
				return embeddedCache;
			}
			embeddedCache = loadEmbedded();
			return embeddedCache;
		}
	}

	private static BlockPalette loadEmbedded() {
		try (var in = BlockPalette.class.getResourceAsStream("/assets/belink/block_palette.tsv")) {
			if (in == null) {
				dev.belink.BeLink.LOGGER.warn("Embedded block palette resource missing; blocks will not translate");
				return new BlockPalette(List.of());
			}
			List<BedrockBlockState> states = new ArrayList<>();
			for (String line : new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8).split("\n")) {
				if (line.isEmpty()) {
					continue;
				}
				String[] parts = line.split("\t", -1);
				Map<String, String> properties = new LinkedHashMap<>();
				if (parts.length > 1 && !parts[1].isEmpty()) {
					for (String pair : parts[1].split(";")) {
						int eq = pair.indexOf('=');
						if (eq > 0) {
							properties.put(pair.substring(0, eq), pair.substring(eq + 1));
						}
					}
				}
				states.add(new BedrockBlockState(parts[0], properties));
			}
			dev.belink.BeLink.LOGGER.info("Loaded embedded Bedrock block palette ({} states)", states.size());
			return new BlockPalette(states);
		} catch (Exception e) {
			dev.belink.BeLink.LOGGER.warn("Could not load embedded block palette: {}", e.getMessage());
			return new BlockPalette(List.of());
		}
	}

	public static BlockPalette fromStartGame(NbtList<NbtMap> paletteNbt) {
		List<BedrockBlockState> states = new ArrayList<>();
		if (paletteNbt != null) {
			for (NbtMap entry : paletteNbt) {
				String name = entry.getString("name");
				Map<String, String> properties = new LinkedHashMap<>();
				NbtMap statesTag = entry.getCompound("states");
				if (statesTag != null) {
					for (Map.Entry<String, Object> property : statesTag.entrySet()) {
						properties.put(property.getKey(), stringify(property.getValue()));
					}
				}
				states.add(new BedrockBlockState(name, properties));
			}
		}
		return new BlockPalette(states);
	}

	private static String stringify(Object value) {
		// NbtMap values are plain Java objects (Byte/Integer/String/...).
		return switch (value) {
			case Byte b -> b != 0 ? "true" : "false";
			case Boolean b -> b.toString();
			case Number n -> n.toString();
			case String s -> s;
			default -> String.valueOf(value);
		};
	}

	public BedrockBlockState get(int runtimeId) {
		if (runtimeId < 0 || runtimeId >= states.size()) {
			return new BedrockBlockState("minecraft:air", Map.of());
		}
		return states.get(runtimeId);
	}

	public int size() {
		return states.size();
	}

	public List<BedrockBlockState> states() {
		return states;
	}
}
