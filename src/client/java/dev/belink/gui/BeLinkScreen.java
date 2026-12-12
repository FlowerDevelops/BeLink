package dev.belink.gui;

import dev.belink.BeLink;
import dev.belink.auth.AuthException;
import dev.belink.auth.LoginProgress;
import dev.belink.auth.model.DeviceCode;
import dev.belink.client.BeLinkClient;
import dev.belink.config.BeLinkConfig;
import net.minecraft.client.gui.GuiGraphicsExtractor;
import net.minecraft.client.gui.components.Button;
import net.minecraft.client.gui.components.EditBox;
import net.minecraft.client.gui.screens.Screen;
import net.minecraft.network.chat.Component;
import net.minecraft.util.FormattedCharSequence;

import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;

/**
 * The BeLink menu: Microsoft sign-in status, device-code login, logout, and
 * the editable Azure credentials (saved to {@code config/belink.json} on
 * every change).
 *
 * <p>All network work runs on a single background thread; progress callbacks
 * are marshalled back to the render thread with {@code Minecraft.execute}.
 * Closing the screen cancels an in-flight login.</p>
 */
public final class BeLinkScreen extends Screen {
	private static final int WHITE = 0xFFFFFF;
	private static final int GRAY = 0xAAAAAA;
	private static final int YELLOW = 0xFFFF55;
	private static final int RED = 0xFF5555;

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
	private Button loginButton;
	private Button logoutButton;
	private Button copyButton;

	// UI state, only touched on the render thread except where noted.
	private volatile boolean busy;
	private volatile boolean cancelled;
	private volatile DeviceCode deviceCode;
	private String statusText;
	private boolean statusIsError;
	private Future<?> loginFuture;

	public BeLinkScreen(Screen parent) {
		super(Component.literal("BeLink"));
		this.parent = parent;
		this.config = BeLinkClient.get().getConfig();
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
		return "Not signed in";
	}

	@Override
	protected void init() {
		super.init();
		int fieldWidth = Math.min(320, Math.max(120, width - 40));
		int left = (width - fieldWidth) / 2;

		// --- Action buttons -------------------------------------------------
		int buttonWidth = (fieldWidth - 16) / 3;
		int buttonsY = 50;
		loginButton = Button.builder(Component.literal("Login"), button -> onLoginPressed())
			.bounds(left, buttonsY, buttonWidth, 20).build();
		logoutButton = Button.builder(Component.literal("Logout"), button -> onLogoutPressed())
			.bounds(left + buttonWidth + 8, buttonsY, buttonWidth, 20).build();
		Button doneButton = Button.builder(Component.literal("Done"), button -> onClose())
			.bounds(left + (buttonWidth + 8) * 2, buttonsY, buttonWidth, 20).build();
		addRenderableWidget(loginButton);
		addRenderableWidget(logoutButton);
		addRenderableWidget(doneButton);

		// --- Device code + copy ---------------------------------------------
		copyButton = Button.builder(Component.literal("Copy code"), button -> onCopyPressed())
			.bounds((width - 140) / 2, 106, 140, 20).build();
		copyButton.active = false;
		copyButton.setVisible(false);
		addRenderableWidget(copyButton);

		// --- Azure credentials (saved immediately on change) ------------------
		int fieldsTop = 138;
		int blockHeight = 32;

		clientIdField = credentialField(left, fieldsTop, fieldWidth,
			"Azure Application (client) ID",
			config.getClientId(),
			value -> {
				config.setClientId(value);
				BeLinkClient.get().getConfigStore().save(config);
			});
		tenantField = credentialField(left, fieldsTop + blockHeight, fieldWidth,
			"Tenant (consumers, common, or your tenant id)",
			config.getTenant(),
			value -> {
				config.setTenant(value);
				BeLinkClient.get().getConfigStore().save(config);
			});
		scopesField = credentialField(left, fieldsTop + blockHeight * 2, fieldWidth,
			"Scopes (space separated)",
			config.scopeString(),
			value -> {
				config.setScopesFromText(value);
				BeLinkClient.get().getConfigStore().save(config);
			});
		updateWidgetStates();
	}

	private EditBox credentialField(int x, int labelY, int fieldWidth, String label,
		String initialValue, java.util.function.Consumer<String> onChange) {
		EditBox field = new EditBox(font, x, labelY + 11, fieldWidth, 20, Component.literal(label));
		field.setMaxLength(256);
		field.setValue(initialValue == null ? "" : initialValue);
		// setValue above may already fire the responder on some versions;
		// saving the same value again is harmless.
		field.setResponder(onChange);
		addRenderableWidget(field);
		return field;
	}

	// --- Login / logout -------------------------------------------------------

