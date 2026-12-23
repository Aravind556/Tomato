package com.tomato.live.common.web;

/** Custom HTTP header names shared by several components' controllers (CONTEXT.md §2). */
public final class ApiHeaders {

    /** {@code true} on a 200 that replays an earlier result (order create, offer accept); absent otherwise. */
    public static final String IDEMPOTENT_REPLAYED = "Idempotent-Replayed";

    private ApiHeaders() {
    }
}
