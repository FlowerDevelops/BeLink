package dev.belink.config;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.BeLink;
import net.fabricmc.loader.api.FabricLoader;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

/**
 * Reads and writes {@code config/belink.json}.
 *
 * <p>Writes happen immediately when the user edits a field in the BeLink
 * screen, so the file on disk always matches what is shown in the UI.
 * This file contains no secrets (public-client credentials only); tokens
 * live in a separate file handled by {@link AccountStore}.</p>
 */
public final class ConfigStore {
	private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

	private final Path file;

	public ConfigStore() {
		this.file = FabricLoader.getInstance().getConfigDir().resolve("belink.json");
	}

	public ConfigStore(Path file) {
		this.file = file;
	}

	public Path getFile() {
		return file;
	}

	/** Loads the config, creating a defaults file on first run. Never throws. */
	public synchronized BeLinkConfig load() {
		try {
			if (!Files.exists(file)) {
				BeLinkConfig defaults = new BeLinkConfig();
				save(defaults);
				return defaults;
			}
			String text = Files.readString(file, StandardCharsets.UTF_8);
			if (text.isBlank()) {
				return new BeLinkConfig();
			}
			JsonObject json = JsonParser.parseString(text).getAsJsonObject();
			return BeLinkConfig.fromJson(json);
		} catch (IOException | RuntimeException e) {
			// A malformed hand-edited file should not crash the game.
			BeLink.LOGGER.warn("Could not read {} ({}); using defaults. Fix or delete the file to clear this.",
				file.getFileName(), e.getClass().getSimpleName());
			return new BeLinkConfig();
		}
	}

	public synchronized void save(BeLinkConfig config) {
		try {
			if (file.getParent() != null) {
				Files.createDirectories(file.getParent());
			}
			Files.writeString(file, GSON.toJson(config.toJson()) + "\n", StandardCharsets.UTF_8);
		} catch (IOException e) {
			BeLink.LOGGER.warn("Could not save {}: {}", file.getFileName(), e.getMessage());
		}
	}
}
