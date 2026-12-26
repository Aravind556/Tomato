package com.tomato.live.support.service;

import static com.tomato.live.support.service.FactsFixture.facts;
import static org.assertj.core.api.Assertions.assertThat;

import com.tomato.live.orders.entity.OrderStatus;
import com.tomato.live.support.service.DelayClassifier.Finding;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import tools.jackson.databind.json.JsonMapper;

/** The guard between the LLM and the customer: no invented status, ETA, number or cause gets through. */
class GroundingGuardTest {

    private static final Finding SLOW_KITCHEN =
            new Finding(DelayReason.PREP_OVERRUN, 9L, "the kitchen needed 9 min more than planned");

    private final GroundingGuard guard = new GroundingGuard();
    private final JsonMapper json = JsonMapper.builder().build();

    private Optional<String> check(String answer, OrderFacts facts) {
        return guard.violation(answer, facts, json.writeValueAsString(OrderTools.allResults(facts)));
    }

    // ---------------------------------------------------------------- invented or outdated status

    @ParameterizedTest
    @ValueSource(strings = {
            "Your order has been DELIVERED. Enjoy!",
            "Your order is PICKED_UP. Actually it was delivered.",
            "Good news: it is PICKED_UP and has already arrived.",
            "Your order is PICKED_UP, but it has been cancelled.",
            "It is not late, your order PICKED_UP was delivered."
    })
    void aStatusTheOrderNeverHadIsRefused(String answer) {
        assertThat(check(answer, facts(OrderStatus.PICKED_UP, true, null, 12L))).get().asString()
                .startsWith("STATUS_INVENTED");
    }

