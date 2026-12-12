package dev.belink.auth.model;

import com.google.gson.JsonArray;
import com.google.gson.JsonObject;

import java.time.Instant;
import java.util.ArrayList;
import java.util.List;

/**
 * Everything cached on disk between launches, in {@code config/belink-tokens.json}
 * (a separate file from the Azure config, with restrictive permissions).
 *
 * <p>Every stage's expiry is tracked so {@code AuthService} can validate the
 * existing chain and only refresh the stages that have actually expired.
 * This object is a credential container: its {@code toString} never contains
 * token values.</p>
 */
public final class CachedTokens {
	private MicrosoftTokens microsoft;
	private XboxLiveToken xboxLive;
	private XstsToken xsts;
	private BedrockChain bedrockChain;
	private MultiplayerToken multiplayerToken;
	private String playFabId = "";
	// PKCS#8 (base64) and SPKI (base64) halves of the Bedrock identity key.
	// The private half is a credential - never log it.
	private String bedrockPrivateKeyBase64;
	private String bedrockPublicKeyBase64;

	public MicrosoftTokens getMicrosoft() {
		return microsoft;
	}

	public void setMicrosoft(MicrosoftTokens microsoft) {
		this.microsoft = microsoft;
	}

	public XboxLiveToken getXboxLive() {
		return xboxLive;
	}

	public void setXboxLive(XboxLiveToken xboxLive) {
		this.xboxLive = xboxLive;
	}

	public XstsToken getXsts() {
		return xsts;
	}

	public void setXsts(XstsToken xsts) {
		this.xsts = xsts;
	}

	public MultiplayerToken getMultiplayerToken() {
		return multiplayerToken;
	}

	public void setMultiplayerToken(MultiplayerToken multiplayerToken) {
		this.multiplayerToken = multiplayerToken;
	}

	public String getPlayFabId() {
		return playFabId == null ? "" : playFabId;
	}

	public void setPlayFabId(String playFabId) {
		this.playFabId = playFabId == null ? "" : playFabId;
	}

	public boolean isMultiplayerTokenValidAt(Instant now, long skewSeconds) {
		return multiplayerToken != null && multiplayerToken.isValidAt(now, skewSeconds);
	}

	public BedrockChain getBedrockChain() {
		return bedrockChain;
	}

	public void setBedrockChain(BedrockChain bedrockChain) {
		this.bedrockChain = bedrockChain;
	}

	public String getBedrockPrivateKeyBase64() {
		return bedrockPrivateKeyBase64;
	}

	public String getBedrockPublicKeyBase64() {
		return bedrockPublicKeyBase64;
	}

	public void setBedrockKeyPairMaterial(String privateKeyBase64, String publicKeyBase64) {
		this.bedrockPrivateKeyBase64 = privateKeyBase64;
		this.bedrockPublicKeyBase64 = publicKeyBase64;
	}

	public BedrockKeyPair keyPair() {
		if (bedrockPrivateKeyBase64 == null || bedrockPublicKeyBase64 == null) {
			return null;
		}
		try {
			return BedrockKeyPair.fromStoredKeys(bedrockPrivateKeyBase64, bedrockPublicKeyBase64);
		} catch (RuntimeException e) {
			return null;
		}
	}

	public boolean hasKeyPair() {
		return bedrockPrivateKeyBase64 != null && !bedrockPrivateKeyBase64.isBlank()
			&& bedrockPublicKeyBase64 != null && !bedrockPublicKeyBase64.isBlank();
	}

	/** The Bedrock login chain, with the self-signed head prepended. */
	public List<String> fullLoginChain() {
		if (bedrockChain == null || !hasKeyPair()) {
			return List.of();
		}
		BedrockKeyPair keyPair = keyPair();
		if (keyPair == null) {
			return List.of();
		}
		List<String> full = new ArrayList<>(3);
		full.add(keyPair.createSelfSignedChainHead());
		full.addAll(bedrockChain.mojangChain());
		return List.copyOf(full);
	}

	public boolean isSignedIn() {
		return microsoft != null && microsoft.hasRefreshToken();
	}

