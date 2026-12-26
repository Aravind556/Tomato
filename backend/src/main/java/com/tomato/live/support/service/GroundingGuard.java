package com.tomato.live.support.service;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.orders.entity.PaymentStatus;
import java.math.BigDecimal;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.regex.MatchResult;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;
import org.springframework.stereotype.Component;

/**
 * Checks an LLM answer against the order's facts before the customer sees it. The rules are deliberately strict: a
 * refused answer costs nothing, because the customer then gets the correct {@link AnswerTemplate} answer instead.
 * <ol>
 *   <li>The current status must be stated, and not as something still to come or not true.</li>
 *   <li>A status the order never had may only be mentioned as not (yet) reached.</li>
 *   <li>An earlier status must not be presented as the current one.</li>
 *   <li>Every number must be in the tool results; an arrival time must be the ETA (±2 min).</li>
 *   <li>Lateness, payment, rider assignment and causes must agree with the data.</li>
 *   <li>No claimed actions ("I told the rider") and no links: support only reads.</li>
 * </ol>
 * It knows words, not meaning: a false sentence in words no rule covers still passes.
 */
@Component
public class GroundingGuard {

    static final int MAX_LENGTH = 700;
    private static final long ETA_TOLERANCE_MIN = 2;

    /** How each status is worded. "On the way to the restaurant" is a rider before pickup, not PICKED_UP. */
    private static final Map<OrderStatus, Pattern> STATUS_WORDS = Map.of(
            OrderStatus.PLACED, regex("\\bplaced\\b"),
            OrderStatus.ACCEPTED, regex("\\baccepted\\b"),
            OrderStatus.READY, regex("\\bready\\b"),
            OrderStatus.PICKED_UP, regex("\\b(picked[ _-]?up|collected|out for delivery"
                    + "|(on (its|their|his|her|the) way|en route)\\b"
                    + "(?!\\s+(now\\s+)?to\\s+(the\\s+)?(restaurant|pick|collect|get))"
                    + "|\\bbringing (it|your|the)\\b|\\bhas your (food|order|meal)\\b|\\b(coming|heading) to you\\b)"),
            OrderStatus.DELIVERED, regex("\\b(delivered|arrived|handed over|dropped off|reached you"
                    + "|you(['’]ve| have)? received)\\b"),
            OrderStatus.CANCELLED, regex("\\bcancell?ed\\b"));

    private static final Pattern CLAUSE_END = regex("[.,;:!?\\n]|\\s[-–—]\\s|\\b(and|but|so|because)\\b");
    private static final Pattern NEGATED = regex("(\\bnot|n['’]t|\\bnever|\\bno|\\byet to)\\s+((yet|longer)\\s+)?(been\\s+|be\\s+)?$"
            + "|\\bno\\s+(\\w+\\s+)?(rider|driver|courier)\\b");
    private static final Pattern TO_COME = regex(
            "\\b(once|until|when|before|if|as soon as|will be|to be|should be|can be|waiting)\\b|['’]ll be\\b"
                    + "|\\bgetting (it|(your|the) \\w+)\\s+$");
    /** "Once the restaurant has accepted it" is still to come, "when it was accepted" is not. */
    private static final Pattern CONDITION = regex(
            "\\b(once|until|when|before|if|as soon as)\\b(?!.*\\b(was|were|had|became|got)\\b)");
    private static final Pattern BEING = regex("\\bbeing\\s+$");
    private static final Pattern HAPPENED = regex("\\b(was|were|has|have|had|became|got)\\b");
    private static final Pattern PRESENT = regex(
            "(\\bis|\\bare|['’]s|\\bstatus:?|\\bcurrently|\\bnow|\\bstill)\\s+"
                    + "((currently|now|still|marked|in|at|as|the)\\s+)*$");

