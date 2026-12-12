package dev.belink.auth.model;

import dev.belink.auth.Redactor;

import java.time.Instant;

/**
 * Stage 3: XSTS token for the Bedrock multiplayer relying party
 * ({@code https://multiplayer.minecraft.net/}).
 *
 * @param token      the XSTS JWT - never log this
 * @param userHash   the {@code uhs} display claim (XBL3.0 header user hash)
 * @param userXuid   the {@code xid} display claim, if present
 * @param gamertag   the {@code gtg} display claim, if present
 * @param expiresAt  the {@code NotAfter} instant from the response, if present
 */
public record XstsToken(String token, String userHash, String userXuid, String gamertag, Instant expiresAt) {
	public XstsToken {
		if (token == null || token.isBlank()) {
			throw new IllegalArgumentException("token is required");
		}
		userHash = userHash == null ? "" : userHash;
		userXuid = userXuid == null ? "" : userXuid;
		gamertag = gamertag == null ? "" : gamertag;
	}

	public boolean isValidAt(Instant now, long skewSeconds) {
		return expiresAt != null && now != null && now.plusSeconds(skewSeconds).isBefore(expiresAt);
	}

	@Override
	public String toString() {
		// Gamertag and XUID are shown in the UI, so they are safe to include.
		return "XstsToken[token=" + Redactor.token() + ", userHash=" + Redactor.token()
			+ ", gamertag=" + gamertag + ", expiresAt=" + expiresAt + "]";
	}
}
