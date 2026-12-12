package dev.belink.auth.model;

import dev.belink.auth.Redactor;

import java.time.Instant;

/**
 * Stage 2: Xbox Live user token from {@code user.auth.xboxlive.com}.
 *
 * @param token      the XBL JWT - never log this
 * @param userHash   the {@code uhs} display claim, needed for the XBL3.0 header
 * @param expiresAt  the {@code NotAfter} instant from the response, if present
 */
public record XboxLiveToken(String token, String userHash, Instant expiresAt) {
	public XboxLiveToken {
		if (token == null || token.isBlank()) {
			throw new IllegalArgumentException("token is required");
		}
		userHash = userHash == null ? "" : userHash;
	}

	public boolean isValidAt(Instant now, long skewSeconds) {
		// If the server did not tell us an expiry, treat the token as stale
		// rather than guessing - it will simply be re-requested.
		return expiresAt != null && now != null && now.plusSeconds(skewSeconds).isBefore(expiresAt);
	}

	@Override
	public String toString() {
		return "XboxLiveToken[token=" + Redactor.token() + ", userHash=" + Redactor.token()
			+ ", expiresAt=" + expiresAt + "]";
	}
}
