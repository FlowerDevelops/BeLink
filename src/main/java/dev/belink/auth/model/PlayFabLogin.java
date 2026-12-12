package dev.belink.auth.model;

import dev.belink.auth.Redactor;

/**
 * PlayFab session from LoginWithXbox: the session ticket used to open a
 * Minecraft franchise session, plus the player's PlayFab id (MCID/PFID).
 *
 * @param sessionTicket PlayFab session ticket - never log this
 * @param playFabId     PlayFab master account id (safe to display/log)
 */
public record PlayFabLogin(String sessionTicket, String playFabId) {
	public PlayFabLogin {
		if (sessionTicket == null || sessionTicket.isBlank()) {
			throw new IllegalArgumentException("sessionTicket is required");
		}
		playFabId = playFabId == null ? "" : playFabId;
	}

	@Override
	public String toString() {
		return "PlayFabLogin[sessionTicket=" + Redactor.token() + ", playFabId=" + playFabId + "]";
	}
}
