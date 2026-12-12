package dev.belink.config;

import dev.belink.auth.model.BedrockChain;
import dev.belink.auth.model.CachedTokens;
import dev.belink.auth.model.MicrosoftTokens;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Instant;
import java.util.Base64;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AccountStoreTest {
	@TempDir
	Path tempDir;

	private static String jwt(String payloadJson) {
		Base64.Encoder encoder = Base64.getUrlEncoder().withoutPadding();
		String header = encoder.encodeToString("{\"alg\":\"ES384\"}".getBytes(StandardCharsets.UTF_8));
		String payload = encoder.encodeToString(payloadJson.getBytes(StandardCharsets.UTF_8));
		return header + "." + payload + "." + encoder.encodeToString(new byte[96]);
	}

	private static CachedTokens tokensFor(String gamertag, String xuid) {
		Instant now = Instant.parse("2026-01-01T00:00:00Z");
		long exp = now.plusSeconds(86400).getEpochSecond();
		CachedTokens tokens = new CachedTokens();
		tokens.setMicrosoft(new MicrosoftTokens("access-" + gamertag, "refresh-" + gamertag,
			now, now.plusSeconds(3600), "Bearer", ""));
		tokens.setBedrockChain(BedrockChain.fromServerChain(List.of(
			jwt("{\"exp\":" + exp + "}"),
			jwt("{\"exp\":" + exp + ",\"extraData\":{\"XUID\":\"" + xuid
				+ "\",\"identity\":\"u\",\"displayName\":\"" + gamertag + "\"}}"))));
		return tokens;
	}

	@Test
	void migratesV1SingleAccountFile() throws Exception {
		Path file = tempDir.resolve("belink-tokens.json");
		// v1 format: the file is a bare CachedTokens object.
		Files.writeString(file, new com.google.gson.Gson().toJson(tokensFor("Alex", "111").toJson()));

		AccountStore store = new AccountStore(file);
		store.load();

		assertEquals(1, store.getAccounts().size());
		assertEquals("Alex", store.getActiveAccount().displayLabel());
		assertEquals("refresh-Alex", store.activeTokens().getMicrosoft().refreshToken());
	}

	@Test
	void persistsMultipleAccountsAndActiveSelection() {
		Path file = tempDir.resolve("belink-tokens.json");
		AccountStore store = new AccountStore(file);
		CachedTokens alex = tokensFor("Alex", "111");
		CachedTokens steve = tokensFor("Steve", "222");
		store.saveTokens(alex);
		store.saveTokens(steve);
		store.switchTo(store.getAccounts().get(0).getId());

		AccountStore reloaded = new AccountStore(file);
		reloaded.load();
		assertEquals(2, reloaded.getAccounts().size());
		assertEquals("Alex", reloaded.getActiveAccount().displayLabel());
		assertEquals("refresh-Steve", reloaded.getAccounts().get(1).getTokens().getMicrosoft().refreshToken());
	}

	@Test
	void reloginSamePlayerDeduplicates() {
		Path file = tempDir.resolve("belink-tokens.json");
		AccountStore store = new AccountStore(file);
		store.saveTokens(tokensFor("Alex", "111"));

		// "Add account" flow that turns out to be the same player again.
		store.saveTokens(tokensFor("Alex", "111"));

		assertEquals(1, store.getAccounts().size());
		assertEquals("Alex", store.getActiveAccount().displayLabel());
		assertNotNull(store.activeTokens());
	}

	@Test
	void removeAccountForSwitchesToRemaining() {
		Path file = tempDir.resolve("belink-tokens.json");
		AccountStore store = new AccountStore(file);
		CachedTokens alex = tokensFor("Alex", "111");
		store.saveTokens(alex);
		store.saveTokens(tokensFor("Steve", "222"));
		// Steve is active after his save; removing Alex leaves Steve.
		String label = store.removeAccountFor(alex);
		assertEquals("Alex", label);
		assertEquals(1, store.getAccounts().size());
		assertTrue(store.getActiveAccount().displayLabel().equals("Steve"));
	}
}
