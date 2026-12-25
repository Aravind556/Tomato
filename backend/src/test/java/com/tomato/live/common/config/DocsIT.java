package com.tomato.live.common.config;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.testsupport.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import tools.jackson.databind.JsonNode;

class DocsIT extends IntegrationTestBase {

    @Test
    void docsServesSwaggerUiWithoutAuth() {
        ApiResponse docs = get("/docs", null);
        assertThat(docs.status()).isIn(200, 301, 302);

        String location = docs.headers().getFirst("Location");
        ApiResponse ui = docs.status() == 200 ? docs : get(location.replaceFirst("^https?://[^/]+", ""), null);
        assertThat(ui.status()).isEqualTo(200);
        assertThat(ui.raw()).containsIgnoringCase("swagger");
    }

    @Test
    void openApiSpecIsPublicAndDescribesTheApi() {
        ApiResponse res = get("/docs/openapi.json", null);

        assertThat(res.status()).isEqualTo(200);
        JsonNode spec = res.body();
        assertThat(spec.get("info").get("title").asString()).isEqualTo("Tomato Live API");
        JsonNode bearer = spec.get("components").get("securitySchemes").get("bearerAuth");
        assertThat(bearer.get("scheme").asString()).isEqualTo("bearer");
        assertThat(bearer.get("bearerFormat").asString()).isEqualTo("JWT");
        assertThat(names(spec.get("paths"))).contains("/api/eval/actors", "/api/auth/login",
                "/api/admin/invariants", "/api/admin/riders", "/api/admin/surge");
        assertThat(names(spec.get("paths"))).doesNotContain("/error");
        // Documented schemas use the same snake_case as the wire format.
        assertThat(names(spec.get("components").get("schemas").get("EvalActorsRequest").get("properties")))
                .contains("rider_capacity", "near");

        assertThat(get("/docs/openapi.json/swagger-config", null).status()).isEqualTo(200);
    }
}
