package dev.belink.auth;

import dev.belink.BeLink;
import dev.belink.auth.model.BedrockChain;
import dev.belink.auth.model.BedrockKeyPair;
import dev.belink.auth.model.CachedTokens;
import dev.belink.auth.model.MicrosoftTokens;
import dev.belink.config.AccountStore;
import dev.belink.config.BeLinkConfig;

import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.function.BooleanSupplier;

/**
 * Orchestrates the staged Bedrock authentication chain and the on-disk cache.
 *
 * <pre>
 *   device code -&gt; Microsoft access/refresh tokens        (MicrosoftAuthClient)
 *               -&gt; Xbox Live user token                   (XboxLiveAuthClient)
 *               -&gt; XSTS token (Bedrock relying party)     (XboxLiveAuthClient)
 *               -&gt; Bedrock chain for our P-384 key        (BedrockAuthClient)
 * </pre>
 *
 * <p>All methods block on network I/O: call them from a background thread,
 * never the render thread. Progress is reported through {@link LoginProgress}
 * and cancellation through a {@link BooleanSupplier}.</p>
 *
 * <p>{@link #ensureValidChain} is the entry point to use before any Bedrock
 * join attempt: it reuses whatever is still valid, refreshes from the
 * refresh token when stages have expired, and only asks for a fresh
 * device-code login (via an {@link AuthException} with
 * {@code needsDeviceCodeLogin}) when the refresh token itself is dead.</p>
 */
public final class AuthService {
	/** Tokens expiring within this window are treated as already expired. */
	public static final long EXPIRY_SKEW_SECONDS = 60;

	private CachedTokens cache;
	private final AccountStore accountStore;
	private final MicrosoftAuthClient microsoft;
	private final XboxLiveAuthClient xbox;
	private final BedrockAuthClient bedrock;
	private final MultiplayerTokenClient multiplayerTokens;
	private final Clock clock;

	public AuthService(AccountStore accountStore,
		MicrosoftAuthClient microsoft, XboxLiveAuthClient xbox, BedrockAuthClient bedrock) {
		this(accountStore, microsoft, xbox, bedrock, new MultiplayerTokenClient(), Clock.systemUTC());
	}

	public AuthService(AccountStore accountStore,
		MicrosoftAuthClient microsoft, XboxLiveAuthClient xbox, BedrockAuthClient bedrock,
		MultiplayerTokenClient multiplayerTokens) {
		this(accountStore, microsoft, xbox, bedrock, multiplayerTokens, Clock.systemUTC());
	}

	public AuthService(AccountStore accountStore,
		MicrosoftAuthClient microsoft, XboxLiveAuthClient xbox, BedrockAuthClient bedrock,
		MultiplayerTokenClient multiplayerTokens, Clock clock) {
		this.accountStore = accountStore;
		this.cache = accountStore.activeOrNewTokens();
		this.microsoft = microsoft;
		this.xbox = xbox;
		this.bedrock = bedrock;
		this.multiplayerTokens = multiplayerTokens;
		this.clock = clock;
	}

	public CachedTokens getCache() {
		return cache;
	}

	/** Points the service at another account's tokens (account switcher). Render-thread/GUI use. */
	public void setCache(CachedTokens cache) {
		this.cache = cache == null ? accountStore.activeOrNewTokens() : cache;
	}

	/**
	 * Starts operating on a brand-new, empty account. The next successful
	 * login registers it as an additional profile in the account switcher
	 * (de-duplicated by gamertag/XUID if it turns out to be the same player).
	 */
	public void beginNewAccount() {
		this.cache = new CachedTokens();
	}

	public AccountStore getAccountStore() {
		return accountStore;
	}

	public boolean isSignedIn() {
		return cache.isSignedIn();
	}

	public String displayName() {
		return cache.displayName();
	}

	/**
	 * Full device-code login: requests a code, waits for the user to approve
	 * it in a browser, then runs every stage and caches the result.
	 */
	public CachedTokens loginWithDeviceCode(BeLinkConfig config, LoginProgress progress,
		BooleanSupplier cancelled) throws AuthException {
		if (progress == null) {
			progress = LoginProgress.noop();
		}
		String validation = config.validationError();
		if (validation != null) {
			throw new AuthException("configuration", validation);
		}
		progress.onStatus("Requesting a sign-in code from Microsoft…");
		var deviceCode = microsoft.requestDeviceCode(config);
		progress.onDeviceCode(deviceCode);

		MicrosoftTokens tokens = microsoft.awaitDeviceCodeToken(config, deviceCode,
			progress::onStatus, cancelled);
		cache.setMicrosoft(tokens);
		// Persist the refresh token immediately, so a later stage failing
		// does not lose the sign-in.
		save();

		completeChain(config, progress, cancelled);
		progress.onStatus("Signed in as " + displayName() + ".");
		return cache;
	}

	/**
	 * Returns once a valid Bedrock chain is cached, refreshing stages as
	 * needed. This is the call to make before attempting to join a Bedrock
	 * server.
	 *
	 * @throws AuthException with {@code needsDeviceCodeLogin} when there is
	 *                       no usable refresh token, so the caller can prompt
	 *                       for a fresh Login
	 */
	public CachedTokens ensureValidChain(BeLinkConfig config, LoginProgress progress) throws AuthException {
		if (progress == null) {
			progress = LoginProgress.noop();
		}
		if (cache.isBedrockChainValidAt(now(), EXPIRY_SKEW_SECONDS)
			&& cache.isMultiplayerTokenValidAt(now(), EXPIRY_SKEW_SECONDS)) {
			return cache;
		}

		MicrosoftTokens microsoftTokens = cache.getMicrosoft();
		if (microsoftTokens != null && microsoftTokens.isAccessTokenValidAt(now(), EXPIRY_SKEW_SECONDS)) {
			// Access token still usable: just redo the downstream stages.
			completeChain(config, progress, () -> false);
			return cache;
		}

		if (microsoftTokens != null && microsoftTokens.hasRefreshToken()) {
			String validation = config.validationError();
			if (validation != null) {
				throw new AuthException("configuration", validation);
			}
			progress.onStatus("Refreshing your Microsoft sign-in…");
			// Throws a needs-login AuthException itself if the refresh token is dead.
			MicrosoftTokens refreshed = microsoft.refreshTokens(config, microsoftTokens.refreshToken());
			cache.setMicrosoft(refreshed);
			save();
			completeChain(config, progress, () -> false);
			return cache;
		}

		throw AuthException.needsLogin("session", "You are not signed in to a Microsoft account.");
	}

