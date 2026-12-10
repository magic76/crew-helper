package com.crewpocket.helper;

/**
 * Allowlisted Gemini Live session modes. A selected model is captured at
 * WebSocket setup, never dynamically injected into an ongoing session.
 *
 * This policy is Android-free so its compatibility contract can be tested
 * with the existing Java runtime replay suite.
 */
final class LiveModelSelection {
    static final String STANDARD = "standard";
    static final String EXTENDED_LOW = "extended_low";
    static final String EXTENDED_MEDIUM = "extended_medium";
    static final String EXTENDED_HIGH = "extended_high";
    static final String LEGACY_38 = "legacy_38";
    static final String DUAL_ENGINE = "dual_engine";

    static final String STANDARD_MODEL = "gemini-4-live";
    // Gemini 4 Live unifies the previous standard and extended-thinking
    // endpoints; thinking depth is selected in the session config.
    static final String EXTENDED_MODEL = STANDARD_MODEL;
    static final String LEGACY_STANDARD_MODEL = "gemini-3.8-live";

    static final class Config {
        final String id;
        final String model;
        final String thinkingLevel;
        final String label;

        Config(String id, String model, String thinkingLevel, String label) {
            this.id = id;
            this.model = model;
            this.thinkingLevel = thinkingLevel;
            this.label = label;
        }

        boolean usesThinking() { return !thinkingLevel.isEmpty(); }
        boolean usesBackgroundPlanner() { return DUAL_ENGINE.equals(id); }
    }

    private static volatile Config lastRequestedSetup;

    private LiveModelSelection() {}

    /** Fail closed to standard Live for old, missing or invalid preferences. */
    static Config resolve(String savedId) {
        if (DUAL_ENGINE.equals(savedId)) {
            return new Config(DUAL_ENGINE, STANDARD_MODEL, "",
                    "Gemini 4 Live + 3.8 Extended Thinking (experimental)");
        }
        if (EXTENDED_LOW.equals(savedId)) {
            return new Config(EXTENDED_LOW, EXTENDED_MODEL, "LOW",
                    "Gemini 4 Live Thinking · Low");
        }
        if (EXTENDED_MEDIUM.equals(savedId)) {
            return new Config(EXTENDED_MEDIUM, EXTENDED_MODEL, "MEDIUM",
                    "Gemini 4 Live Thinking · Medium");
        }
        if (EXTENDED_HIGH.equals(savedId)) {
            return new Config(EXTENDED_HIGH, EXTENDED_MODEL, "HIGH",
                    "Gemini 4 Live Thinking · High");
        }
        if (LEGACY_38.equals(savedId)) {
            return new Config(LEGACY_38, LEGACY_STANDARD_MODEL, "",
                    "Gemini 3.8 Live · Compatibility");
        }
        return new Config(STANDARD, STANDARD_MODEL, "",
                "Gemini 4 Live · Fast");
    }

    static synchronized void noteSetupRequested(Config config) {
        lastRequestedSetup = config;
    }

    static Config lastRequestedSetup() {
        return lastRequestedSetup;
    }

    static String lastRequestedSetupSummary() {
        Config value = lastRequestedSetup;
        return value == null ? "not yet created in this process"
                : value.model + " · thinking="
                    + (value.usesThinking() ? value.thinkingLevel : "OFF");
    }
}