	/**
	 * Best-known display name (gamertag): the Bedrock identity JWT wins,
	 * then the XSTS display claim. Empty when not signed in.
	 */
	public String displayName() {
		if (bedrockChain != null && !bedrockChain.displayName().isBlank()) {
			return bedrockChain.displayName();
		}
		if (xsts != null && !xsts.gamertag().isBlank()) {
			return xsts.gamertag();
		}
		return "";
	}

	public boolean isBedrockChainValidAt(Instant now, long skewSeconds) {
		return bedrockChain != null && bedrockChain.isValidAt(now, skewSeconds) && hasKeyPair();
	}

	public void clear() {
		microsoft = null;
		xboxLive = null;
		xsts = null;
		bedrockChain = null;
		multiplayerToken = null;
		playFabId = "";
		bedrockPrivateKeyBase64 = null;
		bedrockPublicKeyBase64 = null;
	}

	public JsonObject toJson() {
		JsonObject json = new JsonObject();
		if (microsoft != null) {
			JsonObject ms = new JsonObject();
			ms.addProperty("accessToken", microsoft.accessToken());
			ms.addProperty("refreshToken", microsoft.refreshToken());
			ms.addProperty("obtainedAtEpochMs", microsoft.obtainedAt().toEpochMilli());
			ms.addProperty("expiresAtEpochMs", microsoft.expiresAt().toEpochMilli());
			ms.addProperty("tokenType", microsoft.tokenType());
			ms.addProperty("scope", microsoft.scope());
			json.add("microsoft", ms);
		}
		if (xboxLive != null) {
			JsonObject xbl = new JsonObject();
			xbl.addProperty("token", xboxLive.token());
			xbl.addProperty("userHash", xboxLive.userHash());
			if (xboxLive.expiresAt() != null) {
				xbl.addProperty("expiresAtEpochMs", xboxLive.expiresAt().toEpochMilli());
			}
			json.add("xboxLive", xbl);
		}
		if (xsts != null) {
			JsonObject xstsJson = new JsonObject();
			xstsJson.addProperty("token", xsts.token());
			xstsJson.addProperty("userHash", xsts.userHash());
			xstsJson.addProperty("userXuid", xsts.userXuid());
			xstsJson.addProperty("gamertag", xsts.gamertag());
			if (xsts.expiresAt() != null) {
				xstsJson.addProperty("expiresAtEpochMs", xsts.expiresAt().toEpochMilli());
			}
			json.add("xsts", xstsJson);
		}
		if (bedrockChain != null) {
			JsonObject chain = new JsonObject();
			JsonArray array = new JsonArray();
			for (String jwt : bedrockChain.mojangChain()) {
				array.add(jwt);
			}
			chain.add("chain", array);
			if (bedrockChain.expiresAt() != null) {
				chain.addProperty("expiresAtEpochMs", bedrockChain.expiresAt().toEpochMilli());
			}
			chain.addProperty("xuid", bedrockChain.xuid());
			chain.addProperty("identityUuid", bedrockChain.identityUuid());
			chain.addProperty("displayName", bedrockChain.displayName());
			json.add("bedrockChain", chain);
		}
		if (multiplayerToken != null) {
			JsonObject tokenJson = new JsonObject();
			tokenJson.addProperty("token", multiplayerToken.token());
			if (multiplayerToken.expiresAt() != null) {
				tokenJson.addProperty("expiresAtEpochMs", multiplayerToken.expiresAt().toEpochMilli());
			}
			json.add("multiplayerToken", tokenJson);
		}
		if (playFabId != null && !playFabId.isBlank()) {
			json.addProperty("playFabId", playFabId);
		}
		if (bedrockPrivateKeyBase64 != null) {
			json.addProperty("bedrockPrivateKeyBase64", bedrockPrivateKeyBase64);
		}
		if (bedrockPublicKeyBase64 != null) {
			json.addProperty("bedrockPublicKeyBase64", bedrockPublicKeyBase64);
		}
		return json;
	}

