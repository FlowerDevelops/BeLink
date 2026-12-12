package dev.belink.auth;

import com.google.gson.Gson;
import com.google.gson.JsonObject;
import dev.belink.BeLink;
import dev.belink.auth.http.AuthHttpClient;
import dev.belink.auth.model.MultiplayerToken;
import dev.belink.auth.model.PlayFabLogin;
import dev.belink.net.BedrockProtocolInfo;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;
import java.util.UUID;

/**
 * Stage 5: the modern multiplayer token for 1.26.x Bedrock servers.
 *
 * <pre>
 *   XSTS (PlayFab relying party) -> PlayFab LoginWithXbox   (session ticket)
 *                                  -> franchise session/start (MCToken header)
 *                                  -> multiplayer/session/start (signedToken for our public key)
 * </pre>
 *
 * <p>Each call is isolated like the other auth stages. Tokens are never
 * logged; failures surface as actionable {@link AuthException}s.</p>
 */
public final class MultiplayerTokenClient {
	public static final String PLAYFAB_XSTS_RELYING_PARTY = "https://b980a380.minecraft.playfabapi.com/";
	public static final String PLAYFAB_TITLE_ID = "20CA2";

	private static final URI PLAYFAB_LOGIN_URL = URI.create("https://20ca2.playfabapi.com/Client/LoginWithXbox");
	private static final URI SESSION_START_URL =
		URI.create("https://authorization.franchise.minecraft-services.net/api/v1.0/session/start");
	private static final URI MULTIPLAYER_SESSION_START_URL =
		URI.create("https://authorization.franchise.minecraft-services.net/api/v1.0/multiplayer/session/start");
	private static final Gson GSON = new Gson();

	private final AuthHttpClient http;

	public MultiplayerTokenClient(AuthHttpClient http) {
		this.http = http;
	}

	public MultiplayerTokenClient() {
		this(new AuthHttpClient());
	}

	/** Logs in to PlayFab with an Xbox token scoped to the PlayFab relying party. */
	public PlayFabLogin loginWithXbox(String xstsToken, String xstsUserHash) throws AuthException {
		JsonObject info = new JsonObject();
		info.addProperty("GetPlayerProfile", true);
		info.addProperty("GetUserAccountInfo", true);
		JsonObject body = new JsonObject();
		body.addProperty("CreateAccount", true);
		body.add("InfoRequestParameters", info);
		body.addProperty("TitleId", PLAYFAB_TITLE_ID);
		body.addProperty("XboxToken", "XBL3.0 x=" + xstsUserHash + ";" + xstsToken);

		AuthHttpClient.Response response = http.postJson(PLAYFAB_LOGIN_URL, GSON.toJson(body), Map.of());
		// PlayFab wraps results in a lowercase "data" envelope.
		JsonObject data = response.json() != null && response.json().has("data") && response.json().get("data").isJsonObject()
			? response.json().getAsJsonObject("data")
			: response.json() != null && response.json().has("Data") && response.json().get("Data").isJsonObject()
				? response.json().getAsJsonObject("Data") : null;
		if (!response.isSuccess() || data == null) {
			throw new AuthException("playfab",
				"PlayFab sign-in failed (" + AuthHttpClient.errorDetail(response, xstsToken) + "). "
					+ "If this keeps happening, click Logout and sign in again.");
		}
		String ticket = stringField(data, "SessionTicket");
		if (ticket.isBlank()) {
			throw new AuthException("playfab", "PlayFab returned no session ticket. Please try Login again.");
		}
		BeLink.LOGGER.debug("PlayFab session obtained (PlayFabId {})", stringField(data, "PlayFabId"));
		return new PlayFabLogin(ticket, stringField(data, "PlayFabId"));
	}

	/** Opens a Minecraft franchise session; returns the Authorization header value ("MCToken …"). */
	public String startFranchiseSession(PlayFabLogin playFabLogin) throws AuthException {
		JsonObject device = new JsonObject();
		device.addProperty("applicationType", "MinecraftPE");
		device.addProperty("gameVersion", BedrockProtocolInfo.latestMinecraftVersion());
		device.addProperty("id", UUID.randomUUID().toString().replace("-", ""));
		device.addProperty("memory", 32L * 1024 * 1024 * 1024);
		device.addProperty("hardwareMemoryTier", 5);
		device.addProperty("platform", "Windows10");
		device.addProperty("playFabTitleId", PLAYFAB_TITLE_ID);
		device.addProperty("storePlatform", "uwp.store");
		device.addProperty("type", "Windows10");

		JsonObject user = new JsonObject();
		user.addProperty("language", "en");
		user.addProperty("regionCode", "US");
		user.addProperty("languageCode", "en_US");
		user.addProperty("tokenType", "PlayFab");
		user.addProperty("token", playFabLogin.sessionTicket());

		JsonObject body = new JsonObject();
		body.add("device", device);
		body.add("user", user);

		AuthHttpClient.Response response = http.postJson(SESSION_START_URL, GSON.toJson(body), Map.of());
		JsonObject result = resultOf(response);
		if (!response.isSuccess() || result == null) {
			throw new AuthException("franchise-session",
				"Minecraft services session failed (" + AuthHttpClient.errorDetail(response, playFabLogin.sessionTicket()) + "). Please try Login again.");
		}
		String header = stringField(result, "authorizationHeader");
		if (header.isBlank()) {
			throw new AuthException("franchise-session", "Minecraft services returned no session token. Please try Login again.");
		}
		return header;
	}

	/** Requests the multiplayer token bound to our public key. */
	public MultiplayerToken startMultiplayerSession(String authorizationHeader, String publicKeyBase64) throws AuthException {
		JsonObject body = new JsonObject();
		body.addProperty("publicKey", publicKeyBase64);

		AuthHttpClient.Response response = http.postJson(MULTIPLAYER_SESSION_START_URL, GSON.toJson(body),
			Map.of("Authorization", authorizationHeader, "User-Agent", "libhttpclient/1.0.0.0"));
		JsonObject result = resultOf(response);
		if (!response.isSuccess() || result == null) {
			throw new AuthException("multiplayer-token",
				"Multiplayer token request failed (" + AuthHttpClient.errorDetail(response) + "). Please try Login again.");
		}
		String signedToken = stringField(result, "signedToken");
		if (signedToken.isBlank()) {
			throw new AuthException("multiplayer-token", "Minecraft services returned no multiplayer token. Please try Login again.");
		}
		Instant expiresAt = instantField(result, "validUntil");
		// The authorization header is itself a credential; never log it.
		BeLink.LOGGER.debug("Multiplayer token obtained (expires {})", expiresAt);
		return new MultiplayerToken(signedToken, expiresAt);
	}

	private static JsonObject resultOf(AuthHttpClient.Response response) {
		return response.json() != null && response.json().has("result") && response.json().get("result").isJsonObject()
			? response.json().getAsJsonObject("result") : null;
	}

	private static String stringField(JsonObject json, String key) {
		return json.has(key) && json.get(key).isJsonPrimitive() ? json.get(key).getAsString() : "";
	}

	private static Instant instantField(JsonObject json, String key) {
		String value = stringField(json, key);
		if (value.isBlank()) {
			return null;
		}
		try {
			return Instant.parse(value);
		} catch (DateTimeParseException ignored) {
			return null;
		}
	}
}
