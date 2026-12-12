package dev.belink.auth;

import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonObject;
import dev.belink.BeLink;
import dev.belink.auth.http.AuthHttpClient;
import dev.belink.auth.model.BedrockChain;
import dev.belink.auth.model.BedrockKeyPair;

import java.net.URI;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * Stage 4: exchange the Bedrock-scoped XSTS token for the Mojang-signed
 * certificate chain at {@code multiplayer.minecraft.net/authentication}.
 *
 * <p>The request presents our ECDSA P-384 public key; the returned chain is
 * the signed identity a Bedrock login packet needs (with a self-signed head
 * prepended, see {@link BedrockKeyPair#createSelfSignedChainHead()}).</p>
 */
public final class BedrockAuthClient {
	private static final URI AUTHENTICATION_URL = URI.create("https://multiplayer.minecraft.net/authentication");
	private static final Gson GSON = new Gson();

	private final AuthHttpClient http;

	public BedrockAuthClient(AuthHttpClient http) {
		this.http = http;
	}

	public BedrockAuthClient() {
		this(new AuthHttpClient());
	}

	public BedrockChain authenticate(String xstsToken, String xstsUserHash, BedrockKeyPair keyPair) throws AuthException {
		JsonObject body = new JsonObject();
		body.addProperty("identityPublicKey", keyPair.publicKeyBase64());

		AuthHttpClient.Response response = http.postJson(AUTHENTICATION_URL, GSON.toJson(body), Map.of(
			"Authorization", "XBL3.0 x=" + xstsUserHash + ";" + xstsToken,
			"User-Agent", "MCPE/UWP"));
		if (!response.isSuccess() || response.json() == null) {
			throw new AuthException("bedrock",
				"Minecraft Bedrock authentication failed (" + AuthHttpClient.errorDetail(response, xstsToken) + "). "
					+ "Make sure this account owns Minecraft (Bedrock), then click Logout and Login again.");
		}
		List<String> chain = new ArrayList<>();
		if (response.json().has("chain") && response.json().get("chain").isJsonArray()) {
			JsonArray array = response.json().getAsJsonArray("chain");
			for (var element : array) {
				if (element.isJsonPrimitive()) {
					chain.add(element.getAsString());
				}
			}
		}
		try {
			BedrockChain bedrockChain = BedrockChain.fromServerChain(chain);
			BeLink.LOGGER.debug("Bedrock chain obtained for {} (expires {})",
				bedrockChain.displayName(), bedrockChain.expiresAt());
			return bedrockChain;
		} catch (RuntimeException e) {
			throw new AuthException("bedrock", "Minecraft returned an unusable certificate chain. Please try Login again.", e);
		}
	}

	/**
	 * The full three-token chain for a Bedrock login packet:
	 * {@code [self-signed head, Mojang token, identity token]}.
	 */
	public static List<String> buildLoginChain(BedrockKeyPair keyPair, BedrockChain serverChain) {
		List<String> full = new ArrayList<>(3);
		full.add(keyPair.createSelfSignedChainHead());
		full.addAll(serverChain.mojangChain());
		return List.copyOf(full);
	}
}
