package dev.belink.net;

import org.cloudburstmc.protocol.bedrock.codec.BedrockCodec;
import org.cloudburstmc.protocol.bedrock.codec.v2259.Bedrock_v2259;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;
import org.cloudburstmc.protocol.bedrock.packet.NetworkChunkPublisherUpdatePacket;

/**
 * The embedded CloudburstMC Protocol library, as bundled (jar-in-jar) with
 * the mod.
 *
 * <p>Milestone 1 is authentication and menu UI only: packet translation, the
 * RakNet connection and world handling arrive in later milestones. This class
 * exists so the dependency is exercised at compile time and its availability
 * can be reported at startup, instead of surprising us on the first real
 * connection attempt. Access is lazy and failure-tolerant: merely reporting
 * availability must never crash client startup.</p>
 */
public final class BedrockProtocolInfo {
	private BedrockProtocolInfo() {
	}

	private static final class Holder {
		private static final BedrockCodec LATEST_CODEC = Bedrock_v2259.CODEC;
		/** Latest codec with the full-envelope (Certificate + Token) login serializer swapped in. */
		private static final BedrockCodec LOGIN_CODEC = LATEST_CODEC.toBuilder()
			.updateSerializer(LoginPacket.class, LoginSerializerFull.INSTANCE)
			.updateSerializer(NetworkChunkPublisherUpdatePacket.class, ChunkPublisherSerializer.INSTANCE)
			.build();
	}

	/** Codec to use for live sessions: latest protocol, full login envelope. */
	public static BedrockCodec loginCodec() {
		try {
			return Holder.LOGIN_CODEC;
		} catch (LinkageError | RuntimeException e) {
			return latestCodec();
		}
	}

	/** The newest Bedrock codec shipped in the bundled Cloudburst version, or {@code null} if unavailable. */
	public static BedrockCodec latestCodec() {
		try {
			return Holder.LATEST_CODEC;
		} catch (LinkageError | RuntimeException e) {
			return null;
		}
	}

	/** Minecraft version string of the latest bundled codec (e.g. "1.26.70"), or "unknown". */
	public static String latestMinecraftVersion() {
		BedrockCodec codec = latestCodec();
		return codec != null ? codec.getMinecraftVersion() : "unknown";
	}

	/** Protocol version of the latest bundled codec, or {@code -1} if unavailable. */
	public static int latestProtocolVersion() {
		BedrockCodec codec = latestCodec();
		return codec != null ? codec.getProtocolVersion() : -1;
	}

	/** True when the Cloudburst connection classes are loadable. */
	public static boolean isAvailable() {
		try {
			Class.forName("org.cloudburstmc.protocol.bedrock.BedrockClientSession");
			return latestCodec() != null;
		} catch (ClassNotFoundException | LinkageError e) {
			return false;
		}
	}
}