    private static final Pattern NUMBER = regex("\\d+(?:[.,:]\\d+)*");
    private static final Pattern NUMBER_WORD = regex("\\b(an?|half|one|two|three|four|five|six|seven|eight|nine|ten"
            + "|eleven|twelve|fifteen|twenty|thirty|forty|fifty|sixty|few|couple of|several)"
            + "([ -](one|two|three|four|five|six|seven|eight|nine))?( more)?[ -](min(ute)?s?|hours?|seconds?|moments?|riders|offers|times|km"
            + "|kilomet\\w+)\\b");
    private static final Pattern OTHER_TIME_UNIT = regex("\\d\\s*(h|hrs?|hours?|s|secs?|seconds?|days?|am|pm)\\b");
    private static final Pattern DATA_NUMBER = regex("\\d+(?:\\.\\d+)?");

    private static final Pattern ARRIVAL = regex(
            "\\b(arriv\\w*|eta|reach(es)? you|with you|at your|be there|be delivered|be here|get to you|delivery (in|within|time)"
                    + "|(get|have|expect) (it|your|delivery)|takes?|expected (in|within)|min(ute)?s? (away|to go|left))\\b");
    private static final Pattern MINUTES = regex("(\\d+)[ -]?min(?:ute)?s?\\b(?!\\s+(late|ago|behind|over|overdue|more|past|after))");
    private static final Pattern AT_RESTAURANT = regex(
            "\\b(arriv\\w*|reach\\w*|get|gets|be|away|heading)\\b.*\\brestaurant\\b");
    private static final Pattern PROMISE = regex("\\bpromis\\w*");
    private static final Pattern WILL_COME = regex("\\b(will|should|going to|expected to)\\s+(?!not\\b|never\\b|no\\b)(\\w+\\s+){0,3}"
            + "(arrive|reach|deliver|delivered|be there|be with)\\b|\\barriving\\b|\\bis (being )?prepar");

    /** Up to four words between a subject and its verb, none of which denies it or puts it into the future. */
    private static final String WORDS = "(?:\\s+(?!(?:not|never|no|yet|will|be|to|should|can|must|once|until|when|before"
            + "|if|and|but|or)\\b|\\w+n['’]t\\b|\\w+['’]ll\\b)[\\w'’]+){0,4}\\s+";
    private static final String RIDER = "(?:rider|driver|courier|delivery (?:partner|person))";

