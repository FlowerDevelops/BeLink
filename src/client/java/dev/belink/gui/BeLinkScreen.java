package dev.belink.gui;

import dev.belink.BeLink;
import dev.belink.auth.AuthException;
import dev.belink.auth.LoginProgress;
import dev.belink.auth.model.AccountProfile;
import dev.belink.auth.model.DeviceCode;
import dev.belink.client.BeLinkClient;
import dev.belink.config.BeLinkConfig;
import dev.belink.net.BedrockConnectionManager;
import dev.belink.net.ServerAddress;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

/**
 * The BeLink menu, styled after Bedrock's Ore UI (see the Minecraft Wiki
 * <i>Ore UI / Development Gallery</i> sign-in and profile screens): a dark
 * rounded panel with a lighter header strip, one green
 * primary action (Login), quiet secondary actions, an account switcher
 * (shown when signed in), and the Azure credential fields tucked behind an
 * <em>Advanced settings</em> toggle.
 *
 * <p>All network work runs on a single background thread; progress callbacks
 * are marshalled back to the render thread with {@code Minecraft.execute}.
 * Closing the screen cancels an in-flight login.</p>
 */
public final class BeLinkScreen extends Screen {
	private static final int WHITE = 0xFFFFFF;
	private static final int TEXT = 0xFFF4F6F9;
	private static final int MUTED = 0xFFB1B2B5;
	private static final int YELLOW = 0xFFFFD953;
	private static final int RED = 0xFFE5534B;
	private static final int GREEN_DOT = 0xFF6CC349;
	private static final int GREY_DOT = 0xFF8C8D90;
	// Sampled from the gallery sign-in panel: body #313233, header strip #48494A.
	private static final int PANEL_BG = 0xFF313233;
	private static final int HEADER_BG = 0xFF48494A;
	private static final int HEADER_RULE = 0xFF1E1E1F;
	private static final int HEADER_HEIGHT = 40;

	private static final ExecutorService LOGIN_EXECUTOR = Executors.newSingleThreadExecutor(new ThreadFactory() {
		@Override
		public Thread newThread(Runnable runnable) {
			Thread thread = new Thread(runnable, "belink-auth");
			thread.setDaemon(true);
			return thread;
		}
	});

	private final Screen parent;
	private final BeLinkConfig config;

	private EditBox clientIdField;
	private EditBox tenantField;
	private EditBox scopesField;
	private EditBox serverField;
	private OreButton joinButton;
	private OreButton loginButton;
	private OreButton logoutButton;
	private OreButton copyButton;
	private OreButton switchButton;
	private OreButton addAccountButton;
	private OreButton advancedToggleButton;
	private OreButton doneButton;
	private final List<OreButton> accountRows = new ArrayList<>();
	private final List<AccountProfile> accountRowProfiles = new ArrayList<>();

	// UI state, only touched on the render thread except where noted.
	private volatile boolean busy;
	private volatile boolean cancelled;
	private volatile DeviceCode deviceCode;
	private String statusText;
	private boolean statusIsError;
	private boolean showAdvanced;
	private boolean showAccounts;
	private boolean pendingJoin;
	private Future<?> loginFuture;
	private BedrockConnectionManager.State lastConnState;
	private String lastConnStatus = "";

	// Layout, recomputed by relayout() (render thread only).
	private int panelX;
	private int panelY;
	private int panelWidth;
	private int panelBottom;
	private int innerX;
	private int innerWidth;
	private int headerY;
	private int statusY;
	private int deviceY = -1;
	private int fieldsTop = -1;
	private int footerY;
	private int serverLabelY;
	private int connDetailY = -1;
	private boolean connDetailIsError;

	public BeLinkScreen(Screen parent) {
		super(Component.literal("BeLink"));
		this.parent = parent;
		this.config = BeLinkClient.get().getConfig();
		this.showAdvanced = !config.hasClientId();
		this.statusText = initialStatus();
	}

	private String initialStatus() {
		String gamertag = BeLinkClient.get().getAuthService().displayName();
		if (!gamertag.isBlank()) {
			return "Signed in as " + gamertag;
		}
		if (BeLinkClient.get().getAuthService().isSignedIn()) {
			return "Signed in";
		}
		return "Not signed in — click Login to connect your Microsoft account.";
	}

