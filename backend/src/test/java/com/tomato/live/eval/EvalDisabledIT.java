package com.tomato.live.eval;

import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.eval.controller.EvalController;
import com.tomato.live.testsupport.IntegrationTestBase;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationContext;
import org.springframework.test.context.TestPropertySource;

@TestPropertySource(properties = "app.eval.enabled=false")
class EvalDisabledIT extends IntegrationTestBase {

    @Autowired
    ApplicationContext context;

    @Test
    void evalRouteIsA404EnvelopeWhenDisabled() {
        ApiResponse res = post("/api/eval/actors", null, """
                {"riders":1,"near":{"lat":12.9716,"lng":77.5946}}
                """);

        assertErrorEnvelope(res, 404, "NOT_FOUND");
        assertThat(context.getBeanNamesForType(EvalController.class)).isEmpty();
        assertThat(jdbc.sql("SELECT count(*) FROM riders").query(Long.class).single()).isZero();
    }
}
