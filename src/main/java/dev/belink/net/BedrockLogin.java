package dev.belink.net;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.belink.auth.model.BedrockKeyPair;
import org.cloudburstmc.protocol.bedrock.codec.v2259.Bedrock_v2259;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;

import javax.imageio.ImageIO;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Builds the Bedrock {@link LoginPacket}: the Mojang-signed certificate
 * chain (from the M1 auth flow) plus the client-data JWT signed with our
 * ECDSA P-384 identity key.
 */
public final class BedrockLogin {
	private static final Gson GSON = new Gson();

	private BedrockLogin() {
	}

	public static LoginPacket createLoginPacket(List<String> fullLoginChain, BedrockKeyPair keyPair,
		String gamertag, String serverAddress) {
		LoginPacket packet = new LoginPacket();
		packet.setProtocolVersion(BedrockProtocolInfo.latestProtocolVersion());
		packet.setAuthPayload(new CertificateChainPayload(List.copyOf(fullLoginChain), AuthType.FULL));
		packet.setClientJwt(createClientDataJwt(keyPair, gamertag, serverAddress));
		return packet;
	}

	/**
	 * The client-data JWT: device/skin claims signed ES384 with the identity
	 * key. Servers verify it against the public key in the login chain.
	 */
	public static String createClientDataJwt(BedrockKeyPair keyPair, String gamertag, String serverAddress) {
		String headerJson = "{\"alg\":\"ES384\",\"typ\":\"JWT\",\"x5u\":\"" + keyPair.publicKeyBase64() + "\"}";
		JsonObject claims = new JsonObject();
		long now = Instant.now().getEpochSecond();
		claims.addProperty("ClientRandomId", now);
		claims.addProperty("DeviceId", UUID.randomUUID().toString());
		claims.addProperty("DeviceModel", "BeLink");
		claims.addProperty("DeviceOS", 3); // Windows 10 (desktop-class client)
		claims.addProperty("GameVersion", Bedrock_v2259.CODEC.getMinecraftVersion());
		claims.addProperty("GuiScale", -1);
		claims.addProperty("LanguageCode", "en_US");
		claims.addProperty("PlatformOfflineId", "");
		claims.addProperty("PlatformOnlineId", "");
		claims.addProperty("SelfSignedId", UUID.randomUUID().toString());
		claims.addProperty("ServerAddress", serverAddress == null ? "" : serverAddress);
		claims.addProperty("SkinId", UUID.randomUUID().toString());
		claims.addProperty("SkinData", defaultSkinBase64());
		claims.addProperty("SkinGeometryName", "geometry.humanoid.custom");
		claims.addProperty("SkinGeometryData", "");
		claims.addProperty("CapeData", "");
		claims.addProperty("ThirdPartyName", gamertag == null ? "" : gamertag);
		claims.addProperty("UIProfile", 0);
		claims.addProperty("CurrentInputMode", 1);
		claims.addProperty("DefaultInputMode", 1);
		claims.addProperty("GraphicsMode", 1);
		claims.addProperty("IsEditorMode", false);
		claims.addProperty("TrustedSkin", false);
		claims.addProperty("OverrideSkin", false);
		claims.addProperty("CompatibleWithClientSideChunkGen", false);
		claims.addProperty("PremiumSkin", false);
		claims.addProperty("PersonaPieces", "[]");
		claims.addProperty("PieceTintColors", "{}");
		return keyPair.signJwt(headerJson, GSON.toJson(claims));
	}

	/** A plain 64x64 default skin (solid colour with a simple face), as base64 PNG. */
	static String defaultSkinBase64() {
		try {
			BufferedImage image = new BufferedImage(64, 64, BufferedImage.TYPE_INT_ARGB);
			for (int y = 0; y < 64; y++) {
				for (int x = 0; x < 64; x++) {
					int color = 0xFF3FA7C4; // skin base
					if (y >= 8 && y < 16) {
						// hair band on the front face
						if (x >= 8 && x < 16) {
							color = 0xFF5B3A1E;
						}
					}
					if (y >= 11 && y < 13) {
						// eyes
						if ((x >= 9 && x < 11) || (x >= 13 && x < 15)) {
							if (x >= 8 && x < 16) {
								color = 0xFFFFFFFF;
							}
						}
					}
					image.setRGB(x, y, color);
				}
			}
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(image, "png", out);
			return Base64.getEncoder().encodeToString(out.toByteArray());
		} catch (Exception e) {
			// Extremely unlikely; servers generally accept an empty skin field.
			return "";
		}
	}
}