	public static CachedTokens fromJson(JsonObject json) {
		CachedTokens cache = new CachedTokens();
		if (json == null) {
			return cache;
		}
		if (json.has("microsoft") && json.get("microsoft").isJsonObject()) {
			JsonObject ms = json.getAsJsonObject("microsoft");
			String access = string(ms, "accessToken");
			if (!access.isBlank()) {
				Instant obtained = instantMs(ms, "obtainedAtEpochMs");
				Instant expires = instantMs(ms, "expiresAtEpochMs");
				String refresh = string(ms, "refreshToken");
				cache.microsoft = new MicrosoftTokens(access, refresh.isBlank() ? null : refresh,
					obtained, expires, string(ms, "tokenType"), string(ms, "scope"));
			}
		}
		if (json.has("xboxLive") && json.get("xboxLive").isJsonObject()) {
			JsonObject xbl = json.getAsJsonObject("xboxLive");
			String token = string(xbl, "token");
			if (!token.isBlank()) {
				cache.xboxLive = new XboxLiveToken(token, string(xbl, "userHash"), instantMs(xbl, "expiresAtEpochMs"));
			}
		}
		if (json.has("xsts") && json.get("xsts").isJsonObject()) {
			JsonObject xstsJson = json.getAsJsonObject("xsts");
			String token = string(xstsJson, "token");
			if (!token.isBlank()) {
				cache.xsts = new XstsToken(token, string(xstsJson, "userHash"),
					string(xstsJson, "userXuid"), string(xstsJson, "gamertag"),
					instantMs(xstsJson, "expiresAtEpochMs"));
			}
		}
		if (json.has("bedrockChain") && json.get("bedrockChain").isJsonObject()) {
			JsonObject chainJson = json.getAsJsonObject("bedrockChain");
			List<String> chain = new ArrayList<>();
			if (chainJson.has("chain") && chainJson.get("chain").isJsonArray()) {
				for (var element : chainJson.getAsJsonArray("chain")) {
					if (element.isJsonPrimitive()) {
						chain.add(element.getAsString());
					}
				}
			}
			if (chain.size() == 2) {
				Instant expires = instantMs(chainJson, "expiresAtEpochMs");
				// Re-derive claims/expiry from the JWTs if the stored summary is missing.
				BedrockChain parsed = BedrockChain.fromServerChain(chain);
				cache.bedrockChain = new BedrockChain(chain,
					expires != null ? expires : parsed.expiresAt(),
					!string(chainJson, "xuid").isBlank() ? string(chainJson, "xuid") : parsed.xuid(),
					!string(chainJson, "identityUuid").isBlank() ? string(chainJson, "identityUuid") : parsed.identityUuid(),
					!string(chainJson, "displayName").isBlank() ? string(chainJson, "displayName") : parsed.displayName());
			}
		}
		if (json.has("multiplayerToken") && json.get("multiplayerToken").isJsonObject()) {
			JsonObject tokenJson = json.getAsJsonObject("multiplayerToken");
			String token = string(tokenJson, "token");
			if (!token.isBlank()) {
				cache.multiplayerToken = new MultiplayerToken(token, instantMs(tokenJson, "expiresAtEpochMs"));
			}
		}
		if (json.has("playFabId") && json.get("playFabId").isJsonPrimitive()) {
			cache.playFabId = json.get("playFabId").getAsString();
		}
		if (json.has("bedrockPrivateKeyBase64") && json.get("bedrockPrivateKeyBase64").isJsonPrimitive()) {
			cache.bedrockPrivateKeyBase64 = json.get("bedrockPrivateKeyBase64").getAsString();
		}
		if (json.has("bedrockPublicKeyBase64") && json.get("bedrockPublicKeyBase64").isJsonPrimitive()) {
			cache.bedrockPublicKeyBase64 = json.get("bedrockPublicKeyBase64").getAsString();
		}
		return cache;
	}

	private static String string(JsonObject json, String key) {
		return json.has(key) && json.get(key).isJsonPrimitive() ? json.get(key).getAsString() : "";
	}

	private static Instant instantMs(JsonObject json, String key) {
		return json.has(key) && json.get(key).isJsonPrimitive()
			? Instant.ofEpochMilli(json.get(key).getAsLong()) : null;
	}

	@Override
	public String toString() {
		// Summary only - no token values, ever.
		return "CachedTokens[signedIn=" + isSignedIn()
			+ ", gamertag=" + displayName()
			+ ", microsoftExpiresAt=" + (microsoft != null ? microsoft.expiresAt() : null)
			+ ", bedrockExpiresAt=" + (bedrockChain != null ? bedrockChain.expiresAt() : null) + "]";
	}
}
