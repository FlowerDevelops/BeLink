package dev.belink.auth;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.belink.BeLink;
import dev.belink.auth.http.AuthHttpClient;
import dev.belink.auth.model.XboxLiveToken;
import dev.belink.auth.model.XstsToken;

import java.net.URI;
import java.time.Instant;
import java.time.format.DateTimeParseException;
import java.util.Map;

/**
 * Stages 2-3: Xbox Live user token, then an XSTS token scoped to the Bedrock
 * multiplayer relying party ({@code https://multiplayer.minecraft.net/}).
 *
 * <p>Token values from these responses are never logged; on failure only the
 * {@code XErr} code (if the server sent one) is surfaced, mapped to a plain
 * explanation of what the player needs to do.</p>
 */
public final class XboxLiveAuthClient {
	public static final String XBOX_LIVE_RELYING_PARTY = "http://auth.xboxlive.com";
	public static final String BEDROCK_XSTS_RELYING_PARTY = "https://multiplayer.minecraft.net/";

	private static final URI USER_AUTH_URL = URI.create("https://user.auth.xboxlive.com/user/authenticate");
	private static final URI XSTS_AUTHORIZE_URL = URI.create("https://xsts.auth.xboxlive.com/xsts/authorize");
	private static final Gson GSON = new Gson();

	private final AuthHttpClient http;

	public XboxLiveAuthClient(AuthHttpClient http) {
		this.http = http;
	}

	public XboxLiveAuthClient() {
		this(new AuthHttpClient());
	}

	/** Exchanges a Microsoft (Azure v2) access token for an Xbox Live user token. */
	public XboxLiveToken authenticateUserToken(String microsoftAccessToken) throws AuthException {
		JsonObject properties = new JsonObject();
		properties.addProperty("AuthMethod", "RPS");
		properties.addProperty("SiteName", "user.auth.xboxlive.com");
		// Tokens from the Azure v2 / consumers endpoint are "d=" RPS tickets.
		properties.addProperty("RpsTicket", "d=" + microsoftAccessToken);
		JsonObject body = new JsonObject();
		body.add("Properties", properties);
		body.addProperty("RelyingParty", XBOX_LIVE_RELYING_PARTY);
		body.addProperty("TokenType", "JWT");

		AuthHttpClient.Response response = http.postJson(USER_AUTH_URL, GSON.toJson(body),
			Map.of("x-xbl-contract-version", "1"));
		if (!response.isSuccess() || response.json() == null) {
			throw new AuthException("xbox-live-user",
				"Xbox Live rejected the Microsoft token (" + AuthHttpClient.errorDetail(response, microsoftAccessToken) + "). "
					+ "Your Microsoft session may have expired - click Login and sign in again.");
		}
		String token = response.stringField("Token");
		XuiClaims claims = XuiClaims.from(response.json());
		if (token.isBlank()) {
			throw new AuthException("xbox-live-user", "Xbox Live returned no user token. Please try Login again.");
		}
		BeLink.LOGGER.debug("Xbox Live user token obtained (expires {})", instantField(response.json(), "NotAfter"));
		return new XboxLiveToken(token, claims.userHash(), instantField(response.json(), "NotAfter"));
	}

	/** Exchanges the XBL user token for a Bedrock-scoped XSTS token. */
	public XstsToken authorizeXsts(String xboxLiveToken) throws AuthException {
		return authorizeXsts(xboxLiveToken, BEDROCK_XSTS_RELYING_PARTY);
	}

