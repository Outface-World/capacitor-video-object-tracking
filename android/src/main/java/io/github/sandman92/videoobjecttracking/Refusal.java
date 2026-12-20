package io.github.sandman92.videoobjecttracking;

/** A call the plugin refuses at once: {@code code} is one of the refusal reasons of {@code src/definitions.ts}. */
class Refusal extends Exception {

    final String code;

    Refusal(String code, String message) {
        super(message);
        this.code = code;
    }
}