	/** The three-token login chain for an already-validated Bedrock join attempt. */
	public List<String> loginChain() {
		return cache.fullLoginChain();
	}

	/**
	 * Removes the active account entirely (its tokens are deleted from the
	 * account store) and switches to the next remaining account, if any.
	 *
	 * @return the removed account's label (gamertag), or "" if there was none
	 */
	public synchronized String logout() {
		String removedLabel = accountStore.removeAccountFor(cache);
		cache.clear();
		cache = accountStore.activeOrNewTokens();
		BeLink.LOGGER.info("BeLink account {} removed (signed out).", removedLabel.isBlank() ? "<unknown>" : removedLabel);
		return removedLabel;
	}

	/**
	 * Runs whichever downstream stages are missing/expired, reusing anything
	 * still valid. Assumes a valid Microsoft access token is cached.
	 */
	private void completeChain(BeLinkConfig config, LoginProgress progress, BooleanSupplier cancelled) throws AuthException {
		Instant now = now();
		if (cache.getMicrosoft() == null || !cache.getMicrosoft().isAccessTokenValidAt(now, EXPIRY_SKEW_SECONDS)) {
			throw AuthException.needsLogin("session", "Your Microsoft access token has expired.");
		}

		if (cache.getXboxLive() == null || !cache.getXboxLive().isValidAt(now, EXPIRY_SKEW_SECONDS)) {
			progress.onStatus("Signing in to Xbox Live…");
			cache.setXboxLive(xbox.authenticateUserToken(cache.getMicrosoft().accessToken()));
			save();
			// The XSTS/chain below were issued for the previous user token's
			// session; they remain valid in their own right, so keep them
			// unless they have expired (checked next).
		}

		if (cache.getXsts() == null || !cache.getXsts().isValidAt(now(), EXPIRY_SKEW_SECONDS)) {
			if (cancelled != null && cancelled.getAsBoolean()) {
				throw new AuthException("xsts", "Sign-in cancelled.");
			}
			progress.onStatus("Requesting a Bedrock multiplayer token…");
			cache.setXsts(xbox.authorizeXsts(cache.getXboxLive().token()));
			save();
		}

		if (!cache.isBedrockChainValidAt(now(), EXPIRY_SKEW_SECONDS)) {
			if (cancelled != null && cancelled.getAsBoolean()) {
				throw new AuthException("bedrock", "Sign-in cancelled.");
			}
			progress.onStatus("Requesting your Bedrock identity…");
			BedrockKeyPair keyPair = cache.keyPair();
			if (keyPair == null) {
				keyPair = BedrockKeyPair.generate();
				cache.setBedrockKeyPairMaterial(keyPair.privateKeyBase64(), keyPair.publicKeyBase64());
				// A token bound to a previous public key is useless with a new one.
				cache.setMultiplayerToken(null);
				save();
				BeLink.LOGGER.debug("Generated a new Bedrock identity key pair (private key stored in the token cache).");
			}
			BedrockChain chain = bedrock.authenticate(cache.getXsts().token(), cache.getXsts().userHash(), keyPair);
			cache.setBedrockChain(chain);
			save();
		}

		acquireMultiplayerTokenIfNeeded(progress, cancelled);
	}

	/**
	 * Stage 5 (best-effort): PlayFab → franchise → multiplayer token for
	 * 1.26.x servers. Failures are logged and reported via progress, but do
	 * not fail the whole sign-in — the legacy chain login is tried instead.
	 */
	private void acquireMultiplayerTokenIfNeeded(LoginProgress progress, BooleanSupplier cancelled) {
		if (cache.isMultiplayerTokenValidAt(now(), EXPIRY_SKEW_SECONDS)) {
			return;
		}
		if (cache.getXboxLive() == null || cache.keyPair() == null) {
			return;
		}
		if (cancelled != null && cancelled.getAsBoolean()) {
			return;
		}
		progress.onStatus("Requesting multiplayer token…");
		try {
			var xsts = xbox.authorizeXsts(cache.getXboxLive().token(), MultiplayerTokenClient.PLAYFAB_XSTS_RELYING_PARTY);
			var playFabLogin = multiplayerTokens.loginWithXbox(xsts.token(), xsts.userHash());
			cache.setPlayFabId(playFabLogin.playFabId());
			String authorizationHeader = multiplayerTokens.startFranchiseSession(playFabLogin);
			var token = multiplayerTokens.startMultiplayerSession(authorizationHeader, cache.keyPair().publicKeyBase64());
			cache.setMultiplayerToken(token);
			save();
		} catch (AuthException e) {
			BeLink.LOGGER.warn("Multiplayer token unavailable at stage {}: {}; continuing with legacy chain login",
				e.getStage(), e.getMessage());
			progress.onStatus("Multiplayer token unavailable — trying legacy login…");
		}
	}

	private void save() {
		accountStore.saveTokens(cache);
	}

	private Instant now() {
		return Instant.now(clock);
	}
}
