package dev.belink.net;

/**
 * A Bedrock server address as typed by the user: {@code host}, {@code host:port},
 * or bracketed IPv6 ({@code [::1]:19132}). The port defaults to the Bedrock
 * default, 19132.
 */
public record ServerAddress(String host, int port) {
	public static final int DEFAULT_PORT = 19132;
	public static final ServerAddress DEFAULT = new ServerAddress("localhost", DEFAULT_PORT);

	public ServerAddress {
		if (host == null || host.isBlank()) {
			throw new IllegalArgumentException("Server address is empty. Enter an address like play.example.com or play.example.com:19132.");
		}
		host = host.trim();
		if (port < 1 || port > 65535) {
			throw new IllegalArgumentException("Port " + port + " is out of range (1-65535).");
		}
	}

	public static ServerAddress parse(String text) {
		if (text == null || text.isBlank()) {
			return DEFAULT;
		}
		String trimmed = text.trim();
		// Bracketed IPv6: [::1] or [::1]:19132
		if (trimmed.startsWith("[")) {
			int close = trimmed.indexOf(']');
			if (close < 0) {
				throw new IllegalArgumentException("That IPv6 address needs closing brackets, like [::1]:19132.");
			}
			String host = trimmed.substring(1, close);
			String rest = trimmed.substring(close + 1);
			if (rest.isEmpty()) {
				return new ServerAddress(host, DEFAULT_PORT);
			}
			if (rest.startsWith(":")) {
				return new ServerAddress(host, parsePort(rest.substring(1)));
			}
			throw new IllegalArgumentException("Unexpected characters after ']'. Use [host]:port.");
		}
		int colon = trimmed.lastIndexOf(':');
		if (colon < 0) {
			return new ServerAddress(trimmed, DEFAULT_PORT);
		}
		// A bare IPv6 address without brackets has several colons; requiring
		// brackets there avoids ambiguity. If there is exactly one colon,
		// split host:port.
		if (trimmed.indexOf(':') != colon) {
			throw new IllegalArgumentException("IPv6 addresses need brackets, like [::1]:19132.");
		}
		return new ServerAddress(trimmed.substring(0, colon), parsePort(trimmed.substring(colon + 1)));
	}

	private static int parsePort(String text) {
		try {
			return Integer.parseInt(text.trim());
		} catch (NumberFormatException e) {
			throw new IllegalArgumentException("Port '" + text.trim() + "' isn't a number. Use an address like play.example.com:19132.");
		}
	}

	@Override
	public String toString() {
		return host.contains(":") ? "[" + host + "]:" + port : host + ":" + port;
	}
}
