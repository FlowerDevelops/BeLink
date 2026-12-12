package dev.belink.config;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class BeLinkConfigTest {
	@Test
	void defaultsToConsumersTenantAndXboxScopes() {
		BeLinkConfig config = new BeLinkConfig();
		assertEquals("consumers", config.getTenant());
		assertEquals(List.of("XboxLive.signin", "offline_access"), config.getScopes());
		assertEquals("XboxLive.signin offline_access", config.scopeString());
		// Whatever the build ships as its default client ID (may be empty).
		assertEquals(BeLinkConfig.DEFAULT_CLIENT_ID, config.getClientId());
		assertEquals(!BeLinkConfig.DEFAULT_CLIENT_ID.isBlank(), config.hasClientId());
		assertEquals("localhost:19132", config.getServerAddress());
	}

	@Test
	void missingClientIdIsFriendlyValidationError() {
		BeLinkConfig config = new BeLinkConfig();
		config.setClientId("");
		String error = config.validationError();
		assertNotNull(error);
		assertTrue(error.contains("client ID"), error);
		assertTrue(error.contains("Allow public client flows"), error);
	}

	@Test
	void validClientIdPasses() {
		BeLinkConfig config = new BeLinkConfig();
		config.setClientId("  00000000-0000-0000-0000-000000000000  ");
		assertTrue(config.hasClientId());
		assertNull(config.validationError());
		assertEquals("00000000-0000-0000-0000-000000000000", config.getClientId());
	}

	@Test
	void scopesParseFromEditableText() {
		BeLinkConfig config = new BeLinkConfig();
		config.setScopesFromText("XboxLive.signin,  offline_access   extra.scope");
		assertEquals(List.of("XboxLive.signin", "offline_access", "extra.scope"), config.getScopes());
		config.setScopesFromText("   ");
		assertEquals(BeLinkConfig.DEFAULT_SCOPES, config.getScopes());
	}

	@Test
	void savedClientIdOverridesDefaultAndEmptyFallsBack() {
		assertEquals("saved-id-123",
			BeLinkConfig.fromJson(new BeLinkConfig("saved-id-123", "consumers", List.of()).toJson()).getClientId());

		// A file from an older build has "" saved; it must fall back to the default.
		com.google.gson.JsonObject emptySaved = new com.google.gson.JsonObject();
		emptySaved.addProperty("clientId", "");
		assertEquals(BeLinkConfig.DEFAULT_CLIENT_ID, BeLinkConfig.fromJson(emptySaved).getClientId());
	}

	@Test
	void jsonRoundTrip() {
		BeLinkConfig config = new BeLinkConfig("abc-123", "mytenant.example.com", List.of("XboxLive.signin", "offline_access"));
		BeLinkConfig parsed = BeLinkConfig.fromJson(config.toJson());
		assertEquals(config, parsed);
	}
}
