package dev.belink.auth.model;

import dev.belink.auth.Redactor;

import java.time.Instant;

/**
 * Stage 1b: Microsoft OAuth2 tokens (device-code exchange or refresh).
 *
 * @param accessToken     short-lived access token - never log this
 * @param refreshToken    long-lived refresh token - never log this
 * @param obtainedAt      when the tokens were issued (client clock)
 * @param expiresAt       when the access token expires
 * @param tokenType       usually {@code Bearer}
 * @param scope           granted scopes, space separated
 */
public record MicrosoftTokens(
	String accessToken,
	String refreshToken,
	Instant obtainedAt,
	Instant expiresAt,
	String tokenType,
	String scope
) {
	public MicrosoftTokens {
		if (accessToken == null || accessToken.isBlank()) {
			throw new IllegalArgumentException("accessToken is required");
		}
		obtainedAt = obtainedAt == null ? Instant.now() : obtainedAt;
		if (expiresAt == null) {
			expiresAt = obtainedAt.plusSeconds(3600);
		}
		tokenType = tokenType == null || tokenType.isBlank() ? "Bearer" : tokenType;
		scope = scope == null ? "" : scope;
	}

	public boolean isAccessTokenValidAt(Instant now, long skewSeconds) {
		return now != null && expiresAt != null && now.plusSeconds(skewSeconds).isBefore(expiresAt);
	}

	public boolean hasRefreshToken() {
		return refreshToken != null && !refreshToken.isBlank();
	}

	@Override
	public String toString() {
		return "MicrosoftTokens[accessToken=" + Redactor.token()
			+ ", refreshToken=" + (hasRefreshToken() ? Redactor.token() : "<none>")
			+ ", expiresAt=" + expiresAt + ", scope=" + scope + "]";
	}
}
