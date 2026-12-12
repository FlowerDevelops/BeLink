package dev.belink.net;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.belink.auth.model.BedrockKeyPair;
import org.cloudburstmc.protocol.bedrock.codec.v2259.Bedrock_v2259;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;

import java.util.Base64;
import java.util.List;
import java.util.UUID;

/**
 * Builds the Bedrock {@link LoginPacket}: the Mojang-signed certificate
 * chain (from the M1 auth flow), the multiplayer token when we have one
 * (full modern envelope), plus the client-data JWT signed with our ECDSA
 * P-384 identity key.
 */
public final class BedrockLogin {
	private static final Gson GSON = new Gson();

	private BedrockLogin() {
	}

	public static LoginPacket createLoginPacket(List<String> fullLoginChain, BedrockKeyPair keyPair,
		String gamertag, String serverAddress) {
		return createLoginPacket(fullLoginChain, null, null, keyPair, gamertag, serverAddress);
	}

	public static LoginPacket createLoginPacket(List<String> fullLoginChain, String multiplayerToken,
		String playFabId, BedrockKeyPair keyPair, String gamertag, String serverAddress) {
		LoginPacket packet = new LoginPacket();
		packet.setProtocolVersion(BedrockProtocolInfo.latestProtocolVersion());
		AuthPayload authPayload = multiplayerToken != null && !multiplayerToken.isBlank()
			? new FullAuthPayload(fullLoginChain, multiplayerToken)
			: new CertificateChainPayload(List.copyOf(fullLoginChain), AuthType.FULL);
		packet.setAuthPayload(authPayload);
		packet.setClientJwt(createClientDataJwt(keyPair, gamertag, serverAddress, playFabId));
		return packet;
	}

	/**
	 * The client-data JWT: device/skin claims signed ES384 with the identity
	 * key. Servers verify it against the public key in the login chain.
	 * Claim shapes mirror a real Bedrock client (raw RGBA skin bytes,
	 * resource patch, persona lists as JSON arrays).
	 */
	public static String createClientDataJwt(BedrockKeyPair keyPair, String gamertag, String serverAddress) {
		return createClientDataJwt(keyPair, gamertag, serverAddress, null);
	}

	public static String createClientDataJwt(BedrockKeyPair keyPair, String gamertag,
		String serverAddress, String playFabId) {
		String headerJson = "{\"alg\":\"ES384\",\"typ\":\"JWT\",\"x5u\":\"" + keyPair.publicKeyBase64() + "\"}";
		JsonObject claims = new JsonObject();
		claims.addProperty("ClientRandomId", System.currentTimeMillis());
		claims.addProperty("DeviceId", UUID.randomUUID().toString());
		claims.addProperty("DeviceModel", "(Standard system devices) System devices");
		claims.addProperty("DeviceOS", 3); // Windows 10 (desktop-class client)
		claims.addProperty("GameVersion", Bedrock_v2259.CODEC.getMinecraftVersion());
		claims.addProperty("GuiScale", 0);
		claims.addProperty("LanguageCode", "en_US");
		claims.addProperty("PlatformOfflineId", "");
		claims.addProperty("PlatformOnlineId", "");
		claims.addProperty("SelfSignedId", UUID.randomUUID().toString());
		claims.addProperty("ServerAddress", serverAddress == null ? "" : serverAddress);
		claims.addProperty("SkinId", UUID.randomUUID().toString());
		claims.addProperty("SkinData", defaultSkinBase64());
		claims.addProperty("SkinImageWidth", 64);
		claims.addProperty("SkinImageHeight", 64);
		claims.addProperty("SkinGeometryName", "geometry.humanoid.custom");
		claims.addProperty("SkinGeometryData", skinGeometryDataBase64());
		// Real clients send this base64-encoded ("0.0.0"), not raw.
		claims.addProperty("SkinGeometryDataEngineVersion",
			Base64.getEncoder().encodeToString("0.0.0".getBytes(java.nio.charset.StandardCharsets.UTF_8)));
		claims.addProperty("SkinResourcePatch", skinResourcePatchBase64());
		claims.addProperty("SkinColor", "#3FA7C4");
		claims.addProperty("ArmSize", "wide");
		claims.addProperty("CapeData", "");
		claims.addProperty("CapeId", "");
		claims.addProperty("CapeImageWidth", 0);
		claims.addProperty("CapeImageHeight", 0);
		claims.addProperty("CapeOnClassicSkin", false);
		claims.add("AnimatedImageData", new JsonArray());
		claims.addProperty("SkinAnimationData", "");
		claims.addProperty("PlatformType", 0);
		claims.addProperty("MemoryTier", 0);
		claims.addProperty("MaxViewDistance", 0);
		claims.addProperty("PartyId", "");
		claims.addProperty("IsPartyLeader", false);
		claims.addProperty("ProfileHash", "");
		claims.addProperty("ThirdPartyName", gamertag == null ? "" : gamertag);
		// Real PlayFab id when we have a multiplayer token; otherwise a random
		// hex id, matching what unauthenticated clients send.
		claims.addProperty("PlayFabId", playFabId != null && !playFabId.isBlank()
			? playFabId : randomHex16());
		claims.addProperty("UIProfile", 0);
		claims.addProperty("CurrentInputMode", 1);
		claims.addProperty("DefaultInputMode", 1);
		claims.addProperty("GraphicsMode", 1);
		claims.addProperty("FilterProfanity", false);
		claims.addProperty("ClientEditorConnectionIntent", 0);
		claims.addProperty("ClientIsEditorCapable", false);
		claims.addProperty("IsEditorMode", false);
		claims.addProperty("TrustedSkin", false);
		claims.addProperty("OverrideSkin", false);
		claims.addProperty("PersonaSkin", false);
		claims.addProperty("PremiumSkin", false);
		claims.addProperty("CompatibleWithClientSideChunkGen", false);
		claims.add("PersonaPieces", new JsonArray());
		claims.add("PieceTintColors", new JsonArray());
		return keyPair.signJwt(headerJson, GSON.toJson(claims));
	}

