package dev.belink.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.BeLink;
import dev.belink.auth.model.AccountProfile;
import dev.belink.auth.model.CachedTokens;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.List;

/**
 * Persists all signed-in accounts (the account switcher) to
 * {@code config/belink-tokens.json} — the same credential file earlier
 * builds used for a single account.
 *
 * <p>Format v2: {@code {version, activeAccountId, accounts: [{id, label, tokens}]}}.
 * A v1 file (a bare {@link CachedTokens} object) is migrated transparently on
 * load into a single account. The file is written owner-only where the
 * filesystem supports it, and its contents are never logged.</p>
 */
public final class AccountStore {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
	private static final int FORMAT_VERSION = 2;

	private final Path file;
	private final List<AccountProfile> accounts = new ArrayList<>();
	private String activeAccountId;

	public AccountStore() {
		this.file = FabricLoader.getInstance().getConfigDir().resolve("belink-tokens.json");
	}

	public AccountStore(Path file) {
		this.file = file;
	}

	public Path getFile() {
		return file;
	}

	/** Loads all accounts (migrating a v1 single-account file if present). Never throws. */
	public synchronized void load() {
		accounts.clear();
		activeAccountId = null;
		try {
			if (!Files.exists(file)) {
				return;
			}
			String text = Files.readString(file, StandardCharsets.UTF_8);
			if (text.isBlank()) {
				return;
			}
			JsonObject json = JsonParser.parseString(text).getAsJsonObject();
			if (json.has("accounts") && json.get("accounts").isJsonArray()) {
				for (var element : json.getAsJsonArray("accounts")) {
					if (element.isJsonObject()) {
						accounts.add(AccountProfile.fromJson(element.getAsJsonObject()));
					}
				}
				if (json.has("activeAccountId") && json.get("activeAccountId").isJsonPrimitive()) {
					activeAccountId = json.get("activeAccountId").getAsString();
				}
			} else {
				// v1: the whole file is one CachedTokens object.
				CachedTokens tokens = CachedTokens.fromJson(json);
				if (tokens.isSignedIn() || !tokens.displayName().isBlank()) {
					AccountProfile profile = AccountProfile.createNew(tokens);
					profile.refreshLabelFromTokens();
					accounts.add(profile);
					activeAccountId = profile.getId();
				}
			}
			if (activeAccountId == null || findById(activeAccountId) == null) {
				activeAccountId = accounts.isEmpty() ? null : accounts.get(0).getId();
			}
		} catch (IOException | RuntimeException e) {
			accounts.clear();
			activeAccountId = null;
			BeLink.LOGGER.warn("Could not read the BeLink account store ({}); starting signed out. "
				+ "Use Login in the BeLink menu to sign in again.", e.getClass().getSimpleName());
		}
	}

	public synchronized List<AccountProfile> getAccounts() {
		return List.copyOf(accounts);
	}

	public synchronized AccountProfile getActiveAccount() {
		return activeAccountId == null ? null : findById(activeAccountId);
	}

	public synchronized boolean hasAccounts() {
		return !accounts.isEmpty();
	}

	/** Tokens of the active account, or {@code null} when there is none. */
	public synchronized CachedTokens activeTokens() {
		AccountProfile active = getActiveAccount();
		return active == null ? null : active.getTokens();
	}

	/**
	 * Tokens to operate on: the active account's, or a fresh detached cache
	 * when no account exists yet (it becomes an account on first save).
	 */
	public synchronized CachedTokens activeOrNewTokens() {
		CachedTokens active = activeTokens();
		return active != null ? active : new CachedTokens();
	}

	public synchronized boolean isRegistered(CachedTokens tokens) {
		for (AccountProfile profile : accounts) {
			if (profile.getTokens() == tokens) {
				return true;
			}
		}
		return false;
	}

