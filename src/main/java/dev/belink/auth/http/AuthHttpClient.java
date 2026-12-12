package dev.belink.auth.http;

import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import dev.belink.auth.AuthException;
import dev.belink.auth.Redactor;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;

/**
 * The single HTTP funnel for every auth stage.
 *
 * <p>Keeping all requests in one place makes the "never log tokens" rule
 * enforceable: request/response bodies are never logged here, and only the
 * endpoint host/path and status code reach the log. Each stage client then
 * decides how to turn a status code / error object into an actionable
 * {@link AuthException}.</p>
 *
 * <p>An {@link HttpClient} can be injected, which makes each stage client
 * unit-testable with a fake transport.</p>
 */
public final class AuthHttpClient {
	public record Response(int statusCode, String body, JsonObject json) {
		public boolean isSuccess() {
			return statusCode >= 200 && statusCode < 300;
		}

		public String stringField(String key) {
			return json != null && json.has(key) && json.get(key).isJsonPrimitive()
				? json.get(key).getAsString() : "";
		}

		public long longField(String key, long fallback) {
			return json != null && json.has(key) && json.get(key).isJsonPrimitive()
				? json.get(key).getAsLong() : fallback;
		}
	}

	private final HttpClient httpClient;

	public AuthHttpClient() {
		this(HttpClient.newBuilder()
			.connectTimeout(Duration.ofSeconds(15))
			.followRedirects(HttpClient.Redirect.NORMAL)
			.build());
	}

	public AuthHttpClient(HttpClient httpClient) {
		this.httpClient = httpClient;
	}

	public Response postForm(URI uri, Map<String, String> form) throws AuthException {
		StringBuilder body = new StringBuilder();
		boolean first = true;
		for (Map.Entry<String, String> entry : form.entrySet()) {
			if (!first) {
				body.append('&');
			}
			first = false;
			body.append(URLEncoder.encode(entry.getKey(), StandardCharsets.UTF_8));
			body.append('=');
			body.append(URLEncoder.encode(entry.getValue() == null ? "" : entry.getValue(), StandardCharsets.UTF_8));
		}
		HttpRequest request = HttpRequest.newBuilder(uri)
			.timeout(Duration.ofSeconds(30))
			.header("Content-Type", "application/x-www-form-urlencoded")
			.header("Accept", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(body.toString(), StandardCharsets.UTF_8))
			.build();
		return send(request);
	}

	public Response postJson(URI uri, String jsonBody, Map<String, String> headers) throws AuthException {
		HttpRequest.Builder builder = HttpRequest.newBuilder(uri)
			.timeout(Duration.ofSeconds(30))
			.header("Content-Type", "application/json")
			.header("Accept", "application/json")
			.POST(HttpRequest.BodyPublishers.ofString(jsonBody, StandardCharsets.UTF_8));
		if (headers != null) {
			headers.forEach(builder::header);
		}
		return send(builder.build());
	}

	private Response send(HttpRequest request) throws AuthException {
		String endpoint = request.uri().getHost() + request.uri().getPath();
		try {
			HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
			JsonObject json = null;
			try {
				if (response.body() != null && !response.body().isBlank()) {
					var parsed = JsonParser.parseString(response.body());
					if (parsed.isJsonObject()) {
						json = parsed.getAsJsonObject();
					}
				}
			} catch (RuntimeException ignored) {
				json = null;
			}
			return new Response(response.statusCode(), response.body() == null ? "" : response.body(), json);
		} catch (InterruptedException e) {
			Thread.currentThread().interrupt();
			throw new AuthException("network", "Sign-in was cancelled.", e);
		} catch (IOException e) {
			throw new AuthException("network",
				"Could not reach " + Redactor.redact(endpoint) + ". Check your internet connection and try again.", e);
		}
	}

	/** Extracts a server error message without echoing the raw body. */
	public static String errorDetail(Response response, String... secrets) {
		if (response.json() != null) {
			String description = response.stringField("error_description");
			if (!description.isBlank()) {
				return Redactor.redact(description, secrets);
			}
			String error = response.stringField("error");
			if (!error.isBlank()) {
				return Redactor.redact(error, secrets);
			}
			if (response.json().has("XErr")) {
				return "XErr " + response.json().get("XErr").getAsLong();
			}
			if (response.json().has("Message") && response.json().get("Message").isJsonPrimitive()) {
				return Redactor.redact(response.json().get("Message").getAsString(), secrets);
			}
		}
		return "HTTP " + response.statusCode();
	}
}
