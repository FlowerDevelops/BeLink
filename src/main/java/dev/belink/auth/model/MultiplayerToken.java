package dev.belink.auth.model;

import dev.belink.auth.Redactor;

import java.time.Instant;

/**
 * The multiplayer token (signed OIDC JWT) issued by the Minecraft
 * authorization service for our P-384 public key. Modern (1.26.x) Bedrock
 * servers expect this in the login envelope alongside the certificate chain.
 *
 * @param token     the signed token - never log this
 * @param expiresAt when the token expires, if the service told us
 */
public record MultiplayerToken(String token, Instant expiresAt) {
	public MultiplayerToken {
		if (token == null || token.isBlank()) {
			throw new IllegalArgumentException("token is required");
		}
	}

	public boolean isValidAt(Instant now, long skewSeconds) {
		return expiresAt != null && now != null && now.plusSeconds(skewSeconds).isBefore(expiresAt);
	}

	@Override
	public String toString() {
		return "MultiplayerToken[token=" + Redactor.token() + ", expiresAt=" + expiresAt + "]";
	}
}
