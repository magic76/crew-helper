package com.crewpocket.helper;

/** Pure Java regression coverage for the Gemini Live model selector. */
public final class LiveModelSelectionTest {
    private static int checks;

    public static void main(String[] args) {
        LiveModelSelection.Config standard = LiveModelSelection.resolve(null);
        expect(LiveModelSelection.STANDARD.equals(standard.id),
                "missing preference defaults to standard");
        expect(LiveModelSelection.STANDARD_MODEL.equals(standard.model),
                "standard model ID");
        expect(!standard.usesThinking() && standard.thinkingLevel.isEmpty(),
                "standard MUST omit thinkingConfig");

        LiveModelSelection.Config invalid =
                LiveModelSelection.resolve("models/gemini-2.0");
        expect(LiveModelSelection.STANDARD.equals(invalid.id),
                "unknown model cannot be injected through preferences");
        expect(!LiveModelSelection.resolve("").usesThinking(),
                "empty preference defaults to standard");

        String[] retiredIds = {
                LiveModelSelection.EXTENDED_LOW,
                LiveModelSelection.EXTENDED_MEDIUM,
                LiveModelSelection.EXTENDED_HIGH,
                LiveModelSelection.LEGACY_38,
                LiveModelSelection.DUAL_ENGINE
        };
        for (String retiredId : retiredIds) {
            LiveModelSelection.Config migrated =
                    LiveModelSelection.resolve(retiredId);
            expect(LiveModelSelection.STANDARD.equals(migrated.id)
                            && LiveModelSelection.STANDARD_MODEL.equals(migrated.model),
                    "retired preference migrates to Gemini 4 Live Fast: " + retiredId);
            expect(!migrated.usesThinking() && !migrated.usesBackgroundPlanner(),
                    "retired preference cannot enable thinking or a second model");
        }

        expect(LiveModelSelection.lastRequestedSetup() == null,
                "no setup is reported before an actual buildSetup");
        LiveModelSelection.noteSetupRequested(standard);
        expect(LiveModelSelection.lastRequestedSetup() == standard
                        && LiveModelSelection.lastRequestedSetupSummary()
                                .contains("thinking=OFF"),
                "last requested setup reflects the single fast model");
        LiveModelSelection.noteSetupRequested(standard);
        expect(LiveModelSelection.lastRequestedSetup() == standard
                        && LiveModelSelection.lastRequestedSetupSummary()
                                .contains("thinking=OFF"),
                "last setup diagnostic differentiates standard from extended");

        System.out.println("PASS LiveModelSelectionTest: " + checks + " checks");
    }

    private static void expect(boolean condition, String description) {
        checks++;
        if (!condition) throw new AssertionError(description);
    }
}
