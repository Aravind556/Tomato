package com.tomato.live.support.service;

import java.util.regex.Pattern;

/** What a question is about (CONTEXT.md §3). Decided by keywords, not by the LLM. */
public enum Intent {
    WHERE_IS_ORDER,
    WHY_LATE,
    OTHER;

    private static final Pattern WHY = Pattern.compile(
            "\\b(why|late|later|delay\\w*|slow|stuck|taking (so|too) long|not (yet )?(here|arrived)|problem|wrong)\\b",
            Pattern.CASE_INSENSITIVE);
    private static final Pattern WHERE = Pattern.compile(
            "\\b(where|status|when|eta|how (long|far|much longer|soon)|track\\w*|arriv\\w*|reach\\w*|ready|rider|driver"
                    + "|deliver\\w*|update|order)\\b", Pattern.CASE_INSENSITIVE);

    public static Intent of(String question) {
        if (WHY.matcher(question).find()) {
            return WHY_LATE;
        }
        return WHERE.matcher(question).find() ? WHERE_IS_ORDER : OTHER;
    }
}
