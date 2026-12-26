package com.tomato.live.support.dto;

import com.fasterxml.jackson.annotation.JsonAlias;
import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.support.service.DelayClassifier.Finding;
import com.tomato.live.support.service.DelayReason;
import com.tomato.live.support.service.Intent;
import com.tomato.live.support.service.OrderFacts;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/** Bodies of {@code POST /api/support/ask} and of the ops delay views. */
public final class SupportDtos {

    private SupportDtos() {
    }

    public record AskRequest(
            @NotNull @JsonAlias("orderId") UUID orderId,
            @NotBlank @Size(max = 500) @JsonAlias({"message", "query"}) String question) {
    }

    /** Who wrote the answer (CONTEXT.md §3): the LLM (checked against the data) or the fixed template. */
    public enum AnsweredBy { LLM, TEMPLATE }

    /** {@code grounding} is the order data the answer was checked against; {@code tool_calls} the tools that were run. */
    public record AskResponse(String answer, Intent intent, AnsweredBy answeredBy, Grounding grounding,
                              List<String> toolCalls) {
    }

    public record Grounding(OrderStatus status, Long etaSeconds, Long riderDistanceM, boolean late, Long minutesLate,
                            List<DelayReason> delayReasons) {

        public static Grounding of(OrderFacts f) {
            return new Grounding(f.status(), f.etaSeconds(), f.riderDistanceM(), f.late(), f.minutesLate(),
                    f.delays().stream().map(Finding::code).toList());
        }
    }

    /** {@code primary_reason} = the reason that cost the most time; null when nothing slowed the order down. */
    public record OrderDelay(UUID orderId, OrderStatus status, boolean late, Long minutesLate,
                             DelayReason primaryReason, List<ReasonView> reasons) {

        public static OrderDelay of(OrderFacts f) {
            return new OrderDelay(f.orderId(), f.status(), f.late(), f.minutesLate(),
                    f.delays().isEmpty() ? null : f.delays().getFirst().code(),
                    f.delays().stream().map(d -> new ReasonView(d.code(), d.minutes(), d.detail())).toList());
        }
    }

    public record ReasonView(DelayReason code, Long minutes, String detail) {
    }

    /** {@code by_reason} counts orders per primary reason. */
    public record DelaysResponse(int lateOrders, int atRiskOrders, Map<DelayReason, Long> byReason,
                                 List<OrderDelay> orders) {
    }
}
