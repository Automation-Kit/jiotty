package net.yudichev.jiotty.common.rest;

import com.fasterxml.jackson.databind.JsonNode;
import net.yudichev.jiotty.common.lang.Json;

import java.util.Optional;

/// Chooses the part of an unsuccessful response's body that [HttpResponseException#body()] carries in place of a withheld body. The chosen part, such as
/// an API's machine-readable error code, must hold no personal data.
public interface UnsuccessfulResponseDetailExtractor {
    /// Extracts nothing, so the failure carries [RestClients#WITHHELD_BODY].
    UnsuccessfulResponseDetailExtractor NONE = (_, _) -> Optional.empty();
    /// Extracts the `error` field of an [OAuth 2.0 error response](https://www.rfc-editor.org/rfc/rfc6749#section-5.2), a fixed code such as `invalid_grant`
    /// that names the reason for a rejection.
    UnsuccessfulResponseDetailExtractor OAUTH_ERROR_CODE = (_, body) -> Json.tryParse(body, JsonNode.class)
                                                                            .map(root -> root.path("error"))
                                                                            .filter(JsonNode::isTextual)
                                                                            .map(JsonNode::asText);

    /// @param statusCode the unsuccessful response's status code
    /// @param body       the unsuccessful response's body
    /// @return the part of `body` to carry in place of [RestClients#WITHHELD_BODY], or empty to carry [RestClients#WITHHELD_BODY]
    /// @implSpec The part returned must hold no personal data, and the method must not throw: a body that is not in the expected shape, as a proxy's error
    /// page is, must yield empty.
    Optional<String> extract(int statusCode, String body);
}