	@Override
	protected void init() {
		super.init();

		loginButton = new OreButton(0, 0, 10, 24, Component.literal("Login"),
			OreButton.Variant.PRIMARY, this::onLoginPressed);
		logoutButton = new OreButton(0, 0, 10, 24, Component.literal("Logout"),
			OreButton.Variant.SECONDARY, this::onLogoutPressed);
		copyButton = new OreButton(0, 0, 140, 22, Component.literal("Copy code"),
			OreButton.Variant.NEUTRAL, this::onCopyPressed);
		switchButton = new OreButton(0, 0, 190, 22, Component.literal("Switch account"),
			OreButton.Variant.NEUTRAL, () -> {
				showAccounts = !showAccounts;
				if (showAccounts) {
					syncAccountRows();
				}
				relayout();
			});
		addAccountButton = new OreButton(0, 0, 10, 22, Component.literal("+ Add account"),
			OreButton.Variant.SECONDARY, this::onAddAccountPressed);
		advancedToggleButton = new OreButton(0, 0, 190, 22, Component.literal("Advanced settings"),
			OreButton.Variant.NEUTRAL, () -> {
				showAdvanced = !showAdvanced;
				relayout();
			});
		doneButton = new OreButton(0, 0, 190, 22, Component.literal("Done"),
			OreButton.Variant.NEUTRAL, this::onClose);
		addRenderableWidget(loginButton);
		addRenderableWidget(logoutButton);
		addRenderableWidget(copyButton);
		addRenderableWidget(switchButton);
		addRenderableWidget(addAccountButton);
		addRenderableWidget(advancedToggleButton);
		addRenderableWidget(doneButton);

		joinButton = new OreButton(0, 0, 10, 24, Component.literal("Join server"),
			OreButton.Variant.PRIMARY, this::onJoinPressed);
		addRenderableWidget(joinButton);

		serverField = credentialField("Bedrock server address", config.getServerAddress(),
			value -> {
				config.setServerAddress(value);
				BeLinkClient.get().getConfigStore().save(config);
			});

		clientIdField = credentialField("Azure Application (client) ID", config.getClientId(),
			value -> {
				config.setClientId(value);
				BeLinkClient.get().getConfigStore().save(config);
			});
		tenantField = credentialField("Tenant", config.getTenant(),
			value -> {
				config.setTenant(value);
				BeLinkClient.get().getConfigStore().save(config);
			});
		scopesField = credentialField("Scopes", config.scopeString(),
			value -> {
				config.setScopesFromText(value);
				BeLinkClient.get().getConfigStore().save(config);
			});

		syncAccountRows();
		relayout();
	}

	private EditBox credentialField(String label, String initialValue,
		java.util.function.Consumer<String> onChange) {
		EditBox field = new EditBox(font, 0, 0, 100, 20, Component.literal(label));
		field.setMaxLength(256);
		field.setValue(initialValue == null ? "" : initialValue);
		field.setResponder(onChange);
		addRenderableWidget(field);
		return field;
	}

	/**
	 * Rebuilds the account-switcher rows from the account store: one
	 * full-width button per saved account (green = current), like the
	 * list rows on Ore UI profile screens.
	 */
	private void syncAccountRows() {
		for (OreButton row : accountRows) {
			removeWidget(row);
		}
		accountRows.clear();
		accountRowProfiles.clear();
		AccountProfile active = BeLinkClient.get().getAccountStore().getActiveAccount();
		for (AccountProfile profile : BeLinkClient.get().getAccounts()) {
			boolean current = profile == active;
			String label = profile.displayLabel() + (current ? "  (current)" : "");
			OreButton row = new OreButton(0, 0, 10, 22, Component.literal(label),
				current ? OreButton.Variant.PRIMARY : OreButton.Variant.NEUTRAL,
				() -> onAccountRowPressed(profile.getId()));
			addRenderableWidget(row);
			accountRows.add(row);
			accountRowProfiles.add(profile);
		}
	}

