package dev.belink.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonParser;
import dev.belink.BeLink;
import dev.belink.auth.model.CachedTokens;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.PosixFilePermissions;

/**
 * Persists {@link CachedTokens} to {@code config/belink-tokens.json}.
 *
 * <p>This file is a credential store (refresh token + Bedrock private key),
 * so it lives apart from the editable {@code belink.json} and is written
 * with owner-only permissions where the filesystem supports them. Its
 * contents are never logged.</p>
 */
public final class TokenStore {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private final Path file;

	public TokenStore() {
		this.file = FabricLoader.getInstance().getConfigDir().resolve("belink-tokens.json");
	}

	public TokenStore(Path file) {
		this.file = file;
	}

	public Path getFile() {
		return file;
	}

	/** Loads cached tokens, or an empty cache. Never throws, never logs contents. */
	public synchronized CachedTokens load() {
		try {
			if (!Files.exists(file)) {
				return new CachedTokens();
			}
			String text = Files.readString(file, StandardCharsets.UTF_8);
			if (text.isBlank()) {
				return new CachedTokens();
			}
			return CachedTokens.fromJson(JsonParser.parseString(text).getAsJsonObject());
		} catch (IOException | RuntimeException e) {
			BeLink.LOGGER.warn("Could not read the BeLink token cache ({}); starting signed out. "
				+ "Use Login in the BeLink menu to sign in again.", e.getClass().getSimpleName());
			return new CachedTokens();
		}
	}

	public synchronized void save(CachedTokens tokens) {
		try {
			if (file.getParent() != null) {
				Files.createDirectories(file.getParent());
			}
			Files.writeString(file, GSON.toJson(tokens.toJson()) + "\n", StandardCharsets.UTF_8);
			restrictPermissions();
		} catch (IOException e) {
			BeLink.LOGGER.warn("Could not save the BeLink token cache: {}", e.getMessage());
		}
	}

	/** Deletes the token cache file (logout). */
	public synchronized void clear() {
		try {
			Files.deleteIfExists(file);
		} catch (IOException e) {
			BeLink.LOGGER.warn("Could not delete the BeLink token cache: {}", e.getMessage());
		}
	}

	private void restrictPermissions() {
		try {
			Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
		} catch (UnsupportedOperationException | IOException ignored) {
			// Non-POSIX filesystems (e.g. Windows) have no equivalent here.
		}
	}
}
