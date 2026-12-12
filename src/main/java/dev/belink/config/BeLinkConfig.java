package dev.belink.config;

import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Azure app credentials for the Microsoft OAuth2 device-code flow.
 *
 * <p>Stored in {@code config/belink.json}. The app is a <em>public client</em>
 * (no client secret) with "Allow public client flows" enabled in Azure.</p>
 *
 * <p>{@link #DEFAULT_CLIENT_ID} lets a build ship with the maintainer's own
 * Entra app registration pre-filled, so end users don't each have to create
 * an Azure app. A client ID for a public client is a public identifier, not
 * a credential - it is safe to commit (this is how desktop apps ship it).
 * It must be <em>your own</em> app registration: never ship Microsoft's or
 * Minecraft's official client IDs. A value in {@code belink.json} (edited in
 * the menu) always overrides this default.</p>
 */
public final class BeLinkConfig {
	/**
	 * The client ID shipped with this build: paste your Entra app's
	 * "Application (client) ID" here (Overview page of the app registration),
	 * e.g. {@code "11111111-2222-3333-4444-555555555555"}.
	 * Leave empty to require each user to supply their own in the menu/config.
	 */
	public static final String DEFAULT_CLIENT_ID = "9937b498-175c-4bd7-8997-c492dcfb7948";

	public static final String DEFAULT_TENANT = "consumers";
	public static final List<String> DEFAULT_SCOPES = List.of("XboxLive.signin", "offline_access");

	public static final String DEFAULT_SERVER_ADDRESS = "localhost:19132";

	private String clientId = DEFAULT_CLIENT_ID;
	private String tenant = DEFAULT_TENANT;
	private List<String> scopes = new ArrayList<>(DEFAULT_SCOPES);
	private String serverAddress = DEFAULT_SERVER_ADDRESS;

	public BeLinkConfig() {
	}

	public BeLinkConfig(String clientId, String tenant, List<String> scopes) {
		this.clientId = clientId == null ? "" : clientId.trim();
		this.tenant = tenant == null || tenant.isBlank() ? DEFAULT_TENANT : tenant.trim();
		setScopes(scopes);
	}

	public String getClientId() {
		return clientId;
	}

	public void setClientId(String clientId) {
		this.clientId = clientId == null ? "" : clientId.trim();
	}

	public String getTenant() {
		return tenant;
	}

	public void setTenant(String tenant) {
		this.tenant = tenant == null || tenant.isBlank() ? DEFAULT_TENANT : tenant.trim();
	}

	public List<String> getScopes() {
		return List.copyOf(scopes);
	}

	public void setScopes(List<String> scopes) {
		this.scopes = scopes == null || scopes.isEmpty()
			? new ArrayList<>(DEFAULT_SCOPES)
			: new ArrayList<>(scopes);
	}

	/** Parses scopes from an editable text field (space/comma separated). */
	public void setScopesFromText(String text) {
		if (text == null || text.isBlank()) {
			this.scopes = new ArrayList<>(DEFAULT_SCOPES);
			return;
		}
		List<String> parsed = new ArrayList<>();
		for (String part : text.split("[\\s,]+")) {
			if (!part.isBlank()) {
				parsed.add(part.trim());
			}
		}
		this.scopes = parsed.isEmpty() ? new ArrayList<>(DEFAULT_SCOPES) : parsed;
	}

	public String getServerAddress() {
		return serverAddress;
	}

	public void setServerAddress(String serverAddress) {
		this.serverAddress = serverAddress == null || serverAddress.isBlank()
			? DEFAULT_SERVER_ADDRESS : serverAddress.trim();
	}

	/** The {@code scope} form parameter for the device-code / token endpoints. */
	public String scopeString() {
		return String.join(" ", scopes);
	}

	public boolean hasClientId() {
		return clientId != null && !clientId.isBlank();
	}

	/**
	 * Returns a friendly, user-facing error if this config cannot be used to
	 * sign in, or {@code null} if it can. Never throws.
	 */
	public String validationError() {
		if (!hasClientId()) {
			return "No Azure client ID configured. Create an app registration in Azure "
				+ "(public client, \"Allow public client flows\" enabled), paste its "
				+"Application (client) ID above, then try Login again.";
		}
		if (tenant.contains("/") || tenant.contains("?") || tenant.contains("#") || tenant.chars().anyMatch(Character::isWhitespace)) {
			return "The Azure tenant looks invalid. Use \"consumers\" for personal "
				+ "Microsoft accounts, or your tenant id / domain, with no spaces or slashes.";
		}
		return null;
	}

	public JsonObject toJson() {
		JsonObject json = new JsonObject();
		json.addProperty("clientId", clientId);
		json.addProperty("tenant", tenant);
		JsonArray scopesArray = new JsonArray();
		for (String scope : scopes) {
			scopesArray.add(scope);
		}
		json.add("scopes", scopesArray);
		json.addProperty("serverAddress", serverAddress);
		return json;
	}

	public static BeLinkConfig fromJson(JsonObject json) {
		BeLinkConfig config = new BeLinkConfig();
		if (json == null) {
			return config;
		}
		if (json.has("clientId") && json.get("clientId").isJsonPrimitive()) {
			String saved = json.get("clientId").getAsString().trim();
			// A saved (non-empty) value wins; an empty/missing one falls back
			// to the client ID shipped with this build. This also upgrades
			// config files created by older builds, which have "" saved.
			config.clientId = saved.isEmpty() ? DEFAULT_CLIENT_ID : saved;
		}
		if (json.has("tenant") && json.get("tenant").isJsonPrimitive()) {
			config.setTenant(json.get("tenant").getAsString());
		}
		if (json.has("serverAddress") && json.get("serverAddress").isJsonPrimitive()) {
			config.setServerAddress(json.get("serverAddress").getAsString());
		}
		if (json.has("scopes")) {
			JsonElement scopesElement = json.get("scopes");
			if (scopesElement.isJsonArray()) {
				List<String> parsed = new ArrayList<>();
				for (JsonElement element : scopesElement.getAsJsonArray()) {
					if (element.isJsonPrimitive() && !element.getAsString().isBlank()) {
						parsed.add(element.getAsString().trim());
					}
				}
				if (!parsed.isEmpty()) {
					config.scopes = parsed;
				}
			} else if (scopesElement.isJsonPrimitive()) {
				// Tolerate a single space/comma separated string in hand-edited files.
				config.setScopesFromText(scopesElement.getAsString());
			}
		}
		return config;
	}

	@Override
	public boolean equals(Object o) {
		if (this == o) {
			return true;
		}
		if (!(o instanceof BeLinkConfig other)) {
			return false;
		}
		return Objects.equals(clientId, other.clientId)
			&& Objects.equals(tenant, other.tenant)
			&& Objects.equals(scopes, other.scopes)
			&& Objects.equals(serverAddress, other.serverAddress);
	}

	@Override
	public int hashCode() {
		return Objects.hash(clientId, tenant, scopes, serverAddress);
	}

	@Override
	public String toString() {
		// The client id of a public client is an identifier, not a secret.
		return "BeLinkConfig[clientId=" + (hasClientId() ? clientId : "<unset>")
			+ ", tenant=" + tenant + ", scopes=" + scopes + "]";
	}
}
