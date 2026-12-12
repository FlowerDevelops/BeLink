package dev.belink.auth;

/**
 * An authentication failure with a user-actionable message.
 *
 * <p>Messages are written for the player ("Sign in again with the Login
 * button"), never as a raw stack trace or a server response body. Token
 * values are never included; see {@link Redactor}.</p>
 */
public class AuthException extends Exception {
	private final String stage;
	private final boolean needsDeviceCodeLogin;

	public AuthException(String stage, String message) {
		this(stage, message, false, null);
	}

	public AuthException(String stage, String message, boolean needsDeviceCodeLogin) {
		this(stage, message, needsDeviceCodeLogin, null);
	}

	public AuthException(String stage, String message, Throwable cause) {
		this(stage, message, false, cause);
	}

	public AuthException(String stage, String message, boolean needsDeviceCodeLogin, Throwable cause) {
		super(message, cause);
		this.stage = stage == null ? "auth" : stage;
		this.needsDeviceCodeLogin = needsDeviceCodeLogin;
	}

	public String getStage() {
		return stage;
	}

	/**
	 * True when the cached refresh token is dead (or absent) and the only way
	 * forward is a fresh device-code sign-in via the Login button.
	 */
	public boolean isNeedsDeviceCodeLogin() {
		return needsDeviceCodeLogin;
	}

	/** Builds the "please sign in again" variant used when a refresh token dies. */
	public static AuthException needsLogin(String stage, String detail) {
		String message = detail == null || detail.isBlank()
			? "Your Microsoft sign-in has expired. Click Login and sign in again."
			: detail + " Click Login and sign in again.";
		return new AuthException(stage, message, true);
	}
}