    private static final Pattern SAYS_LATE = regex(
            "(\\bis|\\bare|['’]s|\\bwas|\\b(has|have) been|\\bgot)\\s+((?!not\\b|never\\b|\\S*n['’]t\\b)\\S+\\s+){0,3}(late|delayed|overdue|behind schedule)\\b");
    private static final Pattern SAYS_ON_TIME = regex(
            "(\\bnot|n['’]t|\\bnever)\\s+(\\w+\\s+)?(late|delayed|overdue)\\b|\\bon (time|schedule|track)\\b"
                    + "|\\b(no|without( an?y?)?)\\s+(\\w+\\s+)?delays?\\b");
    private static final Pattern SAYS_DELAY = regex(
            "\\bthere(['’]s| is| was| has been) (an?|some)\\s+(\\w+\\s+)?delay\\b");
    private static final Pattern MINUTES_LATE = regex("(\\d+)[ -]?min(?:ute)?s?\\s+(?:late|overdue|behind)\\b"
            + "|\\b(?:late|delayed|overdue) by (?:about )?(\\d+)");
    private static final Pattern PREPARING = regex(
            "(\\bis|\\bare|['’]s|\\bstill|\\bcurrently)\\s+((now|currently|still)\\s+)?(being (prepared|cooked)|preparing|cooking"
                    + "|getting (it|(your|the) \\w+) ready)\\b");
    private static final Pattern COOKED = regex("\\b(food|meal|order|dish|dishes)" + WORDS
            + "(?<!being )(cooked|prepared|finished)\\b");
    private static final Pattern CONFIRMED = regex("\\brestaurant" + WORDS + "(confirmed|approved)\\b"
            + "|\\b(confirmed|approved) by the restaurant\\b");
    private static final Pattern PAID = regex("\\bpayment" + WORDS
            + "(received|confirmed|successful|completed?|through|accepted)\\b|\\bpaid\\b|\\breceived (your|the) payment\\b");
    private static final Pattern RIDER_ASSIGNED = regex("\\b" + RIDER + WORDS + "assigned\\b"
            + "|\\b(your|the) " + RIDER + " is\\b|\\bassigned (an? |your )?" + RIDER + "\\b");
    private static final Pattern NO_RIDER = regex(
            "\\b(no|finding|find|looking for|searching for|waiting for)\\s+(?!(the|your)\\b)(an?\\s+)?(\\w+\\s+)?" + RIDER + "\\b");
    /** True of the past when NO_RIDER_AVAILABLE is a recorded reason, also after a rider was found. */
    private static final Pattern NO_RIDER_THEN = regex("\\bno\\s+(\\w+\\s+)?" + RIDER + "\\s+(was|were)\\b");
    /** Nothing in our data can support these. */
    private static final Pattern UNKNOWABLE = regex("\\b(traffic|weather|rain\\w*|storm|accident|crash|breakdown"
            + "|puncture|flat tyre|roadworks?|refund\\w*|compensat\\w*|coupon|voucher|discount)\\b");
    private static final Pattern CAUSE = regex("\\b(?:because(?: of)?|due to|caused by|owing to)\\s+([^.!?\\n]+)");
    private static final Pattern WORD = regex("[a-z]{4,}");
    /** First four letters of words that say nothing about which cause is meant ("the rider was slow"). */
    private static final Set<String> VAGUE = Set.of("ride", "driv", "rest", "orde", "your", "minu", "time", "took",
            "need", "more", "than", "that", "this", "with", "from", "have", "been", "were", "they", "very", "late",
            "slow", "long", "lost", "dela", "stil");
    /** Support only reads data: it cannot have told anybody anything. */
    private static final Pattern ACTION = regex("\\b(I|we)(['’]ve|['’]ll)?(\\s+(have|will|just|already|now|also))*\\s+"
            + "((told|tell)(?! you\\b)|contact(ed)?|call(ed)?|ask(ed)?|inform(ed)?|notify|notified|message[d]?"
            + "|escalated?|alert(ed)?|remind(ed)?"
            + "|updated|changed|sped|arranged|cancelled)\\b");
    private static final Pattern LINK = regex("https?:|\\bwww\\.|\\S@\\S|\\b[\\w-]+\\.(com|net|org|io|app)\\b");

    private static Pattern regex(String regex) {
        return Pattern.compile(regex, Pattern.CASE_INSENSITIVE);
    }

    /** The answer as plain text: the customer's app does not render markdown. */
    static String clean(String answer) {
        return answer == null ? "" : answer.replaceAll("[*`\"“”]", "").trim();
    }

    /** Empty when the answer may be sent, else why not (for the log). */
    public Optional<String> violation(String answer, OrderFacts facts, String toolResults) {
        String text = clean(answer);
        if (text.isEmpty() || text.length() > MAX_LENGTH) {
            return Optional.of("LENGTH");
        }
        return statusViolation(text, facts)
                .or(() -> numberViolation(text, facts, toolResults))
                .or(() -> claimViolation(text, facts));
    }

    // ------------------------------------------------------------------ status

    private static Optional<String> statusViolation(String text, OrderFacts facts) {
        boolean stated = false;
        for (OrderStatus status : OrderStatus.values()) {
            Matcher m = STATUS_WORDS.get(status).matcher(text);
            while (m.find()) {
                String before = clauseBefore(text, m.start());
                boolean negated = NEGATED.matcher(before).find();
                boolean toCome = !negated && toCome(before);
                if (status == OrderStatus.DELIVERED && facts.status() == OrderStatus.PICKED_UP
                        && BEING.matcher(before).find()) {
                    continue; // "is being delivered" is what PICKED_UP means
                }
                if (status == facts.status()) {
                    if (negated || toCome) {
                        return Optional.of("STATUS_DENIED_" + status);
                    }
                    stated = true;
                } else if (facts.reached().contains(status)) {
                    if (negated || toCome || PRESENT.matcher(before).find()) {
                        return Optional.of("STATUS_OUTDATED_" + status);
                    }
                } else if (!negated && (!toCome || facts.finished())) {
                    return Optional.of("STATUS_INVENTED_" + status);
                }
            }
        }
        if (!stated) {
            return Optional.of("STATUS_MISSING");
        }
        if (facts.finished() && WILL_COME.matcher(text).find()) {
            return Optional.of("FINISHED_ORDER_STILL_COMING");
        }
        if (facts.status() != OrderStatus.ACCEPTED && PREPARING.matcher(text).find()) {
            return Optional.of("STATUS_OUTDATED_PREPARING");
        }
        return Optional.empty();
    }

