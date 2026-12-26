package com.tomato.live.support.controller;

import com.tomato.live.common.security.AuthUser;
import com.tomato.live.support.dto.SupportDtos.AskRequest;
import com.tomato.live.support.dto.SupportDtos.AskResponse;
import com.tomato.live.support.dto.SupportDtos.DelaysResponse;
import com.tomato.live.support.dto.SupportDtos.OrderDelay;
import com.tomato.live.support.service.SupportService;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

/** AI support for customers and the delay reasons for ops. */
@RestController
@Tag(name = "Support")
public class SupportController {

    private final SupportService support;

    public SupportController(SupportService support) {
        this.support = support;
    }

    @PostMapping("/api/support/ask")
    @Operation(summary = "Ask \"where is my order?\" or \"why is it late?\" (the order's customer, or admin)",
            description = "Body: `order_id`, `question` (max 500 characters). The answer is built from real order data "
                    + "through tool calls and checked against it; `grounding` is that data. `answered_by` is `LLM`, or "
                    + "`TEMPLATE` when no LLM is configured, it failed, or its text did not match the data. "
                    + "429 RATE_LIMITED above the per-caller limit.")
    public AskResponse ask(@AuthenticationPrincipal AuthUser caller, @Valid @RequestBody AskRequest request) {
        return support.ask(caller, request.orderId(), request.question());
    }

    @GetMapping("/api/orders/{id}/delay")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Delay reasons of one order (admin)")
    public OrderDelay delay(@PathVariable UUID id) {
        return support.delay(id);
    }

    @GetMapping("/api/admin/delays")
    @PreAuthorize("hasRole('ADMIN')")
    @Operation(summary = "Unfinished orders that are late or slowed down, with classified reasons (admin)",
            description = "Looks at the 500 unfinished orders with the earliest promised time (`app.support.max-listed`); "
                    + "the counts cover only these. Orders still unpaid at their promised time are left out.")
    public DelaysResponse delays() {
        return support.delays();
    }
}
