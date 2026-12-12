package dev.belink.auth;

import dev.belink.auth.http.AuthHttpClient;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpHeaders;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import javax.net.ssl.SSLSession;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.CompletableFuture;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class MultiplayerTokenClientTest {
	/** Fake transport returning canned PlayFab/franchise responses by URL. */
	static final class FakeHttpClient extends HttpClient {
		@Override
		public java.util.Optional<java.util.concurrent.Executor> executor() {
			return Optional.of(java.util.concurrent.ForkJoinPool.commonPool());
		}

		@Override
		public Version version() {
			return Version.HTTP_1_1;
		}

		@Override
		public java.util.Optional<java.net.Authenticator> authenticator() {
			return Optional.empty();
		}

		@Override
		public javax.net.ssl.SSLParameters sslParameters() {
			return new javax.net.ssl.SSLParameters();
		}

		@Override
		public javax.net.ssl.SSLContext sslContext() {
			try {
				return javax.net.ssl.SSLContext.getDefault();
			} catch (Exception e) {
				throw new RuntimeException(e);
			}
		}

		@Override
		public java.util.Optional<java.net.ProxySelector> proxy() {
			return Optional.empty();
		}

		@Override
		public Redirect followRedirects() {
			return Redirect.NEVER;
		}

		@Override
		public java.util.Optional<java.time.Duration> connectTimeout() {
			return Optional.empty();
		}

		@Override
		public java.util.Optional<java.net.CookieHandler> cookieHandler() {
			return Optional.empty();
		}

		@Override
		public <T> HttpResponse<T> send(HttpRequest request, HttpResponse.BodyHandler<T> handler) throws IOException {
			String url = request.uri().toString();
			String body;
			if (url.contains("playfabapi.com/Client/LoginWithXbox")) {
				body = "{\"code\":200,\"data\":{\"SessionTicket\":\"ticket-123\",\"PlayFabId\":\"PF123\"}}";
			} else if (url.contains("multiplayer/session/start")) {
				body = "{\"result\":{\"signedToken\":\"signed.jwt.token\",\"validUntil\":\"2027-01-01T00:00:00Z\"}}";
			} else if (url.contains("session/start")) {
				body = "{\"result\":{\"authorizationHeader\":\"MCToken abc\",\"validUntil\":\"2027-01-01T00:00:00Z\"}}";
			} else {
				body = "{}";
			}
			@SuppressWarnings("unchecked")
			T value = (T) body;
			return new HttpResponse<>() {
				@Override public int statusCode() { return 200; }
				@Override public T body() { return value; }
				@Override public HttpHeaders headers() { return HttpHeaders.of(Map.of(), (a, b) -> true); }
				@Override public HttpRequest request() { return request; }
				@Override public Optional<HttpResponse<T>> previousResponse() { return Optional.empty(); }
				@Override public URI uri() { return request.uri(); }
				@Override public Version version() { return Version.HTTP_1_1; }
				@Override public Optional<SSLSession> sslSession() { return Optional.empty(); }
			};
		}

		@Override
		public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler) {
			try {
				return CompletableFuture.completedFuture(send(request, handler));
			} catch (IOException e) {
				return CompletableFuture.failedFuture(e);
			}
		}

		@Override
		public <T> CompletableFuture<HttpResponse<T>> sendAsync(HttpRequest request, HttpResponse.BodyHandler<T> handler,
			HttpResponse.PushPromiseHandler<T> pushPromiseHandler) {
			return sendAsync(request, handler);
		}
	}

	@Test
	void playFabFranchiseMultiplayerChain() throws Exception {
		MultiplayerTokenClient client = new MultiplayerTokenClient(new AuthHttpClient(new FakeHttpClient()));

		var login = client.loginWithXbox("xsts-token-value", "userhash42");
		assertEquals("ticket-123", login.sessionTicket());
		assertEquals("PF123", login.playFabId());
		assertFalse(login.toString().contains("ticket-123"));

		String authorizationHeader = client.startFranchiseSession(login);
		assertEquals("MCToken abc", authorizationHeader);

		var token = client.startMultiplayerSession(authorizationHeader, "publicKeyBase64==");
		assertEquals("signed.jwt.token", token.token());
		assertEquals(Instant.parse("2027-01-01T00:00:00Z"), token.expiresAt());
		assertFalse(token.toString().contains("signed.jwt.token"));
	}

}
