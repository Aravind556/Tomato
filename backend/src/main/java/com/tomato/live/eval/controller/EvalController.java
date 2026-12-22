package com.tomato.live.eval.controller;

import com.tomato.live.eval.dto.EvalDtos.EvalActorsRequest;
import com.tomato.live.eval.dto.EvalDtos.EvalActorsResponse;
import com.tomato.live.eval.service.EvalService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.security.SecurityRequirements;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import org.springframework.boot.autoconfigure.condition.ConditionalOnBooleanProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * Grader test hook. It is part of the deployed API (the grader calls it over HTTP), not test code.
 * Exists only when {@code EVAL_HOOKS_ENABLED=true}; otherwise the route is a 404.
 */
@RestController
@RequestMapping("/api/eval")
@ConditionalOnBooleanProperty(name = "app.eval.enabled")
@Tag(name = "Eval hooks")
public class EvalController {

    private final EvalService evalService;

    public EvalController(EvalService evalService) {
        this.evalService = evalService;
    }

    @PostMapping("/actors")
    @SecurityRequirements
    @Operation(summary = "Create test actors (riders, restaurants, customers) with tokens",
            description = "Riders are created online, within 2 km of `near`, and indexed in Redis GEO (if Redis fails right after creation, the call still succeeds and each rider is indexed on its first ping). "
                    + "Restaurants are placed within ~3 km of `near`. Counts default to 0 (max 1000), "
                    + "rider_capacity defaults to 2 (1..50).")
    public EvalActorsResponse createActors(@Valid @RequestBody(required = false) EvalActorsRequest request) {
        return evalService.createActors(request != null ? request
                : new EvalActorsRequest(null, null, null, null, null));
    }
}
