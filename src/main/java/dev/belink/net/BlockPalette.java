package dev.belink.net;

import org.cloudburstmc.nbt.NbtMap;
import org.cloudburstmc.nbt.NbtMapBuilder;
import org.cloudburstmc.nbt.NbtList;
import org.cloudburstmc.protocol.bedrock.data.definitions.SimpleBlockDefinition;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * The block palette: an ordered list of Bedrock block states (name +
 * properties). In unhashed mode, chunk palette entries are indices into
 * this list; in hashed mode ({@code StartGame.blockNetworkIdsAreHashes},
 * used by most modern servers) they are FNV-1a hashes of the canonical
 * little-endian NBT encoding of {@code {name, states}}, which we resolve
 * through {@link #getByHash(int)}.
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

	public static final BedrockBlockState UNKNOWN = new BedrockBlockState("minecraft:unknown", Map.of());
	public static final BedrockBlockState AIR = new BedrockBlockState("minecraft:air", Map.of());

	private final List<BedrockBlockState> states;
	/** Parallel to {@link #states}: hashed network id per state (empty if unknown). */
	private final int[] hashes;
	/** Parallel to {@link #states}: typed property values (Byte/Integer/String) for NBT reconstruction. */
	private final List<Map<String, Object>> typedStates;
	private final Map<Integer, Integer> hashToIndex;

	public BlockPalette(List<BedrockBlockState> states) {
		this(states, new int[0], List.of());
	}

	private BlockPalette(List<BedrockBlockState> states, int[] hashes, List<Map<String, Object>> typedStates) {
		this.states = List.copyOf(states);
		this.hashes = hashes != null && hashes.length == states.size() ? hashes : new int[0];
		this.typedStates = typedStates != null && typedStates.size() == states.size()
			? List.copyOf(typedStates) : List.of();
		if (this.hashes.length == states.size() && !states.isEmpty()) {
			Map<Integer, Integer> map = new HashMap<>(states.size() * 2);
			for (int i = 0; i < this.hashes.length; i++) {
				map.putIfAbsent(this.hashes[i], i);
			}
			this.hashToIndex = map;
		} else {
			this.hashToIndex = Map.of();
		}
	}

	private static volatile BlockPalette embeddedCache;

	/**
	 * The canonical runtime-id palette for the negotiated protocol, embedded
	 * as a resource (modern StartGame packets no longer carry the palette —
	 * runtime ids index this per-version list, or hash into it when the
	 * server uses hashed network ids). Derived from minecraft-data
	 * Bedrock 1.26.60 block states (protocol 2225); each row also carries
	 * its FNV-1a network hash and property NBT types. Ids existing in both
	 * versions are stable; newer additions fall back gracefully.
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
			List<Map<String, Object>> typed = new ArrayList<>();
			int[] hashes = new int[30000];
			int count = 0;
			for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
				if (line.isEmpty()) {
					continue;
				}
				String[] parts = line.split("\t", -1);
				Map<String, String> properties = new LinkedHashMap<>();
				Map<String, String> typeChars = new LinkedHashMap<>();
				if (parts.length > 1 && !parts[1].isEmpty()) {
					for (String pair : parts[1].split(";")) {
						int eq = pair.indexOf('=');
						if (eq > 0) {
							properties.put(pair.substring(0, eq), pair.substring(eq + 1));
						}
					}
				}
				if (parts.length > 3 && !parts[3].isEmpty()) {
					for (String pair : parts[3].split(";")) {
						int eq = pair.indexOf('=');
						if (eq > 0) {
							typeChars.put(pair.substring(0, eq), pair.substring(eq + 1));
						}
					}
				}
				Map<String, Object> typedProps = new LinkedHashMap<>();
				for (Map.Entry<String, String> e : properties.entrySet()) {
					typedProps.put(e.getKey(), parseTyped(e.getValue(), typeChars.get(e.getKey())));
				}
				if (count >= hashes.length) {
					int[] bigger = new int[hashes.length * 2];
					System.arraycopy(hashes, 0, bigger, 0, hashes.length);
					hashes = bigger;
				}
				hashes[count++] = parts.length > 2 ? parseHash(parts[2]) : 0;
				states.add(new BedrockBlockState(parts[0], properties));
				typed.add(typedProps);
			}
			if (count != hashes.length) {
				int[] trimmed = new int[count];
				System.arraycopy(hashes, 0, trimmed, 0, count);
				hashes = trimmed;
			}
			dev.belink.BeLink.LOGGER.info("Loaded embedded Bedrock block palette ({} states)", states.size());
			return new BlockPalette(states, hashes, typed);
		} catch (Exception e) {
			dev.belink.BeLink.LOGGER.warn("Could not load embedded block palette: {}", e.getMessage());
			return new BlockPalette(List.of());
		}
	}

	private static int parseHash(String s) {
		try {
			return Integer.parseInt(s.trim());
		} catch (NumberFormatException e) {
			return 0;
		}
	}

	private static Object parseTyped(String value, String typeChar) {
		if (typeChar == null) {
			return value;
		}
		try {
			return switch (typeChar) {
				case "b" -> Byte.parseByte(value);
				case "h" -> Short.parseShort(value);
				case "i" -> Integer.parseInt(value);
				default -> value;
			};
		} catch (NumberFormatException e) {
			return value;
		}
	}

	public static BlockPalette fromStartGame(NbtList<NbtMap> paletteNbt) {
		List<BedrockBlockState> states = new ArrayList<>();
		List<Map<String, Object>> typed = new ArrayList<>();
		int[] hashes = new int[paletteNbt != null ? paletteNbt.size() : 0];
		if (paletteNbt != null) {
			int i = 0;
			for (NbtMap entry : paletteNbt) {
				String name = entry.getString("name");
				Map<String, String> properties = new LinkedHashMap<>();
				Map<String, Object> typedProps = new LinkedHashMap<>();
				NbtMap statesTag = entry.getCompound("states");
				if (statesTag != null) {
					for (Map.Entry<String, Object> property : statesTag.entrySet()) {
						properties.put(property.getKey(), stringify(property.getValue()));
						typedProps.put(property.getKey(), property.getValue());
					}
				}
				states.add(new BedrockBlockState(name, properties));
				typed.add(typedProps);
				hashes[i++] = hashBlockState(name, typedProps);
			}
		}
		return new BlockPalette(states, hashes, typed);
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

	/**
	 * The Bedrock hashed network id of a block state: FNV-1a 32-bit over the
	 * little-endian NBT encoding of {@code TAG_Compound{name: TAG_String,
	 * states: TAG_Compound{sorted properties}}}. {@code minecraft:unknown}
	 * is special-cased to -2 by the game.
	 */
	public static int hashBlockState(String name, Map<String, Object> typedProperties) {
		if ("minecraft:unknown".equals(name)) {
			return -2;
		}
		try {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			writeTagHeader(out, 10, "");
			writeTagHeader(out, 8, "name");
			writeUtf(out, name);
			writeTagHeader(out, 10, "states");
			for (Map.Entry<String, Object> e : new TreeMap<>(typedProperties).entrySet()) {
				writeProperty(out, e.getKey(), e.getValue());
			}
			out.write(0); // end of states compound
			out.write(0); // end of root compound
			return fnv1a32(out.toByteArray());
		} catch (Exception e) {
			return 0;
		}
	}

	private static void writeTagHeader(ByteArrayOutputStream out, int type, String name) {
		out.write(type);
		writeUtf(out, name);
	}

	private static void writeUtf(ByteArrayOutputStream out, String s) {
		byte[] bytes = s.getBytes(StandardCharsets.UTF_8);
		out.write(bytes.length & 0xFF);
		out.write((bytes.length >>> 8) & 0xFF);
		out.writeBytes(bytes);
	}

	private static void writeProperty(ByteArrayOutputStream out, String key, Object value) {
		switch (value) {
			case Byte b -> {
				writeTagHeader(out, 1, key);
				out.write(b);
			}
			case Short s -> {
				writeTagHeader(out, 2, key);
				out.write(s & 0xFF);
				out.write((s >>> 8) & 0xFF);
			}
			case Integer i -> {
				writeTagHeader(out, 3, key);
				writeIntLE(out, i);
			}
			case Long l -> {
				writeTagHeader(out, 4, key);
				for (int shift = 0; shift < 64; shift += 8) {
					out.write((int) ((l >>> shift) & 0xFF));
				}
			}
			case String s -> {
				writeTagHeader(out, 8, key);
				writeUtf(out, s);
			}
			case Boolean b -> {
				writeTagHeader(out, 1, key);
				out.write(b ? 1 : 0);
			}
			default -> {
				writeTagHeader(out, 8, key);
				writeUtf(out, String.valueOf(value));
			}
		}
	}

	private static void writeIntLE(ByteArrayOutputStream out, int v) {
		out.write(v & 0xFF);
		out.write((v >>> 8) & 0xFF);
		out.write((v >>> 16) & 0xFF);
		out.write((v >>> 24) & 0xFF);
	}

	private static int fnv1a32(byte[] data) {
		int hash = 0x811c9dc5;
		for (byte datum : data) {
			hash ^= (datum & 0xFF);
			hash *= 0x01000193;
		}
		return hash;
	}

	public BedrockBlockState get(int runtimeId) {
		if (runtimeId < 0 || runtimeId >= states.size()) {
			return AIR;
		}
		return states.get(runtimeId);
	}

	/** Resolves a hashed network id to its block state; unknown hashes become {@code minecraft:unknown}. */
	public BedrockBlockState getByHash(int hash) {
		Integer index = hashToIndex.get(hash);
		return index != null ? states.get(index) : UNKNOWN;
	}

	public int hashOf(int index) {
		return index >= 0 && index < hashes.length ? hashes[index] : 0;
	}

	public boolean hasHashes() {
		return hashes.length == states.size() && !states.isEmpty();
	}

	/**
	 * Cloudburst block definitions for the codec helper, keyed by runtime id
	 * (hash in hashed mode, palette index otherwise) so packets that carry
	 * block runtime ids (UpdateBlock, item descriptors, ...) decode instead
	 * of failing on a missing definition registry.
	 */
	public List<SimpleBlockDefinition> toBlockDefinitions(boolean hashed) {
		List<SimpleBlockDefinition> defs = new ArrayList<>(states.size());
		for (int i = 0; i < states.size(); i++) {
			Map<String, Object> typedProps = typedStates.isEmpty() ? Map.of() : typedStates.get(i);
			NbtMapBuilder stateBuilder = NbtMap.builder();
			for (Map.Entry<String, Object> e : typedProps.entrySet()) {
				stateBuilder.put(e.getKey(), e.getValue());
			}
			int runtimeId = hashed ? hashOf(i) : i;
			defs.add(new SimpleBlockDefinition(states.get(i).name(), runtimeId, stateBuilder.build()));
		}
		return defs;
	}

	public int size() {
		return states.size();
	}

	public List<BedrockBlockState> states() {
		return states;
	}
}
