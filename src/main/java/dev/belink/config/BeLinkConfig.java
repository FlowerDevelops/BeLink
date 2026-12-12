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
 * (no client secret) with "Allow public client flows" enabled in Azure.
 * The client id is not a secret, but it is still only ever logged at debug
 * level by the config store when the file is (re)written.</p>
 */
public final class BeLinkConfig {
	public static final String DEFAULT_TENANT = "consumers";
	public static final List<String> DEFAULT_SCOPES = List.of("XboxLive.signin", "offline_access");

	private String clientId = "";
	private String tenant = DEFAULT_TENANT;
	private List<String> scopes = new ArrayList<>(DEFAULT_SCOPES);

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
		return json;
	}

	public static BeLinkConfig fromJson(JsonObject json) {
		BeLinkConfig config = new BeLinkConfig();
		if (json == null) {
			return config;
		}
		if (json.has("clientId") && json.get("clientId").isJsonPrimitive()) {
			config.clientId = json.get("clientId").getAsString().trim();
		}
		if (json.has("tenant") && json.get("tenant").isJsonPrimitive()) {
			config.setTenant(json.get("tenant").getAsString());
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
			&& Objects.equals(scopes, other.scopes);
	}

	@Override
	public int hashCode() {
		return Objects.hash(clientId, tenant, scopes);
	}

	@Override
	public String toString() {
		// The client id of a public client is an identifier, not a secret.
		return "BeLinkConfig[clientId=" + (hasClientId() ? clientId : "<unset>")
			+ ", tenant=" + tenant + ", scopes=" + scopes + "]";
	}
}
