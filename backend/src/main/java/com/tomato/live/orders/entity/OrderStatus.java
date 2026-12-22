package com.tomato.live.orders.entity;

/** CONTEXT.md §3 OrderStatus; stored as text ({@code orders_status_chk}). */
public enum OrderStatus {
    PLACED, ACCEPTED, READY, PICKED_UP, DELIVERED, CANCELLED
}
