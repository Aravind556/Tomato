package com.tomato.live.common.security;

/** Actor roles. The JWT {@code role} claim holds the name; Spring authorities are {@code ROLE_<name>}. */
public enum Role {
    CUSTOMER,
    RESTAURANT,
    RIDER,
    ADMIN;

    public String authority() {
        return "ROLE_" + name();
    }
}
