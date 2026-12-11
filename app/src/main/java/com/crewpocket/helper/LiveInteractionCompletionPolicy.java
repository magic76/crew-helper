package com.crewpocket.helper;

/**
 * Fast Live modes finish on turnComplete; thinking modes may complete an audio
 * utterance while the interaction and asynchronous tools are still in progress
 * and therefore require the explicit IDLE status.
 */
final class LiveInteractionCompletionPolicy {
    private LiveInteractionCompletionPolicy() {}

    /**
     * Fast Live modes use turnComplete as the terminal signal. Thinking modes
     * can emit several completed speech turns before the interaction is idle,
     * so they must wait for IDLE instead.
     */
    static boolean isComplete(
            boolean thinkingEnabled,
            String rawInteractionStatus,
            boolean turnComplete,
            boolean freshUserInput,
            boolean frameHasToolCalls,
            int outstandingToolCalls) {
        if (thinkingEnabled) {
            return isComplete(rawInteractionStatus, freshUserInput,
                    frameHasToolCalls, outstandingToolCalls);
        }
        return turnComplete
                && !freshUserInput
                && !frameHasToolCalls
                && outstandingToolCalls == 0;
    }

    static boolean isComplete(
            String rawInteractionStatus,
            boolean freshUserInput,
            boolean frameHasToolCalls,
            int outstandingToolCalls) {
        return "IDLE".equalsIgnoreCase(
                        rawInteractionStatus == null
                                ? "" : rawInteractionStatus.trim())
                && !freshUserInput
                && !frameHasToolCalls
                && outstandingToolCalls == 0;
    }
}
