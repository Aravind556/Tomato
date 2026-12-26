package com.tomato.live.support.service;

import java.util.List;
import java.util.stream.Collectors;
import org.springframework.stereotype.Component;

/**
 * The answer without an LLM: fixed sentences filled from {@link OrderFacts}. Used when no LLM is configured, when it
 * fails or is out of quota, and when {@link GroundingGuard} refuses what it wrote.
 */
@Component
public class AnswerTemplate {

    /** The tools whose data the answer for {@code intent} uses. */
    public List<String> tools(Intent intent) {
        return intent == Intent.WHY_LATE
                ? List.of(OrderTools.ORDER_STATUS, OrderTools.RIDER_AND_ETA, OrderTools.DELAY_ANALYSIS)
                : List.of(OrderTools.ORDER_STATUS, OrderTools.RIDER_AND_ETA);
    }

    public String answer(Intent intent, OrderFacts f) {
        StringBuilder out = new StringBuilder();
        if (intent == Intent.OTHER) {
            out.append("I can only help with the status and the delays of this order. "
                    + "For anything else, please contact our helpline. ");
        }
        out.append(OrderTools.meaning(f));
        out.append(arrival(f));
        if (f.late()) {
            out.append(f.finished() ? " It came " : " It is ").append(f.minutesLate()).append(" min late.");
        }
        if (intent == Intent.WHY_LATE) {
            out.append(why(f));
        }
        return out.toString();
    }

    /** When the order arrives: the live ETA, before that the promised time, "" when there is neither. */
    static String arrival(OrderFacts f) {
        if (f.etaMinutes() != null) {
            return " It should arrive in about " + f.etaMinutes() + " min.";
        }
        return f.minutesUntilPromised() == null ? "" : " It is promised within " + f.minutesUntilPromised() + " min.";
    }

    private static String why(OrderFacts f) {
        String reasons = f.delays().stream().map(DelayClassifier.Finding::detail).collect(Collectors.joining("; "));
        if (f.late()) {
            return reasons.isEmpty() ? " I have no recorded reason for the delay." : " Reason: " + reasons + ".";
        }
        String slowed = reasons.isEmpty() ? "" : " What has slowed it down: " + reasons + ".";
        return (f.finished() ? "" : " It is not late.") + slowed;
    }
}
