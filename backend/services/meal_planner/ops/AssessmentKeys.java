import java.math.BigInteger;
import java.nio.file.*;
import java.security.*;
import java.security.interfaces.RSAPrivateCrtKey;
import java.util.Base64;

// Local only. Launched by dev-credentials.py in its private directory under umask 077.
class AssessmentKeys {
    static String encode(BigInteger n) {
        byte[] raw = n.toByteArray();
        if (raw[0] == 0) raw = java.util.Arrays.copyOfRange(raw, 1, raw.length);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(raw);
    }

    static void generate(String owner) throws Exception {
        String kid = owner + "-assessment";
        var secret = Path.of(kid + ".jwks");
        var published = Path.of("public", kid + ".json");
        if (Files.isRegularFile(secret) && Files.isRegularFile(published)) return;
        if (Files.exists(secret) || Files.exists(published))
            throw new IllegalStateException("Restore both original assessment key files for " + owner);
        var generator = KeyPairGenerator.getInstance("RSA");
        generator.initialize(3072);
        var key = (RSAPrivateCrtKey) generator.generateKeyPair().getPrivate();
        String fields = "\"kty\":\"RSA\",\"kid\":\"%s\",\"use\":\"enc\",\"alg\":\"RSA-OAEP-256\",\"n\":\"%s\",\"e\":\"%s\""
            .formatted(kid, encode(key.getModulus()), encode(key.getPublicExponent()));
        String jwks = "{\"keys\":[{%s}]}";
        Files.writeString(secret, jwks.formatted(fields + ",\"d\":\"" + encode(key.getPrivateExponent()) + "\""),
            StandardOpenOption.CREATE_NEW);
        Files.writeString(published, jwks.formatted(fields), StandardOpenOption.CREATE_NEW);
        if (!published.toFile().setReadable(true, false)) throw new IllegalStateException("Cannot share public key");
    }

    public static void main(String[] args) throws Exception {
        generate("health");
        generate("user");
    }
}