	/** A plain 64x64 default skin as raw RGBA bytes (not a PNG), base64-encoded. */
	static String defaultSkinBase64() {
		byte[] rgba = new byte[64 * 64 * 4];
		for (int y = 0; y < 64; y++) {
			for (int x = 0; x < 64; x++) {
				int i = (y * 64 + x) * 4;
				int r = 0x3F, g = 0xA7, b = 0xC4;
				if (y >= 8 && y < 16 && x >= 8 && x < 16) {
					r = 0x5B; g = 0x3A; b = 0x1E; // hair band (front face)
				}
				if (y >= 11 && y < 13 && x >= 8 && x < 16 && ((x >= 9 && x < 11) || (x >= 13 && x < 15))) {
					r = 0xFF; g = 0xFF; b = 0xFF; // eyes
				}
				rgba[i] = (byte) r;
				rgba[i + 1] = (byte) g;
				rgba[i + 2] = (byte) b;
				rgba[i + 3] = (byte) 0xFF;
			}
		}
		return Base64.getEncoder().encodeToString(rgba);
	}

	private static String skinResourcePatchBase64() {
		String json = "{\"geometry\":{\"default\":\"geometry.humanoid.custom\"}}";
		return Base64.getEncoder().encodeToString(json.getBytes(java.nio.charset.StandardCharsets.UTF_8));
	}

	private static String randomHex16() {
		byte[] bytes = new byte[8];
		new java.security.SecureRandom().nextBytes(bytes);
		StringBuilder sb = new StringBuilder(16);
		for (byte b : bytes) {
			sb.append(String.format("%02x", b));
		}
		return sb.toString();
	}

	private static String skinGeometryDataBase64() {
		return SkinGeometryHolder.BASE64;
	}

	/**
	 * The default humanoid geometry JSON (Mojang's geometry.humanoid.custom,
	 * as embedded by gophertunnel), base64-encoded for the client-data claim.
	 * Strict servers parse this claim; an empty value makes some of them
	 * drop the login.
	 */
	private static final class SkinGeometryHolder {
		private static final String BASE64 = load();

		private static String load() {
			try (var in = BedrockLogin.class.getResourceAsStream("/assets/belink/skin_geometry.json")) {
				if (in == null) {
					return "";
				}
				byte[] bytes = in.readAllBytes();
				return Base64.getEncoder().encodeToString(bytes);
			} catch (Exception e) {
				return "";
			}
		}
	}
}