	private void onAccountRowPressed(String accountId) {
		if (busy) {
			return;
		}
		AccountProfile active = BeLinkClient.get().getAccountStore().getActiveAccount();
		showAccounts = false;
		if (active != null && !accountId.equals(active.getId())) {
			BeLinkClient.get().switchAccount(accountId);
			syncAccountRows();
			String name = BeLinkClient.get().getAuthService().displayName();
			setStatus(name.isBlank() ? "Signed in" : "Signed in as " + name + ".", false);
		} else {
			relayout();
		}
	}

	private void onAddAccountPressed() {
		if (busy) {
			return;
		}
		showAccounts = false;
		// Login into a fresh profile; on success it joins the switcher
		// (de-duplicated in the store if it's the same player).
		BeLinkClient.get().getAuthService().beginNewAccount();
		syncAccountRows();
		onLoginPressed();
	}

	/**
	 * Recomputes every widget position from the current state (screen size,
	 * device-code block, account switcher, advanced fields). Render-thread only.
	 */
	private void relayout() {
		panelWidth = Math.min(360, Math.max(170, width - 32));
		panelX = (width - panelWidth) / 2;
		panelY = 16;
		innerX = panelX + 16;
		innerWidth = panelWidth - 32;
		int centerX = width / 2;

		headerY = panelY + 15;
		int cursor = panelY + HEADER_HEIGHT + 10;

		statusY = cursor;
		int statusLines = Math.min(3, Math.max(1,
			font.split(Component.literal(statusText == null ? "" : statusText), innerWidth).size()));
		cursor += statusLines * 10 + 4;

		// Server section: address + Join (the main action once signed in).
		serverLabelY = cursor;
		cursor += 10;
		serverField.setX(innerX);
		serverField.setY(cursor);
		serverField.setWidth(innerWidth);
		cursor += 20 + 6;
		joinButton.setX(innerX);
		joinButton.setY(cursor);
		joinButton.setWidth(innerWidth);
		joinButton.setHeight(24);
		cursor += 24 + 6;

		BedrockConnectionManager manager = BeLinkClient.get().getConnectionManager();
		String connStatus = manager.getStatusText();
		if (!connStatus.isBlank()) {
			connDetailY = cursor;
			connDetailIsError = manager.getState() == BedrockConnectionManager.State.DISCONNECTED;
			int connLines = Math.min(2, Math.max(1, font.split(Component.literal(connStatus), innerWidth).size()));
			cursor += connLines * 10 + 4;
		} else {
			connDetailY = -1;
			connDetailIsError = false;
		}

		int buttonsY = cursor;
		int halfWidth = (innerWidth - 8) / 2;
		loginButton.setX(innerX);
		loginButton.setY(buttonsY);
		loginButton.setWidth(halfWidth);
		loginButton.setHeight(24);
		logoutButton.setX(innerX + halfWidth + 8);
		logoutButton.setY(buttonsY);
		logoutButton.setWidth(halfWidth);
		logoutButton.setHeight(24);
		cursor += 24 + 10;

		// Device-code block: only takes space while a login is in flight.
		if (deviceCode != null || busy) {
			deviceY = cursor;
			int uriLines = 1;
			if (deviceCode != null) {
				uriLines = Math.min(2, font.split(
					Component.literal("Open " + deviceCode.displayUri()), innerWidth).size());
			}
			int copyY = deviceY + uriLines * 10 + 16;
			copyButton.setX(centerX - 70);
			copyButton.setY(copyY);
			copyButton.setWidth(140);
			copyButton.setHeight(22);
			cursor = copyY + 22 + 8;
		} else {
			deviceY = -1;
		}

		// Toggle row: [Switch account | Advanced settings] when signed in,
		// otherwise just Advanced settings centred.
		boolean signedIn = BeLinkClient.get().getAuthService().isSignedIn();
		switchButton.setVisible(signedIn);
		switchButton.setMessage(Component.literal(showAccounts ? "Hide accounts" : "Switch account"));
		if (signedIn) {
			switchButton.setX(innerX);
			switchButton.setY(cursor);
			switchButton.setWidth(halfWidth);
			switchButton.setHeight(22);
			advancedToggleButton.setX(innerX + halfWidth + 8);
			advancedToggleButton.setWidth(halfWidth);
		} else {
			advancedToggleButton.setX(centerX - 95);
			advancedToggleButton.setWidth(190);
		}
		advancedToggleButton.setY(cursor);
		advancedToggleButton.setHeight(22);
		advancedToggleButton.setMessage(Component.literal(showAdvanced ? "Hide advanced" : "Advanced settings"));
		cursor += 22 + 8;

		// Account switcher rows + add-account row.
		boolean showSwitcher = showAccounts && signedIn;
		for (OreButton row : accountRows) {
			row.setVisible(showSwitcher);
			row.setX(innerX);
			row.setY(cursor);
			row.setWidth(innerWidth);
			row.setHeight(22);
			if (showSwitcher) {
				cursor += 22 + 4;
			}
		}
		addAccountButton.setVisible(showSwitcher);
		addAccountButton.setX(innerX);
		addAccountButton.setY(cursor);
		addAccountButton.setWidth(innerWidth);
		addAccountButton.setHeight(22);
		if (showSwitcher) {
			cursor += 22 + 8;
		}

		if (showAdvanced) {
			fieldsTop = cursor;
			int blockHeight = 32;
			clientIdField.setX(innerX);
			clientIdField.setY(fieldsTop + 11);
			clientIdField.setWidth(innerWidth);
			tenantField.setX(innerX);
			tenantField.setY(fieldsTop + blockHeight + 11);
			tenantField.setWidth(innerWidth);
			scopesField.setX(innerX);
			scopesField.setY(fieldsTop + blockHeight * 2 + 11);
			scopesField.setWidth(innerWidth);
			cursor = fieldsTop + blockHeight * 3 + 4;
		} else {
			fieldsTop = -1;
		}
		clientIdField.setVisible(showAdvanced);
		tenantField.setVisible(showAdvanced);
		scopesField.setVisible(showAdvanced);

		doneButton.setX(centerX - 95);
		doneButton.setY(cursor);
		doneButton.setWidth(190);
		doneButton.setHeight(22);
		cursor += 22 + 8;

		if (showAdvanced) {
			footerY = cursor;
			int footerLines = Math.min(2, font.split(Component.literal(footerText()), innerWidth).size());
			cursor += Math.max(1, footerLines) * 10 + 2;
		} else {
			footerY = -1;
		}

		panelBottom = cursor + 8;
		updateWidgetStates();
	}