    private static boolean toCome(String before) {
        return CONDITION.matcher(before).find()
                || (TO_COME.matcher(before).find() && !HAPPENED.matcher(before).find());
    }

    /** Whether the text states this as a fact: neither denied nor still to come. */
    private static boolean claims(Pattern pattern, String text) {
        return pattern.matcher(text).results().anyMatch(r -> {
            String before = clauseBefore(text, r.start());
            return !NEGATED.matcher(before).find() && !toCome(before);
        });
    }

    /** The words between the start of the clause and {@code index}. */
    private static String clauseBefore(String text, int index) {
        String head = text.substring(0, index);
        Matcher m = CLAUSE_END.matcher(head);
        int start = 0;
        while (m.find()) {
            start = m.end();
        }
        return head.substring(start);
    }

    // ------------------------------------------------------------------ numbers

    private static Optional<String> numberViolation(String text, OrderFacts facts, String toolResults) {
        if (NUMBER_WORD.matcher(text).find() || OTHER_TIME_UNIT.matcher(text).find()) {
            return Optional.of("NUMBER_UNCHECKABLE"); // the tools give minutes and digits only
        }
        Set<BigDecimal> known = DATA_NUMBER.matcher(toolResults).results()
                .map(r -> new BigDecimal(r.group()).stripTrailingZeros()).collect(Collectors.toSet());
        boolean arrivalStated = false;
        for (String sentence : text.split("(?<=[.!?])\\s+|\\n")) {
            Matcher m = MINUTES.matcher(sentence);
            while (m.find()) {
                if (AT_RESTAURANT.matcher(clauseAround(m, sentence)).find()) {
                    return Optional.of("ETA_OF_THE_RIDER"); // the ETA is the order's, at the customer's door
                }
                if (isEta(m.group(1), facts)) {
                    arrivalStated = true;
                } else if (!isPromise(m.group(1), sentence, facts) && !isDelay(m, sentence, facts)) {
                    return Optional.of("ETA_INVENTED");
                }
            }
        }
        Matcher m = NUMBER.matcher(text);
        while (m.find()) {
            String number = m.group();
            boolean plain = DATA_NUMBER.matcher(number).matches(); // not a clock time, range or 1,000
            if (!plain || (!known.contains(new BigDecimal(number).stripTrailingZeros())
                    && !(arrivalStated && isEta(number, facts)))) {
                return Optional.of("NUMBER_INVENTED");
            }
        }
        return Optional.empty();
    }

    /** Whether an accepted answer already says when the order arrives (the ETA, or the promise while there is no ETA). */
    public boolean statesArrival(String answer, OrderFacts facts) {
        for (String sentence : clean(answer).split("(?<=[.!?])\\s+|\\n")) {
            if (ARRIVAL.matcher(sentence).find() || PROMISE.matcher(sentence).find()) {
                Matcher m = MINUTES.matcher(sentence);
                while (m.find()) {
                    if (facts.etaMinutes() != null ? isEta(m.group(1), facts)
                            : isPromise(m.group(1), sentence, facts)) {
                        return true;
                    }
                }
            }
        }
        return false;
    }

    private static boolean isEta(String number, OrderFacts facts) {
        return facts.etaMinutes() != null && number.length() <= 4 && !number.contains(".")
                && Math.abs(Long.parseLong(number) - facts.etaMinutes()) <= ETA_TOLERANCE_MIN;
    }

