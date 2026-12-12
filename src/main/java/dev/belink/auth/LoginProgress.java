package dev.belink.auth;

import dev.belink.auth.model.DeviceCode;

/**
 * Progress reporting for a blocking login attempt.
 *
 * <p>Callbacks are invoked on the (single, background) thread running the
 * login, never on the render thread. GUI implementations must marshal any
 * screen updates back onto the render thread themselves.</p>
 */
public interface LoginProgress {
	/** Called once the device code has been issued and can be shown to the user. */
	void onDeviceCode(DeviceCode deviceCode);

	/** Called with short human-readable progress ("Waiting for you to sign in…"). */
	void onStatus(String status);

	static LoginProgress noop() {
		return new LoginProgress() {
			@Override
			public void onDeviceCode(DeviceCode deviceCode) {
			}

			@Override
			public void onStatus(String status) {
			}
		};
	}
}
