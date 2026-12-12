package dev.belink.net;

import io.netty.buffer.ByteBuf;
import org.cloudburstmc.protocol.bedrock.codec.BedrockCodecHelper;
import org.cloudburstmc.protocol.bedrock.codec.LoginLimits;
import org.cloudburstmc.protocol.bedrock.codec.v818.serializer.LoginSerializer_v818;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthPayload;
import org.cloudburstmc.protocol.bedrock.data.auth.AuthType;
import org.cloudburstmc.protocol.bedrock.data.auth.CertificateChainPayload;
import org.cloudburstmc.protocol.bedrock.packet.LoginPacket;
import org.jose4j.json.JsonUtil;

import java.nio.charset.StandardCharsets;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import static org.cloudburstmc.protocol.common.util.Preconditions.checkArgument;

/**
 * Login serializer that writes the full modern envelope
 * ({@code AuthenticationType} + stringified {@code Certificate} chain +
 * {@code Token}) when the payload is a {@link FullAuthPayload}, and otherwise
 * delegates to the stock v818 serializer. Reading mirrors v818, preserving
 * both halves when both are present.
 */
public final class LoginSerializerFull extends LoginSerializer_v818 {
	public static final LoginSerializerFull INSTANCE = new LoginSerializerFull();

	@Override
	protected String writeAuthJwt(AuthPayload payload) {
		if (payload instanceof FullAuthPayload full) {
			Map<String, Object> object = new HashMap<>();
			object.put("AuthenticationType", AuthType.FULL.ordinal() - 1);
			Map<String, Object> chainJson = new HashMap<>();
			chainJson.put("chain", full.getChain());
			object.put("Certificate", JsonUtil.toJson(chainJson));
			object.put("Token", full.getToken());
			return JsonUtil.toJson(object);
		}
		return super.writeAuthJwt(payload);
	}

	@Override
	protected AuthPayload readAuthJwt(String authJwt) {
		try {
			Map<String, Object> payload = LoginLimits.parseJson(authJwt);
			boolean hasToken = payload.get("Token") instanceof String token && !token.isEmpty();
			boolean hasCert = payload.get("Certificate") instanceof String cert && !cert.isEmpty();
			if (hasToken && hasCert) {
				int ordinal = ((Number) payload.get("AuthenticationType")).intValue();
				AuthType authType = AuthType.values()[ordinal + 1];
				Map<String, Object> certData = LoginLimits.parseJson((String) payload.get("Certificate"));
				checkArgument(certData.get("chain") instanceof List, "Invalid Certificate chain in JWT");
				@SuppressWarnings("unchecked")
				List<String> chain = (List<String>) certData.get("chain");
				return new FullAuthPayload(chain, (String) payload.get("Token"));
			}
		} catch (Exception ignored) {
			// Fall through to the stock reader for other shapes.
		}
		return super.readAuthJwt(authJwt);
	}

	@Override
	public void serialize(ByteBuf buffer, BedrockCodecHelper helper, LoginPacket packet) {
		super.serialize(buffer, helper, packet);
	}
}
