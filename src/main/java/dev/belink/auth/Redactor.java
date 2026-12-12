package dev.belink.auth;

import java.util.regex.Pattern;

/**
 * Keeps credentials out of logs and error messages.
 *
 * <p>BeLink never logs tokens. Where a server-supplied error description is
 * shown to the user, it is passed through here first: any known secret value
 * is replaced, and anything that looks like a JWT ({@code aaa.bbb.ccc}) or a
 * long opaque token is masked as well.</p>
 */
public final class Redactor {
	public static final String REDACTED = "[redacted]";

	private static final Pattern JWT_PATTERN =
		Pattern.compile("[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}\\.[A-Za-z0-9_-]{8,}");
	// Microsoft refresh tokens (M.C...) and similar opaque bearer strings.
	private static final Pattern OPAQUE_TOKEN_PATTERN =
		Pattern.compile("\\b[A-Za-z0-9_\\-\\.]{40,}\\b");

	private Redactor() {
	}

	public static String redact(String text, String... secrets) {
		if (text == null || text.isEmpty()) {
			return text == null ? "" : text;
		}
		String result = text;
		if (secrets != null) {
			for (String secret : secrets) {
				if (secret != null && secret.length() >= 4) {
					result = result.replace(secret, REDACTED);
				}
			}
		}
		result = JWT_PATTERN.matcher(result).replaceAll(REDACTED);
		result = OPAQUE_TOKEN_PATTERN.matcher(result).replaceAll(REDACTED);
		return result;
	}

	/** A safe placeholder to use instead of a token value in {@code toString}. */
	public static String token() {
		return REDACTED;
	}
}