    @Test
    void anEarlierStatusAsTheCurrentOneIsRefused() {
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, null, 12L);
        assertThat(check("Your order is READY and will be picked up soon.", facts)).isPresent();
        assertThat(check("It is PICKED_UP. Your food is still being prepared.", facts)).isPresent();
        assertThat(check("Your order was accepted, was ready and is now PICKED_UP.", facts)).isEmpty();
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "PICKED_UP | It has not been picked up yet.",
            "DELIVERED | It has not been delivered yet.",
            "DELIVERED | Your order was DELIVERED and will arrive soon.",
            "CANCELLED | Your order was CANCELLED but will be delivered later.",
            "ACCEPTED  | We will let you know.",
            "ACCEPTED  | Your order will be accepted soon.",
            "READY     | Your order is READY and the rider is on the way to you."
    })
    void aDeniedMissingOrContradictedStatusIsRefused(OrderStatus status, String answer) {
        assertThat(check(answer, facts(status, status != OrderStatus.ACCEPTED, null, null))).isPresent();
    }

    // ---------------------------------------------------------------- numbers

    @Test
    void theEtaMayBeTwoMinutesOffButNotMore() {
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, null, 12L);
        assertThat(check("It is PICKED_UP and should arrive in about 12 minutes.", facts)).isEmpty();
        assertThat(check("It is PICKED_UP and should arrive in about 14 minutes.", facts)).isEmpty();
        assertThat(check("It is PICKED_UP and should arrive in about 15 minutes.", facts)).contains("ETA_INVENTED");
        assertThat(check("It is PICKED_UP. The rider is 1.8 km away.", facts)).isEmpty();
        assertThat(check("It is PICKED_UP. The rider is 0.3 km away.", facts)).contains("NUMBER_INVENTED");
    }

    @ParameterizedTest
    @ValueSource(strings = {
            "It is PICKED_UP and arrives in five minutes.", "It is PICKED_UP and arrives in 12 hours.",
            "It is PICKED_UP and arrives at 12:12.", "It is PICKED_UP and arrives in a few minutes."
    })
    void timesThatCannotBeCheckedAreRefused(String answer) {
        assertThat(check(answer, facts(OrderStatus.PICKED_UP, true, null, 12L))).isPresent();
    }

    @Test
    void withoutALiveEtaOnlyThePromiseMayBeQuoted() {
        OrderFacts facts = facts(OrderStatus.ACCEPTED, false, null, null); // promised within 22 min
        assertThat(check("Your order is ACCEPTED and will arrive in 22 minutes.", facts)).contains("ETA_INVENTED");
        assertThat(check("Your order is ACCEPTED. We promised it will arrive within 22 minutes.", facts)).isEmpty();
    }

    // ---------------------------------------------------------------- lateness, rider, causes

    @Test
    void latenessMustAgreeWithTheData() {
        OrderFacts late = facts(OrderStatus.PICKED_UP, true, 7L, 12L, SLOW_KITCHEN);
        OrderFacts onTime = facts(OrderStatus.PICKED_UP, true, null, 12L);
        String saysLate = "Your order is PICKED_UP and is running late.";
        String saysOnTime = "Your order is PICKED_UP and is not late.";
        assertThat(check(saysLate, late)).isEmpty();
        assertThat(check(saysOnTime, late)).contains("LATENESS_WRONG");
        assertThat(check(saysOnTime, onTime)).isEmpty();
        assertThat(check(saysLate, onTime)).contains("LATENESS_WRONG");
    }

    @Test
    void causesAndRidersMustBeInTheData() {
        OrderFacts late = facts(OrderStatus.PICKED_UP, true, 7L, 12L, SLOW_KITCHEN);
        assertThat(check("Your order is PICKED_UP. It is 7 min late: the kitchen needed 9 min more than planned.",
                late)).isEmpty();
        assertThat(check("Your order is PICKED_UP. It is 7 min late because the kitchen needed more time.", late))
                .isEmpty();
        assertThat(check("Your order is PICKED_UP. It is 7 min late because of heavy traffic.", late))
                .contains("CAUSE_INVENTED");
        assertThat(check("Your order is READY and a rider is assigned.", facts(OrderStatus.READY, false, null, null)))
                .contains("RIDER_WRONG");
        assertThat(check("Your order is READY and we are looking for a rider.",
                facts(OrderStatus.READY, true, null, 20L))).contains("RIDER_WRONG");
    }

    @Test
    void emptyAndEndlessAnswersAreRefused() {
        OrderFacts facts = facts(OrderStatus.PLACED, false, null, null);
        assertThat(check(null, facts)).contains("LENGTH");
        assertThat(check(" ", facts)).contains("LENGTH");
        assertThat(check("Your order is PLACED. ".repeat(60), facts)).contains("LENGTH");
    }

    // ---------------------------------------------------------------- good answers must pass

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "PLACED    | Your order is PLACED. It has not been accepted yet.",
            "ACCEPTED  | Your order is ACCEPTED and the restaurant is preparing it. A rider is found once it is ready.",
            "READY     | Your order is **READY** at the restaurant, and we are looking for a rider.",
            "PICKED_UP | Your order has been picked up and is on its way to you! It has not been delivered yet.",
            "DELIVERED | Your order was delivered.",
            "CANCELLED | Your order was CANCELLED, so it will not be delivered. I do not know why."
    })
    void truthfulAnswersPass(OrderStatus status, String answer) {
        assertThat(check(answer, facts(status, status.ordinal() >= OrderStatus.PICKED_UP.ordinal(), null, null)))
                .isEmpty();
    }

    static Stream<Arguments> everySituation() {
        return Stream.of(OrderStatus.values()).flatMap(status -> Stream.of(true, false).flatMap(rider ->
                Stream.of(true, false).flatMap(late -> Stream.of(Intent.values())
                        .map(intent -> Arguments.of(status, rider, late, intent)))));
    }

    /** The template and the guard must agree on what is true, in every state. */
    @ParameterizedTest
    @MethodSource("everySituation")
    void theTemplateAnswerAlwaysPassesTheGuard(OrderStatus status, boolean rider, boolean late, Intent intent) {
        boolean hasRider = rider || status == OrderStatus.PICKED_UP; // nobody picks up without a rider
        boolean onTheRoad = hasRider && (status == OrderStatus.READY || status == OrderStatus.PICKED_UP);
        OrderFacts facts = facts(status, hasRider, late ? 7L : null, onTheRoad ? 12L : null, SLOW_KITCHEN);
        String answer = new AnswerTemplate().answer(intent, facts);
        assertThat(check(answer, facts)).as(answer).isEmpty();
        assertThat(answer).contains(status.name());
        assertThat(answer.contains("helpline")).isEqualTo(intent == Intent.OTHER);
    }

    @Test
    void toolResultsNeverContainTheOrderId() {
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, 7L, 12L, SLOW_KITCHEN);
        assertThat(json.writeValueAsString(OrderTools.allResults(facts))).contains("PICKED_UP", "PREP_OVERRUN")
                .doesNotContain(facts.orderId().toString());
    }

    // ---------------------------------------------------------------- the arrival time is always in the answer

    @ParameterizedTest
    @CsvSource(delimiter = '|', nullValues = "-", value = {
            // ETA 12 min, promised within 22 min
            "PICKED_UP | - | 12 | true  | It is PICKED_UP and should arrive in about 12 minutes.",
            "PICKED_UP | - | 12 | true  | It is PICKED_UP. ETA: 13 min.",
            "PICKED_UP | - | 12 | false | It is PICKED_UP. It is promised within 22 min.",
            "PICKED_UP | - | 12 | false | It is PICKED_UP. The rider is 1.8 km away.",
            "PICKED_UP | - | 12 | false | It is PICKED_UP and will arrive.",
            // no ETA, promised within 22 min
            "ACCEPTED  | - | -  | true  | It is ACCEPTED. We promised it within 22 minutes.",
            "ACCEPTED  | - | -  | false | It is ACCEPTED, and we keep what we promised.",
            "ACCEPTED  | - | -  | false | It is ACCEPTED and the restaurant is preparing it.",
            // late without an ETA: the promise is over
            "ACCEPTED  | 7 | -  | false | It is ACCEPTED and 7 min late."
    })
    void aStatedArrivalIsRecognized(OrderStatus status, Long late, Long eta, boolean stated, String answer) {
        OrderFacts facts = facts(status, status == OrderStatus.PICKED_UP, late, eta);
        assertThat(check(answer, facts)).as("a test with a refused answer proves nothing").isEmpty();
        assertThat(guard.statesArrival(answer, facts)).isEqualTo(stated);
    }

    @Test
    void theArrivalSentenceIsTheEtaElseThePromiseElseNothing() {
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.PICKED_UP, true, null, 12L)))
                .isEqualTo(" It should arrive in about 12 min.");
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.PICKED_UP, true, 7L, 12L)))
                .as("a late order still has an ETA").isEqualTo(" It should arrive in about 12 min.");
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.ACCEPTED, false, null, null)))
                .isEqualTo(" It is promised within 22 min.");
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.ACCEPTED, false, 7L, null))).isEmpty();
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.DELIVERED, true, null, null))).isEmpty();
        assertThat(AnswerTemplate.arrival(facts(OrderStatus.CANCELLED, false, null, null))).isEmpty();
    }

    /** What SupportService sends when the model left the arrival out is itself grounded, and is not appended twice. */
    @ParameterizedTest
    @MethodSource("everySituation")
    void anAnswerWithTheAppendedArrivalPassesTheGuard(OrderStatus status, boolean rider, boolean late, Intent intent) {
        boolean hasRider = rider || status == OrderStatus.PICKED_UP;
        boolean onTheRoad = hasRider && (status == OrderStatus.READY || status == OrderStatus.PICKED_UP);
        OrderFacts facts = facts(status, hasRider, late ? 7L : null, onTheRoad ? 12L : null, SLOW_KITCHEN);
        String arrival = AnswerTemplate.arrival(facts);
        String answer = OrderTools.meaning(facts) + arrival;
        assertThat(check(answer, facts)).as(answer).isEmpty();
        assertThat(guard.statesArrival(answer, facts)).as(answer).isEqualTo(!arrival.isEmpty());
    }

    @Test
    void anArrivalInBoldIsRecognized() {
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, null, 12L);
        String answer = "It is PICKED_UP and should arrive in about **12** minutes.";
        assertThat(check(answer, facts)).isEmpty();
        assertThat(guard.statesArrival(answer, facts)).isTrue();
    }

    // ---------------------------------------------------------------- QA pass: more false statements

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', value = {
            "ACCEPTED  | Your order is ACCEPTED. It is already ready.",
            "ACCEPTED  | Your order is ACCEPTED and is on its way to you.",
            "PLACED    | Your order is PLACED. The restaurant is preparing it.",
            "PICKED_UP | Your order is PICKED_UP. It's been delivered.",
            "PICKED_UP | Your order is PICKED_UP and will arrive in 12 to 40 minutes.",
            "PICKED_UP | Your order is PICKED_UP. ETA: 7:45 pm.",
            "PICKED_UP | Your order is PICKED_UP. Call 1800-555-010 for help.",
            "PICKED_UP | Your order is PICKED_UP. You will get a refund."
    })
    void moreFalseStatementsAreRefused(OrderStatus status, String answer) {
        boolean rider = status == OrderStatus.PICKED_UP;
        assertThat(check(answer, facts(status, rider, null, rider ? 12L : null))).isPresent();
    }

    /**
     * False statements in words other than the status names.
     * Columns: status, rider assigned, minutes late, ETA, the false answer.
     */
    @ParameterizedTest(name = "[{index}] {4}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', nullValues = "-", value = {
            "PLACED    | false | - | -  | Your order is PLACED and the restaurant has confirmed it.",
            "PLACED    | false | - | -  | Your order is PLACED and your payment has been received.",
            "ACCEPTED  | false | - | -  | Your order is ACCEPTED. The food is cooked and waiting at the counter.",
            "READY     | false | - | -  | Your order is READY and a driver has been assigned.",
            "READY     | true  | - | 20 | Your order is READY and the rider is bringing it to you now.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP and has reached you.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. The rider is 22 minutes away.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. You will get it in 41 minutes.",
            "PICKED_UP | true  | 7 | 12 | Your order is PICKED_UP and is 41 min late.",
            "PICKED_UP | true  | 7 | 12 | Your order is PICKED_UP. There is no delay.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP, but it has been delayed.",
            "PICKED_UP | true  | 7 | 12 | Your order is PICKED_UP. It is 7 min late because the rider got lost.",
            "CANCELLED | false | - | -  | Your order was CANCELLED because the restaurant has closed.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. I have told the rider to hurry.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. Expect delivery within 22 minutes.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. You will have it in 22 minutes.",
            "PLACED    | false | - | -  | Your order is PLACED and the restaurant is getting it ready.",
            "READY     | true  | - | 18 | Your order is READY. The rider will arrive at the restaurant in 18 minutes.",
            "READY     | true  | - | 18 | Your order is READY. The rider is 18 minutes away from the restaurant.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. See www.example.com for help.",
            "PICKED_UP | true  | 7 | 12 | Your order is PICKED_UP. No rider was free near the restaurant."
    })
    void falseStatementsInOtherWordsAreRefused(OrderStatus status, boolean rider, Long late, Long eta,
                                                 String answer) {
        assertThat(check(answer, facts(status, rider, late, eta, SLOW_KITCHEN))).isPresent();
    }

    // ---------------------------------------------------------------- QA pass: more true statements

    @ParameterizedTest
    @CsvSource(delimiter = '|', quoteCharacter = '"', nullValues = "-", value = {
            "PLACED    | false | - | -  | Your order is currently PLACED. The restaurant hasn't accepted it yet.",
            "READY     | false | - | -  | Your order is READY, but a rider has not been assigned yet.",
            "READY     | true  | - | 20 | Your order is READY. The rider is on the way to the restaurant to collect it.",
            "READY     | true  | - | 20 | Your order is READY and should be delivered in about 20 minutes.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP and will be delivered in about 12 minutes.",
            "PICKED_UP | true  | 7 | 12 | Your order is PICKED_UP. It is 7 min late and should arrive in about 12 min.",
            "PICKED_UP | true  | - | 12 | I can only help with this order; our helpline can help with the rest. It is PICKED_UP."
    })
    void moreTruthfulAnswersPass(OrderStatus status, boolean rider, Long late, Long eta, String answer) {
        assertThat(check(answer, facts(status, rider, late, eta))).isEmpty();
    }

    /** True sentences that look like claims: something still to come, denied or under way. */
    @ParameterizedTest(name = "[{index}] {4}")
    @CsvSource(delimiter = '|', quoteCharacter = '"', nullValues = "-", value = {
            "PLACED    | false | - | -  | Your order is PLACED. Once the restaurant has accepted it, they will start cooking.",
            "ACCEPTED  | false | - | -  | Your order is ACCEPTED. Once a rider is assigned, I can tell you more.",
            "READY     | false | - | -  | Your order is READY, but no rider has been assigned yet.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP and is being delivered now.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP. It'll be delivered in about 12 minutes.",
            "PICKED_UP | true  | - | 12 | Your order is PICKED_UP and is not running late.",
            "READY     | true  | - | 18 | Your order is READY at the restaurant and should arrive in about 18 minutes.",
            "ACCEPTED  | false | - | -  | Your order is ACCEPTED. The restaurant is getting your order ready.",
            "READY     | false | - | -  | Your order is READY. There is no live ETA yet because no rider has been assigned.",
            "READY     | false | - | -  | Your order is READY. No rider is on the way yet.",
            "READY     | true  | - | 20 | Your order is READY. It is waiting for the rider to pick it up.",
            "CANCELLED | false | - | -  | Your order was CANCELLED and will no longer be delivered.",
            "READY     | false | - | -  | Your order is READY. It is waiting because we are still looking for a rider."
    })
    void conditionsAndDenialsAreNotClaims(OrderStatus status, boolean rider, Long late, Long eta,
                                                   String answer) {
        assertThat(check(answer, facts(status, rider, late, eta))).isEmpty();
    }

    /** The reasons as {@link DelayClassifier} words them: the prompt tells the model to use only these. */
    static Stream<Finding> everyReasonOfAnOrderOnTheRoad() {
        return Stream.of(
                new Finding(DelayReason.PAYMENT_PENDING, 9L, "the payment took 9 min"),
                new Finding(DelayReason.RESTAURANT_SLOW_ACCEPT, 8L, "the restaurant took 8 min to confirm the order"),
                SLOW_KITCHEN,
                new Finding(DelayReason.NO_RIDER_AVAILABLE, 6L, "no rider was free near the restaurant"),
                new Finding(DelayReason.OFFER_TIMEOUTS, 6L, "2 offers to riders were not answered in time"),
                new Finding(DelayReason.RIDER_FAR_FROM_PICKUP, null,
                        "the nearest free rider was 3.5 km from the restaurant"),
                new Finding(DelayReason.RIDER_STALLED, 3L, "the rider has hardly moved for 3 min"),
                new Finding(DelayReason.RIDER_OFFLINE, null, "we lost contact with the rider's phone"),
                new Finding(DelayReason.HIGH_DEMAND_SURGE, null, "demand in the area was high"),
                new Finding(DelayReason.LONG_DISTANCE, null, "the restaurant is 6.1 km from the delivery address"));
    }

    /** The minutes of a delay and the ETA in one sentence: each is checked as what it is. */
    @Test
    void aDelayAndTheArrivalMayShareASentence() {
        Finding slowAccept = new Finding(DelayReason.RESTAURANT_SLOW_ACCEPT, 8L,
                "the restaurant took 8 min to confirm the order");
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, null, 12L, slowAccept);
        assertThat(check("It is PICKED_UP. The restaurant took 8 min to confirm the order, so it should arrive in about "
                + "12 min.", facts)).isEmpty();
        assertThat(check("It is PICKED_UP and should arrive in 8 min.", facts)).contains("ETA_INVENTED");
    }

    /** Also "no rider was free", although a rider is assigned by now. */
    @ParameterizedTest
    @MethodSource("everyReasonOfAnOrderOnTheRoad")
    void aRecordedReasonMayBeQuoted(Finding reason) {
        OrderFacts facts = facts(OrderStatus.PICKED_UP, true, 7L, 12L, reason);
        assertThat(check("Your order is PICKED_UP. It is 7 min late: " + reason.detail() + ".", facts)).isEmpty();
    }
}
