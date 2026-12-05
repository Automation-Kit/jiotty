package net.yudichev.jiotty.connector.octopusenergy;

import com.google.common.io.BaseEncoding;

import static java.nio.charset.StandardCharsets.UTF_8;

final class KrakenJwts {
    private static final BaseEncoding JWT_PART_ENCODING = BaseEncoding.base64Url().omitPadding();
    private static final String HEADER = JWT_PART_ENCODING.encode("{\"alg\":\"HS256\",\"typ\":\"JWT\"}".getBytes(UTF_8));

    private KrakenJwts() {
    }

    /// @param payload the JSON of the JWT's claims
    /// @return a JWT with an HS256 header, `payload` and a placeholder signature
    static String createJwt(String payload) {
        return HEADER + '.' + JWT_PART_ENCODING.encode(payload.getBytes(UTF_8)) + ".c2lnbmF0dXJl";
    }
}
