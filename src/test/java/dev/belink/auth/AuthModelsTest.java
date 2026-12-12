package dev.belink.auth;

import com.google.gson.JsonObject;
import dev.belink.auth.http.AuthHttpClient;
import dev.belink.auth.model.BedrockChain;
import dev.belink.auth.model.BedrockKeyPair;
import dev.belink.auth.model.CachedTokens;
import dev.belink.auth.model.JwtSupport;
import dev.belink.auth.model.MicrosoftTokens;
import org.junit.jupiter.api.Test;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AuthModelsTest {
	private static String jwt(String payloadJson) {
		Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
		String header = encoder.encodeToString("{\"alg\":\"ES384\"}".getBytes(StandardCharsets.UTF_8));
		String payload = encoder.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
		String signature = encoder.encodeToString(new byte[96]);
		return header + "." + payload + "." + signature;
	}

	@Test
	void redactorMasksSecretsAndJwts() {
		String secret = "super-secret-refresh-token-value";
		String out = Redactor.redact("failed with " + secret + " and " + jwt("{\"exp\":1}"), secret);
		assertFalse(out.contains(secret), out);
		assertFalse(out.contains("eyJhbGciOiJFUzM4NCJ9"), out);
		assertTrue(out.contains(Redactor.REDACTED), out);
	}

	@Test
	void microsoftTokenExpiryHonoursSkew() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		MicrosoftTokens tokens = new MicrosoftTokens("access-secret-value", "refresh-secret-value", now, now.plusSeconds(3600), "Bearer", "");
		assertTrue(tokens.isAccessTokenValidAt(now.plusSeconds(100), 60));
		assertFalse(tokens.isAccessTokenValidAt(now.plusSeconds(3600 - 30), 60));
		assertTrue(tokens.toString().contains(Redactor.REDACTED));
		assertFalse(tokens.toString().contains("access-secret-value"), tokens.toString());
		assertFalse(tokens.toString().contains("refresh-secret-value"), tokens.toString());
	}

	@Test
	void bedrockChainParsesIdentityClaimsAndExpiry() {
		long exp = Instant.parse("2027-01-01T00:00:00Z").getEpochSecond();
		String mojang = jwt("{\"exp\":" + exp + ",\"identityPublicKey\":\"AAA\"}");
		String identity = jwt("{\"exp\":" + (exp + 60) + ",\"extraData\":{"
			+ "\"XUID\":\"2533274800000001\",\"identity\":\"11111111-2222-3333-4444-555555555555\","
			+ "\"displayName\":\"Steve\",\"titleId\":\"896928775\"}}");
		BedrockChain chain = BedrockChain.fromServerChain(List.of(mojang, identity));
		assertEquals("2533274800000001", chain.xuid());
		assertEquals("Steve", chain.displayName());
		assertEquals(Instant.ofEpochSecond(exp), chain.expiresAt());
		assertFalse(chain.toString().contains(mojang));
		assertFalse(JwtSupport.decodePayload(identity).getAsJsonObject("extraData").isEmpty());
	}

	@Test
	void keyPairSignsEs384SelfSignedHead() {
		BedrockKeyPair keyPair = BedrockKeyPair.generate();
		String head = keyPair.createSelfSignedChainHead();
		String[] parts = head.split("\\.");
		assertEquals(3, parts.length);
		// Raw ES384 signature must be 96 bytes (two 48-byte components).
		assertEquals(96, Base64.getUrlDecoder().decode(padBase64Url(parts[2])).length);
		JsonObject header = JwtSupport.decodeHeader(head);
		assertEquals("ES384", header.get("alg").getAsString());
		assertEquals(keyPair.publicKeyBase64(), header.get("x5u").getAsString());
		JsonObject payload = JwtSupport.decodePayload(head);
		assertEquals(BedrockKeyPair.MOJANG_ROOT_PUBLIC_KEY, payload.get("identityPublicKey").getAsString());
		assertTrue(payload.get("certificateAuthority").getAsBoolean());
		// Stored keys round-trip.
		BedrockKeyPair restored = BedrockKeyPair.fromStoredKeys(keyPair.privateKeyBase64(), keyPair.publicKeyBase64());
		assertEquals(keyPair.publicKeyBase64(), restored.publicKeyBase64());
	}

	@Test
	void selfSignedHeadSignatureVerifies() throws Exception {
		BedrockKeyPair keyPair = BedrockKeyPair.generate();
		String head = keyPair.createSelfSignedChainHead();
		String[] parts = head.split("\\.");
		byte[] rawSignature = Base64.getUrlDecoder().decode(padBase64Url(parts[2]));
		byte[] derSignature = rawToDer(rawSignature);
		var verifier = java.security.Signature.getInstance("SHA384withECDSA");
		verifier.initVerify(keyPair.publicKey());
		verifier.update((parts[0] + "." + parts[1]).getBytes(StandardCharsets.UTF_8));
		assertTrue(verifier.verify(derSignature), "ES384 signature must verify against the public key (x5u)");
	}

	private static String padBase64Url(String segment) {
		int remainder = segment.length() % 4;
		return remainder == 0 ? segment : segment + "=".repeat(4 - remainder);
	}

	/** Raw {@code r || s} -> DER, the inverse of the production conversion. */
	private static byte[] rawToDer(byte[] raw) {
		byte[] r = derInteger(raw, 0);
		byte[] s = derInteger(raw, 48);
		byte[] out = new byte[r.length + s.length + 2];
		out[0] = 0x30;
		out[1] = (byte) (r.length + s.length);
		System.arraycopy(r, 0, out, 2, r.length);
		System.arraycopy(s, 0, out, 2 + r.length, s.length);
		return out;
	}

	private static byte[] derInteger(byte[] raw, int offset) {
		java.math.BigInteger value = new java.math.BigInteger(1,
			java.util.Arrays.copyOfRange(raw, offset, offset + 48));
		byte[] bytes = value.toByteArray();
		byte[] out = new byte[bytes.length + 2];
		out[0] = 0x02;
		out[1] = (byte) bytes.length;
		System.arraycopy(bytes, 0, out, 2, bytes.length);
		return out;
	}

	@Test
	void cachedTokensRoundTripAndBuildFullLoginChain() {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		BedrockKeyPair keyPair = BedrockKeyPair.generate();
		long exp = now.plusSeconds(86400).getEpochSecond();
		BedrockChain chain = BedrockChain.fromServerChain(List.of(
			jwt("{\"exp\":" + exp + "}"),
			jwt("{\"exp\":" + exp + ",\"extraData\":{\"XUID\":\"42\",\"identity\":\"u\",\"displayName\":\"Alex\"}}")));

		CachedTokens cache = new CachedTokens();
		cache.setMicrosoft(new MicrosoftTokens("access-secret", "refresh-secret", now, now.plusSeconds(3600), "Bearer", "XboxLive.signin offline_access"));
		cache.setBedrockChain(chain);
		cache.setBedrockKeyPairMaterial(keyPair.privateKeyBase64(), keyPair.publicKeyBase64());

		CachedTokens restored = CachedTokens.fromJson(cache.toJson());
		assertTrue(restored.isSignedIn());
		assertEquals("Alex", restored.displayName());
		assertTrue(restored.isBedrockChainValidAt(now, 60));
		assertEquals(3, restored.fullLoginChain().size());
		assertEquals(chain.mojangChain(), restored.fullLoginChain().subList(1, 3));
		assertFalse(restored.toString().contains("refresh-secret"));
		assertFalse(restored.toString().contains(keyPair.privateKeyBase64().substring(0, 20)));
	}

	@Test
	void parseMicrosoftTokensKeepsRefreshTokenWhenNotRotated() throws Exception {
		JsonObject json = new JsonObject();
		json.addProperty("access_token", "new-access");
		json.addProperty("expires_in", 7200);
		json.addProperty("token_type", "Bearer");
		Instant obtained = Instant.parse("2026-01-01T00:00:00Z");
		MicrosoftTokens parsed = MicrosoftAuthClient.parseTokens(
			new AuthHttpClient.Response(200, "{}", json), "old-refresh", obtained);
		assertEquals("new-access", parsed.accessToken());
		assertEquals("old-refresh", parsed.refreshToken());
		assertEquals(obtained.plusSeconds(7200), parsed.expiresAt());
	}
}
