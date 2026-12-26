package com.tomato.live.support.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

class IntentTest {

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
            "Where is my order?          | WHERE_IS_ORDER",
            "when will it arrive         | WHERE_IS_ORDER",
            "What's the ETA?             | WHERE_IS_ORDER",
            "why is it late?             | WHY_LATE",
            "Why is my order so delayed? | WHY_LATE",
            "This is taking too long     | WHY_LATE",
            "Tell me a joke              | OTHER"
    })
    void questionsMapToOneIntent(String question, Intent intent) {
        assertThat(Intent.of(question)).isEqualTo(intent);
    }
}
