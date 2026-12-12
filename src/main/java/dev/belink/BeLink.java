package dev.belink;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Shared constants for BeLink.
 *
 * <p>Token values must never be passed to {@link #LOGGER}; see
 * {@code dev.belink.auth.Redactor} for the redaction helper used when an
 * error message might otherwise echo a credential.</p>
 */
public final class BeLink {
	public static final String MOD_ID = "belink";
	public static final String MOD_NAME = "BeLink";
	public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

	private BeLink() {
	}
}