	/**
	 * Persists {@code tokens} as an account: registers it on first save,
	 * refreshes its gamertag label, de-duplicates against an existing
	 * account for the same player (same XUID/gamertag), makes it active,
	 * and writes the file.
	 */
	public synchronized void saveTokens(CachedTokens tokens) {
		AccountProfile profile = findByTokens(tokens);
		if (profile == null) {
			profile = AccountProfile.createNew(tokens);
			accounts.add(profile);
		}
		profile.refreshLabelFromTokens();
		dedupe(profile);
		// dedupe() may have folded this profile into an existing one (and
		// already made that one active); only activate if it still exists.
		if (accounts.contains(profile)) {
			activeAccountId = profile.getId();
		}
		save();
	}

	public synchronized AccountProfile switchTo(String accountId) {
		AccountProfile profile = findById(accountId);
		if (profile != null) {
			activeAccountId = profile.getId();
			save();
		}
		return profile;
	}

	/** Removes the account owning {@code tokens}; returns its label ("" if none). */
	public synchronized String removeAccountFor(CachedTokens tokens) {
		AccountProfile profile = findByTokens(tokens);
		if (profile == null) {
			return "";
		}
		String label = profile.displayLabel();
		accounts.remove(profile);
		if (profile.getId().equals(activeAccountId)) {
			activeAccountId = accounts.isEmpty() ? null : accounts.get(0).getId();
		}
		save();
		return label;
	}

	public synchronized void save() {
		try {
			if (file.getParent() != null) {
				Files.createDirectories(file.getParent());
			}
			JsonObject json = new JsonObject();
			json.addProperty("version", FORMAT_VERSION);
			json.addProperty("activeAccountId", activeAccountId == null ? "" : activeAccountId);
			JsonArray array = new JsonArray();
			for (AccountProfile profile : accounts) {
				array.add(profile.toJson());
			}
			json.add("accounts", array);
			Files.writeString(file, GSON.toJson(json) + "\n", StandardCharsets.UTF_8);
			restrictPermissions();
		} catch (IOException e) {
			BeLink.LOGGER.warn("Could not save the BeLink account store: {}", e.getMessage());
		}
	}

	/** Deletes the whole credential file (all accounts signed out). */
	public synchronized void clearAll() {
		accounts.clear();
		activeAccountId = null;
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			BeLink.LOGGER.warn("Could not delete the BeLink account store: {}", e.getMessage());
		}
	}

	/**
	 * If another profile represents the same player (same XUID, or same
	 * gamertag label), fold {@code profile}'s tokens into it and drop the
	 * duplicate wrapper profile.
	 */
	private void dedupe(AccountProfile profile) {
		String xuid = profile.getTokens().getBedrockChain() != null
			? profile.getTokens().getBedrockChain().xuid() : "";
		String label = profile.displayLabel();
		for (AccountProfile other : List.copyOf(accounts)) {
			if (other == profile) {
				continue;
			}
			String otherXuid = other.getTokens().getBedrockChain() != null
				? other.getTokens().getBedrockChain().xuid() : "";
			boolean samePlayer = (!xuid.isBlank() && xuid.equals(otherXuid))
				|| (!label.isBlank() && !"Microsoft account".equals(label)
					&& label.equalsIgnoreCase(other.displayLabel()));
			if (samePlayer) {
				other.setTokens(profile.getTokens());
				other.refreshLabelFromTokens();
				accounts.remove(profile);
				activeAccountId = other.getId();
				return;
			}
		}
	}

	private AccountProfile findById(String id) {
		if (id == null) {
			return null;
		}
		for (AccountProfile profile : accounts) {
			if (id.equals(profile.getId())) {
				return profile;
			}
		}
		return null;
	}

	private AccountProfile findByTokens(CachedTokens tokens) {
		for (AccountProfile profile : accounts) {
			if (profile.getTokens() == tokens) {
				return profile;
			}
		}
		return null;
	}

	private void restrictPermissions() {
		try {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException | IOException ignored) {
			// Non-POSIX filesystems (e.g. Windows) have no equivalent here.
		}
	}
}
