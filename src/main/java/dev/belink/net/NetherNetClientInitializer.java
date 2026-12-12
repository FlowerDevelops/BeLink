package dev.belink.net;

import dev.belink.BeLink;
import io.netty.buffer.ByteBuf;
import io.netty.channel.Channel;
import io.netty.channel.ChannelHandler;
import io.netty.channel.ChannelHandlerContext;
import io.netty.handler.codec.MessageToMessageCodec;
import org.cloudburstmc.protocol.bedrock.BedrockPeer;
import org.cloudburstmc.protocol.bedrock.PacketDirection;
import org.cloudburstmc.protocol.bedrock.data.PacketCompressionAlgorithm;
import org.cloudburstmc.protocol.bedrock.netty.BedrockBatchWrapper;
import org.cloudburstmc.protocol.bedrock.netty.codec.compression.CompressionCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec;
import org.cloudburstmc.protocol.bedrock.netty.codec.packet.BedrockPacketCodec_v3;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockChannelInitializer;
import org.cloudburstmc.protocol.bedrock.netty.initializer.BedrockClientInitializer;

import javax.crypto.SecretKey;
import java.util.List;

/**
 * {@link BedrockClientInitializer} for NetherNet (WebRTC) channels.
 *
 * <p>The stock initializer hard-codes RakNet assumptions: a 0xFE frame-id
 * codec and the {@code RAK_PROTOCOL_VERSION} channel option (auto-unboxed).
 * Neither exists on a NetherNet channel, whose messages are reassembled
 * batches without the frame byte and whose transport is already encrypted
 * by DTLS. Following Geyser's server-side NetherNet initializer/peer
 * pattern:</p>
 * <ul>
 *   <li>frame codec converts {@link ByteBuf} &lt;-&gt; batch wrapper with no 0xFE;</li>
 *   <li>initial compression is the RakNet-v11 NOOP strategy until the
 *       server negotiates an algorithm via NetworkSettings;</li>
 *   <li>the peer reports RakNet version 11 (so compression negotiation
 *       behaves exactly as on RakNet) and ignores Bedrock AES encryption
 *       (DTLS already encrypts the data channel).</li>
 * </ul>
 */
public abstract class NetherNetClientInitializer extends BedrockClientInitializer {

	@Override
	protected void preInitChannel(Channel channel) {
		channel.attr(PacketDirection.ATTRIBUTE).set(PacketDirection.SERVER_BOUND);
		channel.pipeline().addLast(NetherNetFrameCodec.NAME, NetherNetFrameCodec.INSTANCE);
		var strategy = BedrockChannelInitializer.getCompression(
			PacketCompressionAlgorithm.ZLIB, 11, true);
		channel.pipeline().addLast("compression-codec", new CompressionCodec(strategy, false));
	}

	@Override
	protected void initPacketCodec(Channel channel) {
		channel.pipeline().addLast(BedrockPacketCodec.NAME, new BedrockPacketCodec_v3());
	}

	@Override
	protected BedrockPeer createPeer(Channel channel) {
		return new BedrockPeer(channel, this::createSession) {
			@Override
			public int getRakVersion() {
				return 11;
			}

			@Override
			public void enableEncryption(SecretKey secretKey) {
				// DTLS (WebRTC) already encrypts the data channel; Bedrock
				// AES encryption must not be layered on top.
				BeLink.LOGGER.debug("Skipping Bedrock encryption over NetherNet (DTLS active)");
			}
		};
	}

	/**
	 * NetherNet counterpart to RakNet's frame-id codec: the transport
	 * reassembles SCTP fragments, so every message is exactly one
	 * (compressed) batch, without the 0xFE frame-id byte.
	 */
	@ChannelHandler.Sharable
	public static final class NetherNetFrameCodec extends MessageToMessageCodec<ByteBuf, BedrockBatchWrapper> {
		public static final String NAME = "nethernet-frame-codec";
		public static final NetherNetFrameCodec INSTANCE = new NetherNetFrameCodec();

		@Override
		protected void encode(ChannelHandlerContext ctx, BedrockBatchWrapper msg, List<Object> out) {
			if (msg.getCompressed() == null) {
				throw new IllegalStateException("Bedrock batch was not compressed");
			}
			// Slice so the channel, which fragments by absolute index, always sees a reader index of 0.
			out.add(msg.getCompressed().retainedSlice());
		}

		@Override
		protected void decode(ChannelHandlerContext ctx, ByteBuf msg, List<Object> out) {
			if (!msg.isReadable()) {
				return;
			}
			out.add(BedrockBatchWrapper.newInstance(msg.readRetainedSlice(msg.readableBytes()), null));
		}
	}
}
