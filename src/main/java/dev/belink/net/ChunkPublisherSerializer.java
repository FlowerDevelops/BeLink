package dev.belink.net;

import io.netty.buffer.ByteBuf;
import org.cloudburstmc.math.vector.Vector2i;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodecHelper;
import org.cloudburstmc.protocol.bedrock.codec.BedrockPacketSerializer;
import org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket;
import org.cloudburstmc.protocol.common.util.VarInts;

import java.util.List;

/**
 * {@link NetworkChunkPublisherUpdatePacket} serializer writing only position
 * and radius (the pre-544 wire layout, without the saved-chunks array).
 * CubeCraft's server decoder rejects both Cloudburst's bundled layout
 * (little-endian int32 saved-chunks count) and a varint-count variant —
 * the connection is dropped with a DecoderException as soon as the first
 * publisher update is sent — while vanilla Bedrock servers accept the
 * short form when no chunks are being saved.
 */
public final class ChunkPublisherSerializer implements BedrockPacketSerializer<NetworkChunkPublisherUpdatePacket> {
	public static final ChunkPublisherSerializer INSTANCE = new ChunkPublisherSerializer();

	@Override
	public void serialize(ByteBuf buf, BedrockCodecHelper helper, NetworkChunkPublisherUpdatePacket packet) {
		helper.writeVector3i(buf, packet.getPosition());
		VarInts.writeUnsignedInt(buf, packet.getRadius());
	}

	@Override
	public void deserialize(ByteBuf buf, BedrockCodecHelper helper, NetworkChunkPublisherUpdatePacket packet) {
		packet.setPosition(helper.readVector3i(buf));
		packet.setRadius(VarInts.readUnsignedInt(buf));
		// Tolerate a saved-chunks array if a server ever sends one.
		if (buf.isReadable()) {
			int count = VarInts.readUnsignedInt(buf);
			List<Vector2i> saved = packet.getSavedChunks();
			for (int i = 0; i < count && buf.isReadable(); i++) {
				saved.add(Vector2i.from(VarInts.readInt(buf), VarInts.readInt(buf)));
			}
		}
	}
}