	private String footerText() {
		return showAdvanced
			? "A client ID is not a secret (public client). Tokens live in config/belink-tokens.json — never share that file."
			: "Sign-in uses your Microsoft account. Your tokens stay on this device.";
	}

	// --- Join / login / logout --------------------------------------------------

	private void onJoinPressed() {
		BedrockConnectionManager manager = BeLinkClient.get().getConnectionManager();
		if (manager.isActive()) {
			manager.disconnect("disconnect.disconnected");
			relayout();
			return;
		}
		if (busy) {
			return;
		}
		ServerAddress address;
		try {
			address = ServerAddress.parse(serverField.getValue());
		} catch (IllegalArgumentException e) {
			setStatus(e.getMessage(), true);
			return;
		}
		if (!BeLinkClient.get().getAuthService().isSignedIn()) {
			// Sign in first, then join automatically (see login success).
			pendingJoin = true;
			onLoginPressed();
			return;
		}
		startConnect(address);
	}

	/**
	 * Validates/refreshes the auth chain in the background, then connects.
	 * Runs entirely off the render thread.
	 */
	private void startConnect(ServerAddress address) {
		busy = true;
		setStatus("Checking sign-in…", false);
		BeLinkConfig snapshot = new BeLinkConfig(config.getClientId(), config.getTenant(), config.getScopes());
		LoginProgress progress = new LoginProgress() {
			@Override
			public void onDeviceCode(DeviceCode code) {
			}

			@Override
			public void onStatus(String status) {
				minecraft.execute(() -> setStatus(status, false));
			}
		};
		loginFuture = LOGIN_EXECUTOR.submit(() -> {
			try {
				var auth = BeLinkClient.get().getAuthService();
				auth.ensureValidChain(snapshot, progress);
				var tokens = auth.getCache();
				var keyPair = tokens.keyPair();
				if (keyPair == null || tokens.fullLoginChain().isEmpty()) {
					throw new AuthException("session", "Your sign-in needs a refresh. Click Login to sign in again.", true);
				}
				String multiplayerToken = tokens.getMultiplayerToken() != null
					? tokens.getMultiplayerToken().token() : null;
				BeLinkClient.get().getConnectionManager().connect(
					address, tokens.fullLoginChain(), multiplayerToken, tokens.getPlayFabId(),
					keyPair, auth.displayName());
			} catch (AuthException e) {
				BeLink.LOGGER.warn("BeLink join failed at stage {}: {}", e.getStage(), e.getMessage());
				minecraft.execute(() -> setStatus(e.getMessage(), true));
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("BeLink join failed unexpectedly: {}", e.getMessage());
				minecraft.execute(() -> setStatus("Join failed unexpectedly. See the game log for details, then try again.", true));
			} finally {
				minecraft.execute(() -> {
					busy = false;
					relayout();
				});
			}
			return null;
		});
	}

