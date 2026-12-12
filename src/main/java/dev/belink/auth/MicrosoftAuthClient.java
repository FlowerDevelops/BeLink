package dev.belink.auth;

import dev.belink.BeLink;
import dev.belink.auth.http.AuthHttpClient;
import dev.belink.auth.model.DeviceCode;
import dev.belink.auth.model.MicrosoftTokens;
import dev.belink.config.BeLinkConfig;

import java.net.URI;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Stage 1: Microsoft OAuth2 device-code flow against the v2 endpoint
 * ({@code login.microsoftonline.com/{tenant}/oauth2/v2.0/...}).
 *
 * <p>Each network call is isolated in its own method ({@link #requestDeviceCode},
 * {@link #exchangeDeviceCodeOnce}, {@link #refreshTokens}) so it can be tested
 * and debugged independently. Response bodies (which contain tokens) are
 * never logged.</p>
 */
public final class MicrosoftAuthClient {
	static final String DEVICE_CODE_GRANT = "urn:ietf:params:oauth:grant-type:device_code";

	private final AuthHttpClient http;

	public MicrosoftAuthClient(AuthHttpClient http) {
		this.http = http;
	}

	public MicrosoftAuthClient() {
		this(new AuthHttpClient());
	}

	private URI endpoint(BeLinkConfig config, String suffix) {
		String tenant = config.getTenant();
		return URI.create("https://login.microsoftonline.com/" + tenant + "/oauth2/v2.0/" + suffix);
	}

	/** Requests a fresh device code for the user to approve in a browser. */
	public DeviceCode requestDeviceCode(BeLinkConfig config) throws AuthException {
		String validation = config.validationError();
		if (validation != null) {
			throw new AuthException("configuration", validation);
		}
		Map<String, String> form = new LinkedHashMap<>();
		form.put("client_id", config.getClientId());
		form.put("scope", config.scopeString());

		AuthHttpClient.Response response = http.postForm(endpoint(config, "devicecode"), form);
		if (!response.isSuccess() || response.json() == null) {
			throw new AuthException("device-code",
				"Microsoft would not issue a device code (" + AuthHttpClient.errorDetail(response) + "). "
					+ "Check the client ID and tenant in the BeLink menu, and make sure the Azure app "
					+ "allows public client flows / device code sign-in.");
		}
		try {
			return new DeviceCode(
				response.stringField("device_code"),
				response.stringField("user_code"),
				response.stringField("verification_uri"),
				response.stringField("verification_uri_complete"),
				response.longField("expires_in", 900),
				response.longField("interval", 5),
				response.stringField("message"));
		} catch (IllegalArgumentException e) {
			throw new AuthException("device-code", "Microsoft returned an unusable device code. Please try Login again.", e);
		}
	}

	/**
	 * One polling attempt. Returns {@code null} when the user has not finished
	 * signing in yet ({@code authorization_pending} / {@code slow_down}).
	 */
	public MicrosoftTokens exchangeDeviceCodeOnce(BeLinkConfig config, DeviceCode deviceCode) throws AuthException {
		Map<String, String> form = new LinkedHashMap<>();
		form.put("grant_type", DEVICE_CODE_GRANT);
		form.put("client_id", config.getClientId());
		form.put("device_code", deviceCode.deviceCode());

		AuthHttpClient.Response response = http.postForm(endpoint(config, "token"), form);
		if (response.isSuccess() && response.json() != null) {
			return parseTokens(response, null, Instant.now());
		}
		String error = response.stringField("error");
		return switch (error) {
			case "authorization_pending", "slow_down" -> null;
			case "expired_token" -> throw new AuthException("device-code",
				"The sign-in code expired before it was used. Click Login to get a fresh code.");
			case "access_denied" -> throw new AuthException("device-code",
				"Sign-in was cancelled or denied in the browser. Click Login to try again.");
			default -> throw new AuthException("device-code",
				"Microsoft sign-in polling failed (" + AuthHttpClient.errorDetail(response)
					+ "). Click Login to try again.");
		};
	}

	/**
	 * Polls until the user finishes signing in, the code expires, or
	 * {@code cancelled} becomes {@code true}. Blocks the calling thread -
	 * callers must run this off the render thread.
	 *
	 * @param onWaiting called (off-thread) with a short status after each poll
	 */
	public MicrosoftTokens awaitDeviceCodeToken(BeLinkConfig config, DeviceCode deviceCode,
		Consumer<String> onWaiting, BooleanSupplier cancelled) throws AuthException {
		long deadline = System.nanoTime() + deviceCode.expiresInSeconds() * 1_000_000_000L;
		long intervalSeconds = Math.max(1, deviceCode.intervalSeconds());
		while (true) {
			if (cancelled != null && cancelled.getAsBoolean()) {
				throw new AuthException("device-code", "Sign-in cancelled.");
			}
			if (System.nanoTime() > deadline) {
				throw new AuthException("device-code",
					"The sign-in code expired before it was used. Click Login to get a fresh code.");
			}
			MicrosoftTokens tokens = exchangeDeviceCodeOnce(config, deviceCode);
			if (tokens != null) {
				BeLink.LOGGER.debug("Microsoft device-code sign-in completed (access token expires at {})", tokens.expiresAt());
				return tokens;
			}
			if (onWaiting != null) {
				onWaiting.accept("Waiting for you to finish signing in in your browser…");
			}
			try {
				Thread.sleep(intervalSeconds * 1000L);
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new AuthException("device-code", "Sign-in cancelled.", e);
			}
		}
	}

	/**
	 * Exchanges a refresh token for a fresh access token. When Microsoft does
	 * not return a new refresh token, the old one is kept.
	 */
	public MicrosoftTokens refreshTokens(BeLinkConfig config, String refreshToken) throws AuthException {
		Map<String, String> form = new LinkedHashMap<>();
		form.put("grant_type", "refresh_token");
		form.put("client_id", config.getClientId());
		form.put("refresh_token", refreshToken);
		form.put("scope", config.scopeString());

		AuthHttpClient.Response response = http.postForm(endpoint(config, "token"), form);
		if (!response.isSuccess() || response.json() == null) {
			String error = response.stringField("error");
			if ("invalid_grant".equals(error) || "interaction_required".equals(error) || response.statusCode() == 400) {
				// The refresh token is dead: only a fresh device-code login helps.
				throw AuthException.needsLogin("refresh",
					"Your Microsoft session is no longer valid (" + AuthHttpClient.errorDetail(response) + ").");
			}
			throw new AuthException("refresh",
				"Could not refresh your Microsoft session (" + AuthHttpClient.errorDetail(response)
					+ "). Check your connection and try again.", null);
		}
		return parseTokens(response, refreshToken, Instant.now());
	}

	static MicrosoftTokens parseTokens(AuthHttpClient.Response response, String fallbackRefreshToken, Instant obtainedAt) throws AuthException {
		String accessToken = response.stringField("access_token");
		if (accessToken.isBlank()) {
			throw new AuthException("microsoft-token", "Microsoft returned no access token. Please try Login again.");
		}
		String refreshToken = response.stringField("refresh_token");
		if (refreshToken.isBlank()) {
			refreshToken = fallbackRefreshToken;
		}
		long expiresIn = response.longField("expires_in", 3600);
		if (expiresIn <= 0) {
			expiresIn = 3600;
		}
		return new MicrosoftTokens(accessToken, refreshToken, obtainedAt,
			obtainedAt.plusSeconds(expiresIn),
			response.stringField("token_type"), response.stringField("scope"));
	}
}
