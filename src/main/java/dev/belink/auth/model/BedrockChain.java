package dev.belink.auth.model;

import com.google.gson.JsonObject;
import dev.belink.auth.Redactor;

import java.time.Instant;
import java.util.List;
import java.util.Objects;

/**
 * Stage 4: the Mojang-signed Bedrock certificate chain.
 *
 * <p>{@code multiplayer.minecraft.net/authentication} returns a two-element
 * chain {@code [mojangJwt, identityJwt]} bound to our ECDSA P-384 public key.
 * The full chain presented in a Bedrock login packet additionally prepends a
 * self-signed head token (see {@code BedrockKeyPair}); that head is rebuilt
 * on demand rather than stored, so the stored chain stays exactly what the
 * server issued.</p>
 *
 * @param mojangChain the two server-issued JWTs - never log these
 * @param expiresAt   earliest {@code exp} of the two JWTs, if known
 * @param xuid        Xbox user id from the identity JWT {@code extraData}
 * @param identityUuid Bedrock identity UUID from {@code extraData}
 * @param displayName gamertag from {@code extraData}
 */
public record BedrockChain(
	List<String> mojangChain,
	Instant expiresAt,
	String xuid,
	String identityUuid,
	String displayName
) {
	public BedrockChain {
		Objects.requireNonNull(mojangChain, "mojangChain");
		if (mojangChain.size() != 2) {
			throw new IllegalArgumentException("expected the 2-element Mojang chain, got " + mojangChain.size());
		}
		mojangChain = List.copyOf(mojangChain);
		xuid = xuid == null ? "" : xuid;
		identityUuid = identityUuid == null ? "" : identityUuid;
		displayName = displayName == null ? "" : displayName;
	}

	public String mojangJwt() {
		return mojangChain.get(0);
	}

	public String identityJwt() {
		return mojangChain.get(1);
	}

	public boolean isValidAt(Instant now, long skewSeconds) {
		return expiresAt != null && now != null && now.plusSeconds(skewSeconds).isBefore(expiresAt);
	}

	/** Parses a server chain, extracting expiry and identity claims from the JWTs. */
	public static BedrockChain fromServerChain(List<String> chain) {
		if (chain == null || chain.size() != 2) {
			throw new IllegalArgumentException("expected a 2-element chain from multiplayer.minecraft.net");
		}
		Instant mojangExp = JwtSupport.expiryOf(chain.get(0));
		Instant identityExp = JwtSupport.expiryOf(chain.get(1));
		Instant expiresAt = earliest(mojangExp, identityExp);

		String xuid = "";
		String identityUuid = "";
		String displayName = "";
		try {
			JsonObject payload = JwtSupport.decodePayload(chain.get(1));
			if (payload.has("extraData") && payload.get("extraData").isJsonObject()) {
				JsonObject extra = payload.getAsJsonObject("extraData");
				xuid = stringClaim(extra, "XUID");
				identityUuid = stringClaim(extra, "identity");
				displayName = stringClaim(extra, "displayName");
			}
		} catch (RuntimeException ignored) {
			// Identity claims are nice-to-have for the UI; expiry (above)
			// is what validity checks rely on.
		}
		return new BedrockChain(chain, expiresAt, xuid, identityUuid, displayName);
	}

	private static Instant earliest(Instant a, Instant b) {
		if (a == null) {
			return b;
		}
		if (b == null) {
			return a;
		}
		return a.isBefore(b) ? a : b;
	}

	private static String stringClaim(JsonObject object, String key) {
		if (object.has(key) && object.get(key).isJsonPrimitive()) {
			return object.get(key).getAsString();
		}
		return "";
	}

	@Override
	public String toString() {
		// Chain JWTs are credentials; only safe metadata is shown.
		return "BedrockChain[expiresAt=" + expiresAt + ", xuid=" + xuid
			+ ", displayName=" + displayName + ", tokens=" + Redactor.token() + "]";
	}
}
