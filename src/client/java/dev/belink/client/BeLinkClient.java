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
import dev.belink.gui.BeLinkScreen;
import dev.belink.gui.OreButton;
import dev.belink.net.BedrockProtocolInfo;
import net.fabricmc.api.ClientModInitializer;
import net.fabricmc.fabric.api.client.screen.v1.ScreenEvents;
import net.fabricmc.fabric.api.client.screen.v1.Screens;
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

	@Override
	public void onInitializeClient() {
		instance = this;
		this.config = configStore.load();
		this.accountStore.load();
		this.authService = new AuthService(accountStore,
			new MicrosoftAuthClient(), new XboxLiveAuthClient(), new BedrockAuthClient());
		BeLink.LOGGER.info("BeLink initialized ({} account(s) saved, CloudburstMC protocol available: {}, latest codec protocol {}).",
			accountStore.getAccounts().size(),
			BedrockProtocolInfo.isAvailable(), BedrockProtocolInfo.isAvailable() ? BedrockProtocolInfo.latestProtocolVersion() : -1);

		// A "BeLink" button on the title screen and on the multiplayer screen,
		// bottom-left, clear of the vanilla buttons.
		ScreenEvents.AFTER_INIT.register((client, screen, scaledWidth, scaledHeight) -> {
			if (screen instanceof TitleScreen || screen instanceof JoinMultiplayerScreen) {
				OreButton button = new OreButton(8, scaledHeight - 24, 92, 20,
					Component.literal("BeLink"), OreButton.Variant.PRIMARY, BeLinkScreen.LOGO_ID,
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

	/** Switches the active account in the switcher and repoints the auth service at it. */
	public void switchAccount(String accountId) {
		AccountProfile profile = accountStore.switchTo(accountId);
		if (profile != null) {
			authService.setCache(profile.getTokens());
		}
	}
}
