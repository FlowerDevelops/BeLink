package dev.belink.net;

import io.netty.buffer.ByteBuf;
import org.cloudburstmc.math.vector.Vector2i;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodecHelper;
import org.cloudburstmc.protocol.bedrock.codec.BedrockPacketSerializer;
import org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket;
import org.cloudburstmc.protocol.common.util.VarInts;

import java.util.List;

/**
 * {@link NetworkChunkPublisherUpdatePacket} serializer with the saved-chunks
 * count written as an unsigned varint (the classic Bedrock array encoding).
 * Cloudburst's bundled v544+ serializer writes that count as a little-endian
 * int32 instead; CubeCraft's server decoder rejects the resulting packet
 * after the radius field (connection dropped with a DecoderException as soon
 * as the first publisher update is sent), while position/radius encodings
 * match. Everything else mirrors the upstream serializer.
 */
public final class ChunkPublisherSerializer implements BedrockPacketSerializer<NetworkChunkPublisherUpdatePacket> {
	public static final ChunkPublisherSerializer INSTANCE = new ChunkPublisherSerializer();

	@Override
	public void serialize(ByteBuf buf, BedrockCodecHelper helper, NetworkChunkPublisherUpdatePacket packet) {
		helper.writeVector3i(buf, packet.getPosition());
		VarInts.writeUnsignedInt(buf, packet.getRadius());
		List<Vector2i> saved = packet.getSavedChunks();
		VarInts.writeUnsignedInt(buf, saved == null ? 0 : saved.size());
		if (saved != null) {
			for (Vector2i chunk : saved) {
				VarInts.writeInt(buf, chunk.getX());
				VarInts.writeInt(buf, chunk.getY());
			}
		}
	}

	@Override
	public void deserialize(ByteBuf buf, BedrockCodecHelper helper, NetworkChunkPublisherUpdatePacket packet) {
		packet.setPosition(helper.readVector3i(buf));
		packet.setRadius(VarInts.readUnsignedInt(buf));
		int count = VarInts.readUnsignedInt(buf);
		List<Vector2i> saved = packet.getSavedChunks();
		for (int i = 0; i < count; i++) {
			saved.add(Vector2i.from(VarInts.readInt(buf), VarInts.readInt(buf)));
		}
	}
}