	private void onLoginPressed() {
		if (busy) {
			return;
		}
		String validation = config.validationError();
		if (validation != null) {
			pendingJoin = false;
			if (!showAdvanced) {
				showAdvanced = true;
			}
			setStatus(validation, true);
			return;
		}
		// Snapshot the config: the background thread must not race UI edits.
		BeLinkConfig snapshot = new BeLinkConfig(config.getClientId(), config.getTenant(), config.getScopes());
		busy = true;
		cancelled = false;
		deviceCode = null;
		setStatus("Contacting Microsoft…", false);

		LoginProgress progress = new LoginProgress() {
			@Override
			public void onDeviceCode(DeviceCode code) {
				minecraft.execute(() -> {
					deviceCode = code;
					setStatus("Waiting for you to sign in in your browser…", false);
				});
			}

			@Override
			public void onStatus(String status) {
				minecraft.execute(() -> setStatus(status, false));
			}
		};

		loginFuture = LOGIN_EXECUTOR.submit(() -> {
			try {
				BeLinkClient.get().getAuthService().loginWithDeviceCode(snapshot, progress, () -> cancelled);
				minecraft.execute(() -> {
					showAccounts = false;
					busy = false;
					deviceCode = null;
					syncAccountRows();
					if (!cancelled) {
						String name = BeLinkClient.get().getAuthService().displayName();
						setStatus(name.isBlank() ? "Signed in." : "Signed in as " + name + ".", false);
						if (pendingJoin) {
							pendingJoin = false;
							try {
								startConnect(ServerAddress.parse(serverField.getValue()));
							} catch (IllegalArgumentException e) {
								setStatus(e.getMessage(), true);
							}
						}
					} else {
						pendingJoin = false;
						relayout();
					}
				});
			} catch (AuthException e) {
				BeLink.LOGGER.warn("BeLink login failed at stage {}: {}", e.getStage(), e.getMessage());
				minecraft.execute(() -> {
					pendingJoin = false;
					restoreRegisteredAccountIfNeeded();
					syncAccountRows();
					setStatus(e.getMessage(), true);
					busy = false;
					relayout();
				});
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("BeLink login failed unexpectedly: {}", e.getMessage());
				minecraft.execute(() -> {
					pendingJoin = false;
					restoreRegisteredAccountIfNeeded();
					syncAccountRows();
					setStatus("Login failed unexpectedly. See the game log for details, then try again.", true);
					busy = false;
					relayout();
				});
			}
			return null;
		});
	}

	/**
	 * After a failed/cancelled "add account" attempt the service may be
	 * pointing at a fresh, unregistered cache; fall back to the stored
	 * active account so the menu doesn't look signed out.
	 */
	private void restoreRegisteredAccountIfNeeded() {
		var store = BeLinkClient.get().getAccountStore();
		var auth = BeLinkClient.get().getAuthService();
		if (!store.isRegistered(auth.getCache())) {
			auth.setCache(store.activeOrNewTokens());
		}
	}

