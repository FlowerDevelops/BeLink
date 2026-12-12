package dev.belink.auth.model;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;

/**
 * Minimal JWT payload inspection for Bedrock chain tokens.
 *
 * <p>This is <em>not</em> signature verification: it only reads claims
 * ({@code exp}, {@code extraData}, {@code identityPublicKey}) from tokens
 * Mojang has already authenticated for us over TLS. Servers perform full
 * verification when the chain is presented in a Bedrock login packet.</p>
 */
public final class JwtSupport {
	private JwtSupport() {
	}

	/** Decodes the payload (middle segment) of a compact JWT. */
	public static JsonObject decodePayload(String jwt) {
		if (jwt == null || jwt.isBlank()) {
			throw new IllegalArgumentException("empty JWT");
		}
		String[] parts = jwt.split("\\.", -1);
		if (parts.length != 3) {
			throw new IllegalArgumentException("not a compact JWT (expected 3 segments)");
		}
		byte[] decoded = Base64.getUrlDecoder().decode(pad(parts[1]));
		return JsonParser.parseString(new String(decoded, StandardCharsets.UTF_8)).getAsJsonObject();
	}

	public static JsonObject decodeHeader(String jwt) {
		if (jwt == null || jwt.isBlank()) {
			throw new IllegalArgumentException("empty JWT");
		}
		String[] parts = jwt.split("\\.", -1);
		if (parts.length != 3) {
			throw new IllegalArgumentException("not a compact JWT (expected 3 segments)");
		}
		byte[] decoded = Base64.getUrlDecoder().decode(pad(parts[0]));
		return JsonParser.parseString(new String(decoded, StandardCharsets.UTF_8)).getAsJsonObject();
	}

	/** The {@code exp} claim as an instant, or {@code null} if absent/unparseable. */
	public static Instant expiryOf(String jwt) {
		try {
			JsonObject payload = decodePayload(jwt);
			if (payload.has("exp") && payload.get("exp").isJsonPrimitive()) {
				return Instant.ofEpochSecond(payload.get("exp").getAsLong());
			}
		} catch (RuntimeException ignored) {
			// Treat malformed tokens as having no known expiry.
		}
		return null;
	}

	private static String pad(String segment) {
		int remainder = segment.length() % 4;
		if (remainder == 0) {
			return segment;
		}
		return segment + "=".repeat(4 - remainder);
	}
}
