package com.crewpocket.helper;

/**
 * The single supported Gemini Live session configuration. Historic preference
 * IDs remain recognized so existing installs migrate safely to Gemini 4 Fast.
 */
final class LiveModelSelection {
    static final String STANDARD = "standard";
    /** @deprecated Retained only to migrate old persisted preferences. */
    @Deprecated
    static final String EXTENDED_LOW = "extended_low";
    /** @deprecated Retained only to migrate old persisted preferences. */
    @Deprecated
    static final String EXTENDED_MEDIUM = "extended_medium";
    /** @deprecated Retained only to migrate old persisted preferences. */
    @Deprecated
    static final String EXTENDED_HIGH = "extended_high";
    /** @deprecated Retained only to migrate old persisted preferences. */
    @Deprecated
    static final String LEGACY_38 = "legacy_38";
    /** @deprecated Retained only to migrate old persisted preferences. */
    @Deprecated
    static final String DUAL_ENGINE = "dual_engine";

    static final String STANDARD_MODEL = "gemini-4-live";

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

    /**
     * Migrate every old, missing, or invalid preference to the one supported
     * endpoint and fast interaction mode.
     */
    static Config resolve(String savedId) {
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