	private void onLogoutPressed() {
		if (busy) {
			return;
		}
		BeLinkClient.get().getConnectionManager().disconnect("disconnect.disconnected");
		String removed = BeLinkClient.get().getAuthService().logout();
		showAccounts = false;
		syncAccountRows();
		if (BeLinkClient.get().getAuthService().isSignedIn()) {
			String name = BeLinkClient.get().getAuthService().displayName();
			setStatus(name.isBlank()
				? "Account removed. Signed in to another account."
				: "Account removed. Signed in as " + name + ".", false);
		} else {
			setStatus(removed.isBlank()
				? "Signed out. Click Login to sign in again."
				: "Signed out (" + removed + "). Click Login to sign in again.", false);
		}
	}

	private void onCopyPressed() {
		DeviceCode code = deviceCode;
		if (code == null || minecraft == null) {
			return;
		}
		minecraft.keyboardHandler.setClipboard(code.userCode());
		setStatus("Code copied — paste it into the browser page.", false);
	}

	private void setStatus(String text, boolean isError) {
		statusText = text == null ? "" : text;
		statusIsError = isError;
		if (loginButton != null) {
			// Status length varies (long errors wrap to 3 lines); reflow.
			relayout();
		}
	}

	private void updateWidgetStates() {
		var auth = BeLinkClient.get().getAuthService();
		var manager = BeLinkClient.get().getConnectionManager();
		boolean signedIn = auth.isSignedIn();
		if (joinButton != null) {
			if (manager.isActive()) {
				joinButton.setMessage(Component.literal("Disconnect"));
				joinButton.setVariant(OreButton.Variant.NEUTRAL);
				joinButton.active = true;
			} else {
				joinButton.setMessage(Component.literal(busy ? "Connecting…" : "Join server"));
				joinButton.setVariant(signedIn ? OreButton.Variant.PRIMARY : OreButton.Variant.SECONDARY);
				joinButton.active = !busy;
			}
		}
		if (serverField != null) {
			serverField.setEditable(!busy && !manager.isActive());
		}
		if (loginButton != null) {
			loginButton.active = !busy;
			loginButton.setMessage(Component.literal(busy ? "Signing in…" : "Login"));
			loginButton.setVariant(signedIn ? OreButton.Variant.SECONDARY : OreButton.Variant.PRIMARY);
		}
		if (logoutButton != null) {
			logoutButton.active = !busy && BeLinkClient.get().getAuthService().isSignedIn();
		}
		if (copyButton != null) {
			copyButton.active = deviceCode != null;
			copyButton.setVisible(deviceCode != null);
		}
		if (switchButton != null) {
			switchButton.active = !busy;
		}
		if (addAccountButton != null) {
			addAccountButton.active = !busy;
		}
		for (OreButton row : accountRows) {
			row.active = !busy;
		}
		boolean editable = !busy;
		if (clientIdField != null) {
			clientIdField.setEditable(editable);
		}
		if (tenantField != null) {
			tenantField.setEditable(editable);
		}
		if (scopesField != null) {
			scopesField.setEditable(editable);
		}
	}

	@Override
	public void tick() {
		super.tick();
		// Keep button/field states in sync even if a state change raced init().
		if (loginButton != null && loginButton.active == busy) {
			updateWidgetStates();
		}
		// Poll the connection manager (its callbacks run on Netty threads).
		var manager = BeLinkClient.get().getConnectionManager();
		var connState = manager.getState();
		String connStatus = manager.getStatusText();
		if (connState != lastConnState || !connStatus.equals(lastConnStatus)) {
			lastConnState = connState;
			lastConnStatus = connStatus;
			relayout();
		}
	}

	// --- Rendering --------------------------------------------------------------

	@Override
	public void extractBackground(GuiGraphicsExtractor graphics) {
		super.extractBackground(graphics);
		// Ore-style modal panel (as on Bedrock's sign-in screens): dark body
		// with a lighter header strip across the top, separated by a rule.
		OreButton.fillRounded(graphics, panelX, panelY, panelWidth, panelBottom - panelY, 3, PANEL_BG);
		if (panelWidth > 24 && panelBottom - panelY > HEADER_HEIGHT) {
			OreButton.fillRounded(graphics, panelX, panelY, panelWidth, HEADER_HEIGHT, 3, HEADER_BG);
			graphics.fill(panelX, panelY + HEADER_HEIGHT - 10, panelX + panelWidth, panelY + HEADER_HEIGHT, HEADER_BG);
			graphics.fill(panelX + 1, panelY + HEADER_HEIGHT, panelX + panelWidth - 1, panelY + HEADER_HEIGHT + 1, HEADER_RULE);
		}
	}

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		super.extractRenderState(graphics);

