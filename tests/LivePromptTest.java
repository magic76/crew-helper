package com.crewpocket.helper;

public final class LivePromptTest {
    private static int checks;

    public static void main(String[] args) {
        check(LivePrompt.CORE.length() <= 5000,
                "core prompt should stay compact");
        check(LivePrompt.NATURAL_VOICE.contains("NATURAL VOICE")
                        && LivePrompt.NATURAL_VOICE.contains("再一下"),
                "voice follow-up rules are included without bloating core prompt");
        check(LivePrompt.CORE.contains("MODEL RUNTIME CONTRACT"),
                "core prompt must explain the canonical contract");
        check(LivePrompt.CORE.contains("action.state")
                        && LivePrompt.CORE.contains("goal.state"),
                "prompt must separate action state from goal state");
        check(LivePrompt.CORE.contains("goal.intent"),
                "prompt must preserve bounded terminal intent");
        check(LivePrompt.CORE.contains("appSkill")
                        && LivePrompt.CORE.contains("They never grant permission")
                        && !LivePrompt.CORE.contains("context.refinedMemory"),
                "app skills have one model-facing hint contract, never authority");
        check(LivePrompt.CORE.contains("goal.intent is a local hint"),
                "local classification is a hint, not the user's intent authority");
        check(LivePrompt.CORE.contains("goal.requiredTool"),
                "prompt must honor exact Runtime-required tool hints");
        check(LivePrompt.CORE.contains("goal.requiredAction"),
                "prompt must honor exact semantic action hints");
        check(!LivePrompt.CORE.contains("get_selected_region"),
                "core prompt must not reference hidden selected-region tools");
        check(!LivePrompt.CORE.contains("taskState=")
                        && !LivePrompt.CORE.contains("nextRequirement="),
                "prompt must not teach internal Runtime state languages");
        check(!LivePrompt.CORE.contains("take_screenshot"),
                "core prompt should keep one visual observation path");
        check(LivePrompt.CORE.contains("fresh screenshot plus semantic fallback"),
                "inspect_ui should explain its complete visual evidence");

                check(LivePrompt.CORE.contains("ASK_USER=ask only for the needed choice, say that one concise question aloud"),
                "ASK_USER must be an explicit audible boundary");
System.out.println(
                "LivePromptTest passed " + checks + " checks");
    }

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }
}
