package com.tomato.live.support.service;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.ai.tool.annotation.Tool;

/**
 * The tools the LLM may call for one question. A new object per question, holding the facts of the one order the caller
 * was authorized for. No tool takes an argument, so "look up order X instead" has nothing to act on.
 */
public class OrderTools {

    public static final String ORDER_STATUS = "get_order_status";
    public static final String ORDER_TIMELINE = "get_order_timeline";
    public static final String RIDER_AND_ETA = "get_rider_location_and_eta";
    public static final String DELAY_ANALYSIS = "get_delay_analysis";

    private final OrderFacts facts;
    private final List<String> calls = new ArrayList<>();

    public OrderTools(OrderFacts facts) {
        this.facts = facts;
    }

    /** The tools the model has called so far, in order. */
    public List<String> calls() {
        return List.copyOf(calls);
    }

    @Tool(name = ORDER_STATUS,
            description = "Current status and payment status of the customer's order, and whether it is late.")
    public Map<String, Object> orderStatus() {
        calls.add(ORDER_STATUS);
        return status(facts);
    }

    @Tool(name = ORDER_TIMELINE, description = "What has happened to the order so far and how many minutes ago.")
    public Map<String, Object> orderTimeline() {
        calls.add(ORDER_TIMELINE);
        return timeline(facts);
    }

    @Tool(name = RIDER_AND_ETA,
            description = "How far the rider is from the next stop and in how many minutes the order arrives.")
    public Map<String, Object> riderLocationAndEta() {
        calls.add(RIDER_AND_ETA);
        return riderAndEta(facts);
    }

    @Tool(name = DELAY_ANALYSIS,
            description = "Why the order is late or slow: the recorded reasons, the most important first.")
    public Map<String, Object> delayAnalysis() {
        calls.add(DELAY_ANALYSIS);
        return delays(facts);
    }

    // ------------------------------------------------------------------ the data

    /** Every tool result of an order: all the numbers an answer may contain. */
    static List<Map<String, Object>> allResults(OrderFacts f) {
        return List.of(status(f), timeline(f), riderAndEta(f), delays(f));
    }

    private static Map<String, Object> status(OrderFacts f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("status", f.status().name());
        out.put("meaning", meaning(f));
        out.put("payment_status", f.paymentStatus().name());
        late(out, f);
        if (f.minutesUntilPromised() != null) {
            out.put("promised_within_minutes", f.minutesUntilPromised());
        }
        return out;
    }

    private static Map<String, Object> timeline(OrderFacts f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("steps", f.steps().stream().map(s -> Map.of("step", s.step(), "minutes_ago", s.minutesAgo()))
                .toList());
        out.put("offers_not_answered_by_riders", f.offersExpired());
        return out;
    }

    private static Map<String, Object> riderAndEta(OrderFacts f) {
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("rider_assigned", f.riderAssigned());
        out.put("eta_minutes", f.etaMinutes());
        if (f.etaMinutes() == null) {
            out.put("note", f.finished() ? "The order is finished, there is no ETA."
                    : "No live ETA: no rider with a known position is on the way.");
        } else {
            out.put("eta_note", "eta_minutes is when the order reaches the customer. When the rider reaches the restaurant"
                    + " is not known.");
            out.put("rider_heading_to", f.status() == OrderStatus.PICKED_UP ? "customer" : "restaurant");
            out.put("rider_distance_km", DelayClassifier.km(f.riderDistanceM()));
        }
        return out;
    }

    private static Map<String, Object> delays(OrderFacts f) {
        Map<String, Object> out = new LinkedHashMap<>();
        late(out, f);
        out.put("reasons", f.delays().stream().map(d -> Map.of("code", d.code().name(), "detail", d.detail()))
                .toList());
        return out;
    }

    private static void late(Map<String, Object> out, OrderFacts f) {
        out.put("is_late", f.late());
        if (f.late()) {
            out.put("minutes_late", f.minutesLate());
        }
    }

    /** The status in plain words; also the core sentence of {@link AnswerTemplate}. */
    static String meaning(OrderFacts f) {
        return switch (f.status()) {
            case PLACED -> f.paymentStatus() == PaymentStatus.PAID
                    ? "Your order is PLACED and paid. The restaurant still has to confirm it."
                    : "Your order is PLACED and waiting for payment.";
            case ACCEPTED -> "Your order is ACCEPTED and the restaurant is preparing it.";
            case READY -> f.riderAssigned()
                    ? "Your order is READY at the restaurant. A rider is assigned and will collect it."
                    : "Your order is READY at the restaurant and we are looking for a rider.";
            case PICKED_UP -> "Your order is PICKED_UP and the rider is on the way to you.";
            case DELIVERED -> "Your order was DELIVERED.";
            case CANCELLED -> "Your order was CANCELLED.";
        };
    }
}
