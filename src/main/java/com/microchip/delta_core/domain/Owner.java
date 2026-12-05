package com.microchip.delta_core.domain;

public record Owner(Kind kind, String name) {

    // USER remains readable in job records written before the public-only site.
    public enum Kind { ANON, USER, BOT }

    public String key() {
        return kind + ":" + name;
    }
}