    /** "The restaurant took 8 min to confirm": minutes of a recorded reason, in a clause that is not about arriving. */
    private static boolean isDelay(MatchResult minutes, String sentence, OrderFacts facts) {
        return !ARRIVAL.matcher(clauseAround(minutes, sentence)).find()
                && facts.delays().stream().anyMatch(d -> minutes.group(1).equals(String.valueOf(d.minutes())));
    }

    private static String clauseAround(MatchResult match, String sentence) {
        String rest = sentence.substring(match.start());
        Matcher end = CLAUSE_END.matcher(rest);
        return clauseBefore(sentence, match.start()) + (end.find() ? rest.substring(0, end.start()) : rest);
    }

    private static boolean isPromise(String number, String sentence, OrderFacts facts) {
        return facts.minutesUntilPromised() != null && PROMISE.matcher(sentence).find()
                && number.equals(facts.minutesUntilPromised().toString());
    }

    // ------------------------------------------------------------------ other claims

    private static Optional<String> claimViolation(String text, OrderFacts facts) {
        if (facts.late() ? SAYS_ON_TIME.matcher(text).find()
                : SAYS_LATE.matcher(text).find() || (facts.delays().isEmpty() && SAYS_DELAY.matcher(text).find())) {
            return Optional.of("LATENESS_WRONG");
        }
        if (MINUTES_LATE.matcher(text).results().map(r -> r.group(1) == null ? r.group(2) : r.group(1))
                .anyMatch(minutes -> !minutes.equals(String.valueOf(facts.minutesLate())))) {
            return Optional.of("LATENESS_WRONG");
        }
        if (facts.riderAssigned() ? deniesTheRider(text, facts) : claims(RIDER_ASSIGNED, text)) {
            return Optional.of("RIDER_WRONG");
        }
        if (facts.paymentStatus() != PaymentStatus.PAID && claims(PAID, text)) {
            return Optional.of("PAYMENT_INVENTED");
        }
        if (!facts.reached().contains(OrderStatus.ACCEPTED) && claims(CONFIRMED, text)) {
            return Optional.of("STATUS_INVENTED_ACCEPTED");
        }
        if (!facts.reached().contains(OrderStatus.READY) && !facts.finished() && claims(COOKED, text)) {
            return Optional.of("STATUS_INVENTED_READY");
        }
        if (UNKNOWABLE.matcher(text).find() || !causesAreRecorded(text, facts)) {
            return Optional.of("CAUSE_INVENTED");
        }
        if (ACTION.matcher(text).find()) {
            return Optional.of("ACTION_INVENTED");
        }
        return LINK.matcher(text).find() ? Optional.of("LINK") : Optional.empty();
    }

    private static boolean deniesTheRider(String text, OrderFacts facts) {
        boolean noneAtFirst = facts.delays().stream().anyMatch(d -> d.code() == DelayReason.NO_RIDER_AVAILABLE);
        return NO_RIDER.matcher(noneAtFirst ? NO_RIDER_THEN.matcher(text).replaceAll("") : text).find();
    }

    /** What follows "because" must share a telling word with a recorded reason or with the current status. */
    private static boolean causesAreRecorded(String text, OrderFacts facts) {
        Set<String> recorded = facts.delays().stream().map(d -> d.code().name().replace('_', ' ') + " " + d.detail())
                .flatMap(GroundingGuard::tellingWords).collect(Collectors.toSet());
        tellingWords(OrderTools.meaning(facts)).forEach(recorded::add);
        if (!facts.riderAssigned()) {
            tellingWords("assigned known position").forEach(recorded::add); // "no ETA, because no rider is assigned"
        }
        return CAUSE.matcher(text).results().allMatch(r -> tellingWords(r.group(1)).anyMatch(recorded::contains));
    }

    /** By their first four letters, so that "preparation" matches PREP and "confirming" matches "confirm". */
    private static Stream<String> tellingWords(String text) {
        return WORD.matcher(text).results().map(r -> r.group().substring(0, 4).toLowerCase(Locale.ROOT))
                .filter(w -> !VAGUE.contains(w));
    }
}
