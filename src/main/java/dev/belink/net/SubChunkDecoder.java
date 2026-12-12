package dev.belink.net;

import io.netty.buffer.ByteBuf;
import org.cloudburstmc.protocol.bedrock.packet.LevelChunkPacket;
import org.cloudburstmc.protocol.common.util.VarInts;

/**
 * Decodes the raw subchunk payload of a Bedrock {@link LevelChunkPacket}
 * into per-cell block runtime ids.
 *
 * <p>Format (network, protocol 2259): for each subchunk in
 * {@code subChunksLength} (bottom-up): version byte (8/9), layer count
 * byte, [9 adds a signed section-Y byte], then per layer a paletted
 * storage: header {@code (bits<<1)|runtime}, bit-packed LE32 index words
 * (XZY order, Y fastest), varint palette size, varint runtime ids.
 * Biome storages and block-entity NBT follow the block subchunks and are
 * not needed here. A header of {@code 0xFF} inherits the previous storage.</p>
 */
public final class SubChunkDecoder {
	public static final int CELLS_PER_SUBCHUNK = 4096;

	/** One decoded subchunk: absolute section Y plus per-layer runtime ids (4096 cells each, XZY order). */
	public record DecodedSubChunk(int sectionY, java.util.List<int[]> layers) {
		public int runtimeId(int layer, int localX, int localY, int localZ) {
			return layers.get(layer)[index(localX, localY, localZ)];
		}
	}

	public record DecodedChunk(int chunkX, int chunkZ, int dimension,
		java.util.List<DecodedSubChunk> subChunks) {
	}

	private SubChunkDecoder() {
	}

	/** Minimum section index (Y/16) for a dimension: overworld -4, nether/end 0. */
	public static int minSectionY(int dimension) {
		return dimension == 0 ? -4 : 0;
	}

	public static DecodedChunk decode(LevelChunkPacket packet) {
		return decode(packet.getData(), packet.getChunkX(), packet.getChunkZ(),
			packet.getDimension(), packet.getSubChunksLength());
	}

	/** Decodes from a raw payload buffer (e.g. a buffered copy replayed after world creation). */
	public static DecodedChunk decode(ByteBuf data, int chunkX, int chunkZ, int dimension, int count) {
		java.util.List<DecodedSubChunk> subChunks = new java.util.ArrayList<>(Math.max(0, count));
		int[][] previousLayer = new int[1][];
		for (int i = 0; i < count; i++) {
			subChunks.add(readSubChunk(data, dimension, minSectionY(dimension) + i, previousLayer));
		}
		return new DecodedChunk(chunkX, chunkZ, dimension,
			java.util.List.copyOf(subChunks));
	}

	/**
	 * Decodes the single section carried by a {@code SubChunkPacket}
	 * entry (subchunk-request mode). The section Y is taken from the
	 * caller ({@code center + offset} of the response), which the v9
	 * payload byte merely echoes; trailing block-entity NBT is ignored.
	 */
	public static DecodedSubChunk decodeSingle(ByteBuf data, int dimension, int sectionY) {
		DecodedSubChunk decoded = readSubChunk(data, dimension, sectionY, new int[1][]);
		return new DecodedSubChunk(sectionY, decoded.layers());
	}

	private static DecodedSubChunk readSubChunk(ByteBuf data, int dimension, int fallbackSectionY,
		int[][] previousLayer) {
		int version = data.readUnsignedByte();
		int layerCount;
		int sectionY;
		if (version == 9) {
			layerCount = data.readUnsignedByte();
			sectionY = data.readByte();
		} else if (version == 8) {
			layerCount = data.readUnsignedByte();
			sectionY = fallbackSectionY;
		} else if (version == 1) {
			layerCount = 1;
			sectionY = fallbackSectionY;
		} else {
			throw new IllegalArgumentException("Unsupported subchunk version " + version);
		}
		if (layerCount <= 0 || layerCount > 16) {
			throw new IllegalArgumentException("Implausible subchunk layer count " + layerCount);
		}
		java.util.List<int[]> layers = new java.util.ArrayList<>(layerCount);
		for (int layer = 0; layer < layerCount; layer++) {
			int header = data.readUnsignedByte();
			if (header == 0xFF) {
				if (previousLayer[0] == null) {
					throw new IllegalArgumentException("Inherited palette storage without a previous storage");
				}
				layers.add(previousLayer[0]);
				continue;
			}
			int[] cells = readPalettedStorage(data, header);
			layers.add(cells);
			previousLayer[0] = cells;
		}
		return new DecodedSubChunk(sectionY, java.util.List.copyOf(layers));
	}

	/** Cell index within a subchunk: x*256 + z*16 + y (XZY order, Y fastest). */
	public static int index(int localX, int localY, int localZ) {
		return (localX << 8) | (localZ << 4) | localY;
	}

	private static int[] readPalettedStorage(ByteBuf data, int header) {
		int bits = header >> 1;
		boolean runtime = (header & 1) != 0;
		if (!runtime) {
			throw new IllegalArgumentException("Persistent (NBT) palettes are not expected in network chunks");
		}
		if (bits == 0) {
			int only = VarInts.readInt(data);
			int[] cells = new int[CELLS_PER_SUBCHUNK];
			java.util.Arrays.fill(cells, only);
			return cells;
		}
		int indicesPerWord = 32 / bits;
		int words = (CELLS_PER_SUBCHUNK + indicesPerWord - 1) / indicesPerWord;
		int[] indices = new int[CELLS_PER_SUBCHUNK];
		int mask = (1 << bits) - 1;
		int cell = 0;
		for (int w = 0; w < words; w++) {
			int word = data.readIntLE();
			for (int k = 0; k < indicesPerWord && cell < CELLS_PER_SUBCHUNK; k++) {
				indices[cell++] = (word >>> (k * bits)) & mask;
			}
		}
		int paletteSize = VarInts.readInt(data);
		if (paletteSize < 0 || paletteSize > 1_000_000) {
			throw new IllegalArgumentException("Implausible palette size " + paletteSize);
		}
		int[] palette = new int[paletteSize];
		for (int i = 0; i < paletteSize; i++) {
			palette[i] = VarInts.readInt(data);
		}
		int[] cells = new int[CELLS_PER_SUBCHUNK];
		for (int i = 0; i < CELLS_PER_SUBCHUNK; i++) {
			int paletteIndex = indices[i];
			cells[i] = paletteIndex >= 0 && paletteIndex < palette.length ? palette[paletteIndex] : 0;
		}
		return cells;
	}
}
