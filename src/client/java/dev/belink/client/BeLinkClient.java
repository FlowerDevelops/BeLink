package dev.belink.client;

import dev.belink.BeLink;
import dev.belink.auth.AuthService;
import dev.belink.auth.BedrockAuthClient;
import dev.belink.auth.MicrosoftAuthClient;
import dev.belink.auth.XboxLiveAuthClient;
import dev.belink.auth.model.AccountProfile;
import dev.belink.auth.model.CachedTokens;
import dev.belink.config.AccountStore;
import dev.belink.config.BeLinkConfig;
import dev.belink.config.ConfigStore;
import dev.belink.client.world.CommandsBridge;
import dev.belink.client.world.DroppedItemBridge;
import dev.belink.client.world.EntityBridge;
import dev.belink.client.world.PlayerStateBridge;
import dev.belink.client.world.WorldBridge;
import dev.belink.gui.BeLinkScreen;
import dev.belink.gui.OreButton;
import dev.belink.net.BedrockConnectionManager;
import dev.belink.net.BedrockProtocolInfo;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
import net.minecraft.client.gui.components.AbstractWidget;
import net.minecraft.client.gui.screens.TitleScreen;
import net.minecraft.client.gui.screens.multiplayer.JoinMultiplayerScreen;
import net.minecraft.network.chat.Component;

import java.util.List;

/**
 * Client entry point: loads the Azure config and all saved accounts, then
 * wires up {@link AuthService}. Network work happens only in response to the
 * Login button (off the render thread, from the BeLink screen).
 */
public final class BeLinkClient implements ClientModInitializer {
	private static volatile BeLinkClient instance;

	private final ConfigStore configStore = new ConfigStore();
	private final AccountStore accountStore = new AccountStore();
	private BeLinkConfig config;
	private AuthService authService;
	private BedrockConnectionManager connectionManager;

	@Override
	public void onInitializeClient() {
		instance = this;
		this.config = configStore.load();
		this.accountStore.load();
		this.authService = new AuthService(accountStore,
			new MicrosoftAuthClient(), new XboxLiveAuthClient(), new BedrockAuthClient());
		this.connectionManager = new BedrockConnectionManager();
		WorldBridge worldBridge = new WorldBridge();
		worldBridge.register(connectionManager);
		new EntityBridge().register(connectionManager);
		new DroppedItemBridge().register(connectionManager);
		new CommandsBridge().register(connectionManager);
		connectionManager.addListener(new PlayerStateBridge(connectionManager, worldBridge::getRuntimeEntityId));
		BeLink.LOGGER.info("BeLink initialized ({} account(s) saved, CloudburstMC protocol available: {}, latest codec protocol {}).",
			accountStore.getAccounts().size(),
			BedrockProtocolInfo.isAvailable(), BedrockProtocolInfo.isAvailable() ? BedrockProtocolInfo.latestProtocolVersion() : -1);

		// A "BeLink" button on the title screen (as the next full-width row
		// of the vanilla menu column, under Options/Quit) and on the
		// multiplayer screen (bottom-left, clear of its footer buttons).
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			if (screen instanceof TitleScreen) {
				int centerX = scaledWidth / 2;
				// Lowest widget belonging to the centred menu column
				// (200px buttons start at centerX-100, split-row buttons
				// are 98px at centerX-100 / centerX+2).
				int columnBottom = -1;
				for (AbstractWidget widget : Screens.getWidgets(screen)) {
					if (widget.getWidth() >= 98
						&& widget.getX() >= centerX - 100 && widget.getX() <= centerX + 2
						&& widget.getY() > scaledHeight / 4) {
						columnBottom = Math.max(columnBottom, widget.getY());
					}
				}
				int y = columnBottom >= 0 ? columnBottom + 24 : scaledHeight / 4 + 48 + 4 * 24;
				OreButton button;
				if (y + 20 <= scaledHeight - 4) {
					button = new OreButton(centerX - 100, y, 200, 20,
						Component.literal("BeLink"), OreButton.Variant.PRIMARY,
						() -> client.setScreenAndShow(new BeLinkScreen(screen)));
				} else {
					// Very small GUI: fall back to the bottom-left corner.
					button = new OreButton(8, scaledHeight - 24, 80, 20,
						Component.literal("BeLink"), OreButton.Variant.PRIMARY,
						() -> client.setScreenAndShow(new BeLinkScreen(screen)));
				}
				Screens.getWidgets(screen).add(button);
			} else if (screen instanceof JoinMultiplayerScreen) {
				OreButton button = new OreButton(8, scaledHeight - 24, 80, 20,
					Component.literal("BeLink"), OreButton.Variant.PRIMARY,
					() -> client.setScreenAndShow(new BeLinkScreen(screen)));
				Screens.getWidgets(screen).add(button);
			}
		});
	}

	public static BeLinkClient get() {
		BeLinkClient current = instance;
		if (current == null) {
			throw new IllegalStateException("BeLinkClient has not been initialized yet");
		}
		return current;
	}

	public BeLinkConfig getConfig() {
		return config;
	}

	public ConfigStore getConfigStore() {
		return configStore;
	}

	public AccountStore getAccountStore() {
		return accountStore;
	}

	public List<AccountProfile> getAccounts() {
		return accountStore.getAccounts();
	}

	/** Tokens of the currently active account (account switcher). */
	public CachedTokens getTokens() {
		return authService.getCache();
	}

	public AuthService getAuthService() {
		return authService;
	}

	public BedrockConnectionManager getConnectionManager() {
		return connectionManager;
	}

	/** Switches the active account in the switcher and repoints the auth service at it. */
	public void switchAccount(String accountId) {
		AccountProfile profile = accountStore.switchTo(accountId);
		if (profile != null) {
			authService.setCache(profile.getTokens());
		}
	}
}
