package dev.belink.auth.model;

import com.google.gson.JsonObject;

import java.util.Objects;
import java.util.UUID;

/**
 * One signed-in Microsoft/Xbox account in the account switcher: a stable id,
 * a display label (the gamertag, once known), and that account's full token
 * cache (see {@link CachedTokens}).
 *
 * <p>Profiles are persisted by {@code dev.belink.config.AccountStore} in
 * {@code config/belink-tokens.json} (v2 format). The label is safe to show
 * in the UI; the tokens inside are credentials and are never logged.</p>
 */
public final class AccountProfile {
	private final String id;
	private String label;
	private CachedTokens tokens;

	public AccountProfile(String id, String label, CachedTokens tokens) {
		this.id = id == null || id.isBlank() ? UUID.randomUUID().toString() : id;
		this.label = label == null ? "" : label;
		this.tokens = tokens == null ? new CachedTokens() : tokens;
	}

	public static AccountProfile createNew(CachedTokens tokens) {
		return new AccountProfile(UUID.randomUUID().toString(), "", tokens);
	}

	public String getId() {
		return id;
	}

	public CachedTokens getTokens() {
		return tokens;
	}

	public void setTokens(CachedTokens tokens) {
		this.tokens = Objects.requireNonNull(tokens);
	}

	/** Best label for the switcher UI: cached gamertag, else live token data. */
	public String displayLabel() {
		if (label != null && !label.isBlank()) {
			return label;
		}
		String fromTokens = tokens.displayName();
		return fromTokens.isBlank() ? "Microsoft account" : fromTokens;
	}

	/** Refreshes the stored label from the tokens, once a gamertag is known. */
	public void refreshLabelFromTokens() {
		String name = tokens.displayName();
		if (!name.isBlank()) {
			this.label = name;
		}
	}

	public boolean isSignedIn() {
		return tokens.isSignedIn();
	}

	public JsonObject toJson() {
		JsonObject json = new JsonObject();
		json.addProperty("id", id);
		json.addProperty("label", label == null ? "" : label);
		json.add("tokens", tokens.toJson());
		return json;
	}

	public static AccountProfile fromJson(JsonObject json) {
		String id = json != null && json.has("id") && json.get("id").isJsonPrimitive()
			? json.get("id").getAsString() : "";
		String label = json != null && json.has("label") && json.get("label").isJsonPrimitive()
			? json.get("label").getAsString() : "";
		CachedTokens tokens = json != null && json.has("tokens") && json.get("tokens").isJsonObject()
			? CachedTokens.fromJson(json.getAsJsonObject("tokens")) : new CachedTokens();
		return new AccountProfile(id, label, tokens);
	}

	@Override
	public String toString() {
		// Label only - tokens are credentials.
		return "AccountProfile[id=" + id + ", label=" + displayLabel() + "]";
	}
}
