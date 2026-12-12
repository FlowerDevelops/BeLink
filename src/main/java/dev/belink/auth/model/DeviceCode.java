package dev.belink.auth.model;

import dev.belink.auth.Redactor;

/**
 * Stage 1a: the device-code response from the Microsoft identity endpoint.
 *
 * @param deviceCode       secret polling handle - never log this
 * @param userCode         the short code the user types into the browser
 * @param verificationUri  page the user should open
 * @param verificationUriComplete verification URI with the code pre-filled, if provided
 * @param expiresInSeconds how long the code stays valid
 * @param intervalSeconds minimum seconds between polling attempts
 * @param message          human-readable instructions from Microsoft
 */
public record DeviceCode(
	String deviceCode,
	String userCode,
	String verificationUri,
	String verificationUriComplete,
	long expiresInSeconds,
	long intervalSeconds,
	String message
) {
	public DeviceCode {
		if (deviceCode == null || deviceCode.isBlank()) {
			throw new IllegalArgumentException("deviceCode is required");
		}
		if (userCode == null || userCode.isBlank()) {
			throw new IllegalArgumentException("userCode is required");
		}
		verificationUri = verificationUri == null ? "https://microsoft.com/link" : verificationUri;
		verificationUriComplete = verificationUriComplete == null || verificationUriComplete.isBlank()
			? verificationUri : verificationUriComplete;
		if (expiresInSeconds <= 0) {
			expiresInSeconds = 900;
		}
		if (intervalSeconds <= 0) {
			intervalSeconds = 5;
		}
		message = message == null ? "" : message;
	}

	/** The link to show the user; prefers the pre-filled URI when present. */
	public String displayUri() {
		return verificationUriComplete;
	}

	@Override
	public String toString() {
		return "DeviceCode[userCode=" + userCode + ", verificationUri=" + verificationUri
			+ ", deviceCode=" + Redactor.token() + "]";
	}
}