	/** Exchanges the XBL user token for an XSTS token scoped to {@code relyingParty}. */
	public XstsToken authorizeXsts(String xboxLiveToken, String relyingParty) throws AuthException {
		JsonObject properties = new JsonObject();
		properties.addProperty("SandboxId", "RETAIL");
		JsonArray userTokens = new JsonArray();
		userTokens.add(xboxLiveToken);
		properties.add("UserTokens", userTokens);
		JsonObject body = new JsonObject();
		body.add("Properties", properties);
		body.addProperty("RelyingParty", relyingParty);
		body.addProperty("TokenType", "JWT");

		AuthHttpClient.Response response = http.postJson(XSTS_AUTHORIZE_URL, GSON.toJson(body),
			Map.of("x-xbl-contract-version", "1"));
		if (!response.isSuccess() || response.json() == null) {
			throw xstsFailure(response, xboxLiveToken);
		}
		String token = response.stringField("Token");
		XuiClaims claims = XuiClaims.from(response.json());
		if (token.isBlank()) {
			throw new AuthException("xsts", "Xbox Live returned no XSTS token. Please try Login again.");
		}
		BeLink.LOGGER.debug("XSTS token obtained for gamertag {} (expires {})",
			claims.gamertag(), instantField(response.json(), "NotAfter"));
		return new XstsToken(token, claims.userHash(), claims.xuid(), claims.gamertag(),
			instantField(response.json(), "NotAfter"));
	}

	private AuthException xstsFailure(AuthHttpClient.Response response, String... secrets) {
		long xerr = response.json() != null && response.json().has("XErr") && response.json().get("XErr").isJsonPrimitive()
			? response.json().get("XErr").getAsLong() : -1;
		// Note: XErr values exceed Integer.MAX_VALUE, so compare as longs.
		String hint;
		if (xerr == 2148916233L) {
			hint = "This Microsoft account has no Xbox profile yet. Create one at "
				+ "https://signup.live.com/signup (sign in with an Xbox gamertag), then try Login again.";
		} else if (xerr == 2148916238L) {
			hint = "The account date of birth is under 18 years and cannot proceed unless "
				+ "the account is added to a family by an adult.";
		} else if (xerr == 2148916227L) {
			hint = "This account was banned by Xbox Live and cannot be used.";
		} else if (xerr == 2148916229L) {
			hint = "This account is restricted by a parent/guardian. Check permissions at "
				+ "https://account.microsoft.com/family/.";
		} else if (xerr == 2148916234L) {
			hint = "This account has not accepted the Xbox Terms of Service yet. Sign in to "
				+ "xbox.com once to accept them, then try Login again.";
		} else if (xerr == 2148916236L) {
			hint = "This account requires proof of age. Sign in at "
				+ "https://login.live.com/login.srf and follow the prompts, then try Login again.";
		} else {
			hint = "Xbox Live would not issue a Bedrock token ("
				+ AuthHttpClient.errorDetail(response, secrets) + "). "
				+ "If this keeps happening, click Logout, then Login and sign in again.";
		}
		return new AuthException("xsts", hint);
	}

	/** The {@code DisplayClaims.xui[0]} claims shared by XBL and XSTS responses. */
	record XuiClaims(String userHash, String xuid, String gamertag) {
		static XuiClaims from(JsonObject response) {
			String userHash = "";
			String xuid = "";
			String gamertag = "";
			try {
				if (response.has("DisplayClaims") && response.get("DisplayClaims").isJsonObject()) {
					JsonObject display = response.getAsJsonObject("DisplayClaims");
					if (display.has("xui") && display.get("xui").isJsonArray()
						&& display.getAsJsonArray("xui").size() > 0
						&& display.getAsJsonArray("xui").get(0).isJsonObject()) {
						JsonObject xui = display.getAsJsonArray("xui").get(0).getAsJsonObject();
						userHash = string(xui, "uhs");
						xuid = string(xui, "xid");
						gamertag = string(xui, "gtg");
					}
				}
			} catch (RuntimeException ignored) {
				// Claims are best-effort; the token itself is what matters.
			}
			return new XuiClaims(userHash, xuid, gamertag);
		}

		private static String string(JsonObject object, String key) {
			return object.has(key) && object.get(key).isJsonPrimitive() ? object.get(key).getAsString() : "";
		}
	}

	static Instant instantField(JsonObject json, String key) {
		if (json != null && json.has(key) && json.get(key).isJsonPrimitive()) {
			try {
				return Instant.parse(json.get(key).getAsString());
			} catch (DateTimeParseException ignored) {
				return null;
			}
		}
		return null;
	}
}
