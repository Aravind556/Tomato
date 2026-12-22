package com.tomato.live.common.error;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.common.security.Role;
import com.tomato.live.testsupport.IntegrationTestBase;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import tools.jackson.databind.JsonNode;

class ErrorHandlingIT extends IntegrationTestBase {

    @Test
    void malformedJsonIs400ValidationFailed() {
        ApiResponse res = post("/api/auth/login", null, "{\"email\": ");

        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
    }

    @Test
    void beanValidationListsFieldErrors() {
        ApiResponse res = post("/api/auth/login", null, "{\"email\":\"\"}");

        assertErrorEnvelope(res, 400, "VALIDATION_FAILED");
        List<String> fields = new ArrayList<>();
        res.error().get("details").get("fields").forEach(f -> {
            fields.add(f.get("field").asString());
            assertThat(f.get("message").asString()).isNotBlank();
        });
        assertThat(fields).contains("email", "password");
    }

    @Test
    void unknownRouteIs404Envelope() {
        String token = tokenFor(UUID.randomUUID(), Role.CUSTOMER);

        assertErrorEnvelope(get("/api/does-not-exist", token), 404, "NOT_FOUND");
        assertErrorEnvelope(get("/api/admin/nothing-here", tokenFor(UUID.randomUUID(), Role.ADMIN)), 404, "NOT_FOUND");
    }

    @Test
    void wrongMethodIs405EnvelopeWithAllowHeader() {
        ApiResponse res = request(HttpMethod.DELETE, "/api/admin/invariants", tokenFor(UUID.randomUUID(), Role.ADMIN),
                null, Map.of());

        assertErrorEnvelope(res, 405, "METHOD_NOT_ALLOWED");
        assertThat(res.headers().getFirst("Allow")).contains("GET");
    }

    @Test
    void unsupportedContentTypeIs415Envelope() {
        ApiResponse res = request(HttpMethod.POST, "/api/auth/login", null, "email=a",
                Map.of("Content-Type", "text/plain"));

        assertErrorEnvelope(res, 415, "UNSUPPORTED_MEDIA_TYPE");
    }

    @Test
    void unsupportedAcceptOnAJsonRouteIs406EnvelopeInJson() {
        ApiResponse res = request(HttpMethod.GET, "/api/admin/invariants", tokenFor(UUID.randomUUID(), Role.ADMIN),
                null, Map.of("Accept", "application/xml"));

        assertErrorEnvelope(res, 406, "NOT_ACCEPTABLE");
        assertThat(res.headers().getContentType().toString()).startsWith("application/json");
    }

    /**
     * D11: the grader may POST JSON without a Content-Type. Such a body is read as JSON on the contract
     * routes, while an explicit wrong type still gets 415. Sent with the JDK client directly because
     * RestClient would add a Content-Type for a String body.
     */
    @Test
    void postWithoutContentTypeIsReadAsJsonButAWrongExplicitTypeIs415() throws Exception {
        HttpResponse<String> login = rawPost("/api/auth/login",
                json(Map.of("email", ADMIN_EMAIL, "password", ADMIN_PASSWORD)), null);
        assertThat(login.statusCode()).as(login.body()).isEqualTo(200);
        assertThat(jsonMapper.readTree(login.body()).get("token").asString()).isNotBlank();

        HttpResponse<String> eval = rawPost("/api/eval/actors",
                "{\"riders\":2,\"customers\":1,\"near\":{\"lat\":12.9716,\"lng\":77.5946},\"rider_capacity\":3}", null);
        assertThat(eval.statusCode()).as(eval.body()).isEqualTo(200);
        JsonNode body = jsonMapper.readTree(eval.body());
        assertThat(body.get("riders")).hasSize(2);
        assertThat(body.get("riders").get(0).get("capacity").asInt()).isEqualTo(3);
        assertThat(body.get("customers")).hasSize(1);

        // Malformed JSON without a Content-Type is still a 400 (it was read as JSON), not a 415.
        HttpResponse<String> malformed = rawPost("/api/auth/login", "{\"email\": ", null);
        assertThat(malformed.statusCode()).isEqualTo(400);
        assertThat(jsonMapper.readTree(malformed.body()).get("error").get("code").asString())
                .isEqualTo("VALIDATION_FAILED");

        HttpResponse<String> xml = rawPost("/api/auth/login", "<login/>", "text/xml");
        assertThat(xml.statusCode()).isEqualTo(415);
        assertThat(xml.headers().firstValue("Content-Type")).hasValueSatisfying(
                ct -> assertThat(ct).startsWith("application/json"));
        assertThat(jsonMapper.readTree(xml.body()).get("error").get("code").asString())
                .isEqualTo("UNSUPPORTED_MEDIA_TYPE");
    }

    private HttpResponse<String> rawPost(String path, String body, String contentType) throws Exception {
        HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create("http://localhost:" + port + path))
                .version(HttpClient.Version.HTTP_1_1)
                .POST(HttpRequest.BodyPublishers.ofString(body));
        if (contentType != null) {
            builder.header("Content-Type", contentType);
        }
        try (HttpClient client = HttpClient.newHttpClient()) {
            HttpResponse<String> res = client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
            assertThat(res.request().headers().firstValue("Content-Type"))
                    .isEqualTo(Optional.ofNullable(contentType));
            return res;
        }
    }
}