		int centerX = width / 2;

		// Header strip: wordmark only, centred.
		graphics.centeredText(font, "BeLink", centerX, headerY, WHITE);

		// Status line with a state dot.
		drawStatus(graphics, centerX);

		// Server section label + live connection status.
		graphics.text(font, "Bedrock server", innerX, serverLabelY, MUTED);
		if (connDetailY >= 0) {
			drawWrappedCentered(graphics, BeLinkClient.get().getConnectionManager().getStatusText(),
				centerX, connDetailY, innerWidth, connDetailIsError ? RED : MUTED, 2);
		}

		// Device-code instructions, shown while a login is in flight.
		DeviceCode code = deviceCode;
		if (code != null && deviceY >= 0) {
			int uriLines = drawWrappedCentered(graphics, "Open " + code.displayUri(), centerX, deviceY, innerWidth, TEXT, 2);
			graphics.centeredText(font, "Enter code:  " + code.userCode(), centerX,
				deviceY + Math.max(1, uriLines) * 10 + 4, YELLOW);
		} else if (busy && deviceY >= 0) {
			graphics.centeredText(font, "Waiting for Microsoft…", centerX, deviceY, MUTED);
		}

		// Advanced credential labels (fields themselves are widgets).
		if (showAdvanced && fieldsTop >= 0) {
			boolean needsClientId = !config.hasClientId() && !busy;
			graphics.text(font, needsClientId ? "Application (client) ID (required)" : "Application (client) ID",
				innerX, fieldsTop + 1, needsClientId ? YELLOW : MUTED);
			graphics.text(font, "Tenant", innerX, fieldsTop + 32 + 1, MUTED);
			graphics.text(font, "Scopes", innerX, fieldsTop + 64 + 1, MUTED);
		}

		if (footerY >= 0) {
			drawWrappedCentered(graphics, footerText(), centerX, footerY, innerWidth, MUTED, 2);
		}
	}

	private void drawStatus(GuiGraphicsExtractor graphics, int centerX) {
		List<FormattedCharSequence> lines = font.split(Component.literal(statusText == null ? "" : statusText), innerWidth);
		int shown = Math.min(Math.max(1, lines.size()), 3);
		int color = statusIsError ? RED : TEXT;
		for (int i = 0; i < shown; i++) {
			FormattedCharSequence line = lines.get(i);
			int lineWidth = font.width(line);
			graphics.text(font, line, centerX - lineWidth / 2, statusY + i * 10, color);
			if (i == 0 && !statusIsError) {
				int dotColor = BeLinkClient.get().getAuthService().isSignedIn() ? GREEN_DOT : GREY_DOT;
				int dotX = centerX - lineWidth / 2 - 12;
				int dotY = statusY + 2;
				OreButton.fillRounded(graphics, dotX, dotY, 7, 7, 3, dotColor);
			}
		}
	}

	private int drawWrappedCentered(GuiGraphicsExtractor graphics, String text, int centerX, int y,
		int maxWidth, int color, int maxLines) {
		if (text == null || text.isBlank()) {
			return 0;
		}
		List<FormattedCharSequence> lines = font.split(Component.literal(text), maxWidth);
		int shown = maxLines > 0 ? Math.min(lines.size(), maxLines) : lines.size();
		for (int i = 0; i < shown; i++) {
			FormattedCharSequence line = lines.get(i);
			int lineX = centerX - font.width(line) / 2;
			graphics.text(font, line, lineX, y + i * 10, color);
		}
		return shown;
	}

	// --- Lifecycle ----------------------------------------------------------------

	@Override
	public void onClose() {
		if (minecraft != null) {
			minecraft.setScreenAndShow(parent);
		}
	}

	@Override
	public void removed() {
		super.removed();
		cancelled = true;
		if (loginFuture != null && !loginFuture.isDone()) {
			loginFuture.cancel(true);
		}
		busy = false;
	}
}
