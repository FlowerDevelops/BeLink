package dev.belink.net;

import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.BeLink;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;

/**
 * Pre-flight check for NetherNet (WebRTC) support on a Bedrock server.
 *
 * <p>A NetherNet-capable server advertises itself over plain HTTP at
 * {@code http://<host>:<port>/v1/join} with a small JSON document (protocol,
 * version, name, ...). {@link #probe(ServerAddress)} performs that GET so the
 * caller ({@code BedrockConnectionManager.connect()}) can choose between the
 * NetherNet WebRTC transport and the RakNet UDP transport.</p>
 *
 * <p><strong>Blocking IO: call only from background threads.</strong> The
 * probe uses short timeouts (about 1.2s to connect, 1.8s for the whole
 * request) and never throws: any failure — unreachable host, timeout,
 * non-200 response, or malformed body — is reported as
 * {@code Result(false, -1, "", "")}.</p>
 */
public final class NetherNetProbe {
	public record Result(boolean supported, int protocol, String version, String name) {
	}

	private static final Result UNSUPPORTED = new Result(false, -1, "", "");

	private static final HttpClient CLIENT = HttpClient.newBuilder()
		.connectTimeout(Duration.ofMillis(1200))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build();

	private NetherNetProbe() {
	}

	/**
	 * Performs a blocking HTTP GET of {@code http://<host>:<port>/v1/join}
	 * (IPv6 hosts are bracketed) and reports whether the server advertises
	 * NetherNet support. Never throws.
	 *
	 * <p>Call only from background threads: this blocks on network IO for up
	 * to roughly the connect + request timeouts.</p>
	 *
	 * @param address server to probe; {@code null} yields an unsupported result
	 * @return the probe outcome; on any failure
	 *         {@code Result(false, -1, "", "")}
	 */
	public static Result probe(ServerAddress address) {
		if (address == null) {
			BeLink.LOGGER.debug("NetherNet probe skipped: no server address");
			return UNSUPPORTED;
		}
		URI uri;
		try {
			uri = URI.create(joinUrl(address));
		} catch (RuntimeException e) {
			BeLink.LOGGER.debug("NetherNet probe to {} failed: {}", address, e.getMessage());
			return UNSUPPORTED;
		}
		HttpRequest request = HttpRequest.newBuilder(uri)
			.timeout(Duration.ofMillis(1800))
			.header("Accept", "application/json")
			.GET()
			.build();
		try {
			HttpResponse<String> response = CLIENT.send(request,
				HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			if (response.statusCode() != 200) {
				BeLink.LOGGER.debug("NetherNet probe to {} returned HTTP {}", address, response.statusCode());
				return UNSUPPORTED;
			}
			// Vanilla BDS can answer 200 with an empty body and still serve
			// NetherNet; treat a blank 200 as supported with unknown fields.
			if (response.body() == null || response.body().isBlank()) {
				Result empty = new Result(true, -1, "", "");
				BeLink.LOGGER.debug("NetherNet probe to {}: supported (empty join document)", address);
				return empty;
			}
			Result parsed = parseJoinDocument(response.body());
			if (parsed == null) {
				BeLink.LOGGER.debug("NetherNet probe to {} returned a malformed join document", address);
				return UNSUPPORTED;
			}
			BeLink.LOGGER.debug("NetherNet probe to {}: supported={}, protocol={}, version={}",
				address, parsed.supported(), parsed.protocol(), parsed.version());
			return parsed;
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			BeLink.LOGGER.debug("NetherNet probe to {} was interrupted", address);
			return UNSUPPORTED;
		} catch (Exception e) {
			BeLink.LOGGER.debug("NetherNet probe to {} failed: {}", address, e.getMessage());
			return UNSUPPORTED;
		}
	}

	/**
	 * Parses a {@code /v1/join} JSON body.
	 *
	 * <p>Contract: returns {@code null} when the body is {@code null}, blank,
	 * does not parse as JSON, or parses to something other than a JSON object.
	 * For a JSON object it always returns a result: {@code supported} is true
	 * only when a usable {@code protocol} field is present, {@code protocol}
	 * defaults to {@code -1} and {@code version}/{@code name} to {@code ""}
	 * when absent (an unparseable {@code protocol} counts as absent, while any
	 * string {@code version}/{@code name} fields are preserved).</p>
	 */
	static Result parseJoinDocument(String body) {
		if (body == null || body.isBlank()) {
			return null;
		}
		JsonElement parsed;
		try {
			parsed = JsonParser.parseString(body);
		} catch (RuntimeException e) {
			return null;
		}
		if (parsed == null || !parsed.isJsonObject()) {
			return null;
		}
		JsonObject document = parsed.getAsJsonObject();
		int protocol = -1;
		boolean supported = false;
		JsonElement protocolElement = document.get("protocol");
		if (protocolElement != null && !protocolElement.isJsonNull()) {
			try {
				protocol = protocolElement.getAsInt();
				supported = true;
			} catch (RuntimeException e) {
				protocol = -1;
				supported = false;
			}
		}
		return new Result(supported, protocol,
			stringField(document, "version"), stringField(document, "name"));
	}

	private static String stringField(JsonObject document, String key) {
		JsonElement element = document.get(key);
		if (element == null || element.isJsonNull() || !element.isJsonPrimitive()) {
			return "";
		}
		try {
			String value = element.getAsString();
			return value != null ? value : "";
		} catch (RuntimeException e) {
			return "";
		}
	}

	private static String joinUrl(ServerAddress address) {
		String host = address.host().trim();
		String hostPart;
		if (host.startsWith("[") && host.endsWith("]")) {
			hostPart = host;
		} else if (host.contains(":")) {
			hostPart = "[" + host + "]";
		} else {
			hostPart = host;
		}
		return "http://" + hostPart + ":" + address.port() + "/v1/join";
	}
}