	private void onLoginPressed() {
		if (busy) {
			return;
		}
		String validation = config.validationError();
		if (validation != null) {
			setStatus(validation, true);
			return;
		}
		// Snapshot the config: the background thread must not race UI edits.
		BeLinkConfig snapshot = new BeLinkConfig(config.getClientId(), config.getTenant(), config.getScopes());
		busy = true;
		cancelled = false;
		deviceCode = null;
		setStatus("Contacting Microsoft…", false);
		updateWidgetStates();

		LoginProgress progress = new LoginProgress() {
			@Override
			public void onDeviceCode(DeviceCode code) {
				minecraft.execute(() -> {
					deviceCode = code;
					setStatus("Waiting for you to sign in in your browser…", false);
					updateWidgetStates();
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
					if (!cancelled) {
						String name = BeLinkClient.get().getAuthService().displayName();
						setStatus(name.isBlank() ? "Signed in." : "Signed in as " + name + ".", false);
					}
					busy = false;
					deviceCode = null;
					updateWidgetStates();
				});
			} catch (AuthException e) {
				BeLink.LOGGER.warn("BeLink login failed at stage {}: {}", e.getStage(), e.getMessage());
				minecraft.execute(() -> {
					setStatus(e.getMessage(), true);
					busy = false;
					updateWidgetStates();
				});
			} catch (RuntimeException e) {
				BeLink.LOGGER.warn("BeLink login failed unexpectedly: {}", e.getMessage());
				minecraft.execute(() -> {
					setStatus("Login failed unexpectedly. See the game log for details, then try again.", true);
					busy = false;
					updateWidgetStates();
				});
			}
			return null;
		});
	}

	private void onLogoutPressed() {
		if (busy) {
			return;
		}
		BeLinkClient.get().getAuthService().logout();
		deviceCode = null;
		setStatus("Signed out. Click Login to sign in again.", false);
	}

	private void onCopyPressed() {
		DeviceCode code = deviceCode;
		if (code == null || minecraft == null) {
			return;
		}
		minecraft.keyboardHandler.setClipboard(code.userCode());
		setStatus("Code " + code.userCode() + " copied - paste it into the browser page.", false);
	}

	private void setStatus(String text, boolean isError) {
		statusText = text == null ? "" : text;
		statusIsError = isError;
	}

	private void updateWidgetStates() {
		if (loginButton != null) {
			loginButton.active = !busy;
		}
		if (logoutButton != null) {
			logoutButton.active = !busy;
		}
		if (copyButton != null) {
			copyButton.active = deviceCode != null;
			copyButton.setVisible(deviceCode != null);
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
	}

	// --- Rendering --------------------------------------------------------------

	@Override
	public void extractRenderState(GuiGraphicsExtractor graphics) {
		super.extractRenderState(graphics);

		graphics.centeredText(font, title, width / 2, 14, WHITE);

		int columnWidth = Math.min(320, Math.max(120, width - 40));
		int left = (width - columnWidth) / 2;

		// Status line (wrapped, centred).
		drawWrappedCentered(graphics, statusText, width / 2, 28, columnWidth,
			statusIsError ? RED : GRAY, 2);

		// Device-code instructions, shown while a login is in flight.
		DeviceCode code = deviceCode;
		if (code != null) {
			int uriLines = drawWrappedCentered(graphics, "1. Open " + code.displayUri(), width / 2, 70, columnWidth, WHITE, 2);
			graphics.centeredText(font, "2. Enter this code: " + code.userCode(), width / 2,
				70 + Math.max(1, uriLines) * (font.lineHeight + 1) + 2, YELLOW);
		} else if (busy) {
			graphics.centeredText(font, "Follow the instructions above to finish signing in.", width / 2, 78, GRAY);
		}

		// Field labels.
		int fieldsTop = 138;
		int blockHeight = 32;
		graphics.text(font, "Azure credentials (saved to config/belink.json)", left, fieldsTop - 13, WHITE);
		boolean needsClientId = !config.hasClientId() && !busy;
		graphics.text(font, needsClientId ? "Application (client) ID (required)" : "Application (client) ID",
			left, fieldsTop + 1, needsClientId ? YELLOW : GRAY);
		graphics.text(font, "Tenant", left, fieldsTop + blockHeight + 1, GRAY);
		graphics.text(font, "Scopes", left, fieldsTop + blockHeight * 2 + 1, GRAY);

		// Footer note.
		String note = "The Azure app must be a public client with \"Allow public client flows\" enabled. "
			+ "Tokens are stored separately in config/belink-tokens.json - never share that file.";
		drawWrappedCentered(graphics, note, width / 2, fieldsTop + blockHeight * 3 + 8, columnWidth, GRAY, 3);
	}

	/** Draws wrapped text centred on {@code centerX}; returns the number of lines drawn. */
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
			graphics.text(font, line, lineX, y + i * (font.lineHeight + 1), color);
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
