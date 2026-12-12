package dev.belink.auth.model;

import dev.belink.auth.Redactor;

import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.KeyPair;
import java.security.KeyPairGenerator;
import java.security.PrivateKey;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.ECGenParameterSpec;
import java.security.spec.PKCS8EncodedKeySpec;
import java.security.spec.X509EncodedKeySpec;
import java.time.Instant;
import java.util.Base64;

/**
 * The client's ECDSA P-384 (ES384) identity key pair for Bedrock login.
 *
 * <p>The public key (SubjectPublicKeyInfo, base64) is sent to
 * {@code multiplayer.minecraft.net/authentication}; Mojang binds it to the
 * account in the returned chain. The private key is a credential: it is
 * persisted only inside the token cache file and never logged.</p>
 */
public final class BedrockKeyPair {
	/**
	 * Mojang's Bedrock root public key (base64 SPKI DER). The self-signed head
	 * token of the login chain names this key as its {@code identityPublicKey},
	 * which anchors the chain at Mojang when a server verifies it.
	 */
	public static final String MOJANG_ROOT_PUBLIC_KEY =
		"MHYwEAYHKoZIzj0CAQYFK4EEACIDYgAECRXueJeTDqNRRgJi/vlRufByu/2G0i2Ebt6YMar5QX/R0DIIyrJMcUpruK4QveTfJSTp3Shlq4Gk34cD/4GUWwkv0DVuzeuB+tXija7HBxii03NHDbPAD0AKnLr2wdAp";

	private final KeyPair keyPair;

	private BedrockKeyPair(KeyPair keyPair) {
		this.keyPair = keyPair;
	}

	public static BedrockKeyPair generate() {
		try {
			KeyPairGenerator generator = KeyPairGenerator.getInstance("EC");
			generator.initialize(new ECGenParameterSpec("secp384r1"));
			return new BedrockKeyPair(generator.generateKeyPair());
		} catch (Exception e) {
			throw new IllegalStateException("ECDSA P-384 is not available", e);
		}
	}

	public static BedrockKeyPair fromStoredKeys(String privateKeyPkcs8Base64, String publicKeySpkiBase64) {
		try {
			KeyFactory factory = KeyFactory.getInstance("EC");
			PrivateKey privateKey = factory.generatePrivate(
				new PKCS8EncodedKeySpec(Base64.getDecoder().decode(privateKeyPkcs8Base64)));
			PublicKey publicKey = factory.generatePublic(
				new X509EncodedKeySpec(Base64.getDecoder().decode(publicKeySpkiBase64)));
			return new BedrockKeyPair(new KeyPair(publicKey, privateKey));
		} catch (Exception e) {
			throw new IllegalArgumentException("stored Bedrock key pair is unreadable", e);
		}
	}

	/** PKCS#8 private key (base64) - a credential, never log this. */
	public String privateKeyBase64() {
		return Base64.getEncoder().encodeToString(keyPair.getPrivate().getEncoded());
	}

	/** SubjectPublicKeyInfo public key (standard base64), as Bedrock expects on the wire. */
	public String publicKeyBase64() {
		return Base64.getEncoder().encodeToString(keyPair.getPublic().getEncoded());
	}

	public PublicKey publicKey() {
		return keyPair.getPublic();
	}

	/** The private key half - a credential, never log it. Used for login handshakes. */
	public PrivateKey privateKey() {
		return keyPair.getPrivate();
	}

	/**
	 * Builds the self-signed head token of the login chain:
	 * {@code {identityPublicKey: <Mojang root>, certificateAuthority: true}},
	 * signed ES384 with {@code x5u} naming our public key.
	 *
	 * @return a compact JWT; safe to present to a Bedrock server, never log it
	 */
	public String createSelfSignedChainHead() {
		long now = Instant.now().getEpochSecond();
		String headerJson = "{\"alg\":\"ES384\",\"typ\":\"JWT\",\"x5u\":\"" + publicKeyBase64() + "\"}";
		// identityPublicKey values here are base64 (no JSON-special characters).
		String payloadJson = "{\"identityPublicKey\":\"" + MOJANG_ROOT_PUBLIC_KEY
			+ "\",\"certificateAuthority\":true,\"iat\":" + now + "}";
		return signJwt(headerJson, payloadJson);
	}

	/** Signs {@code header.payload} as ES384 and returns a compact JWT. */
	public String signJwt(String headerJson, String payloadJson) {
		String header = base64Url(headerJson.getBytes(StandardCharsets.UTF_8));
		String payload = base64Url(payloadJson.getBytes(StandardCharsets.UTF_8));
		String signingInput = header + "." + payload;
		byte[] signature = signRaw(signingInput.getBytes(StandardCharsets.UTF_8));
		return signingInput + "." + base64Url(signature);
	}

	private byte[] signRaw(byte[] data) {
		try {
			Signature signer = Signature.getInstance("SHA384withECDSA");
			signer.initSign(keyPair.getPrivate());
			signer.update(data);
			return derToRaw(signer.sign(), 48);
		} catch (Exception e) {
			throw new IllegalStateException("failed to sign with the Bedrock key", e);
		}
	}

	/** Converts a DER ECDSA signature to raw {@code r || s} (JWS form). */
	static byte[] derToRaw(byte[] der, int componentSize) {
		// DER: SEQUENCE { INTEGER r, INTEGER s }.
		int[] pos = {0};
		if ((der[pos[0]++] & 0xFF) != 0x30) {
			throw new IllegalArgumentException("bad DER signature");
		}
		readDerLength(der, pos); // sequence length (value itself is not needed)
		BigInteger r = readDerInteger(der, pos);
		BigInteger s = readDerInteger(der, pos);
		byte[] out = new byte[componentSize * 2];
		writePadded(out, 0, r, componentSize);
		writePadded(out, componentSize, s, componentSize);
		return out;
	}

	/** Reads a DER length at {@code pos}, advancing the cursor past it. */
	private static int readDerLength(byte[] der, int[] pos) {
		int first = der[pos[0]++] & 0xFF;
		if ((first & 0x80) == 0) {
			return first;
		}
		int bytes = first & 0x7F;
		int value = 0;
		for (int i = 0; i < bytes; i++) {
			value = (value << 8) | (der[pos[0]++] & 0xFF);
		}
		return value;
	}

	private static BigInteger readDerInteger(byte[] der, int[] pos) {
		if ((der[pos[0]++] & 0xFF) != 0x02) {
			throw new IllegalArgumentException("bad DER integer");
		}
		int length = readDerLength(der, pos);
		BigInteger value = new BigInteger(1,
			java.util.Arrays.copyOfRange(der, pos[0], pos[0] + length));
		pos[0] += length;
		return value;
	}

	private static void writePadded(byte[] out, int destOffset, BigInteger value, int size) {
		byte[] bytes = value.toByteArray();
		int srcOffset = Math.max(0, bytes.length - size);
		int count = Math.min(size, bytes.length - srcOffset);
		System.arraycopy(bytes, srcOffset, out, destOffset + (size - count), count);
	}

	private static String base64Url(byte[] bytes) {
		return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
	}

	@Override
	public String toString() {
		// The public key is not secret (it is sent to Mojang and presented to
		// servers), but there is no need to spray it through logs either.
		boolean p384 = publicKey() instanceof ECPublicKey ec
			&& ec.getParams().getCurve().getField().getFieldSize() == 384;
		return "BedrockKeyPair[p384=" + p384 + ", privateKey=" + Redactor.token() + "]";
	}
}
