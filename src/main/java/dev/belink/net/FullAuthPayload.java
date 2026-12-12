package dev.belink.net;

import org.cloudburstmc.protocol.bedrock.data.auth.AuthPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;

import java.util.List;
import java.util.Objects;

/**
 * Modern (1.26.x) login auth payload carrying <em>both</em> the legacy
 * certificate chain and the multiplayer OIDC token, as real Bedrock clients
 * send. Serialized by {@link LoginSerializerFull}.
 */
public final class FullAuthPayload implements AuthPayload {
	private final List<String> chain;
	private final String token;

	public FullAuthPayload(List<String> chain, String token) {
		this.chain = List.copyOf(Objects.requireNonNull(chain));
		this.token = Objects.requireNonNull(token);
	}

	public List<String> getChain() {
		return chain;
	}

	public String getToken() {
		return token;
	}

	@Override
	public AuthType getAuthType() {
		return AuthType.FULL;
	}
}
