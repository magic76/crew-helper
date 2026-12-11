package com.crewpocket.helper;

import android.media.AudioFormat;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.AudioAttributes;
import android.media.MediaRecorder;
import android.util.Base64;
import android.util.Log;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import org.json.JSONArray;
import org.json.JSONObject;
import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Locale;
import java.util.Set;
import java.util.ArrayList;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import android.content.Context;
import android.os.Handler;
import android.os.Looper;

/** Gemini Live backed by OkHttp's production WebSocket implementation. */
final class NativeGeminiLiveClient {
    // 0100 latency trace: diagnose model-vs-runtime wait and reject stale post-finish tools.
    // 0073: AgentRuntimeV2 production authority is staged per action/package.
    private static final String TAG = "CrewNativeLive";
    interface Listener {
        void onStatus(String text);
        void onStopped(String reason);
        void onTranscript(String role, String text);
        void onSpeakingChanged(boolean speaking);
        void onMicrophoneLevel(double dbfs, double gateDbfs, boolean sending);
    }
    private final String voiceName;
    private volatile String noiseMode;
    private volatile int noiseSuppression;
    private final String liveTone;
    private volatile int interruptionSensitivity;
    private final String audioOutput;
    private final Listener listener;
    /** App-owned storage must not depend on AccessibilityService being alive. */
    private final Context appContext;
    private final NotebookToolHandler notebookToolHandler;
    private final AppPlaybookStore appPlaybookStore;
    private final AppCapabilityStore appCapabilityStore;
    private final AppCapabilityRegistry appCapabilityRegistry;
    private final AppCapabilityExecutor appCapabilityExecutor;
    private final AppAutonomyStore appAutonomyStore;
    private final TaskRecipeStore taskRecipeStore;
    private final RefinedMemoryStore refinedMemoryStore;
    private final RefinedMemoryRefinery refinedMemoryRefinery;
    private final RefinedMemoryUseTrace refinedMemoryUseTrace =
            new RefinedMemoryUseTrace();
    private final ConversationLoopRecipe conversationLoopRecipe =
            new ConversationLoopRecipe();
    private final DelegatedSendLease delegatedSendLease =
            new DelegatedSendLease();
    private volatile long taskRecipeCandidateGeneration = -1L;
    private volatile String taskRecipeCandidateId = "";
    private final PhoneRuntimeExecutor phoneRuntimeExecutor;
    private final HelperCoachBridge helperCoachBridge;
    private final CandidateArbitrationExperimentController
            candidateArbitrationController;
    private final RuntimeToolExecutor runtimeToolExecutor;
    private final LiveAudioController liveAudioController;
    private final GeminiLiveTurnHandler geminiLiveTurnHandler;
    private final ObservationVerificationController observationVerificationController;
    private final DeckRuntimeController deckRuntimeController;
    private final MemoryRuleController memoryRuleController;
    private final ToolExecutionCoordinator toolExecutionCoordinator;
    private final java.util.HashSet<String> injectedAppPlaybooks = new java.util.HashSet<String>();
    // 0117: one-shot App teaching is Runtime-owned, never inferred from a model tool choice.
    private static final long APP_TEACH_MODE_TTL_MS = 45_000L;
    private volatile boolean appTeachModeArmed = false;
    private volatile long appTeachModeUntilMs = 0L;
    private volatile long runtimeAppTeachHandledGeneration = -1L;
    private volatile String runtimeAppTeachHandledMessage = "";
    private final LiveVisionController visionController;
    private final VisualTapLease visualTapLease = new VisualTapLease();
    private volatile boolean running;
    private volatile String stage = "尚未開始";
    private final GeminiLiveConnection liveConnection;
    private String resumptionHandle;
    private boolean reconnecting;
    private volatile long visualHoldUntil;
    private volatile boolean setupReady;
    private long screenFrameSequence;
    // Navigation is deliberately repeatable during a presentation. All other
    // tools keep the conservative 3-run default safety limit.
    // Model-turn ordering remains separate from Agent task-state ownership.
    private final Object agentLock = new Object();
    private final AgentTaskCoordinator agentTaskCoordinator =
            new AgentTaskCoordinator();
    private final AgentResponseCoordinator agentResponseCoordinator;
    private final ToolCallDispatcher toolCallDispatcher;
    private final Set<String> internalCoachToolIds =
            java.util.Collections.synchronizedSet(new HashSet<String>());
    private final java.util.concurrent.ConcurrentMap<String, HelperCoachRuntimePolicy.Advice>
            internalCoachAdviceByToolId = new java.util.concurrent.ConcurrentHashMap<String, HelperCoachRuntimePolicy.Advice>();
    private volatile Thread activeToolThread;
    // 0018: a goal can span several execution tasks/follow-ups inside one Live session.
    // Safety/tool budgets remain per AgentTaskRecord; they are NOT shared for the whole call.
    private static final long CONVERSATION_GOAL_IDLE_MS = 45_000L;
    private String conversationGoalId = "";
    private long conversationGoalTouchedAt = 0L;
    private int conversationGoalTaskIndex = 0;
    private String conversationGoalHint = "";
    private String customPrompt = "";
    private final java.util.concurrent.atomic.AtomicBoolean screenCaptureInProgress = new java.util.concurrent.atomic.AtomicBoolean(false);
    private final ContextPayloadAudit contextPayloadAudit =
            new ContextPayloadAudit();
    private final WorkingContext workingContext = new WorkingContext();
    private final UserActionScope userActionScope = new UserActionScope();
    // 0070: observational-only state projection. It must never gate execution.
    private final ShadowAgentRuntime shadowAgentRuntime = new ShadowAgentRuntime();
    // 0071: authoritative v2 action transaction runtime.
    private final AgentRuntimeV2 agentRuntimeV2 = new AgentRuntimeV2();
    private String authorizationTranscript = "";
    // Incremented for every finalized user utterance (and typed instruction).
    // Tool calls retain the generation that created them, preventing an old
    // model turn from mutating the phone after the user has changed their mind.
    private long userIntentGeneration = 0L;
    // 0100 latency trace + stale same-intent tool guard is owned by
    // AgentTaskCoordinator.
    // 0052: standalone "送出/發送/send" is owned directly by Runtime.
    private volatile boolean runtimeSendCurrentExecuting = false;
    private volatile long runtimeSendGuardUntil = 0L;
    // Finalized user turns are coordinated separately from model/tool frames.
    // Tool calls never grant authority; only finalized user input advances this.
    private final LiveTurnCoordinator liveTurnCoordinator = new LiveTurnCoordinator();
    private final LiveHumanTurnBoundary liveHumanTurnBoundary =
            new LiveHumanTurnBoundary();
    private final Object internalDirectiveTurnLock = new Object();
    private static final long INTERNAL_DIRECTIVE_TOOL_TTL_MS = 8_000L;
    private long pendingInternalDirectiveGeneration = -1L;
    private long pendingInternalDirectiveUntilMs = 0L;
    private final VoiceExecutionGuard voiceExecutionGuard =
            new VoiceExecutionGuard();
    private volatile long runtimeSendCurrentHandledGeneration = -1L;
    private AudioIncidentRecorder audioIncidentRecorder;
    private volatile PendingCondition pendingCondition = null;
    private final Object pendingChoiceLock = new Object();
    private PendingUiChoice pendingUiChoice;
    private volatile boolean pendingChoiceExecuting = false;
    private volatile SelectedRegionContext latestSelectedRegion;

    // 0046: Gemini Live may split toolCall/modelTurn/turnComplete across
    // different WebSocket frames. Extended Thinking can also emit multiple
    // completed speech utterances before the interaction becomes idle.
    private boolean currentModelTurnHadToolCall = false;
    private boolean currentModelTurnBlocksDeckAutoAdvance = false;
    private boolean currentModelTurnProducedSpeech = false;
    // 0047: transcript text is not audible-output proof.
    private boolean currentModelTurnReceivedAudio = false;
    private String lastReportedInteractionStatus = "";
    private long lastAppOpenRecoveryGeneration = -1L;
    private long lastNoToolTurnTraceGeneration = -1L;
    // Per-session read-only Live diagnosis, separate from opt-in export trace.
    private final LiveSelfDiagnosisPolicy liveSelfDiagnosis =
            new LiveSelfDiagnosisPolicy();
    // Snapshot at client creation: a settings change cannot silently change
    // the model during session resumption or a network reconnect.
    private final LiveModelSelection.Config liveModel;
    private final BackgroundThinkingPlanner backgroundThinkingPlanner;

    NativeGeminiLiveClient(String apiKey, Listener listener) { this(apiKey, "", AppConfig.DEFAULT_VOICE, "auto", 35, "warm", "", 55, "call", listener); }
    NativeGeminiLiveClient(String apiKey, String serverUrl, Listener listener) { this(apiKey, serverUrl, AppConfig.DEFAULT_VOICE, "auto", 35, "warm", "", 55, "call", listener); }
    NativeGeminiLiveClient(String apiKey, String serverUrl, String voiceName, String noiseMode, int noiseSuppression, Listener listener) {
        this(apiKey, serverUrl, voiceName, noiseMode, noiseSuppression, "warm", "", 55, "call", listener);
    }
    NativeGeminiLiveClient(String apiKey, String serverUrl, String voiceName, String noiseMode, int noiseSuppression, String liveTone, Listener listener) {
        this(apiKey, serverUrl, voiceName, noiseMode, noiseSuppression, liveTone, "", 55, "call", listener);
    }
    NativeGeminiLiveClient(String apiKey, String serverUrl, String voiceName, String noiseMode, int noiseSuppression, String liveTone, String customPrompt, Listener listener) {
        this(apiKey, serverUrl, voiceName, noiseMode, noiseSuppression, liveTone, customPrompt, 55, "call", listener);
    }
    NativeGeminiLiveClient(String apiKey, String serverUrl, String voiceName, String noiseMode, int noiseSuppression, String liveTone, String customPrompt, int interruptionSensitivity, String audioOutput, Listener listener) {
        this(null, apiKey, serverUrl, voiceName, noiseMode, noiseSuppression, liveTone, customPrompt,
                interruptionSensitivity, audioOutput, listener);
    }
    NativeGeminiLiveClient(Context context, String apiKey, String serverUrl, String voiceName, String noiseMode, int noiseSuppression, String liveTone, String customPrompt, int interruptionSensitivity, String audioOutput, Listener listener) {
        this.appContext = context == null ? null : context.getApplicationContext();
        this.liveModel = LiveModelSelection.resolve(
                AppConfig.getLiveModelId(this.appContext));
        this.backgroundThinkingPlanner = new BackgroundThinkingPlanner(
                apiKey, this.liveModel.usesBackgroundPlanner());
        this.voiceName = voiceName == null || voiceName.trim().isEmpty()
                ? AppConfig.DEFAULT_VOICE : voiceName.trim();
        this.noiseMode = "quiet".equals(noiseMode) || "noisy".equals(noiseMode)
                ? noiseMode : "auto";
        this.noiseSuppression = Math.max(0, Math.min(100, noiseSuppression));
        this.liveTone = liveTone == null ? "warm" : liveTone;
        this.customPrompt = customPrompt == null ? "" : customPrompt.trim();
        this.interruptionSensitivity =
                Math.max(0, Math.min(100, interruptionSensitivity));
        this.audioOutput = "media".equals(audioOutput) ? "media" : "call";
        this.listener = listener;
        this.liveConnection = new GeminiLiveConnection(
                apiKey,
                new GeminiLiveConnection.Listener() {
                    @Override public void onOpened() {
                        CrewDebugTrace.record("LIVE_FRAME", userIntentGeneration,
                                "", "NONE", "NONE", "WEBSOCKET_OPEN");
                        try {
                            NativeGeminiLiveClient.this.reconnecting = false;
                            NativeGeminiLiveClient.this.reportStage(
                                    "Gemini WebSocket 已連線，送出設定…");
                            if (!NativeGeminiLiveClient.this.liveConnection.send(
                                    NativeGeminiLiveClient.this.buildSetup())) {
                                throw new Exception("setup 傳送失敗");
                            }
                            NativeGeminiLiveClient.this.reportStage(
                                    "等待 Gemini setupComplete…");
                        } catch (Exception error) {
                            NativeGeminiLiveClient.this.fail(
                                    "設定失敗：" + error.getMessage(), error);
                        }
                    }

                    @Override public void onFrame(String text, boolean binary) {
                        NativeGeminiLiveClient.this.logInboundFrame(text, binary);
                        try {
                            NativeGeminiLiveClient.this.handleJson(text);
                        } catch (Exception error) {
                            NativeGeminiLiveClient.this.fail(
                                    binary
                                            ? "Gemini binary 回覆錯誤：" + error.getMessage()
                                            : "Gemini 回覆錯誤：" + error.getMessage(),
                                    error);
                        }
                    }

                    @Override public void onClosed(int code, String reason) {
                        if (NativeGeminiLiveClient.this.running
                                && !NativeGeminiLiveClient.this.reconnecting) {
                            NativeGeminiLiveClient.this.fail(
                                    "Gemini 已關閉連線（" + code + "）：" + reason,
                                    null);
                        }
                    }

                    @Override public void onFailure(
                            String detail,
                            Throwable error) {
                        NativeGeminiLiveClient.this.fail(
                                "Gemini WebSocket 失敗：" + detail,
                                error);
                    }
                });

        this.notebookToolHandler = new NotebookToolHandler(this.appContext);
        this.appPlaybookStore = new AppPlaybookStore(this.appContext);
        this.appCapabilityStore = new AppCapabilityStore(this.appContext);
        this.appCapabilityRegistry =
                new AppCapabilityRegistry(
                        this.appContext,
                        this.appCapabilityStore);
        this.appCapabilityExecutor =
                new AppCapabilityExecutor(
                        this.appContext,
                        this.appCapabilityRegistry);
        AppCapabilitySync.maybeSync(
                this.appContext,
                this.appCapabilityStore);
        this.appAutonomyStore = new AppAutonomyStore(this.appContext);
        this.taskRecipeStore = new TaskRecipeStore(this.appContext);
        this.refinedMemoryStore =
                new RefinedMemoryStore(this.appContext);
        this.refinedMemoryRefinery =
                new RefinedMemoryRefinery(this.refinedMemoryStore);
        this.toolCallDispatcher = new ToolCallDispatcher(
                new ToolCallDispatcher.Host() {
                    @Override public void executeTool(JSONObject call) {
                        CrewDebugTrace.record("TOOL_EXECUTING",
                                call.optLong("_crew_intent_generation", -1L),
                                call.optString("id", ""),
                                call.optString("name", ""),
                                call.optJSONObject("args") == null ? "" :
                                    call.optJSONObject("args").optString("action", ""),
                                "EXECUTING");
                        executeSingleTool(call);
                    }

                    @Override public void onToolQueued(
                            String id,
                            String name,
                            long generation) {
                        CrewDebugTrace.record("TOOL_QUEUED", generation, id,
                                name, "", "QUEUED");
                        shadowAgentRuntime.onToolQueued(id, name, generation);
                        agentRuntimeV2.onToolQueued(id, name, generation);
                    }

                    @Override public void onDuplicateIgnored(
                            String id,
                            String name,
                            long generation) {
                        CrewDebugTrace.record("TOOL_COALESCED", generation, id,
                                name, "", "COALESCED");
                        shadowAgentRuntime.onDuplicateIgnored(
                                id, name, generation);
                    }

                    @Override public void onWorkerChanged(Thread worker) {
                        activeToolThread = worker;
                    }

                    @Override public void onDispatchError(Exception error) {
                        Log.w(TAG, "工具呼叫排程失敗", error);
                    }
                });
        this.visionController = new LiveVisionController(
                new LiveVisionController.Sender() {
                    @Override public boolean send(String payload) {
                        return NativeGeminiLiveClient.this.liveConnection.send(payload);
                    }
                },
                this.contextPayloadAudit);
        this.candidateArbitrationController =
                new CandidateArbitrationExperimentController(
                        this.appContext,
                        new CandidateArbitrator(apiKey),
                        new CandidateArbitrator(apiKey));
        this.phoneRuntimeExecutor = new PhoneRuntimeExecutor(
                this.appContext,
                this.visionController,
                new PhoneRuntimeExecutor
                        .LocatorArbitrationObserver() {
                    @Override
                    public CandidateArbitrationExperimentController.Decision
                            onLocatorDecision(
                                    JSONObject semanticDecision) {
                        JSONObject progress =
                                NativeGeminiLiveClient.this
                                        .workingContext
                                        .toProgressJson();
                        String goal = progress.optString(
                                "rootGoal",
                                progress.optString("goal", ""));
                        return NativeGeminiLiveClient.this
                                .candidateArbitrationController
                                .evaluate(
                                        NativeGeminiLiveClient.this
                                                .agentTaskCoordinator
                                                .activeTaskId(),
                                        NativeGeminiLiveClient.this
                                                .userIntentGeneration,
                                        goal,
                                        progress.optString(
                                                "goalIntent", ""),
                                        progress.optString(
                                                "currentApp", ""),
                                        semanticDecision);
                    }

                    @Override
                    public boolean isGenerationCurrent(
                            long generation) {
                        return NativeGeminiLiveClient.this
                                .isCurrentUserIntent(generation);
                    }

                    @Override
                    public boolean isCandidateAuthorized(
                            long generation,
                            String candidateMetadata) {
                        if (!NativeGeminiLiveClient.this
                                .isCurrentUserIntent(generation)) {
                            return false;
                        }
                        String metadata =
                                candidateMetadata == null
                                        ? ""
                                        : candidateMetadata;
                        boolean lowRisk =
                                !ActionSafetyPolicy.blocks(metadata)
                                        && !UserActionScope
                                                .looksLikeSendTarget(
                                                        metadata);
                        if (!lowRisk) return false;
                        return !NativeGeminiLiveClient.this
                                .userActionScope
                                .shouldBlockTapForSearch(
                                        metadata,
                                        false,
                                        true);
                    }

                    @Override
                    public void onBaselineCandidate(
                            String eventId,
                            String candidateId) {
                        NativeGeminiLiveClient.this
                                .candidateArbitrationController
                                .recordBaselineCandidate(
                                        eventId,
                                        candidateId);
                    }

                    @Override
                    public void onTreatmentRevalidation(
                            String eventId,
                            CandidateArbitrationExecutionPolicy.Verdict verdict,
                            String executedCandidateId,
                            boolean executed) {
                        NativeGeminiLiveClient.this
                                .candidateArbitrationController
                                .recordTreatmentRevalidation(
                                        eventId,
                                        verdict,
                                        executedCandidateId,
                                        executed);
                    }
                });
        this.runtimeToolExecutor = new RuntimeToolExecutor(
                this.appContext,
                this.notebookToolHandler,
                this.visionController,
                this.phoneRuntimeExecutor);
        this.geminiLiveTurnHandler = new GeminiLiveTurnHandler();
        this.observationVerificationController =
                new ObservationVerificationController(
                        this.phoneRuntimeExecutor,
                        this.agentRuntimeV2,
                        this.shadowAgentRuntime,
                        this.workingContext);
        this.audioIncidentRecorder = this.appContext == null
                ? null : new AudioIncidentRecorder(this.appContext);
        this.liveAudioController = new LiveAudioController(
                this.audioOutput,
                new LiveAudioController.Host() {
                    @Override public boolean isRunning() {
                        return NativeGeminiLiveClient.this.running;
                    }

                    @Override public boolean isAgentMuted() {
                        return NativeGeminiLiveClient.this.agentMuted;
                    }

                    @Override public boolean isInterruptedCurrentTurn() {
                        return NativeGeminiLiveClient.this.interruptedCurrentTurn;
                    }

                    @Override public boolean isAiSpeaking() {
                        return NativeGeminiLiveClient.this.aiSpeaking;
                    }

                    @Override public boolean isVoiceInterruptionAllowed() {
                        return NativeGeminiLiveClient.this.allowVoiceInterruption;
                    }

                    @Override public String getNoiseMode() {
                        return NativeGeminiLiveClient.this.noiseMode;
                    }

                    @Override public int getNoiseSuppression() {
                        return NativeGeminiLiveClient.this.noiseSuppression;
                    }

                    @Override public int getInterruptionSensitivity() {
                        return NativeGeminiLiveClient.this.interruptionSensitivity;
                    }

                    @Override public boolean canSendRealtime() {
                        return NativeGeminiLiveClient.this.liveConnection.isAvailable();
                    }

                    @Override public boolean sendRealtime(String payload) {
                        return NativeGeminiLiveClient.this.liveConnection.send(payload);
                    }

                    @Override public void onStatus(String text) {
                        NativeGeminiLiveClient.this.listener.onStatus(text);
                    }

                    @Override public void onMicrophoneLevel(
                            double dbfs,
                            double gateDbfs,
                            boolean sending) {
                        NativeGeminiLiveClient.this.listener.onMicrophoneLevel(
                                dbfs, gateDbfs, sending);
                    }

                    @Override public void onUpstreamPcm(
                            byte[] pcm,
                            int count,
                            double rms,
                            double noiseFloor,
                            double gateThreshold) {
                        AudioIncidentRecorder recorder =
                                NativeGeminiLiveClient.this.audioIncidentRecorder;
                        if (recorder != null) {
                            recorder.onUpstreamPcm(
                                    pcm, count, rms, noiseFloor, gateThreshold);
                        }
                    }

                    @Override public void onFailure(
                            String message,
                            Throwable error) {
                        NativeGeminiLiveClient.this.fail(message, error);
                    }
                });

        this.agentResponseCoordinator = new AgentResponseCoordinator(
                this.agentTaskCoordinator,
                new AgentResponseCoordinator.Host() {
                    @Override public void reportStage(String text) {
                        NativeGeminiLiveClient.this.reportStage(text);
                    }

                    @Override public boolean sendInternalDirective(String text) {
                        return NativeGeminiLiveClient.this
                                .sendInternalAgentDirective(text);
                    }

                    @Override public void finishTask(
                            AgentTaskRecord task,
                            String reason,
                            String finalReply) {
                        NativeGeminiLiveClient.this
                                .finishAgentTask(task, reason, finalReply);
                    }
                });

        this.deckRuntimeController = new DeckRuntimeController(
                new DeckRuntimeController.Host() {
                    @Override public boolean isRunning() {
                        return NativeGeminiLiveClient.this.running;
                    }

                    @Override public boolean hasLiveSession() {
                        return NativeGeminiLiveClient.this.liveConnection.isAvailable();
                    }

                    @Override public boolean isInterruptedCurrentTurn() {
                        return NativeGeminiLiveClient.this.interruptedCurrentTurn;
                    }

                    @Override public boolean isAgentMuted() {
                        return NativeGeminiLiveClient.this.agentMuted;
                    }

                    @Override public long lastPlaybackActiveAt() {
                        return NativeGeminiLiveClient.this.liveAudioController
                                .getLastPlaybackActiveAt();
                    }

                    @Override public void resetModelTurnState() {
                        NativeGeminiLiveClient.this.resetCurrentModelTurnState();
                    }

                    @Override public void sendInternalDirective(String text) {
                        NativeGeminiLiveClient.this.sendInternalAgentDirective(text);
                    }

                    @Override public void reportStage(String text) {
                        NativeGeminiLiveClient.this.reportStage(text);
                    }
                });

        this.memoryRuleController = new MemoryRuleController(
                this.appContext,
                new MemoryRuleController.Host() {
                    @Override public void reportStage(String text) {
                        NativeGeminiLiveClient.this.reportStage(text);
                    }

                    @Override public void sendInternalDirective(String text) {
                        NativeGeminiLiveClient.this.sendInternalAgentDirective(text);
                    }

                    @Override public void updateTrustedAction(String action) {
                        NativeGeminiLiveClient.this.userActionScope
                                .updateFromTrustedAction(action);
                    }
                });

        this.toolExecutionCoordinator = new ToolExecutionCoordinator(
                this.runtimeToolExecutor,
                this.deckRuntimeController,
                new ToolExecutionCoordinator.Host() {
                    @Override public JSONObject getSelectedRegionForTool()
                            throws Exception {
                        SelectedRegionContext selected =
                                NativeGeminiLiveClient.this.latestSelectedRegion;
                        if (selected != null
                                && selected.isFresh()
                                && !selected.hardSensitive) {
                            PerformanceMetrics
                                    .recordSelectedRegionMetadataFallback();
                        }
                        return NativeGeminiLiveClient.this
                                .getSelectedRegionContext();
                    }

                    @Override public JSONObject rememberAppGuidance(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .rememberCurrentAppGuidance(args);
                    }

                    @Override public JSONObject listAppGuidance()
                            throws Exception {
                        return NativeGeminiLiveClient.this
                                .listCurrentAppGuidance();
                    }

                    @Override public JSONObject listAppCapabilities(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .listAppCapabilities(args);
                    }

                    @Override public JSONObject runAppCapability(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .runAppCapability(args);
                    }

                    @Override public JSONObject inspectUiForTool(
                            JSONObject args) throws Exception {
                        SelectedRegionContext selected =
                                NativeGeminiLiveClient.this.latestSelectedRegion;
                        if (selected != null
                                && selected.isFresh()
                                && !selected.hardSensitive) {
                            PerformanceMetrics
                                    .recordSelectedRegionFullScreenInspect();
                        }
                        return NativeGeminiLiveClient.this.inspectUi(args);
                    }

                    @Override public JSONObject tapElement(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this
                                .tapSemanticElement(args);
                    }

                    @Override public JSONObject waitForCondition(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .waitForCondition(args);
                    }

                    @Override public JSONObject launchApp(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.launchApp(args);
                    }

                    @Override public JSONObject swipe(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.swipe(args);
                    }

                    @Override public JSONObject tap(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.tap(args);
                    }

                    @Override public JSONObject typeText(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.typeText(args);
                    }

                    @Override public JSONObject searchCurrentApp(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .searchCurrentApp(args);
                    }

                    @Override public JSONObject commitSearch()
                            throws Exception {
                        return NativeGeminiLiveClient.this.commitSearch();
                    }

                    @Override public JSONObject sendText(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this
                                .sendTextToPhone(args);
                    }

                    @Override public JSONObject pressKey(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.pressKey(args);
                    }

                    @Override public JSONObject takePhoto(JSONObject args)
                            throws Exception {
                        return NativeGeminiLiveClient.this.takePhoto(args);
                    }

                    @Override public JSONObject startScreenMonitor(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .startScreenMonitor(args);
                    }

                    @Override public JSONObject waitThenAction(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .waitThenAction(args);
                    }

                    @Override public JSONObject startConversationLoop(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .startConversationLoop(args);
                    }

                    @Override public JSONObject continueConversationLoop(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .continueConversationLoop(args);
                    }

                    @Override public JSONObject stopConversationLoop(
                            JSONObject args) throws Exception {
                        return NativeGeminiLiveClient.this
                                .stopConversationLoop(args);
                    }
                });

        this.helperCoachBridge = this.appContext == null
                ? null : HelperCoachBridge.get(this.appContext);
        if (this.helperCoachBridge != null) {
            this.helperCoachBridge.setAdviceListener(
                    new HelperCoachBridge.AdviceListener() {
                        @Override public boolean onCoachAdvice(
                                HelperCoachRuntimePolicy.Observation observation,
                                HelperCoachRuntimePolicy.Advice advice,
                                String retryTarget,
                                long intentGeneration) {
                            return NativeGeminiLiveClient.this
                                    .queueCoachAdvice(
                                            observation,
                                            advice,
                                            retryTarget,
                                            intentGeneration);
                        }
                    });
        }

        shadowAgentRuntime.setListener(new AgentLedger.Listener() {
            @Override public void onEvent(AgentEvent event, AgentState state) {
                Log.d(TAG, "AgentLedger " + event.type + " => " + state.phase);
            }
        });
        agentRuntimeV2.setListener(new AgentLedger.Listener() {
            @Override public void onEvent(AgentEvent event, AgentState state) {
                Log.d(TAG, "AgentRuntimeV2 " + event.type + " => " + state.phase);
            }
        });
    }


    boolean isRunning() { return running; }
    String getStage() { return stage; }
    String getAudioOutputBackend() {
        return liveAudioController.getAudioOutputBackend();
    }
    boolean canSendVisualFrame() { return running && System.currentTimeMillis() >= visualHoldUntil; }
    boolean isSetupReadyForSelection() {
        return running && setupReady && liveConnection.isAvailable();
    }

    void setAgentMaxSteps(int steps) {
        agentTaskCoordinator.setMaxSteps(steps);
    }
    int getAgentMaxSteps() {
        return agentTaskCoordinator.maxSteps();
    }
    boolean hasActiveAgentTask() {
        return agentTaskCoordinator.hasActive();
    }
    String getAgentTaskStatus() {
        return agentTaskCoordinator.status();
    }
    JSONArray getAgentTaskHistory() {
        return agentTaskCoordinator.historyJson();
    }

    /**
     * Interrupt + Correction.
     *
     * - stop playback immediately
     * - cancel/freeze unfinished phone-agent work
     * - retain only a non-sensitive task hint
     * - open a short window in which an elliptical utterance is interpreted
     *   as a correction to the interrupted/recent task
     */
    boolean beginCorrectionWindow() {
        if (!running) return false;

        shadowAgentRuntime.onInterrupted("USER_CORRECTION");
        agentRuntimeV2.onInterrupted("USER_CORRECTION");

        // IMPORTANT: interrupt is a LOCAL CONTROL EVENT, not a conversation turn.
        // Do not call sendInternalAgentDirective() here. Doing so can make Gemini
        // acknowledge the interruption with "好的/了解/你繼續", which is unwanted.
        if (aiSpeaking) {
            triggerLocalInterruption();
        } else {
            liveAudioController.stopPlayback();
        }

        // Do not retain tool args, typed text, message bodies, or other
        // potentially sensitive content.
        String hint = agentTaskCoordinator.activeHint();
        boolean hadTask = !hint.isEmpty();

        if (hadTask) {
            cancelAgentTask("使用者打斷，等待修正");
        }

        correctionHandler.removeCallbacks(clearCorrectionWindow);
        correctionWindowActive = false;
        correctionWindowUntil = 0L;
        correctionTaskHint = "";
        correctionContextPendingInjection = false;
        reportStage("已打斷，等待下一句指令");
        return true;
    }

    private void consumeCorrectionWindowOnUserSpeech(String inputText) {
        if (!correctionWindowActive || inputText == null || inputText.trim().isEmpty()) return;
        if (System.currentTimeMillis() > correctionWindowUntil) {
            clearCorrectionWindow.run();
            return;
        }

        if (correctionContextPendingInjection) {
            String taskContext = correctionTaskHint == null || correctionTaskHint.isEmpty()
                    ? "最近被打斷的語音回覆或 Agent 任務"
                    : correctionTaskHint;
            // Deferred injection: only now, after a real next utterance exists.
            // Explicitly prohibit acknowledging the mechanics of interruption.
            sendInternalAgentDirective(
                    "【Deferred Correction Context】使用者上一輪曾主動打斷。"
                    + "請把剛收到的最新使用者語句視為主要輸入。若它是『不是這個』『改成…』"
                    + "『上一個』『等等』『不要這樣』等省略式語句，優先承接最近任務做修正；"
                    + "若它是完整且明顯不相關的新命令，視為新目標。"
                    + "不要說『好的』『了解』『你繼續』『你是說…』來確認打斷本身，"
                    + "直接執行修正後的意圖或直接回答；只有缺少必要資訊時才問最小澄清問題。"
                    + "不得自動重試已取消的 mutation。最近任務提示：" + taskContext);
        }

        correctionHandler.removeCallbacks(clearCorrectionWindow);
        correctionWindowActive = false;
        correctionWindowUntil = 0L;
        correctionTaskHint = "";
        correctionContextPendingInjection = false;
    }

    private void touchConversationGoal(String safeHint) {
        long now = System.currentTimeMillis();
        if (conversationGoalId.isEmpty() || now - conversationGoalTouchedAt > CONVERSATION_GOAL_IDLE_MS) {
            conversationGoalId = "goal_" + now;
            conversationGoalTaskIndex = 0;
            conversationGoalHint = "";
            workingContext.resetTransientForNewGoal();
            observationVerificationController.resetNoProgress();
            pendingCondition = null;
            phoneRuntimeExecutor.resetTransientState();
        }
        conversationGoalTouchedAt = now;
        if (safeHint != null && !safeHint.trim().isEmpty()) {
            conversationGoalHint = safeHint.trim();
        }
    }

    private void resetConversationGoal() {
        conversationGoalId = "";
        conversationGoalTouchedAt = 0L;
        conversationGoalTaskIndex = 0;
        conversationGoalHint = "";
    }

    /** Cancels queued work and disconnects the currently blocking local bridge request. */
    boolean cancelAgentTask(String reason) {
        return cancelAgentTask(reason, "");
    }

    private boolean cancelAgentTask(String reason, String category) {
        AgentTaskRecord task = category == null || category.trim().isEmpty()
                ? agentTaskCoordinator.cancelActive(reason)
                : agentTaskCoordinator.cancelActive(reason, category);
        if (task == null) return false;

        cancelPendingCoachAdvice(task.taskId, "TASK_CANCELLED");

        if (helperCoachBridge != null) {
            helperCoachBridge.recordTaskOutcome(
                    task.taskId,
                    currentCoachAppPackage(),
                    GoalIntentKey.derive(task.recipeGoal),
                    Math.max(0L, System.currentTimeMillis() - task.startedAt),
                    task.lastTaskState,
                    task.lastCompletionEvidence,
                    false);
            helperCoachBridge.clearActiveTask(task.taskId);
        }

        sendCancelledToolCalls(toolCallDispatcher.clearPending());
        agentResponseCoordinator.clear();
        phoneRuntimeExecutor.cancelActiveRequest();
        Thread worker = activeToolThread;
        if (worker != null) worker.interrupt();

        liveTurnCoordinator.closeOperationalGeneration(
                task.intentGeneration);
        CrewDebugTrace.record("TASK_CANCELLED", task.intentGeneration,
                "", "NONE", "NONE", task.cancelCategory);
        PerformanceMetrics.markAgentTaskFinished(
                task.taskId, task.intentGeneration, "CANCELLED");
        PerformanceMetrics.recordAgentTask(
                Math.max(0L, System.currentTimeMillis() - task.startedAt));
        reportStage("Agent 任務已停止：" + task.endReason);
        shadowAgentRuntime.onTaskCancelled(task.taskId, task.endReason);
        agentRuntimeV2.onTaskCancelled(task.taskId, task.endReason);
        return true;
    }

    /**
     * Do not promote an effectful TAP, a search result for MEDIA:PLAY, or
     * unverified model narration into whole-task success. Only evidence
     * proven for the ORIGINAL goal can close the prior task.
     */
    private void finishVerifiedPriorGoalBeforeSupersession() {
        AgentTaskRecord previous = agentTaskCoordinator.activeRunning();
        if (previous == null) return;
        boolean verified;
        synchronized (agentTaskCoordinator.monitor()) {
            verified = agentTaskCoordinator.isActive(previous)
                    && !previous.finished
                    && !previous.cancelled
                    && TaskSupersessionEvidencePolicy.canFinalizePriorGoal(
                            GoalIntentKey.derive(previous.recipeGoal),
                            previous.lastTaskState,
                            previous.lastCompletionEvidence,
                            previous.refinedMemoryTerminalVerified,
                            previous.requiresPostActionInspection,
                            previous.blockedReason != null);
        }
        if (!verified) return;
        finishAgentTask(previous, AgentTaskEndReason.COMPLETED,
                previous.finalReply);
    }

    private void supersedeActiveAgentTaskForNewUserInstruction(
            String previousUserTurn,
            String newUserTurn) {
        AgentTaskRecord active = agentTaskCoordinator.activeRunning();
        if (active == null) return;

        UserRetryAfterUnconfirmedOutcomePolicy.Decision retry =
                UserRetryAfterUnconfirmedOutcomePolicy.evaluate(
                        previousUserTurn,
                        newUserTurn,
                        System.currentTimeMillis(),
                        active.lastSuccessfulMutationAtMs,
                        active.mutationActions,
                        active.lastTaskState);
        if (retry.retry) {
            synchronized (agentTaskCoordinator.monitor()) {
                if (agentTaskCoordinator.isActive(active)
                        && !active.finished
                        && !active.cancelled) {
                    active.retryIntentFamily = retry.intentFamily;
                }
            }
            boolean cancelled = cancelAgentTask(
                    "使用者重試尚未確認完成的操作",
                    UserRetryAfterUnconfirmedOutcomePolicy.CATEGORY);
            if (cancelled) {
                reportStage("已收到新指令，停止上一個任務並重新處理");
            }
            return;
        }

        if (cancelAgentTask("新使用者指令取代舊任務")) {
            reportStage("已收到新指令，停止上一個任務");
        }
    }

    /**
     * Start a new finalized user turn without throwing away useful short-term
     * task continuity. The newest turn is authoritative; rootGoal survives only
     * inside the existing 45-second conversation-goal window.
     */
    private void handleRefinedMemoryUserTurn(
            String userText,
            double transcriptConfidence) {
        boolean correctionLike =
                RefinedMemoryEvidencePolicy
                        .looksLikeCorrectionText(userText);
        boolean reliableCorrection =
                RefinedMemoryEvidencePolicy
                        .looksLikeReliableCorrection(
                                userText,
                                transcriptConfidence);
        if (reliableCorrection) {
            long correctionAt = System.currentTimeMillis();
            candidateArbitrationController.recordCorrection(
                    userIntentGeneration,
                    correctionAt,
                    CORRECTION_WINDOW_MS);
        }
        if (!correctionLike) {
            // The user moved on. Do not let a later unrelated correction
            // penalize a memory used by an older task.
            refinedMemoryUseTrace.clear();
            return;
        }
        if (!reliableCorrection) {
            // Preserve the short-lived trace for a possible clearer repeat,
            // but never punish memory from a low-confidence ASR transcript.
            return;
        }

        RefinedMemoryUseTrace.Snapshot trace =
                refinedMemoryUseTrace.consumeRecentCorrection(
                        System.currentTimeMillis());
        if (trace.isEmpty()) return;

        int changed = refinedMemoryStore.applyCorrection(
                trace.usedMemoryIds,
                trace.learnedMemoryIds,
                trace.taskId,
                "USER_CORRECTION");
        if (changed > 0) {
            Log.i(
                    TAG,
                    "RefinedMemory correction quarantined="
                            + changed
                            + " sourceTask="
                            + trace.taskId
                            + " used="
                            + trace.usedMemoryIds.size()
                            + " learned="
                            + trace.learnedMemoryIds.size()
                            + " injections="
                            + trace.injectionCount);
        }
    }

    private void beginNewUserIntent(String userText) {
        beginUserIntent(userText, true);
    }

    private void beginContinuationUserIntent(String userText) {
        beginUserIntent(userText, false);
    }

    private void beginUserIntent(
            String userText,
            boolean supersedeActiveTask) {
        // A new human utterance must not re-label an already verified goal as
        // CANCELLED merely because its final spoken acknowledgement is late.
        // This runs BEFORE WorkingContext changes to the new user's goal.
        if (supersedeActiveTask) {
            finishVerifiedPriorGoalBeforeSupersession();
        }
        String previousUserTurn =
                workingContext.toJson().optString("latestUserTurn", "");

        liveTurnCoordinator.closeOperationalGeneration(
                userIntentGeneration);
        clearPendingInternalDirectiveTurn();

        // Human foreground ownership always outranks a retained auto-chat lease.
        // The original start command is exempt so it can arm/reuse the loop.
        if (conversationLoopRecipe.isActive()
                && ConversationLoopPolicy.shouldYieldToUserTurn(userText)) {
            releaseConversationLoopForHumanTakeover(
                    "USER_TURN_TAKEOVER",
                    false);
        }

        // A finalized user instruction supersedes any incomplete model-turn
        // bookkeeping from the previous interaction.
        resetCurrentModelTurnState();
        synchronized (injectedAppPlaybooks) {
            injectedAppPlaybooks.clear();
        }
        long now = System.currentTimeMillis();
        boolean startNewCapsule = conversationGoalId.isEmpty()
                || now - conversationGoalTouchedAt < 0L
                || now - conversationGoalTouchedAt > CONVERSATION_GOAL_IDLE_MS;

        if (startNewCapsule) {
            conversationGoalId = "goal_" + now;
            conversationGoalTaskIndex = 0;
            conversationGoalHint = "";
            conversationGoalTouchedAt = now;
            workingContext.startNewGoal(userText);
            observationVerificationController.resetNoProgress();
            pendingCondition = null;
            phoneRuntimeExecutor.resetTransientState();
        } else {
            conversationGoalTouchedAt = now;
            workingContext.beginUserTurn(userText);
            // A new user utterance supersedes any old asynchronous wait, even
            // when it is a follow-up within the same task capsule.
            pendingCondition = null;
        }
        MediaFlowDiagnostic.voiceTurn(
                "NEW_INTENT",
                workingContext.toProgressJson()
                        .optString("goalIntent", ""));

        SelectedRegionContext selectedReference = latestSelectedRegion;
        if (selectedReference != null
                && selectedReference.isFresh()
                && !selectedReference.hardSensitive) {
            workingContext.setSelectedReference(
                    selectedReference.sourcePackage,
                    selectedReference.semanticText);
        } else {
            if (selectedReference != null && !selectedReference.isFresh()) {
                latestSelectedRegion = null;
            }
            workingContext.clearSelectedReference();
        }

        String shadowTaskId = "";
        JSONArray cancelledToolCalls;
        synchronized (agentLock) {
            userIntentGeneration++;
            contextPayloadAudit.beginTurn(userIntentGeneration);
            PerformanceMetrics.markAgentUserIntent(userIntentGeneration);
            // Calls that have not started belong to the old utterance. An
            // executing call is additionally guarded by its generation below.
            cancelledToolCalls = toolCallDispatcher.resetForNewIntent();
            shadowTaskId = agentTaskCoordinator.activeTaskId();
        }
        sendCancelledToolCalls(cancelledToolCalls);
        CrewDebugTrace.intent(userIntentGeneration,
                workingContext.toProgressJson().optString("goalIntent", ""));
        LivePipelineDiagnostic.onIntent(userIntentGeneration,
                workingContext.toProgressJson().optString("goalIntent", ""));
        liveSelfDiagnosis.newIntent(userIntentGeneration,
                workingContext.toProgressJson().optString("goalIntent", ""));
        // Never block the Live WebSocket or delay the first action. This
        // optional one-shot planner cannot execute a phone or notebook tool.
        backgroundThinkingPlanner.newIntent(
                userIntentGeneration, userText,
                workingContext.toProgressJson().optString("goalIntent", ""));

        taskRecipeCandidateGeneration = -1L;
        taskRecipeCandidateId = "";

        shadowAgentRuntime.onUserIntent(
                userIntentGeneration, conversationGoalId, shadowTaskId, startNewCapsule);
        agentRuntimeV2.onUserIntent(
                userIntentGeneration, conversationGoalId, shadowTaskId, startNewCapsule);

        if (supersedeActiveTask) {
            supersedeActiveAgentTaskForNewUserInstruction(
                    previousUserTurn,
                    userText);
        }
        Log.d(TAG, "新的使用者意圖：generation=" + userIntentGeneration
                + " capsule=" + (startNewCapsule ? "NEW" : "CONTINUE")
                + " supersede=" + supersedeActiveTask);
    }

    private void mergeFinalizedVoiceSegmentIntoCurrentIntent(
            String effectiveText,
            String reason) {
        conversationGoalTouchedAt = System.currentTimeMillis();
        workingContext.mergeUserTurnSegment(effectiveText);
        // A late speech fragment may change the goal; do not reuse advice
        // based on an earlier partial transcript.
        backgroundThinkingPlanner.invalidate();
        MediaFlowDiagnostic.voiceTurn(
                "MERGED_SEGMENT",
                workingContext.toProgressJson()
                        .optString("goalIntent", ""));
        Log.d(
                TAG,
                "Merged finalized voice segment into generation="
                        + userIntentGeneration
                        + " reason="
                        + (reason == null ? "" : reason));
    }

    private boolean isCurrentUserIntent(long generation) {
        synchronized (agentLock) { return generation == userIntentGeneration; }
    }

    private boolean isFinishedIntentGeneration(long generation) {
        return agentTaskCoordinator.isFinishedIntentGeneration(generation);
    }

    private void sendCancelledToolCalls(JSONArray cancelled) {
        if (cancelled == null || cancelled.length() == 0) return;
        LivePipelineDiagnostic.onCancelledQueued(cancelled.length());
        for (int i = 0; i < cancelled.length(); i++) {
            JSONObject item = cancelled.optJSONObject(i);
            if (item == null) continue;
            CrewDebugTrace.record("TOOL_CANCELLED", userIntentGeneration,
                    item.optString("id", ""), item.optString("name", ""),
                    "NONE", "SUPERSEDED_BY_NEW_INTENT");
        }
        try {
            JSONObject payload = new JSONObject().put("toolResponse",
                    new JSONObject().put("functionResponses", cancelled));
            if (!liveConnection.send(payload.toString())) {
                Log.w(TAG, "Could not report cancelled pending Live tool calls");
            }
        } catch (Exception error) {
            Log.w(TAG, "Could not serialize cancelled Live tool calls", error);
        }
    }

    private void sendFinishedIntentToolResponse(String id, String name) {
        try {
            sendToolResponse(id, name, new JSONObject()
                    .put("success", false)
                    .put("stale", true)
                    .put("blockedByRuntime", true)
                    .put("taskState", "DONE")
                    .put("error", "TASK_ALREADY_FINISHED")
                    .put("instruction",
                            "This user intent already finished. Do not call more tools; wait for a new user instruction."));
        } catch (Exception ignored) {}
    }

    boolean sendText(String text) {
        if (!running || !liveConnection.isAvailable()
                || text == null || text.trim().isEmpty()) return false;
        try {
            String input = text.trim();
            if (audioIncidentRecorder != null) audioIncidentRecorder.markTypedInput(input);

            if (tryHandleRuntimeElementReferenceTurn(input)) {
                listener.onTranscript("你", input);
                return true;
            }
            if (consumePendingUiChoiceInput(input)) return true;
            if (hasPendingUiChoice()) clearPendingUiChoiceSilently();

            handleRefinedMemoryUserTurn(input, -1.0d);
            beginNewUserIntent(input);
            liveHumanTurnBoundary.forceNewTurn(
                    input, System.currentTimeMillis());
            voiceExecutionGuard.onFinalizedTypedTurn(
                    userIntentGeneration, input);
            userActionScope.updateFromUserText(input);
            recordFinalizedSendAuthorization(input);
            if (tryHandleRuntimeAppTeaching(input)) {
                listener.onTranscript("你", input);
                return true;
            }
            if (tryHandleRuntimeSendCurrent(input)) {
                listener.onTranscript("你", input);
                return true;
            }
            JSONObject part = new JSONObject().put("text", text.trim());
            JSONObject turn = new JSONObject().put("role", "user").put("parts", new JSONArray().put(part));
            String payload = new JSONObject().put(
                    "clientContent",
                    new JSONObject()
                            .put("turns", new JSONArray().put(turn))
                            .put("turnComplete", true))
                    .toString();
            boolean sent = liveConnection.send(payload);
            if (sent) {
                contextPayloadAudit.logTypedTurn(
                        userIntentGeneration,
                        ContextPayloadBudget.utf8Bytes(text.trim()),
                        ContextPayloadBudget.utf8Bytes(payload));
                listener.onTranscript("你", text.trim());
            }
            return sent;
        } catch (Exception error) {
            Log.e(TAG, "文字訊息傳送失敗", error);
            return false;
        }
    }

    void sendCameraBytes(final byte[] jpegBytes) {
        if (jpegBytes == null || jpegBytes.length == 0) return;
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean sent = visionController.sendJpegBytes(jpegBytes);
                    Log.d(TAG, sent ? "即時相機視訊影格已送達 Gemini" : "即時相機視訊影格未送達");
                } catch (Exception error) { Log.w(TAG, "相機影格傳送失敗：" + error.getMessage()); }
            }
        }, "crew-native-live-camera").start();
    }

    /** Sends a background visual frame while a native Live call is active. */
    void sendCameraFrame(final String path) {
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean sent = visionController.sendImageFile(path, false);
                    Log.d(TAG, sent ? "相機影格已送達 Gemini" : "相機影格未送達 Gemini");
                } catch (Exception error) { Log.w(TAG, "相機影格傳送失敗：" + error.getMessage()); }
            }
        }, "crew-native-live-camera").start();
    }


    /**
     * Send only the user-selected crop as visual context.
     *
     * IMPORTANT: this method deliberately does NOT update visionController.lastVisionWidth(),
     * visionController.lastVisionHeight(), visionController.lastScreenWidth(), or visionController.lastScreenHeight(). A crop is never
     * a valid coordinate space for phone execution.
     */
    boolean sendSelectedRegion(final SelectedRegionContext selected) {
        if (selected == null
                || !selected.isFresh()
                || selected.hardSensitive
                || !selected.hasFrozenSnapshot()
                || !isSetupReadyForSelection()) {
            return false;
        }

        if (!screenCaptureInProgress.compareAndSet(false, true)) {
            return false;
        }

        latestSelectedRegion = selected;
        workingContext.setSelectedReference(
                selected.sourcePackage, selected.semanticText);

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    boolean sent = visionController.sendSelectedRegionSnapshot(selected);
                    if (!sent) {
                        throw new Exception("selected-region visual channel unavailable");
                    }
                    PerformanceMetrics.recordSelectedRegionCropContext();

                    reportStage("已讀取框選區域，直接說你想怎麼處理");
                    if (appContext != null) {
                        FloatingBubbleManager.getInstance(appContext)
                                .showCompactStatus(
                                        "已框選",
                                        "直接說你想怎麼處理");
                    }
                } catch (Exception error) {
                    Log.w(
                            TAG,
                            "框選區域傳送失敗："
                                    + (error.getMessage() == null
                                            ? error.getClass().getSimpleName()
                                            : error.getMessage()));
                    if (appContext != null) {
                        FloatingBubbleManager.getInstance(appContext)
                                .showCompactStatus(
                                        "框選讀取失敗",
                                        "請重新框選一次");
                    }
                } finally {
                    screenCaptureInProgress.set(false);
                }
            }
        }, "crew-selected-region").start();

        return true;
    }



    void sendScreenFrame() {
        if (!running || !setupReady || !liveConnection.isAvailable()) {
            Log.d(TAG, "略過螢幕影格：Gemini 尚未完成 setupComplete");
            return;
        }
        if (!screenCaptureInProgress.compareAndSet(false, true)) {
            Log.d(TAG, "略過螢幕影格：前一幀截圖仍在處理中，避免延遲堆疊");
            return;
        }
        new Thread(new Runnable() {
            @Override public void run() {
                long perfStarted = android.os.SystemClock.elapsedRealtime();
                boolean perfSuccess = false;
                try {
                    JSONObject result = runtimeToolExecutor.execute(
                            "take_screenshot", new JSONObject());
                    perfSuccess = result.optBoolean("success", false);
                    long sequence = ++screenFrameSequence;
                    Log.d(TAG, perfSuccess ? "螢幕影格 #" + sequence + " 已送達 Gemini（" + System.currentTimeMillis() + "）" : "螢幕影格 #" + sequence + " 未送達 Gemini：" + result.optString("error"));
                } catch (Exception error) {
                    Log.w(TAG, "螢幕影格傳送失敗：" + error.getMessage());
                } finally {
                    PerformanceMetrics.recordScreenFrame(
                            android.os.SystemClock.elapsedRealtime() - perfStarted,
                            perfSuccess);
                    screenCaptureInProgress.set(false);
                }
            }
        }, "crew-native-live-screen").start();
    }

    void start() {
        if (running) return;
        running = true;
        boolean debugEnabled = appContext.getSharedPreferences(
                "crew_debug_lab", android.content.Context.MODE_PRIVATE)
                .getBoolean("enabled", false);
        CrewDebugTrace.setEnabled(debugEnabled);
        if (debugEnabled) CrewDebugTrace.startSession();
        LivePipelineDiagnostic.startSession(System.currentTimeMillis());
        liveSelfDiagnosis.reset();
        lastAppOpenRecoveryGeneration = -1L;
        lastNoToolTurnTraceGeneration = -1L;
        loadVoiceprintProfile();
        reportStage("建立 Gemini WebSocket…");
        liveConnection.start();
    }

    private void connect() {
        if (!running) return;
        liveConnection.connect();
    }

    private volatile long serverInterruptedCount = 0L;
    private volatile boolean agentMuted = false;
    private volatile boolean aiSpeaking = false;
    private volatile boolean interruptedCurrentTurn = false;
    private final Handler interruptionHandler = new Handler(Looper.getMainLooper());
    private static final long CORRECTION_WINDOW_MS = 12_000L;
    private volatile boolean correctionWindowActive = false;
    private volatile long correctionWindowUntil = 0L;
    private volatile String correctionTaskHint = "";
    private volatile boolean correctionContextPendingInjection = false;
    private final Handler correctionHandler = new Handler(Looper.getMainLooper());
    private final Runnable clearCorrectionWindow = new Runnable() {
        @Override public void run() {
            correctionWindowActive = false;
            correctionWindowUntil = 0L;
            correctionTaskHint = "";
            correctionContextPendingInjection = false;
        }
    };
    private final Runnable clearInterruptedFallback = new Runnable() {
        @Override public void run() {
            // Some interrupted turns never carry turnComplete.  Never let a
            // stale guard permanently discard audio from the next answer.
            interruptedCurrentTurn = false;
        }
    };
    private volatile boolean allowVoiceInterruption = true; // 🎙️ 語音插話：預設開啟（隨時自由說話打斷 AI；若關閉則為防插話保護模式）
    boolean isDeckAutoAdvanceActive() {
        return deckRuntimeController.isAutoAdvanceActive();
    }
    void setDeckAutoAdvanceActive(boolean active) {
        deckRuntimeController.setAutoAdvanceActive(active);
    }

    void configureDeckStartup(String mode, String deckId) {
        deckRuntimeController.configureStartup(mode, deckId);
    }

    void configureDeckStartup(String mode, String deckId, String workspaceId) {
        deckRuntimeController.configureStartup(mode, deckId, workspaceId);
    }





    boolean isAgentMuted() { return agentMuted; }

    boolean isAppTeachModeArmed() {
        if (appTeachModeArmed && System.currentTimeMillis() > appTeachModeUntilMs) {
            clearAppTeachModeState();
            PerformanceMetrics.recordAppTeachExpired();
        }
        return appTeachModeArmed;
    }

    boolean armAppTeachMode() {
        if (!running) return false;
        appTeachModeArmed = true;
        appTeachModeUntilMs = System.currentTimeMillis() + APP_TEACH_MODE_TTL_MS;
        PerformanceMetrics.recordAppTeachArmed();
        return true;
    }

    boolean cancelAppTeachMode() {
        boolean wasArmed = isAppTeachModeArmed();
        clearAppTeachModeState();
        if (wasArmed) PerformanceMetrics.recordAppTeachCancelled();
        return wasArmed;
    }

    private void clearAppTeachModeState() {
        appTeachModeArmed = false;
        appTeachModeUntilMs = 0L;
    }

    private boolean isRuntimeAppTeachHandledGeneration(long generation) {
        return generation >= 0L && generation == runtimeAppTeachHandledGeneration;
    }

    boolean isAiSpeaking() { return aiSpeaking; }
    boolean isVoiceInterruptionAllowed() { return allowVoiceInterruption; }
    boolean isSetupReady() { return setupReady; }
    void setAllowVoiceInterruption(boolean allow) { this.allowVoiceInterruption = allow; }
    String getNoiseMode() { return noiseMode; }
    void setNoiseMode(String mode) { noiseMode = "quiet".equals(mode) || "noisy".equals(mode) ? mode : "auto"; }
    int getNoiseSuppression() { return noiseSuppression; }
    void setNoiseSuppression(int value) { noiseSuppression = Math.max(0, Math.min(100, value)); }
    int getInterruptionSensitivity() { return interruptionSensitivity; }
    void setInterruptionSensitivity(int value) { interruptionSensitivity = Math.max(0, Math.min(100, value)); }

    void loadVoiceprintProfile() {
        // Voiceprint bypassed for direct, robust latency-free communication
        Log.d(TAG, "🎙️ 原生收音初始化完成（無聲紋延遲門控，直連模式）");
    }

    boolean toggleAgentMute() {
        // 🛑 Tap-to-Interrupt: If AI is speaking, clicking center button instantly interrupts the AI
        if (aiSpeaking) {
            markCurrentTurnInterrupted();
            aiSpeaking = false;
            liveAudioController.stopPlayback();
            listener.onSpeakingChanged(false);
            // Send zeroed silence frame to trigger Gemini server VAD turn completion instantly
            try {
                if (liveConnection.isAvailable()) {
                    byte[] silence = new byte[3200];
                    JSONObject root = new JSONObject();
                    JSONObject audio = new JSONObject();
                    audio.put("mimeType", "audio/pcm;rate=16000");
                    audio.put("data", Base64.encodeToString(silence, Base64.NO_WRAP));
                    root.put("realtimeInput", new JSONObject().put("audio", audio));
                    liveConnection.send(root.toString());
                }
            } catch (Exception ignored) {}
            return false; // remains unmuted, but interrupted
        }
        agentMuted = !agentMuted;
        return agentMuted;
    }



    private void triggerLocalInterruption() {
        markCurrentTurnInterrupted();
        aiSpeaking = false;
        liveAudioController.stopPlayback();
        listener.onSpeakingChanged(false);
        Log.d(TAG, "⚡ 本地零延遲語音插話觸發：立即停止播放並無縫收音");
    }

    private void markCurrentTurnInterrupted() {
        interruptedCurrentTurn = true;
        deckRuntimeController.onTurnInterrupted();
        interruptionHandler.removeCallbacks(clearInterruptedFallback);
        interruptionHandler.postDelayed(clearInterruptedFallback, 1800);
    }

    void stop() {
        contextPayloadAudit.flushTurn();
        if (helperCoachBridge != null) {
            helperCoachBridge.setAdviceListener(null);
            helperCoachBridge.clearActiveTask(
                    agentTaskCoordinator.activeTaskId());
        }
        stopConversationDelegation("LIVE_SESSION_STOPPED");
        backgroundThinkingPlanner.stop();
        workingContext.setPendingTask("");

        boolean wasRunning = running;
        correctionHandler.removeCallbacks(clearCorrectionWindow);
        correctionWindowActive = false;
        correctionWindowUntil = 0L;
        correctionTaskHint = "";
        correctionContextPendingInjection = false;
        resetConversationGoal();
        pendingCondition = null;
        observationVerificationController.clearSemanticTransient();
        workingContext.clear();
        cancelAgentTask("通話已結束");
        deckRuntimeController.cancelAutoAdvance();
        resetCurrentModelTurnState();
        running = false;
        setupReady = false;
        interruptionHandler.removeCallbacks(clearInterruptedFallback);
        liveAudioController.stop();
        voiceExecutionGuard.clear();
        liveTurnCoordinator.reset();
        liveHumanTurnBoundary.reset();
        clearPendingInternalDirectiveTurn();
        internalCoachToolIds.clear();
        internalCoachAdviceByToolId.clear();
        liveConnection.stop();
        if (wasRunning) listener.onStopped("已結束");
    }

    /** Avoid logging base64 PCM: formatting those large messages can starve audio. */
    private void logInboundFrame(String text, boolean binary) {
        String kind = text.contains("setupComplete") || text.contains("setup_complete") ? "setupComplete"
                : text.contains("toolCall") || text.contains("tool_call") ? "toolCall"
                : text.contains("inlineData") || text.contains("inline_data") ? "audio/modelTurn"
                : text.contains("turnComplete") || text.contains("turn_complete") ? "turnComplete" : "server event";
        Log.d(TAG, "Gemini " + (binary ? "binary " : "") + kind + " (" + text.length() + " chars)");
    }
    private void handleJson(String raw) throws Exception {
        GeminiLiveTurnHandler.Frame frame =
                geminiLiveTurnHandler.parse(raw);
        LivePipelineDiagnostic.onFrame(frame.interactionStatus, frame.turnComplete,
                frame.modelTurnPresent || !frame.outputText.isEmpty(),
                frame.hasToolCalls());
        if ("IDLE".equalsIgnoreCase(frame.interactionStatus)) {
            CrewDebugTrace.record("LIVE_FRAME", userIntentGeneration, "",
                    "", "", "IDLE");
        } else if ("IN_PROGRESS".equalsIgnoreCase(frame.interactionStatus)) {
            CrewDebugTrace.record("LIVE_FRAME", userIntentGeneration, "",
                    "", "", "IN_PROGRESS");
        } else if (frame.turnComplete) {
            CrewDebugTrace.record("LIVE_FRAME", userIntentGeneration, "",
                    "", "", "TURN_COMPLETE");
        }
        boolean interactionComplete = LiveInteractionCompletionPolicy.isComplete(
                liveModel.usesThinking(),
                frame.interactionStatus,
                frame.turnComplete,
                hasFreshInput(frame),
                frame.hasToolCalls(),
                toolCallDispatcher.inFlightCountForTest());
        boolean utteranceComplete = isModelUtteranceComplete(frame);

        if (!frame.interimInputText.isEmpty()) {
            liveHumanTurnBoundary.noteInterim(
                    frame.interimInputText,
                    System.currentTimeMillis());
            liveTurnCoordinator.closeOperationalGeneration(
                    userIntentGeneration);
            clearPendingInternalDirectiveTurn();
            voiceExecutionGuard.onInterimVoice(
                    frame.interimInputText);
        }

        if (frame.resumable && !frame.resumptionHandle.isEmpty()) {
            resumptionHandle = frame.resumptionHandle;
        }

        if (frame.goAway) {
            if (resumptionHandle == null
                    || resumptionHandle.isEmpty()) {
                throw new Exception(
                        "Gemini 要求結束通話，但未提供可續接 session");
            }
            reportStage("🔄 正在延續長通話…");
            reconnecting = true;
            liveConnection.closeForReconnect(
                    "Resuming Gemini Live session");
            new Handler(Looper.getMainLooper()).postDelayed(
                    new Runnable() {
                        @Override public void run() {
                            connect();
                        }
                    },
                    120);
            return;
        }

        if (frame.setupComplete) {
            CrewDebugTrace.record("LIVE_FRAME", userIntentGeneration,
                    "", "NONE", "NONE", "SETUP_COMPLETE");
            setupReady = true;
            reportStage("🎙️ 已連線，直接說話");
            liveAudioController.start();
            deckRuntimeController.dispatchStartupIfNeeded(
                    setupReady);
            return;
        }

        // Finalized transcription text is authoritative, but one finalized
        // segment is not automatically a brand-new foreground intent. Gemini
        // Live may finalize multiple speech segments while the human experiences
        // one spoken instruction.
        String completeUserInput = frame.inputText;
        if (!completeUserInput.isEmpty()) {
            clearPendingInternalDirectiveTurn();
            if (audioIncidentRecorder != null) {
                audioIncidentRecorder.onVoiceTranscript(
                        completeUserInput);
            }
            listener.onTranscript(
                    "你", completeUserInput);

            // Session lifetime is user-owned. Explicit close phrases are handled
            // locally so Gemini cannot forget, delay, or reinterpret the request.
            if (UserActionScope.isExplicitEndCallCommand(
                    completeUserInput)) {
                reportStage("已收到結束指令");
                stop();
                return;
            }

            if (tryHandleRuntimeElementReferenceTurn(
                    completeUserInput)) {
                return;
            }

            if (consumePendingUiChoiceInput(
                    completeUserInput)) {
                return;
            }

            if (hasPendingUiChoice()) {
                clearPendingUiChoiceSilently();
            }

            long voiceRoutingStartedAt = System.nanoTime();
            String voiceBoundaryDecision = "";
            String voiceBoundaryReason = "";
            String effectiveUserInput = completeUserInput;
            boolean continuedHumanTurn = false;
            VoiceExecutionGuard.TurnDisposition voiceDisposition;

            // A pending sensitive-action confirmation is intentionally a
            // distinct human turn; preserve the existing confirmation lease.
            boolean pendingVoiceConfirmation =
                    !voiceExecutionGuard.pendingSummary().isEmpty();
            if (pendingVoiceConfirmation) {
                voiceDisposition =
                        voiceExecutionGuard.onFinalizedVoiceTurn(
                                userIntentGeneration + 1L,
                                completeUserInput,
                                frame.inputConfidence);
                boolean confirmationContinuation =
                        voiceDisposition
                                != VoiceExecutionGuard.TurnDisposition.NORMAL;
                if (confirmationContinuation) {
                    beginContinuationUserIntent(completeUserInput);
                } else {
                    beginNewUserIntent(completeUserInput);
                }
                voiceBoundaryDecision = "VOICE_CONFIRMATION";
                voiceBoundaryReason = confirmationContinuation
                        ? "CONFIRMATION_RESPONSE" : "CONFIRMATION_REPLACED";
                liveHumanTurnBoundary.forceNewTurn(
                        completeUserInput,
                        System.currentTimeMillis());
                PerformanceMetrics.recordLiveHumanTurnNewIntent(
                        confirmationContinuation
                                ? "VOICE_CONFIRMATION"
                                : "CONFIRMATION_REPLACED");
            } else {
                AgentTaskRecord activeVoiceTask =
                        agentTaskCoordinator.activeRunning();
                Thread foregroundToolWorker = activeToolThread;
                boolean activeForegroundOperation =
                        activeVoiceTask != null
                                && (activeVoiceTask.requiresPostActionInspection
                                    || (foregroundToolWorker != null
                                        && foregroundToolWorker.isAlive()));
                boolean activeAgentThinking =
                        activeVoiceTask != null
                                && activeVoiceTask.awaitingModel;
                LiveHumanTurnBoundary.Resolution boundary =
                        liveHumanTurnBoundary.resolve(
                                completeUserInput,
                                System.currentTimeMillis(),
                                activeVoiceTask != null,
                                activeVoiceTask == null
                                        ? -1L
                                        : activeVoiceTask.intentGeneration,
                                userIntentGeneration,
                                liveTurnCoordinator.latest().generation,
                                frame.interactionStatus,
                                frame.waitingForInput,
                                frame.interrupted,
                                activeForegroundOperation,
                                activeAgentThinking);

                effectiveUserInput = boundary.effectiveText;
                voiceBoundaryDecision = boundary.decision.name();
                voiceBoundaryReason = boundary.reason;
                if (boundary.decision
                        == LiveHumanTurnBoundary.Decision.NEW_INTENT) {
                    handleRefinedMemoryUserTurn(
                            effectiveUserInput,
                            frame.inputConfidence);
                    beginNewUserIntent(effectiveUserInput);
                    PerformanceMetrics.recordLiveHumanTurnNewIntent(
                            boundary.reason);
                } else {
                    continuedHumanTurn = true;
                    mergeFinalizedVoiceSegmentIntoCurrentIntent(
                            effectiveUserInput,
                            boundary.reason);
                    if (boundary.decision
                            == LiveHumanTurnBoundary.Decision
                                    .BIND_CURRENT_GENERATION) {
                        PerformanceMetrics.recordLiveHumanTurnBoundCurrent(
                                boundary.reason);
                    } else {
                        PerformanceMetrics.recordLiveHumanTurnMergedSegment(
                                boundary.reason);
                    }
                }

                voiceDisposition =
                        voiceExecutionGuard.onFinalizedVoiceTurn(
                                userIntentGeneration,
                                effectiveUserInput,
                                frame.inputConfidence);
            }

            VoiceDebugTrace.record(
                    appContext,
                    completeUserInput,
                    voiceBoundaryDecision,
                    voiceBoundaryReason,
                    frame.inputConfidence,
                    (System.nanoTime() - voiceRoutingStartedAt) / 1_000_000L);

            authorizationTranscript =
                    effectiveUserInput;
            if (authorizationTranscript.length() > 4096) {
                authorizationTranscript =
                        authorizationTranscript.substring(
                                0, 4096);
            }

            if (voiceDisposition
                    == VoiceExecutionGuard.TurnDisposition.CONFIRMATION_ACCEPTED) {
                workingContext.setPendingTask("");
                reportStage("語音確認完成，等待執行原動作");
            } else {
                if (continuedHumanTurn) {
                    userActionScope.updateFromContinuedUserText(
                            effectiveUserInput);
                } else {
                    userActionScope.updateFromUserText(
                            effectiveUserInput);
                }
                if (voiceDisposition
                        == VoiceExecutionGuard.TurnDisposition.CONFIRMATION_REJECTED) {
                    workingContext.setPendingTask("");
                    reportStage("已取消上一個語音確認");
                }
            }
            recordFinalizedSendAuthorization(
                    effectiveUserInput);

            if (tryHandleRuntimeAppTeaching(
                    effectiveUserInput)) {
                return;
            }
            if (tryHandleRuntimeSendCurrent(
                    effectiveUserInput)) {
                return;
            }
            if (isStopAgentTaskPhrase(
                    effectiveUserInput)) {
                deckRuntimeController.cancelAutoAdvance();
                cancelAgentTask(
                        "使用者語音停止任務");
            } else if (memoryRuleController.processInput(
                    effectiveUserInput)) {
                return;
            }
        }

        boolean responseHasToolCall =
                frame.hasToolCalls();
        boolean responseHasModelAudio = false;
        boolean responseHasModelText = false;
        for (GeminiLiveTurnHandler.ModelPart part
                : frame.modelParts) {
            if (part.hasAudio()) responseHasModelAudio = true;
            if (part.hasText()) responseHasModelText = true;
        }
        boolean substantiveModelProgress =
                LiveModelProgressPolicy.hasSubstantiveProgress(
                        responseHasToolCall,
                        frame.outputText,
                        frame.modelTurnPresent,
                        responseHasModelAudio,
                        responseHasModelText);

        if (responseHasToolCall) {
            authorizationTranscript = "";
            boolean internalDirectiveToolFrame =
                    consumePendingInternalDirectiveToolFrame(
                            userIntentGeneration);
            if (internalDirectiveToolFrame) {
                liveTurnCoordinator.openOperationalGeneration(
                        userIntentGeneration);
            }
            markCurrentModelTurnToolCall(
                    toolCallsAllowDeckNarrationAdvance(
                            frame.toolCalls));
            agentResponseCoordinator.clear();
            for (int i = 0;
                    i < frame.toolCalls.length();
                    i++) {
                JSONObject call =
                        frame.toolCalls.optJSONObject(i);
                if (call != null) {
                    if (internalDirectiveToolFrame) {
                        try {
                            call.put(
                                    "_crew_internal_directive",
                                    true);
                        } catch (Exception ignored) {}
                    }
                    LivePipelineDiagnostic.onToolFrame(
                            call.optString("name", ""),
                            call.optJSONObject("args") == null ? "" :
                                    call.optJSONObject("args").optString("action", ""));
                    CrewDebugTrace.record("LIVE_TOOL_CALL", userIntentGeneration,
                            call.optString("id", ""),
                            call.optString("name", ""),
                            call.optJSONObject("args") == null ? "" :
                                    call.optJSONObject("args").optString("action", ""),
                            "NONE");
                    liveSelfDiagnosis.toolReceived(
                            call.optString("id", ""), userIntentGeneration,
                            call.optString("name", ""),
                            call.optJSONObject("args") == null ? "" :
                                    call.optJSONObject("args").optString("action", ""));
                    executeToolAsync(call);
                }
            }
        }

        liveHumanTurnBoundary.observeServerState(
                frame.turnComplete,
                frame.interactionStatus,
                frame.waitingForInput);

        if (!frame.serverPresent) {
            if (utteranceComplete) {
                finishModelUtterance(interactionComplete);
            }
            reportInteractionStatus(frame, responseHasModelAudio);
            maybeRecoverNoToolAppOpen(frame, interactionComplete);
            return;
        }

        if (frame.interrupted) {
            long interruptedIndex =
                    ++serverInterruptedCount;
            long lastBargeInAdmissionAt =
                    liveAudioController
                            .getLastBargeInAdmissionAt();
            long sinceBargeInMs =
                    lastBargeInAdmissionAt <= 0L
                            ? -1L
                            : Math.max(
                                    0L,
                                    System.currentTimeMillis()
                                            - lastBargeInAdmissionAt);
            Log.w(
                    TAG,
                    "0120 serverContent.interrupted #"
                            + interruptedIndex
                            + " aiSpeaking="
                            + aiSpeaking
                            + " allowVoiceInterruption="
                            + allowVoiceInterruption
                            + " sinceBargeInAdmitMs="
                            + sinceBargeInMs
                            + " outputState="
                            + liveAudioController
                                    .getLastAudioOutputState());
            liveAudioController.stopPlayback();
            if (aiSpeaking) {
                aiSpeaking = false;
                listener.onSpeakingChanged(false);
            }
            interruptionHandler.removeCallbacks(
                    clearInterruptedFallback);
            interruptedCurrentTurn = false;
            resetCurrentModelTurnState();
            return;
        }

        boolean agentAwaitingIncompleteAction =
                isAgentAwaitingIncompleteAction();
        boolean clearAgentWatchdog =
                LiveModelProgressPolicy.shouldClearAgentWatchdog(
                        responseHasToolCall,
                        substantiveModelProgress,
                        agentAwaitingIncompleteAction);

        if (clearAgentWatchdog
                && !responseHasToolCall) {
            // A completed/answer-ready task may progress via final text/audio.
            // An incomplete phone task must produce the next tool call instead.
            agentResponseCoordinator.onModelResponse();
        } else if (!responseHasToolCall
                && frame.modelTurnPresent) {
            Log.d(
                    TAG,
                    substantiveModelProgress
                            && agentAwaitingIncompleteAction
                            ? "Model output without next action; keep Agent action watchdog armed"
                            : "Empty modelTurn envelope; keep Agent response watchdog armed");
        }

        if (!frame.outputText.isEmpty()
                && !runtimeSendCurrentExecuting
                && !shouldWithholdUnverifiedAgentReply()) {
            if (!responseHasToolCall) {
                Log.d(
                        TAG,
                        "0047 transcript received; waiting for Gemini PCM");
            }
            listener.onTranscript(
                    "Gemini", frame.outputText);
        }

        if (frame.modelTurnPresent) {
            authorizationTranscript = "";
            if (substantiveModelProgress) {
                visualHoldUntil =
                        System.currentTimeMillis() + 1800;
            }

            boolean withholdForVerification =
                    shouldWithholdUnverifiedAgentReply()
                            || runtimeSendCurrentExecuting;
            if (!interruptedCurrentTurn
                    && !withholdForVerification) {
                if (substantiveModelProgress
                        && !aiSpeaking) {
                    aiSpeaking = true;
                    listener.onSpeakingChanged(true);
                }

                for (GeminiLiveTurnHandler.ModelPart part
                        : frame.modelParts) {
                    if (part.hasAudio()) {
                        byte[] responsePcm =
                                Base64.decode(
                                        part.audioBase64,
                                        Base64.DEFAULT);
                        noteCurrentModelTurnAudioReceived(
                                responsePcm.length);
                        boolean audioAccepted =
                                liveAudioController.enqueueAudio(
                                        responsePcm);
                        if (!responseHasToolCall
                                && audioAccepted) {
                            markCurrentModelTurnSpeech();
                            liveHumanTurnBoundary.noteModelSpeech();
                            markAgentUserVisibleReplyProduced();
                        }
                    }

                    if (part.hasText()) {
                        if (!responseHasToolCall) {
                            appendAgentFinalText(part.text);
                        }
                        listener.onTranscript(
                                "Gemini", part.text);
                    }
                }
            } else if (withholdForVerification) {
                Log.d(
                        TAG,
                        "暫緩未驗證的 Agent 回覆，等待 inspect_ui 證據");
            }
        }

        if (responseHasModelAudio || responseHasModelText) {
            CrewDebugTrace.record("MODEL_SPEECH", userIntentGeneration,
                    "", "NONE", "NONE", "NONE");
        }
        if (utteranceComplete) {
            finishModelUtterance(interactionComplete);
        }
        reportInteractionStatus(frame, responseHasModelAudio);
        maybeRecoverNoToolAppOpen(frame, interactionComplete);

    }

    private void maybeRecoverNoToolAppOpen(
            GeminiLiveTurnHandler.Frame frame, boolean interactionComplete) {
        if (frame == null || !running
                || agentTaskCoordinator.activeRunning() != null) return;
        LiveTurnCoordinator.FinalizedTurn last = liveTurnCoordinator.latest();
        if (last.generation != userIntentGeneration) return;
        int calls = LivePipelineDiagnostic.currentIntentTools();
        boolean completedSpokenNoToolTurn =
                frame.turnComplete
                && currentModelTurnProducedSpeech
                && !frame.hasToolCalls()
                && calls == 0
                && toolCallDispatcher.inFlightCountForTest() == 0
                && !hasFreshInput(frame);
        if (completedSpokenNoToolTurn
                && lastNoToolTurnTraceGeneration != userIntentGeneration) {
            lastNoToolTurnTraceGeneration = userIntentGeneration;
            CrewDebugTrace.record("NO_TOOL_TURN_COMPLETE",
                    userIntentGeneration, "", "NONE", "NONE",
                    "NO_TOOL_CALL");
        }
        // An intermediate spoken turn is diagnostic evidence only. Never
        // send clientContent while Extended Thinking is IN_PROGRESS: an
        // outbound turnComplete would interrupt the pending background work.
        if (!interactionComplete) return;
        String goal = workingContext.toProgressJson().optString("goalIntent", "");
        boolean shouldNudge = LiveAppOpenRecoveryPolicy.shouldRecover(
                goal, last.text, currentForegroundPackageName(),
                frame.interactionStatus, hasFreshInput(frame),
                calls, lastAppOpenRecoveryGeneration == userIntentGeneration);
        if (!shouldNudge) return;
        lastAppOpenRecoveryGeneration = userIntentGeneration;
        CrewDebugTrace.record("RECOVERY_REQUESTED", userIntentGeneration,
                "", "phone_action", "OPEN_APP", "RECOVERY_ONCE");
        markPendingInternalDirectiveTurn(userIntentGeneration);
        boolean sent = sendInternalAgentDirective(
                "【Runtime 同一指令工具續接】上一句使用者已明確要求開啟一個 App，"
                        + "但本次回應在沒有任何手機工具呼叫的情況下就結束了。"
                        + "現在不要口頭宣稱已開啟、不要 TAP 舊畫面；"
                        + "請直接呼叫 phone_action(action=OPEN_APP, target=剛才使用者指定的 App 名稱)。"
                        + "如無法辨識名稱就簡短詢問，不要猜測。");
        if (!sent) {
            CrewDebugTrace.record("RECOVERY_FAILED", userIntentGeneration,
                    "", "phone_action", "OPEN_APP", "SOCKET_CLOSED");
            clearPendingInternalDirectiveTurn();
            Log.w(TAG, "Bounded app-open recovery could not reach Live server");
        } else {
            reportStage("正在補上未執行的 App 開啟動作…");
        }
    }

    private static boolean isModelUtteranceComplete(
            GeminiLiveTurnHandler.Frame frame) {
        if (frame == null) return false;
        String status = frame.interactionStatus == null
                ? ""
                : frame.interactionStatus.trim().toUpperCase(Locale.ROOT);
        return frame.turnComplete
                || ("IDLE".equals(status)
                    && !hasFreshInput(frame));
    }

    private static boolean hasFreshInput(
            GeminiLiveTurnHandler.Frame frame) {
        return frame != null
                && (!frame.inputText.isEmpty()
                    || !frame.interimInputText.isEmpty());
    }

    private void finishModelUtterance(boolean interactionComplete) {
        boolean deckNarrationTurn =
                shouldAutoAdvanceDeckAfterCurrentTurn();
        boolean deckTurnWasInterrupted = interruptedCurrentTurn;

        liveAudioController.finishTurn();
        visualHoldUntil = System.currentTimeMillis() + 1000;
        interruptedCurrentTurn = false;
        interruptionHandler.removeCallbacks(clearInterruptedFallback);
        if (aiSpeaking) {
            aiSpeaking = false;
            listener.onSpeakingChanged(false);
        }

        if (!interactionComplete) return;

        if (shouldEvaluateAgentTaskAtTurnComplete()) {
            agentResponseCoordinator.finishIfAwaitingModel();
        }
        closeOperationalGenerationIfIdle();
        clearExpiredInternalDirectiveTurn();
        deckRuntimeController.onNarrationTurnComplete(
                deckNarrationTurn,
                deckTurnWasInterrupted);
        resetCurrentModelTurnState();
    }

    private void reportInteractionStatus(
            GeminiLiveTurnHandler.Frame frame,
            boolean modelAudioPresent) {
        if (frame == null || frame.interactionStatus == null) return;
        String status = frame.interactionStatus.trim().toUpperCase(Locale.ROOT);
        if ("IN_PROGRESS".equals(status)) {
            boolean utteranceEnded = frame.turnComplete;
            boolean statusChanged = !"IN_PROGRESS".equals(
                    lastReportedInteractionStatus);
            if (utteranceEnded || (statusChanged && !modelAudioPresent)) {
                reportStage("🤔 Gemini 正在思考並處理任務…");
            }
            lastReportedInteractionStatus = status;
        } else if ("IDLE".equals(status)) {
            boolean becameIdle = !"IDLE".equals(
                    lastReportedInteractionStatus);
            lastReportedInteractionStatus = status;
            if (becameIdle && !hasFreshInput(frame)
                    && !frame.turnComplete && !modelAudioPresent) {
                reportStage("🎙️ 已就緒，請說話");
            }
        }
    }

    /**
     * 0054: auto-advance after audible narration. A Deck-only tool call may
     * precede that narration in the same model turn; unrelated tools still block it.
     */
    private boolean shouldAutoAdvanceDeckAfterCurrentTurn() {
        synchronized (agentLock) {
            return DeckTurnAdvancePolicy.shouldAdvance(
                    currentModelTurnProducedSpeech,
                    currentModelTurnReceivedAudio,
                    currentModelTurnBlocksDeckAutoAdvance);
        }
    }

    /**
     * 0052: standalone send-only commands never depend on Gemini tool choice.
     * Runtime owns the physical SEND_CURRENT operation.
     */
    private void recordFinalizedSendAuthorization(String text) {
        liveTurnCoordinator.onFinalizedUserTurn(userIntentGeneration, text);

        taskRecipeCandidateGeneration = -1L;
        taskRecipeCandidateId = "";
        if (userActionScope.canSend()
                || userActionScope.blocksNamedRecipientMessagingAction()) {
            return;
        }

        JSONObject progress = workingContext.toProgressJson();
        String currentPackage = progress.optString("currentApp", "");
        TaskRecipeStore.Match match =
                taskRecipeStore.findMatching(text, currentPackage);
        if (match != null && !match.id.isEmpty()) {
            taskRecipeCandidateGeneration = userIntentGeneration;
            taskRecipeCandidateId = match.id;
            Log.i(TAG, "TaskRecipe candidate generation="
                    + userIntentGeneration + " steps=" + match.stepCount);
        }
    }

    /**
     * Gemini Live may emit send_text in one frame and the finalized user
     * transcription in the next. Give only SEND a short grace window so the
     * authoritative user transcript can arrive. The model tool call itself
     * never grants permission.
     */
    private long awaitFinalizedOperationalGeneration(
            String requestedName,
            JSONObject requestedArgs,
            long queuedGeneration,
            boolean internalDirective) {
        if (!requiresFinalizedOperationalTurn(
                requestedName, requestedArgs)) {
            return queuedGeneration;
        }

        LiveTurnCoordinator.FinalizedTurn latest =
                liveTurnCoordinator.latest();
        LiveTurnOrderingPolicy.Decision decision =
                LiveTurnOrderingPolicy.decide(
                        internalDirective,
                        queuedGeneration,
                        latest.generation,
                        liveTurnCoordinator
                                .isOperationalGenerationOpen(
                                        queuedGeneration));

        if (decision
                == LiveTurnOrderingPolicy.Decision
                        .BYPASS_INTERNAL) {
            PerformanceMetrics.recordLiveTurnOrderingInternalBypass();
            return queuedGeneration;
        }
        if (decision
                == LiveTurnOrderingPolicy.Decision
                        .USE_QUEUED_GENERATION) {
            return queuedGeneration;
        }
        if (decision
                == LiveTurnOrderingPolicy.Decision
                        .USE_NEXT_FINALIZED_GENERATION) {
            PerformanceMetrics.recordLiveTurnOrderingReconciled(
                    queuedGeneration,
                    latest.generation,
                    0L);
            return latest.generation;
        }

        long waitStarted = System.currentTimeMillis();
        PerformanceMetrics.recordLiveTurnOrderingWait();
        LiveTurnCoordinator.FinalizedTurn finalized =
                liveTurnCoordinator.awaitOperationalOrNext(
                        queuedGeneration, 2500L);
        long waitedMs =
                Math.max(
                        0L,
                        System.currentTimeMillis() - waitStarted);
        if (finalized.generation == queuedGeneration
                && liveTurnCoordinator
                        .isOperationalGenerationOpen(
                                queuedGeneration)) {
            PerformanceMetrics.recordLiveTurnOrderingReconciled(
                    queuedGeneration,
                    finalized.generation,
                    waitedMs);
            Log.i(
                    TAG,
                    "Operational tool bound to finalized current generation wait="
                            + waitedMs
                            + "ms generation="
                            + queuedGeneration
                            + " name="
                            + requestedName);
            return queuedGeneration;
        }

        if (finalized.generation == queuedGeneration + 1L) {
            PerformanceMetrics.recordLiveTurnOrderingReconciled(
                    queuedGeneration,
                    finalized.generation,
                    waitedMs);
            Log.i(
                    TAG,
                    "Operational tool reconciled after finalized transcript wait="
                            + waitedMs
                            + "ms queuedGeneration="
                            + queuedGeneration
                            + " finalizedGeneration="
                            + finalized.generation
                            + " name="
                            + requestedName);
            return finalized.generation;
        }

        PerformanceMetrics.recordLiveTurnOrderingTimeout(
                queuedGeneration,
                finalized.generation,
                waitedMs);
        return Long.MIN_VALUE;
    }

    private boolean requiresFinalizedOperationalTurn(
            String requestedName,
            JSONObject requestedArgs) {
        if (SemanticPhoneAction.TOOL_NAME.equals(requestedName)) {
            return true;
        }
        return "send_text".equals(requestedName)
                || "start_conversation_loop".equals(requestedName)
                || "stop_conversation_loop".equals(requestedName)
                || "end_voice_session".equals(requestedName)
                || "wait_then_action".equals(requestedName)
                || "cancel_schedule".equals(requestedName);
    }

    private long awaitFinalizedSendAuthorization(
            String requestedName,
            JSONObject requestedArgs,
            long queuedGeneration) {
        if (!"send_text".equals(requestedName)) {
            return queuedGeneration;
        }

        AgentTaskRecord delegatedTask =
                agentTaskCoordinator.active();
        if (delegatedTask != null
                && conversationLoopRecipe.canSend()
                && delegatedSendLease.canSend(
                        delegatedTask.taskId)) {
            return queuedGeneration;
        }

        long currentGeneration = userIntentGeneration;
        if (queuedGeneration == currentGeneration
                && userActionScope.canSend()) {
            return queuedGeneration;
        }

        LiveTurnCoordinator.FinalizedTurn finalized =
                liveTurnCoordinator.latest();

        if (finalized.generation != queuedGeneration + 1L) {
            finalized = liveTurnCoordinator.awaitNextAfter(
                    queuedGeneration, 1400L);
        }
        if (finalized.generation != queuedGeneration + 1L) {
            return queuedGeneration;
        }

        // A standalone send-only utterance is Runtime-owned. Never re-arm a
        // model send after Runtime has already claimed that finalized turn.
        if (runtimeSendCurrentHandledGeneration == finalized.generation
                && SendAuthorization.isStandaloneCurrentScreenSendCommand(
                        finalized.text)) {
            return finalized.generation;
        }

        if (!sendToolMatchesFinalizedUserIntent(
                requestedArgs, finalized.text)) {
            return queuedGeneration;
        }

        if (!ensureSendAuthorizationFromFinalized(
                finalized, requestedArgs)) {
            return queuedGeneration;
        }

        return finalized.generation;
    }

    private long awaitFinalizedLiteralTypeGeneration(
            String requestedName,
            JSONObject requestedArgs,
            long queuedGeneration) {
        String text = literalTypeText(requestedName, requestedArgs);
        if (text.isEmpty() || text.length() > 64) {
            return queuedGeneration;
        }

        LiveTurnCoordinator.FinalizedTurn latest =
                liveTurnCoordinator.latest();
        if (latest.generation == queuedGeneration
                && typeToolMatchesFinalizedIntent(text, latest.text)) {
            return queuedGeneration;
        }

        LiveTurnCoordinator.FinalizedTurn finalized =
                liveTurnCoordinator.awaitNextAfter(
                        queuedGeneration, 900L);
        if (finalized.generation != queuedGeneration + 1L
                || !typeToolMatchesFinalizedIntent(
                        text, finalized.text)) {
            return queuedGeneration;
        }

        Log.i(
                TAG,
                "TYPE reconciled to finalized turn generation="
                        + finalized.generation);
        return finalized.generation;
    }

    private String literalTypeText(
            String requestedName,
            JSONObject requestedArgs) {
        JSONObject args = requestedArgs == null
                ? new JSONObject() : requestedArgs;
        if ("type_text".equals(requestedName)) {
            return args.optString("text", "").trim();
        }
        if (SemanticPhoneAction.TOOL_NAME.equals(requestedName)
                && "TYPE".equalsIgnoreCase(
                        args.optString("action", "").trim())) {
            return args.optString("text", "").trim();
        }
        return "";
    }

    private boolean typeToolMatchesFinalizedIntent(
            String toolText,
            String finalizedText) {
        if (toolText == null
                || toolText.trim().isEmpty()
                || finalizedText == null
                || finalizedText.trim().isEmpty()) {
            return false;
        }
        String normalizedTool = TextMatch.caseFold(toolText)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()]", "");
        String normalizedFinal = TextMatch.caseFold(finalizedText)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()]", "");
        return !normalizedTool.isEmpty()
                && normalizedFinal.contains(normalizedTool);
    }

    private boolean sendToolMatchesFinalizedUserIntent(
            JSONObject requestedArgs,
            String finalizedText) {
        if (requestedArgs == null || finalizedText == null) return false;
        String toolText = requestedArgs.optString("text", "").trim();
        if (toolText.isEmpty()) {
            return SendAuthorization.isStandaloneCurrentScreenSendCommand(finalizedText);
        }
        String normalizedTool = TextMatch.caseFold(toolText)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()]", "");
        String normalizedFinal = TextMatch.caseFold(finalizedText)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()]", "");
        return !normalizedTool.isEmpty() && normalizedFinal.contains(normalizedTool);
    }

    private boolean ensureSendAuthorizationFromFinalized(
            LiveTurnCoordinator.FinalizedTurn finalized,
            JSONObject requestedArgs) {
        if (finalized == null
                || finalized.generation != userIntentGeneration
                || userActionScope.isMessageCommitDispatched()
                || runtimeSendCurrentExecuting
                || runtimeSendCurrentHandledGeneration
                        == finalized.generation) {
            return false;
        }

        SendAuthorization probe = new SendAuthorization();
        probe.updateFromUserText(finalized.text);
        if (!probe.canAttempt()) {
            return false;
        }
        if (!sendToolMatchesFinalizedUserIntent(
                requestedArgs, finalized.text)) {
            return false;
        }

        userActionScope.updateFromUserText(finalized.text);
        boolean restored = userActionScope.canSend();
        if (restored) {
            Log.i(
                    TAG,
                    "RuntimeSend restored authorization from finalized turn generation="
                            + finalized.generation);
        }
        return restored;
    }

    private void setConversationWaitingVisual(boolean waiting) {
        try {
            FloatingBubbleManager.getInstance(appContext)
                    .setConversationWaiting(waiting);
        } catch (Exception ignored) {}
    }

    private void stopConversationDelegation(String reason) {
        String stopReason =
                reason == null || reason.isEmpty()
                        ? "CONVERSATION_DELEGATION_STOPPED"
                        : reason;
        conversationLoopRecipe.stop(stopReason);
        delegatedSendLease.revoke(stopReason);
        setConversationWaitingVisual(false);
        workingContext.setPendingTask("");
    }

    private void releaseConversationLoopForHumanTakeover(
            String reason,
            boolean cancelLoopOwnedTask) {
        if (!conversationLoopRecipe.isActive()
                && !delegatedSendLease.isActive()) {
            return;
        }

        AgentTaskRecord active = agentTaskCoordinator.activeRunning();
        boolean loopOwnedTask = isConversationLoopOwnedTask(active);

        stopConversationDelegation(
                reason == null || reason.isEmpty()
                        ? "HUMAN_TAKEOVER"
                        : reason);

        if (cancelLoopOwnedTask && loopOwnedTask) {
            cancelAgentTask("使用者接管自動聊天");
        }
        reportStage("自動聊天已讓出控制");
    }

    private boolean tryHandleRuntimeSendCurrent(String inputText) {
        if (!UserActionScope.isStandaloneCurrentScreenSendCommand(inputText)) {
            return false;
        }
        if (!userActionScope.canSend()) {
            return false;
        }

        final long generation;
        synchronized (agentLock) {
            generation = userIntentGeneration;
        }

        runtimeSendCurrentHandledGeneration = generation;
        runtimeSendCurrentExecuting = true;
        runtimeSendGuardUntil = Long.MAX_VALUE;

        new Thread(new Runnable() {
            @Override public void run() {
                JSONObject result;
                try {
                    result = sendTextToPhone(new JSONObject());
                } catch (Exception error) {
                    result = new JSONObject();
                    try {
                        result.put("success", false)
                                .put("stage", "RUNTIME")
                                .put("error", error.getMessage() == null
                                        ? "SEND_CURRENT_FAILED"
                                        : error.getMessage());
                    } catch (Exception ignored) {}
                }

                runtimeSendCurrentExecuting = false;
                runtimeSendGuardUntil = System.currentTimeMillis() + 1200L;

                if (!isCurrentUserIntent(generation)) {
                    return;
                }

                boolean success = result.optBoolean("success", false);
                String stage = result.optString("stage", success ? "DONE" : "UNKNOWN");
                String error = result.optString("error", "");

                try {
                    FloatingBubbleManager.getInstance(appContext).showRuntimeUiState(
                            success
                                    ? RuntimeUiState.success("已送出", "")
                                    : RuntimeUiState.error(
                                            "訊息尚未送出",
                                            stage + (error.isEmpty()
                                                    ? ""
                                                    : " · " + error)));
                } catch (Exception ignored) {}

                workingContext.updateLastResult(success ? "STEP_OK" : "STEP_FAILED");

                try {
                    if (success) {
                        sendInternalAgentDirective(
                                "【Runtime Send 完成】目前輸入框已送出一次。"
                                + "不要再呼叫工具，只用一句很短的話告知使用者已送出。");
                    } else {
                        sendInternalAgentDirective(
                                "【Runtime Send 未完成】Runtime 沒有重送。stage="
                                + stage + (error.isEmpty() ? "" : " error=" + error)
                                + "。不要呼叫手機工具；只用一句很短的話告知使用者尚未送出。");
                    }
                } catch (Exception ignored) {}
            }
        }, "CrewRuntimeSendCurrent").start();

        return true;
    }

    private boolean isStopAgentTaskPhrase(String text) {
        String clean = text == null ? "" : text.replaceAll("\\s+", "");
        return clean.contains("停止任務") || clean.contains("取消任務") || clean.contains("停止執行") || clean.contains("停止agent")
                || clean.contains("停止簡報") || clean.contains("暫停簡報") || clean.contains("不要翻頁") || clean.contains("先別翻頁") || clean.contains("關閉簡報");
    }

    /** 0033: Runtime matches; recorded plans execute without Gemini phone tools. */








    private static String mapToSupportedVoice(String name) {
        if (name == null || name.trim().isEmpty()) return "Kore";
        String v = name.trim();
        // Keep the configured current Gemini Live voice intact.  The old client
        // collapsed 30 picker entries into five voices, so audition and calls
        // never matched.  Legacy names are retained only for existing installs.
        for (VoiceInfo voice : VoiceCatalog.ALL_VOICES) {
            if (voice.name.equalsIgnoreCase(v)) return voice.name;
        }
        if ("Ganymede".equalsIgnoreCase(v)) return "Gacrux";
        if ("Titan".equalsIgnoreCase(v) || "Caliban".equalsIgnoreCase(v)) return "Alnilam";
        if ("Hyperion".equalsIgnoreCase(v) || "Mimas".equalsIgnoreCase(v)) return "Puck";
        if ("Aegaeon".equalsIgnoreCase(v) || "Prospero".equalsIgnoreCase(v)) return "Rasalgethi";
        if ("Callisto".equalsIgnoreCase(v) || "Rhea".equalsIgnoreCase(v)
                || "Dione".equalsIgnoreCase(v) || "Galatea".equalsIgnoreCase(v)) return "Kore";
        if ("Europa".equalsIgnoreCase(v) || "Io".equalsIgnoreCase(v)
                || "Tethys".equalsIgnoreCase(v) || "Ariel".equalsIgnoreCase(v)
                || "Miranda".equalsIgnoreCase(v) || "Sycorax".equalsIgnoreCase(v)
                || "Titania".equalsIgnoreCase(v)) return "Aoede";
        return "Kore"; // Default fallback (Kore, Callisto, Rhea, Dione, Miranda, Galatea)
    }

    private String buildSetup() throws Exception {
        JSONObject root = new JSONObject(); JSONObject setup = new JSONObject();
        LiveModelSelection.Config model = liveModel;
        setup.put("model", "models/" + model.model);
        JSONObject generation = new JSONObject();
        generation.put("responseModalities", new JSONArray().put("AUDIO"));
        // Gemini 4 Live uses one endpoint for fast and thinking modes. Fast
        // mode omits thinkingConfig; deeper modes set thinkingLevel and require
        // every declared function to be asynchronous.
        if (model.usesThinking()) {
            generation.put("thinkingConfig", new JSONObject()
                    .put("thinkingLevel", model.thinkingLevel));
        }
        String safeVoice = mapToSupportedVoice(voiceName);
        generation.put("speechConfig", new JSONObject().put("voiceConfig", new JSONObject().put("prebuiltVoiceConfig", new JSONObject().put("voiceName", safeVoice))));
        setup.put("generationConfig", generation);

        // 0097: Gemini server VAD is the speech/turn authority. Android keeps
        // capture/AEC/NS, but Runtime no longer guesses speech from RMS energy.
        JSONObject automaticActivityDetection = new JSONObject()
                .put("disabled", false)
                .put("startOfSpeechSensitivity", "START_SENSITIVITY_HIGH")
                .put("endOfSpeechSensitivity", "END_SENSITIVITY_LOW")
                .put("prefixPaddingMs", SERVER_VAD_PREFIX_PADDING_MS)
                .put("silenceDurationMs", SERVER_VAD_SILENCE_DURATION_MS);
        setup.put("realtimeInputConfig", new JSONObject()
                .put("automaticActivityDetection", automaticActivityDetection)
                .put("activityHandling", "START_OF_ACTIVITY_INTERRUPTS"));
        Log.i(TAG, "0097 server VAD active: start=HIGH end=LOW prefix="
                + SERVER_VAD_PREFIX_PADDING_MS + "ms silence="
                + SERVER_VAD_SILENCE_DURATION_MS + "ms");
        // Match the web Live session: its context is continuously compressed,
        // and Gemini can renew the socket before the upstream lifetime expires.
        setup.put("contextWindowCompression", new JSONObject().put("triggerTokens", "25000")
                .put("slidingWindow", new JSONObject().put("targetTokens", "10000")));
        if (resumptionHandle != null && !resumptionHandle.isEmpty()) {
            setup.put("sessionResumption", new JSONObject().put("handle", resumptionHandle));
        } else {
            setup.put("sessionResumption", new JSONObject());
        }
        JSONObject inputAudioTranscription = new JSONObject()
                .put("mode", "SMART")
                .put("customVocabulary", new JSONArray()
                        .put("Crew")
                        .put("Crew Helper")
                        .put("Gemini")
                        .put("Google Maps")
                        .put("Apple Music")
                        .put("WhatsApp")
                        .put("LINE")
                        .put("YouTube")
                        .put("Samsung")
                        .put("One UI"));
        setup.put("inputAudioTranscription", inputAudioTranscription);
        setup.put("outputAudioTranscription", new JSONObject());
        JSONArray modelTools =
                LiveToolCatalog.build(
                        deckRuntimeController.isSessionMode(),
                        deckRuntimeController.isCreateStartup(),
                        deckRuntimeController.isPresentStartup(),
                        deckRuntimeController.hasWorkspaceStartup());
        if (model.usesThinking()) {
            for (int i = 0; i < modelTools.length(); i++) {
                JSONObject declaration = modelTools.optJSONObject(i);
                if (declaration != null) {
                    declaration.put("behavior", "NON_BLOCKING");
                }
            }
        }
        CrewDebugTrace.count("TOOL_CATALOG", userIntentGeneration,
                "NONE", modelTools.length());
        boolean phoneToolDeclared = false;
        for (int i = 0; i < modelTools.length(); i++) {
            JSONObject declaration = modelTools.optJSONObject(i);
            if (declaration != null
                    && "phone_action".equals(
                            declaration.optString("name", ""))) {
                phoneToolDeclared = true;
                break;
            }
        }
        CrewDebugTrace.count("PHONE_TOOL_DECLARED",
                userIntentGeneration, "NONE", phoneToolDeclared ? 1 : 0);
        setup.put("tools", new JSONArray().put(new JSONObject().put(
                "functionDeclarations", modelTools)));
        String customPrompt = this.customPrompt;
        String deckInstruction = "";
        if (deckRuntimeController.isSessionMode()) {
            deckInstruction = deckRuntimeController.isCreateStartup()
                    ? LivePrompt.DECK_CREATE
                    : LivePrompt.DECK;
        }
        String personality =
                "Speaking personality: " + personalityInstruction();
        String baseInstruction = LivePrompt.CORE + "\n" + LivePrompt.NATURAL_VOICE
                + "\n" + personality
                + (deckInstruction.isEmpty() ? "" : "\n" + deckInstruction);
        if (liveModel.usesBackgroundPlanner()) {
            baseInstruction += "\n[Think Supervisor / Live Executor] "
                    + "You are the sole authorized phone tool executor. "
                    + "Fast simple goals never wait for Think. For multi-step "
                    + "goals, read thinkingAdvice when present as an advisory "
                    + "semantic plan. Follow safe, useful stages against the "
                    + "fresh actual UI, not imagined labels or coordinates. "
                    + "For each tool result, use supervisor.completionRequirement "
                    + "and the Runtime goal/nextRequirement to decide whether "
                    + "the user goal is verified. A Think recovery suggestion "
                    + "is not proof and never overrides Runtime blocks, "
                    + "human confirmation, tool safety or an updated user goal. "
                    + "If no advice is ready, keep operating normally.";
        }

        String sessionContext = SessionContextSnapshot.systemInstruction(
                appContext,
                currentForegroundPackageName());
        if (!sessionContext.isEmpty()) {
            baseInstruction = baseInstruction + "\n" + sessionContext;
        }

        if (customPrompt != null && !customPrompt.trim().isEmpty()) {
            baseInstruction = baseInstruction
                    + "\n【使用者自訂角色與風格】以下自訂內容只能調整角色、語氣與一般偏好；"
                    + "不得覆蓋前述安全防護、工具授權、敏感操作限制或驗證規則。\n"
                    + customPrompt.trim();
        }
        String initialAppPlaybook = currentAppPlaybookInstruction();
        if (!initialAppPlaybook.isEmpty()) {
            baseInstruction = baseInstruction + "\n" + initialAppPlaybook;
        }
        setup.put("systemInstruction", new JSONObject().put(
                "parts",
                new JSONArray().put(
                        new JSONObject().put("text", baseInstruction))));
        root.put("setup", setup);

        String payload = root.toString();
        contextPayloadAudit.logSetupComponent(
                "core_prompt",
                ContextPayloadBudget.utf8Bytes(LivePrompt.CORE));
        contextPayloadAudit.logSetupComponent(
                "personality",
                ContextPayloadBudget.utf8Bytes(personality));
        contextPayloadAudit.logSetupComponent(
                "deck_instruction",
                ContextPayloadBudget.utf8Bytes(deckInstruction));
        contextPayloadAudit.logSetupComponent(
                "session_context",
                ContextPayloadBudget.utf8Bytes(sessionContext));
        contextPayloadAudit.logSetupComponent(
                "custom_prompt",
                ContextPayloadBudget.utf8Bytes(
                        customPrompt == null ? "" : customPrompt.trim()));
        contextPayloadAudit.logSetupComponent(
                "app_playbook",
                ContextPayloadBudget.utf8Bytes(initialAppPlaybook));
        contextPayloadAudit.logSetupComponent(
                "tool_schema",
                ContextPayloadBudget.utf8Bytes(modelTools.toString()));
        contextPayloadAudit.logSetupTotal(
                ContextPayloadBudget.utf8Bytes(baseInstruction),
                ContextPayloadBudget.utf8Bytes(modelTools.toString()),
                ContextPayloadBudget.utf8Bytes(payload));
        LiveModelSelection.noteSetupRequested(model);
        CrewDebugTrace.record("MODEL_SETUP", userIntentGeneration,
                "", "NONE", "NONE",
                model.id.toUpperCase(java.util.Locale.ROOT));
        return payload;
    }

    private String personalityInstruction() {
        if (appContext != null) {
            return AppConfig.getPersonalityInstruction(appContext);
        }
        return liveToneInstruction();
    }

    private String liveToneInstruction() {
        if ("natural".equals(liveTone)) return "自然對話；語氣平衡、清楚，不刻意表演。";
        if ("lively".equals(liveTone)) return "活潑有精神；節奏明快、帶正向情緒，但不可浮誇或過度喧鬧。";
        if ("professional".equals(liveTone)) return "專業俐落；條理清晰、用詞精確、少寒暄。";
        if ("calm".equals(liveTone)) return "沉穩安定；放慢些許節奏，使用溫和且讓人安心的語氣。";
        if ("urgent".equals(liveTone)) return "緊急直接；先說最重要的結論與下一步，保持冷靜、不可製造恐慌。";
        return "溫暖親切；自然帶有友善起伏，讓人容易感受關心，但保持簡潔。";
    }



    private void executeToolAsync(final JSONObject call) {
        final long generation;
        synchronized (agentLock) {
            generation = userIntentGeneration;
        }
        toolCallDispatcher.enqueue(call, generation);
    }

    /**
     * Safe model-facing overview: current generation only, and at most eight
     * already-sanitized Debug Lab events when manual tracing is enabled.
     */
    private JSONObject buildLiveDiagnosticSummary(long generation)
            throws Exception {
        LiveSelfDiagnosisPolicy.Snapshot state =
                liveSelfDiagnosis.snapshot(generation);
        JSONObject out = new JSONObject()
                .put("success", true)
                .put("scope", "CURRENT_INTENT")
                .put("intentGeneration", state.generation)
                .put("goalIntent", state.goal)
                .put("lastTool", state.lastTool)
                .put("lastAction", state.lastAction)
                .put("lastFailureCode", state.failure)
                .put("observedToolCalls", state.observedCalls)
                .put("failures", state.failures)
                .put("recoveryOffered", state.recoveryOffered)
                .put("recoveryConsumed", state.recoveryConsumed)
                .put("instruction",
                        "這是本次指令的 Runtime 證據摘要，不是根因證明。"
                                + "未經 Runtime 驗證不可宣稱操作成功。");
        CrewDebugTrace.Snapshot trace = CrewDebugTrace.snapshot();
        if (trace.enabled) {
            String[] lines = trace.jsonl.split("\\n");
            JSONArray recent = new JSONArray();
            int first = Math.max(0, lines.length - 96);
            for (int i = first; i < lines.length; i++) {
                if (lines[i].isEmpty()) continue;
                JSONObject event;
                try {
                    event = new JSONObject(lines[i]);
                } catch (Exception ignored) {
                    continue;
                }
                if (event.optLong("generation", -1L) != generation) continue;
                if (recent.length() == 8) {
                    JSONArray tail = new JSONArray();
                    for (int j = 1; j < recent.length(); j++) {
                        tail.put(recent.opt(j));
                    }
                    recent = tail;
                }
                recent.put(event);
            }
            out.put("debugEvents", recent);
            out.put("debugEventsDropped", trace.dropped);
        }
        return out;
    }

    /**
     * Generates at most one low-risk option per finalized user generation.
     * This tool DOES NOT execute it or grant extra Android permissions.
     */
    private JSONObject buildLiveRecoveryOptions(long generation)
            throws Exception {
        LiveSelfDiagnosisPolicy.Snapshot state =
                liveSelfDiagnosis.snapshot(generation);
        AgentTaskRecord active = agentTaskCoordinator.activeRunning();
        boolean canInspect = active == null
                || active.consecutiveVisualObservations < 2;
        LiveSelfDiagnosisPolicy.Option option = liveSelfDiagnosis.offer(
                generation,
                liveTurnCoordinator.latest().text,
                currentForegroundPackageName(),
                canInspect);
        JSONObject out = new JSONObject()
                .put("success", true)
                .put("scope", "CURRENT_INTENT")
                .put("intentGeneration", generation)
                .put("failureCode", state.failure)
                .put("hasRecoveryOption", option != null)
                .put("maxRecoveryAttempts", 1)
                .put("bypassesRuntimeSafety", false);
        if (option != null) {
            JSONObject next = new JSONObject()
                    .put("tool", option.tool)
                    .put("reason", option.reason);
            if (!"NONE".equals(option.action)) {
                next.put("action", option.action);
            }
            if (!option.target.isEmpty()) {
                next.put("target", option.target);
            }
            out.put("option", next);
            out.put("instruction",
                    "只能用上述一般工具嘗試一次；所有操作仍必須通過 Runtime 驗證。"
                            + "若被拒絕或失敗，停止復原並向使用者說明。");
        } else {
            out.put("instruction",
                    "沒有足夠證據或安全且未使用的復原方案。"
                            + "不可猜測座標、重複相同動作或繞過 Runtime。");
        }
        return out;
    }

    private void executeSingleTool(final JSONObject call) {
        LivePipelineDiagnostic.onExecution();
        final String id = call.optString("id", "tool_" + System.nanoTime());
        final String requestedName = call.optString("name", "unknown");
        final JSONObject requestedArgs = call.optJSONObject("args") == null
                ? new JSONObject() : call.optJSONObject("args");
        MediaFlowDiagnostic.modelTool(
                "RECEIVED",
                requestedName,
                requestedArgs.optString("action", ""),
                workingContext.toProgressJson()
                        .optString("goalIntent", ""));
        long callIntentGeneration = call.optLong("_crew_intent_generation", -1L);
        boolean internalDirectiveTool =
                call.optBoolean(
                        "_crew_internal_directive",
                        false);

        // Gemini Live may emit the tool frame before the authoritative
        // finalized user transcript. User-originated operational tools must
        // bind to an explicitly open finalized generation. Runtime internal
        // directives are marked separately and bypass this user-turn barrier.
        long reconciledGeneration = awaitFinalizedOperationalGeneration(
                requestedName,
                requestedArgs,
                callIntentGeneration,
                internalDirectiveTool);
        if (reconciledGeneration == Long.MIN_VALUE) {
            CrewDebugTrace.record("RUNTIME_GATE", callIntentGeneration,
                    id, requestedName,
                    requestedArgs.optString("action", ""),
                    "OPERATIONAL_TURN_NOT_FINALIZED");
            MediaFlowDiagnostic.toolGate(
                    "OPERATIONAL_TURN_NOT_FINALIZED",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            try {
                sendToolResponse(
                        id,
                        requestedName,
                        runtimeBlocked(
                                "OPERATIONAL_TURN_NOT_FINALIZED",
                                "工具 frame 先於 authoritative finalized user turn 到達。Runtime 已阻止沿用上一輪 generation；不要向使用者宣告功能失敗，等待目前使用者語句 finalized 後由新 turn 繼續。"));
            } catch (Exception ignored) {}
            return;
        }
        reconciledGeneration = awaitFinalizedSendAuthorization(
                requestedName, requestedArgs, reconciledGeneration);
        reconciledGeneration = awaitFinalizedLiteralTypeGeneration(
                requestedName, requestedArgs, reconciledGeneration);

        if (reconciledGeneration != callIntentGeneration) {
            callIntentGeneration = reconciledGeneration;
            try {
                call.put("_crew_intent_generation", callIntentGeneration);
            } catch (Exception ignored) {}
            // Live function calls may precede authoritative transcription.
            // Rebind diagnosis to the reconciled generation, not arrival time.
            liveSelfDiagnosis.toolReceived(id, callIntentGeneration,
                    requestedName, requestedArgs.optString("action", ""));

            LiveTurnCoordinator.FinalizedTurn finalizedTurn =
                    liveTurnCoordinator.latest();
            if (runtimeSendCurrentHandledGeneration == callIntentGeneration
                    && finalizedTurn.generation == callIntentGeneration
                    && SendAuthorization.isStandaloneCurrentScreenSendCommand(
                            finalizedTurn.text)) {
                JSONObject runtimeOwned = new JSONObject();
                try {
                    runtimeOwned.put("success", true)
                            .put("taskState", "IN_PROGRESS")
                            .put("runtimeHandled", "SEND_CURRENT")
                            .put(
                                    "message",
                                    "Runtime 已接管這次送出；不要再呼叫 send_text 或其他 mutation。");
                    sendToolResponse(id, requestedName, runtimeOwned);
                } catch (Exception ignored) {}
                return;
            }
        }

        if (!isCurrentUserIntent(callIntentGeneration)) {
            CrewDebugTrace.record("RUNTIME_GATE", callIntentGeneration,
                    id, requestedName,
                    requestedArgs.optString("action", ""),
                    "STALE_USER_INTENT");
            MediaFlowDiagnostic.toolGate(
                    "STALE_USER_INTENT",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            // The user has already spoken a new command.  Do not execute a
            // queued mutation from the old turn, and do not create a new task
            // record that would inherit its repeat counter.
            shadowAgentRuntime.onStaleActionRejected(
                    id, requestedName, callIntentGeneration, userIntentGeneration);
            sendBlockedToolResponse(id, requestedName, "使用者已有新指令，舊操作已取消。");
            return;
        }
        if (isFinishedIntentGeneration(callIntentGeneration)) {
            MediaFlowDiagnostic.toolGate(
                    "FINISHED_INTENT",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            PerformanceMetrics.recordStalePostFinishTool(requestedName);
            sendFinishedIntentToolResponse(id, requestedName);
            return;
        }
        JSONObject coachPreflightFailure = preflightCoachSyntheticCall(
                call, callIntentGeneration);
        if (coachPreflightFailure != null) {
            try { sendToolResponse(id, requestedName, coachPreflightFailure); }
            catch (Exception ignored) {}
            return;
        }
        // The privileged virtual-display experiment was intentionally retired.
        // A stale model background_phone call or explicit virtual-display
        // request MUST NOT be silently redirected to the physical display.
        LiveTurnCoordinator.FinalizedTurn virtualRequestTurn = liveTurnCoordinator.latest();
        String requestText = virtualRequestTurn.generation == callIntentGeneration
                ? virtualRequestTurn.text : "";
        if (RetiredVirtualDisplayPolicy.mustBlock(requestText, requestedName)) {
            CrewDebugTrace.record("RUNTIME_GATE", callIntentGeneration, id,
                    requestedName, requestedArgs.optString("action", ""),
                    "VIRTUAL_DISPLAY_REMOVED");
            try {
                sendToolResponse(id, requestedName, runtimeBlocked(
                        "VIRTUAL_DISPLAY_REMOVED",
                        "已移除需要 Shizuku／ADB Shell 的背景虛擬螢幕操作；"
                        + "沒有將此操作轉到手機主螢幕。如需操作主螢幕，請明確重新下達指令。"));
            } catch (Exception ignored) {}
            return;
        }

        // Read-only diagnosis is handled after stale/finished generation gates
        // but before any semantic mutation or Android Runtime operation.
        if ("inspect_runtime_trace".equals(requestedName)
                || "get_recovery_options".equals(requestedName)) {
            try {
                JSONObject diagnostic = "inspect_runtime_trace".equals(requestedName)
                        ? buildLiveDiagnosticSummary(callIntentGeneration)
                        : buildLiveRecoveryOptions(callIntentGeneration);
                sendToolResponse(id, requestedName, diagnostic);
                // A diagnostic lookup is not a terminal phone step. The Live
                // response watchdog must remain armed for the next model action.
                AgentTaskRecord waitingTask = agentTaskCoordinator.activeRunning();
                if (waitingTask != null) {
                    synchronized (agentTaskCoordinator.monitor()) {
                        if (agentTaskCoordinator.isActive(waitingTask)
                                && !waitingTask.finished
                                && !waitingTask.cancelled) {
                            waitingTask.awaitingModel = true;
                            waitingTask.watchdogPrompted = false;
                        }
                    }
                    agentResponseCoordinator.scheduleWatchdog(waitingTask);
                }
            } catch (Exception error) {
                Log.w(TAG, "Read-only Live diagnosis response failed", error);
            }
            return;
        }

        // A published recovery option is consumed only through the ordinary
        // phone/inspection tool path, never bypassing preflight or permission.
        if (liveSelfDiagnosis.isRecoveryTargetMismatch(callIntentGeneration,
                requestedName, requestedArgs.optString("action", ""),
                requestedArgs.optString("target", ""))) {
            try {
                sendToolResponse(id, requestedName, runtimeBlocked(
                        "RECOVERY_TARGET_MISMATCH",
                        "復原目標與 Runtime 核准的選項不同，不執行。"
                                + "請依 get_recovery_options 的 target 原樣呼叫，"
                                + "或停止並詢問使用者。"));
            } catch (Exception ignored) {}
            return;
        }
        if (liveSelfDiagnosis.isRepeatedRecovery(callIntentGeneration,
                requestedName, requestedArgs.optString("action", ""))) {
            try {
                sendToolResponse(id, requestedName, runtimeBlocked(
                        "RECOVERY_LIMIT_REACHED",
                        "這次指令的安全復原已用過一次，不可重複。"
                                + "請向使用者回報尚未完成的原因。"));
            } catch (Exception ignored) {}
            return;
        }
        liveSelfDiagnosis.consumeRecovery(callIntentGeneration,
                requestedName, requestedArgs.optString("action", ""));

        String currentGoalIntent =
                workingContext.toProgressJson().optString("goalIntent", "");
        if (ToolIntentRoutingPolicy.requiresOpenAppAction(
                currentGoalIntent,
                requestedName,
                requestedArgs.optString("action", ""),
                liveTurnCoordinator.latest().text)) {
            CrewDebugTrace.record("RUNTIME_GATE", callIntentGeneration,
                    id, requestedName,
                    requestedArgs.optString("action", ""),
                    "APP_OPEN_ACTION_REQUIRED");
            try {
                sendToolResponse(id, requestedName, runtimeBlocked(
                        "APP_OPEN_ACTION_REQUIRED",
                        "使用者最新指令是開啟 App。這個非 OPEN_APP 動作與目前目的不符；"
                                + "不要點擊舊畫面或播放控制。請改用 "
                                + "phone_action(action=OPEN_APP, target=使用者指定的 App)。"));
            } catch (Exception error) {
                Log.w(TAG, "Failed to report incompatible app-open tool", error);
            }
            return;
        }
        if (isRuntimeAppTeachHandledGeneration(callIntentGeneration)) {
            MediaFlowDiagnostic.toolGate(
                    "APP_TEACH_HANDLED",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            PerformanceMetrics.recordAppTeachToolSuppressed();
            JSONObject handled = new JSONObject();
            try {
                handled.put("success", true);
                handled.put("runtimeHandled", "APP_TEACH");
                handled.put("message", runtimeAppTeachHandledMessage.isEmpty()
                        ? "Runtime 已處理這次 App 教學；不要再呼叫工具，只要簡短回覆使用者。"
                        : runtimeAppTeachHandledMessage);
                sendToolResponse(id, requestedName, handled);
            } catch (Exception ignored) {}
            return;
        }

        // Element-reference mode is a hard human boundary. The user's numbered
        // answer/cancel is consumed directly by Runtime before model routing.
        // Any model tool arriving while the overlay is active is therefore
        // stale/queued work and must not change or re-observe the screen.
        if (ElementReferenceWaitPolicy.shouldBlockModelTool(
                ElementReferenceRuntime.isActive(),
                requestedName)) {
            MediaFlowDiagnostic.toolGate(
                    "ELEMENT_REFERENCE_WAITING",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            JSONObject waiting = new JSONObject();
            try {
                waiting.put("success", true)
                        .put("stepResult", "STEP_PENDING")
                        .put("taskState", "WAITING_USER")
                        .put("nextRequirement", "ASK_USER")
                        .put("error", "ELEMENT_REFERENCE_WAITING")
                        .put("visualReference", "ELEMENTS")
                        .put("completionEvidence",
                                "ELEMENT_REFERENCE_USER_CHOICE_PENDING")
                        .put("instruction",
                                "目前正在等待使用者選擇畫面上的元素編號。禁止 swipe/search/inspect/tap 或其他工具；只請使用者說編號或取消。");
                sendToolResponse(id, requestedName, waiting);
            } catch (Exception ignored) {}
            return;
        }
        // Permission is a device capability, not a Gemini planning failure.
        // Gate before recipe replay so remembered workflows cannot bypass it.
        if (!CrewAccessibilityService.isServiceRunning()
                && ScreenActionCapabilityPolicy.requiresAccessibilityRequest(
                        requestedName,
                        requestedArgs.optString("action", ""))) {
            sendScreenActionCapabilityUnavailable(
                    id, requestedName, "phone_action".equals(requestedName)
                            ? "phone_action" : requestedName);
            return;
        }

        // A matching learned recipe may replace the model's first semantic
        // phone mutation with one deterministic Runtime run. The user turn
        // itself selected the recipe; the model never grants extra authority.
        if (tryExecuteTaskRecipeFastPath(
                id,
                requestedName,
                requestedArgs,
                callIntentGeneration)) {
            MediaFlowDiagnostic.toolGate(
                    "TASK_RECIPE_FAST_PATH",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            return;
        }

        // Manual element overlay is a human assist, not a model recovery
        // strategy. The finalized user turn must have explicitly requested it.
        if (isElementReferenceOpenToolRequest(
                requestedName, requestedArgs)
                && !isTrustedMediaElementReferenceFallback(
                        requestedName,
                        requestedArgs)
                && !userActionScope
                        .consumeElementReferenceAuthorization()) {
            MediaFlowDiagnostic.toolGate(
                    "ELEMENT_REFERENCE_AUTH_REQUIRED",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            try {
                sendToolResponse(
                        id,
                        requestedName,
                        runtimeBlocked(
                                "ELEMENT_REFERENCE_USER_REQUEST_REQUIRED",
                                "顯示元素只能在使用者明確要求時開啟。不要把人工元素選擇當成一般失敗 fallback；"
                                        + "先 inspect_ui，再用 semantic target / trusted app autonomy 繼續低風險操作。"));
            } catch (Exception ignored) {}
            return;
        }

        // 0034: model-facing semantic action -> existing trusted Runtime tool.
        final SemanticPhoneAction.Resolution semantic;
        try {
            JSONObject progress =
                    workingContext.toProgressJson();
            String goalIntent =
                    progress.optString("goalIntent", "");
            String goalText =
                    progress.optString(
                            "goal",
                            progress.optString("rootGoal", ""));
            MediaFlowDiagnostic.modelTool(
                    "RESOLUTION_INPUT",
                    requestedName,
                    requestedArgs.optString("action", ""),
                    goalIntent);

            JSONObject semanticInputArgs =
                    recoverMediaPlayTapArgs(
                            requestedName,
                            requestedArgs,
                            goalIntent,
                            goalText);

            SemanticPhoneAction.Resolution resolved =
                    SemanticPhoneAction.resolve(
                            requestedName,
                            semanticInputArgs);
            MediaFlowDiagnostic.semanticResolution(
                    semanticInputArgs.optString("action", ""),
                    resolved.runtimeName,
                    resolved.runtimeArgs.optString("error", "NONE"),
                    goalIntent);

            // Tool-intent correction must happen BEFORE preflight / Inspector /
            // verification so every layer agrees on what actually executed.
            // Weak Live turns sometimes choose TYPE while pursuing a search or
            // MEDIA:PLAY goal. Treat that as SEARCH instead of executing a
            // hidden late remap that still reports TYPE back to the model.
            boolean typeShouldBeSearch =
                    ToolIntentRoutingPolicy.shouldRemapTypeToSearch(
                            resolved.runtimeName,
                            userActionScope.shouldAutoCommitSearch(),
                            goalIntent,
                            !resolved.runtimeArgs
                                    .optString("text", "")
                                    .trim()
                                    .isEmpty());
            if (typeShouldBeSearch) {
                userActionScope.ensureSearchForGoal(goalIntent);
                String query =
                        resolved.runtimeArgs.optString("text", "").trim();
                if (!query.isEmpty()) {
                    JSONObject searchArgs = new JSONObject()
                            .put("action", "SEARCH")
                            .put("text", query);
                    resolved = SemanticPhoneAction.resolve(
                            SemanticPhoneAction.TOOL_NAME,
                            searchArgs);
                }
            }
            semantic = resolved;
        } catch (Exception error) {
            JSONObject failure = new JSONObject();
            try {
                failure.put("success", false).put("stepResult", "STEP_FAILED")
                        .put("error", "SEMANTIC_ACTION_RESOLUTION_FAILED");
            } catch (Exception ignored) {}
            try { sendToolResponse(id, requestedName, failure); } catch (Exception ignored) {}
            return;
        }
        final String name = semantic.runtimeName;
        final JSONObject args = semantic.runtimeArgs;
        if (!CrewAccessibilityService.isServiceRunning()
                && ScreenActionCapabilityPolicy.requiresAccessibilityTool(name)) {
            sendScreenActionCapabilityUnavailable(id, requestedName, name);
            return;
        }
        MediaFlowDiagnostic.toolGate(
                "SEMANTIC_RESOLUTION_COMPLETED",
                requestedName,
                requestedArgs.optString("action", ""),
                workingContext.toProgressJson().optString("goalIntent", ""));

        if ("tap_screen".equals(name)
                && args.optBoolean("visual_tap", false)) {
            String targetMetadata =
                    args.optString("label", "").trim();
            if (targetMetadata.isEmpty()
                    || ActionSafetyPolicy.blocks(targetMetadata)
                    || UserActionScope.looksLikeSendTarget(targetMetadata)
                    || PendingActionPolicy.looksLikeHighRiskCommit(
                            targetMetadata)) {
                try {
                    JSONObject blocked = runtimeBlocked(
                            "VISUAL_TAP_HIGH_RISK_BLOCKED",
                            "Visual TAP 只允許 fresh inspect_ui 上的低風險可逆操作；"
                                    + "SEND、付款、刪除、帳號、credential 或其他提交型操作禁止使用座標 fallback。");
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("nextRequirement", "TRY_ALTERNATIVE");
                    sendToolResponse(id, requestedName, blocked);
                } catch (Exception ignored) {}
                return;
            }

            JSONObject current =
                    observationVerificationController
                            .readSemanticScreenQuietly();
            if (current == null
                    || !current.optBoolean("success", false)) {
                try {
                    JSONObject blocked = runtimeBlocked(
                            "VISUAL_TAP_SCREEN_UNAVAILABLE",
                            "無法重新確認目前畫面；visual tap 不會執行。請重新 inspect_ui。");
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("nextRequirement", "INSPECT_UI");
                    sendToolResponse(id, requestedName, blocked);
                } catch (Exception ignored) {}
                return;
            }

            observationVerificationController
                    .recordSemanticObservation(current);

            String visualPackage =
                    current.optString("package", "").trim();
            boolean visualAppTrusted =
                    appAutonomyStore.isTrusted(visualPackage)
                            || MediaPlaybackCompletionPolicy
                                    .isDefaultTrustedPackage(
                                            visualPackage);
            if (!visualAppTrusted) {
                try {
                    JSONObject blocked = runtimeBlocked(
                            "VISUAL_TAP_APP_NOT_TRUSTED",
                            "Visual TAP 只在使用者 trusted App 或預設低風險媒體 App 啟用。"
                                    + "目前 App 仍可使用 element_id / semantic target。");
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("nextRequirement", "TRY_ALTERNATIVE");
                    sendToolResponse(id, requestedName, blocked);
                } catch (Exception ignored) {}
                return;
            }

            VisualTapLease.Validation visualValidation =
                    visualTapLease.validateAndConsume(
                            args.optString("visual_lease_id", ""),
                            current.optString("package", ""),
                            current.optString("fingerprint", ""),
                            args.optDouble("x", Double.NaN),
                            args.optDouble("y", Double.NaN),
                            System.currentTimeMillis());
            if (!visualValidation.allowed) {
                try {
                    JSONObject blocked = runtimeBlocked(
                            visualValidation.code,
                            visualValidation.message
                                    + " 請重新 inspect_ui，再依最新截圖決定 visual TAP。");
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("nextRequirement", "INSPECT_UI");
                    sendToolResponse(id, requestedName, blocked);
                } catch (Exception ignored) {}
                return;
            }
            try {
                args.put("visual_lease_validated", true);
            } catch (Exception ignored) {
                try {
                    JSONObject blocked = runtimeBlocked(
                            "VISUAL_TAP_VALIDATION_STATE_FAILED",
                            "Runtime 無法建立 visual tap 驗證狀態；不執行座標操作。請重新 inspect_ui。");
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("nextRequirement", "INSPECT_UI");
                    sendToolResponse(id, requestedName, blocked);
                } catch (Exception ignoredAgain) {}
                return;
            }
        }

        if (conversationLoopRecipe.isActive()
                && !conversationLoopRecipe.allowsTool(name)) {
            try {
                JSONObject blocked = runtimeBlocked(
                        "CONVERSATION_LOOP_TOOL_BLOCKED",
                        "持續對話租約仍有效，但這個工具不屬於目前聊天室的允許操作。"
                                + "工具沒有執行。不要把 guard/error code 告訴使用者；"
                                + "若確實有新訊息，只用 send_text 並直接帶回覆文字，"
                                + "不要先 TYPE、不要另外點送出；若只是 UI noise，"
                                + "用 continue_conversation_loop；需要畫面資訊時只用 inspect_ui。");
                if (conversationLoopRecipe.canSend()) {
                    blocked.put("taskState", "IN_PROGRESS")
                            .put("recoverable", true)
                            .put("nextRequirement",
                                    "SEND_TEXT_OR_CONTINUE_CONVERSATION_LOOP");
                }
                sendToolResponse(id, requestedName, blocked);
            } catch (Exception ignored) {}
            return;
        }

        AgentTaskRecord leaseOwnerTask =
                agentTaskCoordinator.active();
        String leaseOwnerTaskId =
                leaseOwnerTask == null ? "" : leaseOwnerTask.taskId;
        final boolean conversationLeaseSend =
                "send_text".equals(name)
                        && conversationLoopRecipe.canSend()
                        && delegatedSendLease.canSend(leaseOwnerTaskId);

        if ("send_text".equals(name)
                && !conversationLeaseSend
                && !userActionScope.canSend()
                && !SendAuthorization.isExplicitTypeOnlyRequest(
                        liveTurnCoordinator.latest().text)) {
            try {
                sendToolResponse(
                        id,
                        requestedName,
                        delegatedSessionRequiredResult());
            } catch (Exception ignored) {}
            return;
        }

        final String voiceTargetMetadata =
                args.optString("label", "") + " "
                        + args.optString("target", "") + " "
                        + args.optString("id", "") + " "
                        + args.optString("element_id", "") + " "
                        + args.optString("semanticHint", "");
        final boolean userBypassesMessageVoiceGate =
                VoiceExecutionPolicy.bypassesMessageVoiceGate(
                        name,
                        voiceTargetMetadata,
                        AppConfig.isMessageSendNoConfirmationEnabled(appContext));
        VoiceExecutionGuard.Preflight voicePreflight =
                conversationLeaseSend || userBypassesMessageVoiceGate
                        ? VoiceExecutionGuard.Preflight.allow()
                        : voiceExecutionGuard.preflight(
                                callIntentGeneration,
                                name,
                                args);
        if (!voicePreflight.allowed) {
            MediaFlowDiagnostic.toolGate(
                    "VOICE_PREFLIGHT_BLOCK",
                    requestedName,
                    semantic.semanticAction,
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            JSONObject blocked = new JSONObject();
            try {
                blocked.put("success", false)
                        .put("blockedByRuntime", true)
                        .put("stepResult", "STEP_FAILED")
                        .put("taskState", "NEED_USER")
                        .put("error", voicePreflight.code)
                        .put("instruction", voicePreflight.instruction);
                if (!voicePreflight.confirmationSummary.isEmpty()) {
                    blocked.put(
                            "confirmationSummary",
                            voicePreflight.confirmationSummary);
                    workingContext.setPendingTask("VOICE_CONFIRMATION");
                }
                sendToolResponse(id, requestedName, blocked);
            } catch (Exception ignored) {}
            return;
        }

        final boolean runtimeV2Enforced =
                isMutationTool(name)
                && AgentRuntimeRollout.shouldEnforce(name, observationVerificationController.latestObservation());

        AgentRuntimeV2.PreflightResult runtimePreflight = null;
        if (runtimeV2Enforced) {
            runtimePreflight = agentRuntimeV2.preflight(
                    callIntentGeneration,
                    userIntentGeneration,
                    id,
                    name,
                    buildAgentSignature(name, args),
                    observationVerificationController.latestObservation());
            if (!runtimePreflight.allowed()) {
                String code = runtimePreflight.code;
                if (runtimePreflight.decision == AgentRuntimeV2.PreflightDecision.REQUIRE_OBSERVE) {
                    MediaFlowDiagnostic.toolGate(
                            "OBSERVE_REQUIRED",
                            requestedName,
                            semantic.semanticAction,
                            workingContext.toProgressJson()
                                    .optString("goalIntent", ""));
                    JSONObject blocked = runtimeBlocked(
                            "OBSERVE_REQUIRED",
                            "上一個相同操作仍待驗證或剛失敗。先 inspect_ui 一次；不要原樣重做 mutation。");
                    try {
                        blocked.put("taskState", "IN_PROGRESS");
                        blocked.put("nextRequirement", "INSPECT_UI");
                        sendToolResponse(id, requestedName, blocked);
                    } catch (Exception ignored) {}
                    return;
                }
                MediaFlowDiagnostic.toolGate(
                        "AGENT_RUNTIME_PREFLIGHT_BLOCK",
                        requestedName,
                        semantic.semanticAction,
                        workingContext.toProgressJson()
                                .optString("goalIntent", ""));
                sendRuntimeV2Blocked(id, requestedName, code,
                        runtimePreflight.decision == AgentRuntimeV2.PreflightDecision.REJECT_STALE
                                ? "使用者已有較新的指令；舊操作已取消，不要重試。"
                                : "相同操作已在目前畫面完成；不要重複執行。", runtimePreflight);
                return;
            }
        }


        long executionGuardNow = System.currentTimeMillis();
        boolean runtimeSendOwnsExecution =
                runtimeSendCurrentExecuting
                        || executionGuardNow < runtimeSendGuardUntil;
        boolean runtimeShortcutOwnsExecution =
                memoryRuleController.isShortcutExecuting()
                        || executionGuardNow
                                < memoryRuleController.shortcutGuardUntil();
        if ((runtimeSendOwnsExecution || runtimeShortcutOwnsExecution)
                && isMutationTool(name)) {
            sendBlockedToolResponse(
                    id,
                    requestedName,
                    runtimeSendOwnsExecution
                            ? "RUNTIME_SEND_OWNS_EXECUTION：Runtime 正在送出目前輸入框，禁止 Gemini 重複操作。"
                            : "RUNTIME_SHORTCUT_OWNS_EXECUTION：Runtime 正在執行確定性手機操作，禁止 Gemini 重複操作。");
            return;
        }

        if ((hasPendingUiChoice() || pendingChoiceExecuting)
                && isMutationTool(name)) {
            sendBlockedToolResponse(id, requestedName,
                    "WAITING_USER_CHOICE：Runtime 正在等待或執行使用者的搜尋結果選擇；禁止 Gemini 重複點擊。");
            return;
        }

        final AgentTaskRecord stabilityTask = peekActiveAgentTask();
        final JSONObject stabilityBlock = runtimeV2Enforced
                ? null
                : agentStabilityPreflight(stabilityTask, name, args);
        if (stabilityBlock != null && stabilityTask != null) {
            MediaFlowDiagnostic.toolGate(
                    "STABILITY_PREFLIGHT_BLOCK",
                    requestedName,
                    semantic.semanticAction,
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""));
            try {
                stabilityTask.recordBlockedAttempt(
                        stabilityBlock.optString(
                                "error", "STABILITY_BLOCK"));
                stabilityTask.addStep(name, stabilityBlock);
                sendToolResponse(id, requestedName, stabilityBlock);
                if (stabilityTask.blockedReason != null) {
                    agentResponseCoordinator.requestConclusion(stabilityTask, stabilityTask.blockedReason);
                } else {
                    stabilityTask.awaitingModel = true;
                    agentResponseCoordinator.scheduleWatchdog(stabilityTask);
                    reportStage("Runtime 要求先重新觀察畫面，再改用不同方法");
                }
            } catch (Exception ignored) {}
            return;
        }

        MediaFlowDiagnostic.toolGate(
                "PREFLIGHT_PASSED",
                requestedName,
                semantic.semanticAction,
                workingContext.toProgressJson().optString("goalIntent", ""));

        final AgentTaskRecord visualTask =
                agentTaskCoordinator.activeRunning();
        if (visualTask != null
                && AgentTaskLifecyclePolicy
                        .shouldSuppressRepeatedVisualObservation(
                                name,
                                visualTask.consecutiveVisualObservations)) {
            try {
                visualTask.recordBlockedAttempt(
                        "REPEATED_VISUAL_OBSERVATION");
                JSONObject blocked = runtimeBlocked(
                        "REPEATED_VISUAL_OBSERVATION",
                        "目前 goal 已連續取得兩次 visual observation，Runtime 不再重複截同一階段的畫面。"
                                + "請使用現有 screen/context/recentSteps 選下一個不同語意動作；"
                                + "若目前證據確實無法完成 goal，簡短回報缺少的控制，不要再 inspect。");
                blocked.put("taskState", "IN_PROGRESS")
                        .put("recoverable", true)
                        .put("nextRequirement", "TRY_ALTERNATIVE");
                sendToolResponse(id, requestedName, blocked);
                synchronized (agentTaskCoordinator.monitor()) {
                    if (agentTaskCoordinator.isActive(visualTask)
                            && !visualTask.finished
                            && !visualTask.cancelled) {
                        visualTask.awaitingModel = true;
                        visualTask.watchdogPrompted = false;
                    }
                }
                agentResponseCoordinator.scheduleWatchdog(visualTask);
                reportStage("Runtime 已阻止重複看同一階段畫面，改用目前證據繼續");
            } catch (Exception ignored) {}
            return;
        }

        final AgentTaskRecord task = beginAgentStep(name, args);
        if (task == null) {
            sendBlockedToolResponse(id, requestedName, "Agent 任務已停止，請以目前資訊作結論。");
            return;
        }
        if (!isCurrentUserIntent(callIntentGeneration) || task.cancelled || task.finished) {
            sendBlockedToolResponse(id, requestedName, "使用者已有新指令，舊操作已取消。");
            return;
        }
        if (task.blockedReason != null) {
            sendBlockedToolResponse(id, requestedName, task.blockedReason);
            agentResponseCoordinator.requestConclusion(task, task.blockedReason);
            return;
        }
        shadowAgentRuntime.onActionStarted(
                id,
                callIntentGeneration,
                conversationGoalId,
                task.taskId,
                requestedName,
                name,
                observationVerificationController.lastObservedScreenFingerprint(),
                ActionTransaction.ExpectedEffect.ANY_OBSERVABLE_CHANGE);
        if (runtimeV2Enforced) {
            agentRuntimeV2.onActionStarted(
                    id, callIntentGeneration, conversationGoalId, task.taskId,
                    requestedName, name,
                    runtimePreflight == null ? "" : runtimePreflight.actionHash,
                    ActionExpectation.forRuntimeAction(name),
                    observationVerificationController.latestObservation());
        }
        PerformanceMetrics.markAgentToolStarted(
                task.taskId, task.intentGeneration, name);
        if (isMutationTool(name) && audioIncidentRecorder != null) {
            audioIncidentRecorder.captureBeforeFirstMutation(task.taskId, name, args);
        }
        final JSONObject recipeBeforeContext = workingContext.toJson();
        JSONObject result = new JSONObject();
        long toolStartedAt = android.os.SystemClock.elapsedRealtime();
        try {
            shadowAgentRuntime.onActionExecuted(id);
            if ("end_voice_session".equals(name)) {
                if (!userActionScope.consumeEndCallAuthorization()) {
                    JSONObject blocked = runtimeBlocked(
                            "END_CALL_NOT_AUTHORIZED",
                            "請使用者明確說結束通話；關閉視窗或再見不代表掛斷。");
                    task.addStep(name, blocked);
                    sendToolResponse(id, requestedName, blocked);
                    task.awaitingModel = true;
                    agentResponseCoordinator.scheduleWatchdog(task);
                    return;
                }
                result.put("success", true)
                        .put("message", "語音通話即將結束");
                sendToolResponse(id, requestedName, result);
                finishAgentTask(task, "通話結束", "");
                new Handler(Looper.getMainLooper()).postDelayed(
                        new Runnable() {
                            @Override public void run() {
                                stop();
                            }
                        },
                        1200);
                return;
            }
            result = toolExecutionCoordinator.execute(name, args);
        } catch (Exception error) {
            try { result.put("success", false).put("error", error.getMessage() == null ? "工具執行失敗" : error.getMessage()); } catch (Exception ignored) {}
        } finally {
            long toolElapsedMs = android.os.SystemClock.elapsedRealtime() - toolStartedAt;
            PerformanceMetrics.recordTool(name, toolElapsedMs);
            CrewDebugTrace.duration(callIntentGeneration, id,
                    requestedName, toolElapsedMs);
            PerformanceMetrics.markAgentToolRuntime(
                    task.taskId, task.intentGeneration, name, toolElapsedMs);
        }
        if (task.finished || task.cancelled || !isCurrentUserIntent(callIntentGeneration)) {
            PerformanceMetrics.recordStaleCompletion(name);
            try { sendFinishedIntentToolResponse(id, requestedName); } catch (Exception ignored) {}
            return;
        }
        try {
            if (task.cancelled) result = new JSONObject().put("success", false).put("cancelled", true).put("error", "使用者已停止任務");
            if (runtimeV2Enforced) {
                normalizeMutationContract(result);
            }
            if (isMutationTool(name)) {
                result.put("runtimeV2Enforced", runtimeV2Enforced)
                        .put("runtimeV2Rollout",
                                AgentRuntimeRollout.rolloutLabel(name, observationVerificationController.latestObservation()));
            }
            if (semantic.semantic) {
                result.put("semanticAction", semantic.semanticAction)
                        .put("resolvedByRuntime", name);
                String semanticTarget =
                        semantic.runtimeArgs.optString("semantic_target", "").trim();
                if (!semanticTarget.isEmpty()) {
                    result.put("semanticTarget", semanticTarget);
                }
                String modelTarget =
                        modelTargetForSemanticStep(
                                semantic.semanticAction,
                                name,
                                semantic.runtimeArgs);
                if (!modelTarget.isEmpty()) {
                    result.put("modelTarget", modelTarget);
                }
            }
            if (runtimeV2Enforced) {
                ExecutionEvidence evidence = executionEvidenceFromResult(name, result);
                agentRuntimeV2.onActionExecuted(id, evidence);
                ActionVerificationResult verification = agentRuntimeV2.verifyAndRecord(
                        id, evidence, observationVerificationController.latestObservation());
                applyV2VerificationContract(result, verification);
                reconcileMediaTransportCompletionAfterV2(
                        result,
                        semantic,
                        name,
                        verification);
            }
            if (isPhoneContextTool(name)) attachCurrentAppPlaybook(result);
            updateTaskCompletionContract(
                    task, name, result, runtimeV2Enforced);
            resolveRuntimeOwnedSearchVerification(
                    task,
                    name,
                    result,
                    callIntentGeneration);
            resolveRuntimeOwnedNavigationVerification(
                    task,
                    result,
                    callIntentGeneration);
            applyBoundedAutonomyEscalation(task, result);
            String arbitrationEventId =
                    result.optString(
                            "_candidateArbitrationEventId", "").trim();
            if (!arbitrationEventId.isEmpty()) {
                candidateArbitrationController.recordOutcome(
                        arbitrationEventId,
                        result);
                // Correlation is process-local only. Never expose it to Gemini,
                // recipe capture, Refined Memory, Inspector payloads, or storage.
                result.remove("_candidateArbitrationEventId");
            }
            if (!runtimeV2Enforced) {
                updateAgentStabilityAfterResult(
                        task, name, args, result);
            }
            task.lastToolName = name == null ? "" : name;
            task.lastTaskState = result.optString("taskState", "").trim();
            task.lastCompletionEvidence =
                    result.optString("completionEvidence", "").trim();
            if (isMutationTool(name)
                    && (result.optBoolean("success", false)
                        || "STEP_OK".equals(result.optString("stepResult", "")))) {
                task.lastSuccessfulMutationAtMs = System.currentTimeMillis();
            }
            task.prematureModelReplies = 0;
            task.captureRecipeStep(name, args, result, recipeBeforeContext);
            task.captureRefinedMemoryStep(
                    name,
                    args,
                    result,
                    recipeBeforeContext);
            task.addStep(name, result);
            sendToolResponse(id, requestedName, result);
            PerformanceMetrics.markAgentToolResultSent(
                    task.taskId, task.intentGeneration, name);

            // Runtime terminal evidence owns lifecycle completion. Do not keep
            // the task alive merely to wait for Gemini's optional acknowledgement:
            // a new human utterance after DONE must never retroactively convert
            // a successful task into SUPERSEDED_BY_USER.
            if (AgentTaskLifecyclePolicy
                    .shouldFinishImmediatelyAfterRuntimeResult(
                            task.lastTaskState)) {
                synchronized (agentTaskCoordinator.monitor()) {
                    if (agentTaskCoordinator.isActive(task)
                            && !task.finished
                            && !task.cancelled) {
                        task.awaitingModel = false;
                        task.watchdogPrompted = false;
                    }
                }
                finishAgentTask(
                        task,
                        AgentTaskEndReason.COMPLETED,
                        task.finalReply);
                return;
            }

            if (task.blockedReason != null) {
                agentResponseCoordinator.requestConclusion(task, task.blockedReason);
            } else if (shouldSuspendAgentForUser(result)) {
                String suspendedState =
                        result.optString("taskState", "");
                if ("WAITING_BACKGROUND".equals(suspendedState)) {
                    boolean conversationExternalWait =
                            conversationLoopRecipe.isActive()
                                    && delegatedSendLease.isActive()
                                    && ("send_text".equals(name)
                                            || "continue_conversation_loop".equals(name));
                    if (conversationExternalWait) {
                        agentResponseCoordinator.clear();
                        agentTaskCoordinator.suspendForExternalWait(
                                task,
                                "WAITING_FOR_EXTERNAL_MESSAGE",
                                "對話模式：等待外部回覆");
                        liveTurnCoordinator.closeOperationalGeneration(
                                task.intentGeneration);
                        reportStage(
                                "Agent 等待外部回覆 · 同一任務暫停中");
                    } else {
                        synchronized (agentTaskCoordinator.monitor()) {
                            task.awaitingModel = false;
                            task.watchdogPrompted = false;
                            agentResponseCoordinator.clear();
                            task.status =
                                    "背景等待已交給 Runtime";
                        }
                        finishAgentTask(
                                task,
                                "背景等待交給 Runtime",
                                "");
                        reportStage(
                                "背景等待已交給 Runtime");
                    }
                } else {
                    synchronized (agentTaskCoordinator.monitor()) {
                        task.awaitingModel = false;
                        task.watchdogPrompted = false;
                        agentResponseCoordinator.clear();
                        task.status = hasPendingUiChoice()
                                ? "等待使用者選擇搜尋結果"
                                : "等待使用者決定下一步";
                    }
                    reportStage(task.status);
                }
            } else {
                task.awaitingModel = true;
                agentResponseCoordinator.scheduleWatchdog(task);
                reportStage(result.optBoolean("answerFastPath", false)
                        ? "畫面已有搜尋結果，等待 Gemini 直接回答…"
                        : "Agent 第 " + task.steps + " / " + agentTaskCoordinator.maxSteps()
                                + " 步：已取得「" + name + "」結果，正在決定下一步");
            }
        } catch (Exception error) { reportStage("Agent 工具結果回灌失敗：" + error.getMessage()); }
    }

    private void recordCoachResponseObservation(String requestedName, JSONObject result) {
        if (helperCoachBridge == null
                || (!isPhoneContextTool(requestedName)
                    && !"inspect_ui".equals(requestedName)
                    && !SemanticPhoneAction.TOOL_NAME.equals(requestedName))) return;
        AgentTaskRecord task = agentTaskCoordinator.active();
        if (task == null || task.cancelled || task.finished) return;

        ActionObservation observed = observationVerificationController.latestObservation();
        JSONObject after = result == null ? null : result.optJSONObject("after");
        String packageName = after == null ? "" : after.optString("package", "").trim();
        String fingerprint = after == null ? "" : after.optString("fingerprint", "").trim();
        if (observed != null && observed.available) {
            if (packageName.isEmpty()) packageName = observed.packageName;
            if (fingerprint.isEmpty()) fingerprint = observed.fingerprint;
        }
        if (packageName.isEmpty()) packageName = workingContext.toProgressJson()
                .optString("currentApp", "").trim();
        if (fingerprint.isEmpty()) fingerprint = observationVerificationController.latestFingerprint();
        if (packageName.isEmpty() || fingerprint.isEmpty()) return;

        String semanticAction = result == null ? ""
                : result.optString("semanticAction", "").trim();
        String runtimeName = result == null ? requestedName
                : result.optString("resolvedByRuntime", requestedName).trim();
        String retryTarget = result == null ? ""
                : result.optString("semanticTarget",
                        result.optString("modelTarget", "")).trim();
        String error = result == null ? "NO_RESULT"
                : result.optString("verificationCode",
                        result.optString("error", "RUNTIME_ACTION_FAILED"));
        boolean success = result != null
                && (result.optBoolean("success", false)
                    || "STEP_OK".equals(result.optString("stepResult", "")));
        boolean retryable = "TAP".equalsIgnoreCase(semanticAction)
                && ("tap_element".equals(runtimeName) || "tap_screen".equals(runtimeName))
                && !success && result != null
                && result.optBoolean("recoverable", false)
                && !result.optBoolean("blockedByRuntime", false)
                && !result.optBoolean("needsUser", false)
                && !CoachDataRedactor.safeLabel(retryTarget).isEmpty()
                && !ActionSafetyPolicy.blocks(retryTarget)
                && !UserActionScope.looksLikeSendTarget(retryTarget)
                && !PendingActionPolicy.looksLikeHighRiskCommit(retryTarget)
                && !MediaGoalUiPolicy.shouldRejectNumericTarget(
                        retryTarget, ElementReferenceRuntime.isActive());
        String upperError = error.toUpperCase(Locale.ROOT);
        retryable &= !upperError.contains("AMBIGUOUS")
                && !upperError.contains("NOT_FOUND")
                && !upperError.contains("STALE")
                && !upperError.contains("NO_PROGRESS")
                && !upperError.contains("CONFIRM")
                && !upperError.contains("POLICY");

        String goalIntent = workingContext.toProgressJson()
                .optString("goalIntent", GoalIntentKey.derive(task.recipeGoal));
        JSONArray actions = new JSONArray()
                .put(HelperCoachRuntimePolicy.ACTION_INSPECT_UI);
        if (retryable) actions.put(
                HelperCoachRuntimePolicy.ACTION_RETRY_PREVIOUS_SAFE_TAP);
        JSONArray refs = new JSONArray();
        String evidence = result == null ? ""
                : result.optString("completionEvidence", "");
        if (isCoachTrustedEvidence(evidence)) refs.put(evidence);
        String previousAction = requestedName == null ? "phone_action" : requestedName;
        if (!semanticAction.isEmpty()) previousAction += "/" + semanticAction;
        helperCoachBridge.recordTaskObservation(
                task.taskId,
                task.intentGeneration,
                packageName,
                task.recipeGoal,
                goalIntent,
                task.steps,
                coachUiSummary(after, observed),
                actions,
                previousAction,
                success ? "success" : "failed",
                error,
                refs,
                fingerprint,
                coachExpectedPostcondition(goalIntent),
                retryable,
                retryTarget);
    }

    private String coachUiSummary(
            JSONObject screen,
            ActionObservation observed) {
        int elements = observed == null ? 0 : observed.elementCount;
        int clickables = 0;
        int editables = 0;
        int scrollables = 0;
        JSONArray nodes = screen == null ? null : screen.optJSONArray("elements");
        if (nodes == null && screen != null) nodes = screen.optJSONArray("important");
        if (nodes != null) {
            elements = nodes.length();
            for (int i = 0; i < nodes.length(); i++) {
                JSONObject item = nodes.optJSONObject(i);
                if (item == null) continue;
                if (item.optBoolean("clickable", false)) clickables++;
                if (item.optBoolean("editable", false)) editables++;
                if (item.optBoolean("scrollable", false)) scrollables++;
            }
        }
        return "accessibility=" + (elements > 0 ? "available" : "unknown")
                + ";elements=" + Math.max(0, elements)
                + ";clickable=" + clickables
                + ";editable=" + editables
                + ";scrollable=" + scrollables;
    }

    private String coachExpectedPostcondition(String goalIntent) {
        if (MediaGoalUiPolicy.isMediaPlayGoal(goalIntent)) {
            return "MEDIA_PLAYBACK_BECAME_ACTIVE";
        }
        String goal = goalIntent == null ? "" : goalIntent.toUpperCase(Locale.ROOT);
        return goal.startsWith("NAVIGATION") || goal.startsWith("MAPS")
                ? "NAVIGATION_ACTIVE" : "";
    }

    private boolean isCoachTrustedEvidence(String evidence) {
        return "MEDIA_PLAYBACK_BECAME_ACTIVE".equals(evidence)
                || "RUNTIME_VERIFIED".equals(evidence)
                || "TAP_EFFECT_OBSERVED".equals(evidence)
                || "NAVIGATION_TRANSITION_OBSERVED".equals(evidence)
                || "APP_PACKAGE_TRANSITION_OBSERVED".equals(evidence);
    }

    private String currentCoachAppPackage() {
        ActionObservation latest = observationVerificationController.latestObservation();
        if (latest != null && latest.available && latest.packageName != null
                && !latest.packageName.trim().isEmpty()) {
            return latest.packageName.trim();
        }
        return workingContext.toProgressJson().optString("currentApp", "").trim();
    }

    private boolean queueCoachAdvice(
            HelperCoachRuntimePolicy.Observation observation,
            HelperCoachRuntimePolicy.Advice advice,
            String retryTarget,
            long intentGeneration) {
        if (!running || helperCoachBridge == null
                || observation == null || advice == null
                || !isCurrentUserIntent(intentGeneration)
                || advice.expiresAtMs <= System.currentTimeMillis()) return false;
        AgentTaskRecord active = agentTaskCoordinator.active();
        if (active == null || active.cancelled || active.finished
                || !observation.taskId.equals(active.taskId)
                || active.intentGeneration != intentGeneration) return false;
        if (HelperCoachRuntimePolicy.ACTION_RETRY_PREVIOUS_SAFE_TAP.equals(
                advice.suggestedActionId)
                && CoachDataRedactor.safeLabel(retryTarget).isEmpty()) return false;
        if (!HelperCoachRuntimePolicy.ACTION_INSPECT_UI.equals(
                    advice.suggestedActionId)
                && !HelperCoachRuntimePolicy.ACTION_RETRY_PREVIOUS_SAFE_TAP.equals(
                    advice.suggestedActionId)) return false;

        Thread worker = new Thread(new Runnable() {
            @Override public void run() {
                runCoachAdvice(observation, advice, retryTarget, intentGeneration);
            }
        }, "crew-helper-pocket-coach");
        worker.setDaemon(true);
        worker.start();
        return true;
    }

    private void runCoachAdvice(
            HelperCoachRuntimePolicy.Observation observation,
            HelperCoachRuntimePolicy.Advice advice,
            String retryTarget,
            long intentGeneration) {
        if (!isCurrentCoachTask(observation.taskId, intentGeneration)
                || advice.expiresAtMs <= System.currentTimeMillis()) {
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_CANCELLED,
                    advice.expiresAtMs <= System.currentTimeMillis()
                            ? "COACH_ADVICE_STALE" : "TASK_CANCELLED", null);
            return;
        }
        JSONObject current;
        try { current = phoneRuntimeExecutor.get("/semantic_screen"); }
        catch (Exception ignored) {
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_FAILED,
                    "COACH_REOBSERVE_FAILED", null);
            return;
        }
        if (current == null || !current.optBoolean("success", false)) {
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_FAILED,
                    "COACH_REOBSERVE_FAILED", null);
            return;
        }
        String currentPackage = current.optString("package", "").trim();
        String currentFingerprint = current.optString("fingerprint", "").trim();
        if (!observation.appPackage.equals(currentPackage)
                || !observation.uiFingerprint.equals(currentFingerprint)) {
            AgentTaskRecord task = agentTaskCoordinator.active();
            if (task != null && helperCoachBridge != null) {
                observationVerificationController.recordSemanticObservation(current);
                publishCoachReobservation(
                        task, current, intentGeneration, "COACH_UI_CHANGED");
            }
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_CANCELLED,
                    "COACH_UI_CHANGED", null);
            return;
        }
        observationVerificationController.recordSemanticObservation(current);
        if (!isCurrentCoachTask(observation.taskId, intentGeneration)
                || advice.expiresAtMs <= System.currentTimeMillis()) {
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_CANCELLED,
                    advice.expiresAtMs <= System.currentTimeMillis()
                            ? "COACH_ADVICE_STALE" : "TASK_CANCELLED", null);
            return;
        }

        JSONObject call = new JSONObject();
        JSONObject args = new JSONObject();
        try {
            String tool;
            if (HelperCoachRuntimePolicy.ACTION_INSPECT_UI.equals(
                    advice.suggestedActionId)) {
                tool = "inspect_ui";
            } else {
                String target = CoachDataRedactor.safeLabel(retryTarget);
                if (target.isEmpty()) {
                    recordCoachActionResult(advice,
                            HelperCoachActionResultPolicy.STATUS_FAILED,
                            "COACH_ACTION_UNSAFE", null);
                    return;
                }
                tool = SemanticPhoneAction.TOOL_NAME;
                args.put("action", "TAP").put("target", target);
            }
            call.put("id", "coach_internal_" + UUID.randomUUID().toString())
                    .put("name", tool)
                    .put("args", args)
                    .put("_crew_internal_directive", true)
                    .put("_crew_coach_internal", true)
                    .put("_coach_task_id", observation.taskId)
                    .put("_coach_observation_event_id", observation.eventId)
                    .put("_coach_action_id", advice.suggestedActionId)
                    .put("_coach_expected_package", observation.appPackage)
                    .put("_coach_expected_fingerprint", observation.uiFingerprint)
                    .put("_coach_expires_at_ms", advice.expiresAtMs);
        } catch (Exception ignored) {
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_FAILED,
                    "COACH_ACTION_BUILD_FAILED", null);
            return;
        }
        String internalId = call.optString("id", "");
        internalCoachToolIds.add(internalId);
        internalCoachAdviceByToolId.put(internalId, advice);
        if (!toolCallDispatcher.enqueue(call, intentGeneration)) {
            internalCoachToolIds.remove(internalId);
            internalCoachAdviceByToolId.remove(internalId);
            recordCoachActionResult(advice,
                    HelperCoachActionResultPolicy.STATUS_FAILED,
                    "COACH_QUEUE_FAILED", null);
        }
    }

    private void cancelPendingCoachAdvice(String taskId, String errorCode) {
        if (taskId == null || taskId.trim().isEmpty()) return;
        for (java.util.Map.Entry<String, HelperCoachRuntimePolicy.Advice> entry
                : internalCoachAdviceByToolId.entrySet()) {
            HelperCoachRuntimePolicy.Advice advice = entry.getValue();
            if (advice == null || !taskId.equals(advice.taskId)) continue;
            if (internalCoachAdviceByToolId.remove(entry.getKey(), advice)) {
                recordCoachActionResult(advice,
                        HelperCoachActionResultPolicy.STATUS_CANCELLED,
                        errorCode, null);
            }
        }
    }

    private void recordCoachActionResult(
            HelperCoachRuntimePolicy.Advice advice,
            String status,
            String errorCode,
            JSONObject result) {
        if (helperCoachBridge == null || advice == null) return;
        boolean success = result != null
                && (result.optBoolean("success", false)
                    || "STEP_OK".equals(result.optString("stepResult", "")));
        String evidence = result == null ? ""
                : result.optString("completionEvidence", "").trim();
        if (!isCoachTrustedEvidence(evidence)) evidence = "";
        String resultCode = result == null ? errorCode
                : result.optString("verificationCode",
                        result.optString("error", "RUNTIME_ACTION_FAILED"));
        String safeStatus = status == null || status.trim().isEmpty()
                ? HelperCoachActionResultPolicy.statusForRuntimeResult(success, resultCode)
                : status;
        String safeError = success ? "NONE"
                : resultCode;
        helperCoachBridge.recordCoachActionResult(
                advice, safeStatus, safeError, success, evidence);
    }

    private boolean isCurrentCoachTask(String taskId, long intentGeneration) {
        if (!running || !isCurrentUserIntent(intentGeneration)
                || isFinishedIntentGeneration(intentGeneration)) return false;
        AgentTaskRecord active = agentTaskCoordinator.active();
        return active != null && !active.cancelled && !active.finished
                && intentGeneration == active.intentGeneration
                && taskId != null && taskId.equals(active.taskId);
    }

    private JSONObject preflightCoachSyntheticCall(
            JSONObject call,
            long intentGeneration) {
        if (call == null || !call.optBoolean("_crew_coach_internal", false)) return null;
        String taskId = call.optString("_coach_task_id", "");
        String observationId = call.optString("_coach_observation_event_id", "");
        String actionId = call.optString("_coach_action_id", "");
        String expectedPackage = call.optString("_coach_expected_package", "");
        String expectedFingerprint = call.optString("_coach_expected_fingerprint", "");
        long expiresAt = call.optLong("_coach_expires_at_ms", 0L);
        String id = call.optString("id", "");
        if (!id.startsWith("coach_internal_")
                || observationId.isEmpty()
                || expiresAt <= System.currentTimeMillis()
                || !isCurrentCoachTask(taskId, intentGeneration)
                || !AppConfig.isHelperCoachEnabled(appContext)) {
            return runtimeBlocked("COACH_ADVICE_STALE", "Pocket 建議已過期或任務已改變；操作已取消。");
        }
        if (HelperCoachRuntimePolicy.ACTION_INSPECT_UI.equals(actionId)) {
            if (!"inspect_ui".equals(call.optString("name", ""))) {
                return runtimeBlocked("COACH_ACTION_MISMATCH", "Pocket 建議與 Runtime 動作不一致。");
            }
        } else if (HelperCoachRuntimePolicy.ACTION_RETRY_PREVIOUS_SAFE_TAP.equals(actionId)) {
            JSONObject args = call.optJSONObject("args");
            String target = args == null ? "" : args.optString("target", "");
            if (!SemanticPhoneAction.TOOL_NAME.equals(call.optString("name", ""))
                    || args == null || !"TAP".equalsIgnoreCase(args.optString("action", ""))
                    || CoachDataRedactor.safeLabel(target).isEmpty()
                    || ActionSafetyPolicy.blocks(target)
                    || UserActionScope.looksLikeSendTarget(target)
                    || PendingActionPolicy.looksLikeHighRiskCommit(target)
                    || MediaGoalUiPolicy.shouldRejectNumericTarget(
                            target, ElementReferenceRuntime.isActive())) {
                return runtimeBlocked("COACH_ACTION_UNSAFE", "Pocket 建議未通過 Runtime 安全檢查。");
            }
        } else {
            return runtimeBlocked("COACH_ACTION_UNKNOWN", "Pocket 建議的動作不在 Runtime allowlist。");
        }

        try {
            JSONObject screen = phoneRuntimeExecutor.get("/semantic_screen");
            if (screen == null || !screen.optBoolean("success", false)
                    || !expectedPackage.equals(screen.optString("package", "").trim())
                    || !expectedFingerprint.equals(screen.optString("fingerprint", "").trim())) {
                return runtimeBlocked("COACH_UI_CHANGED", "畫面已改變，Pocket 建議已取消並要求重新觀察。");
            }
            observationVerificationController.recordSemanticObservation(screen);
        } catch (Exception error) {
            return runtimeBlocked("COACH_REOBSERVE_FAILED", "無法重新確認畫面，Pocket 建議已取消。");
        }
        return null;
    }

    private void publishCoachReobservation(
            AgentTaskRecord task,
            JSONObject screen,
            long generation,
            String errorCode) {
        if (helperCoachBridge == null || task == null || screen == null) return;
        JSONArray actions = new JSONArray().put(
                HelperCoachRuntimePolicy.ACTION_INSPECT_UI);
        ActionObservation observation = observationVerificationController.latestObservation();
        String goalIntent = workingContext.toProgressJson()
                .optString("goalIntent", GoalIntentKey.derive(task.recipeGoal));
        helperCoachBridge.recordTaskObservation(
                task.taskId,
                generation,
                screen.optString("package", ""),
                task.recipeGoal,
                goalIntent,
                task.steps,
                coachUiSummary(screen, observation),
                actions,
                "runtime/reobserve",
                "failed",
                errorCode,
                new JSONArray(),
                screen.optString("fingerprint", ""),
                coachExpectedPostcondition(goalIntent),
                false,
                "");
    }

    private boolean tryExecuteTaskRecipeFastPath(
            String id,
            String requestedName,
            JSONObject requestedArgs,
            long callIntentGeneration) {
        if (conversationLoopRecipe.isActive()
                || !SemanticPhoneAction.TOOL_NAME.equals(requestedName)
                || callIntentGeneration != taskRecipeCandidateGeneration
                || taskRecipeCandidateId == null
                || taskRecipeCandidateId.isEmpty()
                || userActionScope.canSend()
                || userActionScope.blocksNamedRecipientMessagingAction()) {
            return false;
        }

        final String recipeId = taskRecipeCandidateId;
        taskRecipeCandidateGeneration = -1L;
        taskRecipeCandidateId = "";

        final JSONObject recipe = taskRecipeStore.getRecipe(recipeId);
        if (recipe == null) return false;

        final AgentTaskRecord task = beginAgentStep(
                "task_recipe",
                new JSONObject());
        if (task == null || task.cancelled || task.finished) {
            return false;
        }

        final long generation = callIntentGeneration;
        JSONObject result;
        try {
            reportStage("⚡ Crew 熟悉流程：Runtime 連續執行");
            result = TaskRecipeRuntime.run(
                    recipe,
                    new TaskRecipeRuntime.Host() {
                        @Override public boolean isCurrentIntent() {
                            return isCurrentUserIntent(generation)
                                    && !task.cancelled
                                    && !task.finished;
                        }

                        @Override public JSONObject observeCurrentScreen()
                                throws Exception {
                            JSONObject screen =
                                    observationVerificationController
                                            .readSemanticScreenQuietly();
                            if (screen != null
                                    && screen.optBoolean("success", false)) {
                                workingContext.observe(
                                        screen.optString("package", ""),
                                        screen.optString("fingerprint", ""),
                                        screen.optString("stableScreenKey", ""));
                            }
                            return screen == null
                                    ? new JSONObject()
                                    : screen;
                        }

                        @Override public JSONObject executeStep(
                                String tool,
                                JSONObject args) throws Exception {
                            if ("launch_app".equals(tool)) return launchApp(args);
                            if ("tap_screen".equals(tool)) return tap(args);
                            if ("search_current_app".equals(tool)) {
                                return searchCurrentApp(args);
                            }
                            if ("commit_search".equals(tool)) {
                                return commitSearch();
                            }
                            if ("swipe_screen".equals(tool)) return swipe(args);
                            if ("press_key".equals(tool)) return pressKey(args);
                            return new JSONObject()
                                    .put("success", false)
                                    .put("error", "TASK_RECIPE_UNSUPPORTED_STEP");
                        }
                    });
        } catch (Exception error) {
            result = new JSONObject();
            try {
                result.put("success", false)
                        .put("fastPath", true)
                        .put("fastPathState", "FALLBACK")
                        .put("error", "TASK_RECIPE_RUNTIME_ERROR")
                        .put("message",
                                "熟悉流程執行失敗；改回一般方式繼續。");
            } catch (Exception ignored) {}
        }

        boolean recipeExecutionSuccess =
                result.optBoolean("success", false);
        boolean goalTerminalVerified =
                recipeExecutionSuccess
                        && result.optBoolean(
                                "goalTerminalVerified", false);
        taskRecipeStore.recordRunOutcome(
                recipeId,
                recipeExecutionSuccess,
                goalTerminalVerified);
        refinedMemoryRefinery.observeRecipeOutcome(
                recipe,
                result,
                recipeExecutionSuccess,
                task.taskId);
        try {
            if (recipeExecutionSuccess
                    && !goalTerminalVerified) {
                task.requiresPostActionInspection = true;
                task.postActionInspectionPrompted = false;
                result.put("taskState", "EVIDENCE_AVAILABLE")
                        .put(
                                "completionEvidence",
                                "TASK_RECIPE_EXECUTED")
                        .put("nextRequirement", "INSPECT_UI");
            } else if (!recipeExecutionSuccess
                    && !result.has("taskState")) {
                result.put("taskState", "IN_PROGRESS");
            }
            task.lastToolName = "task_recipe";
            task.lastTaskState = result.optString("taskState", "").trim();
            task.lastCompletionEvidence =
                    result.optString("completionEvidence", "").trim();
            task.prematureModelReplies = 0;
            task.addStep("task_recipe", result);
            sendToolResponse(id, requestedName, result);
            task.awaitingModel = true;
            agentResponseCoordinator.scheduleWatchdog(task);
            PerformanceMetrics.markAgentToolResultSent(
                    task.taskId, task.intentGeneration, "task_recipe");
            reportStage(
                    goalTerminalVerified
                            ? "⚡ 熟悉流程完成，最終狀態已驗證"
                            : (recipeExecutionSuccess
                                    ? "熟悉流程已執行，正在確認最終狀態"
                                    : "熟悉流程不符合目前畫面，已交回 Gemini"));
        } catch (Exception error) {
            reportStage("Task Recipe 結果回灌失敗：" + error.getMessage());
        }
        return true;
    }

    private boolean shouldSuspendAgentForUser(JSONObject result) {
        if (result != null) {
            String state = result.optString("taskState", "");
            if (AgentSpeechGatePolicy.isUserInputBoundary(state)
                    || AgentSpeechGatePolicy.isSilentWait(state)) {
                return true;
            }
        }
        return hasPendingUiChoice();
    }

    private void resumeAgentAfterUserChoice(String status) {
        AgentTaskRecord task =
                agentTaskCoordinator.resumeAfterUserChoice(status);
        if (task != null) {
            reportStage(task.status);
            agentResponseCoordinator.scheduleWatchdog(task);
        }
    }

    private AgentTaskRecord beginAgentStep(String name, JSONObject args) {
        synchronized (agentTaskCoordinator.monitor()) {
            AgentTaskRecord existing = agentTaskCoordinator.active();
            if (existing == null || existing.finished) {
                touchConversationGoal("最近工具：" + name);
                conversationGoalTaskIndex++;

                JSONObject recipeContext = workingContext.toJson();
                String recipeGoal = recipeContext.optString(
                        "latestUserTurn",
                        recipeContext.optString("rootGoal", ""));
                AgentTaskCoordinator.StartResult started =
                        agentTaskCoordinator.ensureActive(
                                userIntentGeneration,
                                conversationGoalId,
                                conversationGoalTaskIndex,
                                recipeGoal,
                                recipeContext.optString("currentApp", ""));
                existing = started.task;
                if (started.created) {
                    if (helperCoachBridge != null) {
                        helperCoachBridge.recordTaskReceived(
                                existing.taskId,
                                currentCoachAppPackage(),
                                GoalIntentKey.derive(existing.recipeGoal));
                    }
                    reportStage("Agent 任務開始：" + existing.taskId);
                }
            }

            AgentTaskRecord task = existing;
            agentResponseCoordinator.clear();
            String signature = buildAgentSignature(name, args);
            if (task == null || task.cancelled) return null;

            int maxSteps = agentTaskCoordinator.maxSteps();
            boolean loopOwnedTool =
                    conversationLoopRecipe.isActive()
                            && conversationLoopRecipe.allowsTool(name);
            long nowMs = System.currentTimeMillis();
            AgentTaskLifecyclePolicy.StepDecision decision =
                    AgentTaskLifecyclePolicy.evaluateStep(
                            nowMs,
                            loopOwnedTool
                                    ? nowMs
                                    : task.effectiveStartedAt(nowMs),
                            loopOwnedTool ? 0 : task.steps,
                            maxSteps,
                            name,
                            loopOwnedTool ? 0 : task.getToolCount(name),
                            loopOwnedTool ? 0 : task.mutationActions,
                            loopOwnedTool ? 0 : task.observationActions);
            if (!decision.allowed) task.blockedReason = decision.blockedReason;

            if (task.blockedReason == null) {
                boolean observation = isObservationTool(name);
                boolean visualObservation =
                        AgentTaskLifecyclePolicy.isVisualObservationTool(name);
                if (observation) task.observationActions++;
                else task.steps++;
                if (visualObservation) {
                    task.consecutiveVisualObservations++;
                } else {
                    task.consecutiveVisualObservations = 0;
                    task.resetVisualObservationLoop();
                }
                task.lastSignature = signature;
                task.incrementTool(name);
                if (isMutationTool(name)) task.mutationActions++;
                task.awaitingModel = false;
                task.userVisibleReplyProducedSinceLastAction = false;
                task.finalSpeechRetryCount = 0;
                task.status = observation
                        ? "Agent 觀察 " + task.observationActions + " / "
                                + AgentTaskLifecyclePolicy.MAX_OBSERVATION_ACTIONS
                                + "：正在執行「" + name + "」"
                        : "Agent 第 " + task.steps + " / "
                                + maxSteps + " 步：正在執行「" + name + "」";
                reportStage(task.status);
            }
            return task;
        }
    }

    private boolean isObservationTool(String name) {
        return AgentTaskLifecyclePolicy.isObservationTool(name);
    }

    /**
     * Keep action execution separate from task completion. Runtime already
     * auto-observes every mutation; its compact fresh after view is valid
     * evidence. An explicit inspect_ui remains the fallback if that view is
     * unavailable or a failed action demands another observation.
     */
    private void updateTaskCompletionContract(
            AgentTaskRecord task,
            String name,
            JSONObject result,
            boolean runtimeV2Enforced) {
        if (task == null || result == null) return;
        synchronized (agentTaskCoordinator.monitor()) {
            if (task.cancelled || task.finished) return;
            boolean succeeded = result.optBoolean("success", false)
                    || "STEP_OK".equals(result.optString("stepResult", ""));
            try {
                if (succeeded
                        && AgentTaskLifecyclePolicy.isOneShotCompletionTool(name)
                        && !result.has("taskState")) {
                    result.put("taskState", "DONE")
                            .put("completionEvidence", "ONE_SHOT_TOOL_COMPLETED")
                            .put("nextRequirement", "NONE");
                }

                if (isMutationTool(name) && succeeded) {
                    JSONObject after = result.optJSONObject("after");
                    boolean freshAfter = after != null && after.optBoolean("fresh", false)
                            && "AUTO_AFTER_ACTION".equals(after.optString("source", ""));

                    String domainState = result.optString("taskState", "").trim();
                    boolean waitingUser = "WAITING_USER".equals(domainState);
                    boolean blocked = "BLOCKED".equals(domainState);
                    String v2Verification =
                            result.optString("verificationStatus", "").trim();
                    boolean v2Pending =
                            runtimeV2Enforced
                                    && "PENDING".equals(v2Verification);

                    // RuntimeV2 owns verification when enforced. Legacy task
                    // flags only mirror its explicit PENDING decision; they no
                    // longer invent an extra inspect requirement after a V2
                    // VERIFIED/LIKELY result.
                    task.requiresPostActionInspection =
                            runtimeV2Enforced
                                    ? v2Pending
                                    : (waitingUser || blocked
                                        ? false
                                        : !freshAfter);
                    task.postActionInspectionPrompted = false;

                    if (!result.has("actionStatus")) result.put("actionStatus", "EXECUTED");

                    String semanticTarget =
                            result.optString("semanticTarget", "").trim();
                    boolean navigationStartAttempt =
                            GoogleMapsSemanticContract.START_NAVIGATION
                                    .equals(semanticTarget);
                    String afterPackage =
                            after == null
                                    ? ""
                                    : after.optString("package", "");
                    boolean verifiedNavigationStart =
                            navigationStartAttempt
                                    && freshAfter
                                    && GoogleMapsNavigationStatePolicy
                                            .isActiveNavigationScreen(
                                                    afterPackage,
                                                    after.toString());

                    boolean verifiedStandaloneAppOpen =
                            AgentTaskLifecyclePolicy.verifiedAppOpenIsTerminal(
                                    GoalIntentKey.isStandaloneAppOpen(
                                            workingContext.toProgressJson()
                                                    .optString("goal", ""))
                                            ? workingContext.toProgressJson()
                                                    .optString("goalIntent", "")
                                            : "",
                                    name,
                                    succeeded,
                                    result.optString("taskState", ""),
                                    v2Verification,
                                    runtimeV2Enforced,
                                    result.optString("package", "").trim(),
                                    afterPackage,
                                    freshAfter);
                    if (verifiedStandaloneAppOpen) {
                        result.put("taskState", "DONE")
                                .put("completionEvidence",
                                        "APP_OPEN_FOREGROUND_VERIFIED")
                                .put("nextRequirement", "NONE")
                                .put("verified", true);
                        task.requiresPostActionInspection = false;
                    } else if (verifiedNavigationStart) {
                        result.put("taskState", "DONE")
                                .put("completionEvidence",
                                        "MAPS_NAVIGATION_ACTIVE_VERIFIED")
                                .put("nextRequirement", "NONE")
                                .put("verified", true);
                        task.requiresPostActionInspection = false;
                    } else {
                        if (navigationStartAttempt) {
                            // The Start tap may have executed, but screen change
                            // alone is not proof that turn-by-turn guidance is
                            // active. Force one fresh observation before any
                            // user-visible completion claim.
                            task.requiresPostActionInspection = true;
                            task.postActionInspectionPrompted = false;
                            result.put("taskState", "EVIDENCE_AVAILABLE")
                                    .put(
                                            "completionEvidence",
                                            "MAPS_NAVIGATION_START_NEEDS_ACTIVE_STATE")
                                    .put("nextRequirement", "INSPECT_UI");
                        }
                        if (!result.has("taskState")) {
                            result.put(
                                    "taskState",
                                    runtimeV2Enforced && !v2Pending
                                            ? "EVIDENCE_AVAILABLE"
                                            : (freshAfter
                                                ? "EVIDENCE_AVAILABLE"
                                                : "IN_PROGRESS"));
                        }
                        if (!result.has("completionEvidence")) {
                            result.put(
                                    "completionEvidence",
                                    runtimeV2Enforced && !v2Pending
                                            ? "RUNTIME_V2_VERIFIED"
                                            : (freshAfter
                                                ? "AUTO_AFTER_ACTION"
                                                : "PENDING_POST_ACTION_INSPECTION"));
                        }
                        if (!result.has("nextRequirement")) {
                            result.put(
                                    "nextRequirement",
                                    runtimeV2Enforced && !v2Pending
                                            ? "CONTINUE_GOAL"
                                            : (freshAfter
                                                ? "CONTINUE_GOAL"
                                                : "INSPECT_UI"));
                        }
                    }
                }

                if (("inspect_ui".equals(name) || "take_screenshot".equals(name))
                        && succeeded) {
                    if (task.requiresPostActionInspection) {
                        task.requiresPostActionInspection = false;
                        task.postActionInspectionPrompted = false;
                    }

                    String domainState = result.optString("taskState", "").trim();
                    boolean waitingUser = "WAITING_USER".equals(domainState);
                    boolean blocked = task.blockedReason != null
                            || "BLOCKED".equals(domainState);
                    JSONObject progressForCompletion =
                            workingContext.toProgressJson();
                    JSONObject semanticFallback =
                            result.optJSONObject("semanticFallback");
                    String inspectedPackage =
                            result.optString("package", "");
                    boolean activeNavigation =
                            "NAVIGATION:START".equals(
                                    progressForCompletion.optString(
                                            "goalIntent", ""))
                                    && GoogleMapsNavigationStatePolicy
                                            .isActiveNavigationScreen(
                                                    inspectedPackage,
                                                    semanticFallback == null
                                                            ? result.toString()
                                                            : semanticFallback.toString());
                    if (activeNavigation) {
                        result.put("taskState", "DONE")
                                .put(
                                        "completionEvidence",
                                        "MAPS_NAVIGATION_ACTIVE_VERIFIED")
                                .put("nextRequirement", "NONE")
                                .put("verified", true);
                        task.requiresPostActionInspection = false;
                    }

                    boolean answerFastPath =
                            !activeNavigation
                                    && !conversationLoopRecipe.isActive()
                                    && InformationAnswerFastPathPolicy.shouldOffer(
                                    name,
                                    true,
                                    task.getToolCount("search_current_app"),
                                    task.getToolCount("commit_search"),
                                    blocked,
                                    waitingUser,
                                    progressForCompletion.optString("goal", ""),
                                    progressForCompletion.optString("rootGoal", ""));

                    if (activeNavigation) {
                        // Terminal state already written from the fresh
                        // semantic screen above.
                    } else if (answerFastPath) {
                        result.put("answerFastPath", true)
                                .put("taskState", "ANSWER_READY")
                                .put("completionEvidence", "SEARCH_RESULT_SCREEN_INSPECTED")
                                .put("nextRequirement", "ANSWER_IF_SUFFICIENT")
                                .put("instruction",
                                        InformationAnswerFastPathPolicy.instruction());
                        PerformanceMetrics.markAgentAnswerReady(
                                task.taskId, task.intentGeneration);
                    } else {
                        if (!result.has("taskState")) {
                            result.put("taskState", "EVIDENCE_AVAILABLE");
                        }
                        if (!result.has("completionEvidence")) {
                            result.put("completionEvidence", "CURRENT_SCREEN_INSPECTED");
                        }
                    }
                }
            } catch (Exception ignored) {}
        }
    }

    /**
     * Search submission is an immediate UI-settlement problem, not a
     * background wait. Once SEARCH/COMMIT_SEARCH is pending, Runtime performs
     * the bounded fresh reads itself so the task cannot deadlock merely because
     * Gemini failed to emit the expected inspect_ui tool call.
     */
    private void resolveRuntimeOwnedSearchVerification(
            AgentTaskRecord task,
            String toolName,
            JSONObject result,
            long intentGeneration) {
        if (task == null || result == null) return;

        if (!RuntimeOwnedSearchVerificationPolicy.shouldVerify(
                toolName,
                result.optString("taskState", ""),
                result.optString("nextRequirement", ""),
                result.optString("verificationStatus", ""),
                result.optString("searchTransaction", ""))) {
            return;
        }

        reportStage("正在確認搜尋結果");

        final long[] delaysMs =
                new long[] {300L, 650L, 1050L};
        JSONObject latest = null;
        boolean resultsObserved = false;

        for (long delayMs : delaysMs) {
            if (task.finished
                    || task.cancelled
                    || !isCurrentUserIntent(intentGeneration)) {
                return;
            }

            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }

            latest =
                    observationVerificationController
                            .readSemanticScreenQuietly();
            if (latest == null
                    || !latest.optBoolean("success", false)) {
                continue;
            }

            observationVerificationController
                    .recordSemanticObservation(latest);
            JSONObject reverification =
                    observationVerificationController
                            .consumeReverificationSummary();

            if (reverification != null
                    && reverification.optBoolean(
                            "searchResultsCommitted",
                            false)) {
                resultsObserved = true;
                break;
            }
        }

        synchronized (agentTaskCoordinator.monitor()) {
            if (task.finished
                    || task.cancelled
                    || !agentTaskCoordinator.isActive(task)) {
                return;
            }

            task.requiresPostActionInspection = false;
            task.postActionInspectionPrompted = false;

            try {
                if (latest != null
                        && latest.optBoolean("success", false)) {
                    result.put(
                            "after",
                            ModelScreenView.compact(
                                    latest,
                                    "RUNTIME_SEARCH_VERIFY"));
                }

                if (resultsObserved) {
                    userActionScope.markSearchResultsObserved();
                    result.put("success", true)
                            .put("stepResult", "STEP_OK")
                            .put("verified", true)
                            .put(
                                    "verificationStatus",
                                    "VERIFIED")
                            .put(
                                    "searchTransaction",
                                    "RESULTS_OBSERVED")
                            .put(
                                    "taskState",
                                    "EVIDENCE_AVAILABLE")
                            .put(
                                    "completionEvidence",
                                    "SEARCH_RESULT_SURFACE_OBSERVED_RUNTIME_OWNED")
                            .put(
                                    "nextRequirement",
                                    "CONTINUE_GOAL")
                            .put(
                                    "instruction",
                                    "Runtime 已自行完成搜尋後畫面驗證。不要再次 SEARCH/COMMIT_SEARCH/inspect_ui；直接依目前結果繼續原始目標。");
                    reportStage("搜尋結果已確認");
                    return;
                }

                String packageName =
                        latest == null
                                ? currentForegroundPackageName()
                                : latest.optString(
                                        "package",
                                        currentForegroundPackageName());
                String goalIntent =
                        workingContext.toProgressJson()
                                .optString("goalIntent", "");

                if (RuntimeOwnedSearchVerificationPolicy
                        .shouldOpenElementFallback(
                                packageName,
                                goalIntent,
                                false)) {
                    JSONObject reference =
                            ElementReferenceRuntime.startExplicit();
                    if ("ELEMENT_REFERENCE_WAITING".equals(
                            reference.optString("error", ""))) {
                        result.put("success", true)
                                .put(
                                        "stepResult",
                                        "STEP_PENDING")
                                .put(
                                        "verificationStatus",
                                        "PENDING")
                                .put(
                                        "searchTransaction",
                                        "PENDING_RESULTS")
                                .put(
                                        "taskState",
                                        "WAITING_USER")
                                .put(
                                        "nextRequirement",
                                        "ASK_USER")
                                .put(
                                        "completionEvidence",
                                        "SEARCH_PENDING_ELEMENT_REFERENCE_FALLBACK")
                                .put(
                                        "visualReference",
                                        "ELEMENTS")
                                .put(
                                        "choices",
                                        reference.optJSONArray(
                                                "choices"))
                                .put(
                                        "error",
                                        "ELEMENT_REFERENCE_WAITING")
                                .put(
                                        "instruction",
                                        "Runtime 已自行等待並確認搜尋仍無法取得可靠結果結構，現在已標示真實可點元素。只請使用者說元素編號；收到編號後 Runtime 會直接點擊並續接原本播放目標。");
                        result.remove("blockedByRuntime");
                        reportStage(
                                "搜尋結果需要選擇，已顯示可點元素");
                        return;
                    }

                    result.put(
                            "elementFallbackError",
                            reference.optString(
                                    "error",
                                    "ELEMENT_REFERENCE_UNAVAILABLE"));
                }

                result.put("success", true)
                        .put("stepResult", "STEP_OK")
                        .put(
                                "verificationStatus",
                                "UNCONFIRMED")
                        .put(
                                "taskState",
                                "IN_PROGRESS")
                        .put(
                                "completionEvidence",
                                "SEARCH_RUNTIME_VERIFY_EXHAUSTED")
                        .put(
                                "nextRequirement",
                                "CONTINUE_GOAL")
                        .put(
                                "instruction",
                                "Runtime 已完成 bounded 搜尋後驗證，仍未取得可證明的結果 surface。不要再等待或重複搜尋；依最新畫面採取一個不同的低風險 recovery。");
            } catch (Exception ignored) {}
        }

        reportStage("搜尋結果尚未確認，繼續處理");
    }

    /**
     * Google Maps START is a special terminal boundary. Once Runtime has
     * physically tapped Start, Runtime owns the short post-action verification
     * instead of asking Gemini to remember to call inspect_ui.
     *
     * This keeps completion deterministic:
     * - verified active guidance -> DONE
     * - still not active after bounded fresh reads -> IN_PROGRESS and return
     *   control to Gemini for recovery, without another verification prompt
     */
    private void resolveRuntimeOwnedNavigationVerification(
            AgentTaskRecord task,
            JSONObject result,
            long intentGeneration) {
        if (task == null || result == null) return;
        if (!GoogleMapsSemanticContract.START_NAVIGATION.equals(
                result.optString("semanticTarget", "").trim())) {
            return;
        }
        if (!"MAPS_NAVIGATION_START_NEEDS_ACTIVE_STATE".equals(
                result.optString("completionEvidence", "").trim())) {
            return;
        }

        reportStage("正在確認導航是否已開始");

        // Google Maps often animates from route planning into turn-by-turn
        // guidance for well over 1s. Keep verification Runtime-owned, but give
        // the UI a bounded ~2.7s total settle window before asking Gemini to
        // recover. This is still much cheaper than a failed tool/model loop.
        final long[] delaysMs = new long[]{450L, 850L, 1400L};
        JSONObject latest = null;
        boolean activeNavigation = false;

        for (long delayMs : delaysMs) {
            if (task.finished
                    || task.cancelled
                    || !isCurrentUserIntent(intentGeneration)) {
                return;
            }

            try {
                Thread.sleep(delayMs);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }

            latest =
                    observationVerificationController
                            .readSemanticScreenQuietly();
            if (latest == null
                    || !latest.optBoolean("success", false)) {
                continue;
            }

            observationVerificationController
                    .recordSemanticObservation(latest);

            activeNavigation =
                    GoogleMapsNavigationStatePolicy
                            .isActiveNavigationScreen(
                                    latest.optString("package", ""),
                                    latest.toString());
            if (activeNavigation) break;
        }

        synchronized (agentTaskCoordinator.monitor()) {
            if (task.finished
                    || task.cancelled
                    || !agentTaskCoordinator.isActive(task)) {
                return;
            }

            task.requiresPostActionInspection = false;
            task.postActionInspectionPrompted = false;

            try {
                if (activeNavigation) {
                    result.put("taskState", "DONE")
                            .put(
                                    "completionEvidence",
                                    "MAPS_NAVIGATION_ACTIVE_VERIFIED")
                            .put("nextRequirement", "NONE")
                            .put("verified", true)
                            .put("verificationStatus", "VERIFIED")
                            .put(
                                    "instruction",
                                    "Navigation is verified active. Do not call more tools. Give at most one brief completion acknowledgement.");
                } else {
                    result.put("taskState", "IN_PROGRESS")
                            .put(
                                    "completionEvidence",
                                    "MAPS_NAVIGATION_ACTIVE_NOT_CONFIRMED")
                            .put("nextRequirement", "CONTINUE_GOAL")
                            .put("verified", false)
                            .put(
                                    "instruction",
                                    "Runtime already performed three bounded fresh checks over ~2.7s and active navigation is still not confirmed. Do not ask the user yet. Continue autonomously with one necessary low-risk recovery action only.");
                }
            } catch (Exception ignored) {}
        }

        reportStage(
                activeNavigation
                        ? "導航已確認啟動"
                        : "尚未確認導航啟動，繼續處理");
    }

    /**
     * Low-risk autonomy gets one fresh recovery. Repeated uncertainty or a
     * deterministic no-progress loop asks the human instead of spending more
     * tool turns on inspect/retry/back/swipe guesses.
     */
    private void applyBoundedAutonomyEscalation(
            AgentTaskRecord task,
            JSONObject result) {
        if (task == null || result == null) return;

        synchronized (agentTaskCoordinator.monitor()) {
            if (task.finished
                    || task.cancelled
                    || !agentTaskCoordinator.isActive(task)) {
                return;
            }

            String state =
                    result.optString("taskState", "").trim();
            if ("DONE".equals(state)
                    || "ANSWER_READY".equals(state)
                    || "BLOCKED".equals(state)
                    || "WAITING_USER".equals(state)
                    || "WAITING_BACKGROUND".equals(state)) {
                return;
            }

            AutonomyEscalationPolicy.Decision decision =
                    AutonomyEscalationPolicy.evaluate(
                            task.autonomyRecoveryAttempts,
                            result.optString("decision", ""),
                            result.optString("error", ""),
                            result.optString("nextRequirement", ""),
                            result.optString(
                                    "completionEvidence", ""));

            if (decision
                    == AutonomyEscalationPolicy.Decision.NONE) {
                return;
            }

            if (decision
                    == AutonomyEscalationPolicy.Decision.RECOVER_ONCE) {
                if (MediaGoalUiPolicy.isMediaPlayGoal(
                        workingContext.toProgressJson()
                                .optString("goalIntent", ""))) {
                    MediaFlowDiagnostic.autonomy(
                            "RECOVER_ONCE",
                            task.autonomyRecoveryAttempts + 1,
                            result.optString(
                                    "completionEvidence",
                                    result.optString("error", "NONE")));
                }
                task.autonomyRecoveryAttempts++;
                try {
                    result.put(
                                    "autonomyRecoveryAttempt",
                                    task.autonomyRecoveryAttempts)
                            .put(
                                    "autonomyRecoveryLimit",
                                    AutonomyEscalationPolicy
                                            .MAX_AUTONOMOUS_UNCERTAIN_RECOVERIES);
                } catch (Exception ignored) {}
                return;
            }

            task.requiresPostActionInspection = false;
            task.postActionInspectionPrompted = false;
            if (MediaGoalUiPolicy.isMediaPlayGoal(
                    workingContext.toProgressJson()
                            .optString("goalIntent", ""))) {
                MediaFlowDiagnostic.autonomy(
                        "EXHAUSTED",
                        task.autonomyRecoveryAttempts,
                        "AUTONOMY_RECOVERY_EXHAUSTED");
            }
            try {
                String previousEvidence =
                        result.optString(
                                "completionEvidence", "");
                if (!previousEvidence.isEmpty()) {
                    result.put(
                            "previousCompletionEvidence",
                            previousEvidence);
                }
                result.put("taskState", "WAITING_USER")
                        .put("nextRequirement", "ASK_USER")
                        .put("needsUser", true)
                        .put("recoverable", false)
                        .put(
                                "completionEvidence",
                                "AUTONOMY_RECOVERY_EXHAUSTED")
                        .put(
                                "instruction",
                                AutonomyEscalationPolicy
                                        .userInstruction());
            } catch (Exception ignored) {}
        }
    }

    private boolean isMutationTool(String name) {
        return AgentTaskLifecyclePolicy.isMutationTool(name);
    }

    private AgentTaskRecord peekActiveAgentTask() {
        return agentTaskCoordinator.activeRunning();
    }

    private JSONObject agentStabilityPreflight(AgentTaskRecord task, String name, JSONObject args) {
        if (task == null || task.finished || task.cancelled || !isMutationTool(name)) return null;
        synchronized (agentTaskCoordinator.monitor()) {
            JSONObject progress = workingContext.toProgressJson();
            String currentPackage =
                    progress.optString("currentApp", "");
            String recoveryMetadata =
                    name + " " + (args == null ? "" : args.toString());
            boolean trustedRecovery =
                    AppAutonomyPolicy.mayRecoverWithoutObservation(
                            appAutonomyStore.isTrusted(currentPackage),
                            name,
                            recoveryMetadata);

            AgentTaskLifecyclePolicy.StabilityDecision decision =
                    AgentTaskLifecyclePolicy.evaluateStability(
                            task.finished,
                            task.cancelled,
                            name,
                            trustedRecovery
                                    ? false
                                    : task.requireObservationAfterFailure,
                            trustedRecovery
                                    ? false
                                    : observationVerificationController
                                            .semanticObserveRequired(),
                            buildAgentSignature(name, args),
                            task.lastFailedMutationSignature,
                            task.failedMutationScreenFingerprint,
                            observationVerificationController.latestFingerprint());
            if (!decision.blocked) return null;

            task.stabilityBlocks++;
            if (AgentTaskLifecyclePolicy.shouldStopAfterStabilityBlock(task.stabilityBlocks)) {
                task.blockedReason = "Runtime 已連續兩次阻止無效重試，停止本次 Agent loop；請向使用者簡短回報目前卡點。";
            }
            try {
                return new JSONObject()
                        .put("success", false)
                        .put("stepResult", "STEP_FAILED")
                        .put("blockedByRuntime", true)
                        .put("error", decision.code)
                        .put("instruction", decision.instruction);
            } catch (Exception ignored) {
                return new JSONObject();
            }
        }
    }

    private void normalizeMutationContract(JSONObject result) {
        if (result == null) return;
        try {
            if (!result.has("stepResult")) {
                result.put("stepResult", result.optBoolean("success", false) ? "STEP_OK" : "STEP_FAILED");
            }
            if (!result.has("success")) {
                result.put("success", "STEP_OK".equals(result.optString("stepResult", "")));
            }
        } catch (Exception ignored) {}
    }

    private void updateAgentStabilityAfterResult(AgentTaskRecord task,
                                                 String name,
                                                 JSONObject args,
                                                 JSONObject result) {
        if (task == null || result == null) return;
        synchronized (agentTaskCoordinator.monitor()) {
            if ("inspect_ui".equals(name) && result.optBoolean("success", false)) {
                task.requireObservationAfterFailure = false;
                task.stabilityBlocks = 0;
                String observed = result.optString("fingerprint", observationVerificationController.latestFingerprint());
                if (!task.failedMutationScreenFingerprint.isEmpty()
                        && !observed.isEmpty()
                        && !task.failedMutationScreenFingerprint.equals(observed)) {
                    task.lastFailedMutationSignature = "";
                    task.failedMutationScreenFingerprint = "";
                    task.consecutiveMutationFailures = 0;
                }
                return;
            }

            if (!isMutationTool(name)) return;

            boolean success = result.optBoolean("success", false)
                    || "STEP_OK".equals(result.optString("stepResult", ""));
            if (success) {
                task.requireObservationAfterFailure = false;
                task.lastFailedMutationSignature = "";
                task.failedMutationScreenFingerprint = "";
                task.consecutiveMutationFailures = 0;
                task.stabilityBlocks = 0;
                return;
            }

            if (result.optBoolean("cancelled", false)
                    || result.optBoolean("agentStopped", false)
                    || result.optBoolean("blockedByRuntime", false)
                    || result.has("policy")) {
                return;
            }

            task.lastFailedMutationSignature = buildAgentSignature(name, args);
            task.failedMutationScreenFingerprint = observationVerificationController.latestFingerprint();
            task.consecutiveMutationFailures++;

            if (!observationVerificationController.blocksOutcomeReconciliation(result)) {
                task.requireObservationAfterFailure = true;
            }

            if (AgentTaskLifecyclePolicy.shouldStopAfterMutationFailure(
                    task.consecutiveMutationFailures)) {
                task.blockedReason = "連續 3 次手機操作失敗，Runtime 已停止繼續試錯；請回報目前畫面與卡點，不要再呼叫工具。";
            }
        }
    }

    private String modelTargetForSemanticStep(
            String semanticAction,
            String runtimeName,
            JSONObject args) {
        String action = semanticAction == null
                ? "" : semanticAction.trim().toUpperCase();
        JSONObject safe = args == null ? new JSONObject() : args;

        String semanticTarget =
                safe.optString("semantic_target", "").trim();
        if (!semanticTarget.isEmpty()) return semanticTarget;

        if ("SEARCH".equals(action)) return "QUERY";
        if ("TYPE".equals(action)) return "EDITABLE_FIELD";
        if ("SCROLL".equals(action)) {
            String direction = safe.optString("direction", "").trim();
            return direction.isEmpty() ? "SCREEN" : "SCROLL:" + direction;
        }
        if ("BACK".equals(action) || "HOME".equals(action)) {
            return action;
        }
        if ("TAKE_PHOTO".equals(action)
                || "take_photo".equals(runtimeName)) {
            return "CAMERA:"
                    + safe.optString("camera", "BACK")
                            .trim().toUpperCase(Locale.ROOT)
                    + ":"
                    + safe.optString("purpose", "CAPTURE")
                            .trim().toUpperCase(Locale.ROOT);
        }
        if ("OPEN_APP".equals(action)
                || "launch_app".equals(runtimeName)) {
            return AgentTapDiagnostic.sanitizeTarget(
                    safe.optString("app", safe.optString("target", "")));
        }
        if ("TAP".equals(action)
                || "tap_screen".equals(runtimeName)
                || "tap_element".equals(runtimeName)) {
            return AgentTapDiagnostic.sanitizeTarget(
                    safe.optString(
                            "label",
                            safe.optString("target", "")));
        }
        return "";
    }

    private String buildAgentSignature(String name, JSONObject args) {
        // Each advance has a different logical position, so it is not a model loop.
        if ("advance_deck".equals(name)) {
            return name + ":" + args.toString()
                    + ":at=" + deckRuntimeController.activeIndex();
        }
        return name + ":" + args.toString();
    }

    private void sendBlockedToolResponse(String id, String name, String reason) {
        AgentTaskRecord task = agentTaskCoordinator.activeRunning();
        if (task != null) task.recordBlockedAttempt(reason);
        try { sendToolResponse(id, name, new JSONObject().put("success", false).put("agentStopped", true).put("error", reason)); }
        catch (Exception ignored) {}
    }

    private void sendRuntimeV2Blocked(String id, String name, String code,
                                      String instruction, AgentRuntimeV2.PreflightResult preflight) {
        AgentTaskRecord task = agentTaskCoordinator.activeRunning();
        if (task != null) task.recordBlockedAttempt(code);
        try {
            JSONObject blocked = runtimeBlocked(code, instruction);
            blocked.put("verificationStatus", "BLOCKED");
            blocked.put("runtimeV2", true);
            sendToolResponse(id, name, blocked);
        } catch (Exception ignored) {}
    }

    private ExecutionEvidence executionEvidenceFromResult(String name, JSONObject result) {
        boolean blocked = result != null && (result.optBoolean("blockedByRuntime", false)
                || result.has("policy"));
        boolean cancelled = result != null && result.optBoolean("cancelled", false);
        boolean runtimeVerified = result != null && (result.optBoolean("verified", false)
                || (("search_current_app".equals(name) || "commit_search".equals(name))
                    && result.optBoolean("resultsObserved", false)));
        if ("launch_app".equals(name) && result != null) {
            String launchedPackage = result.optString("package", "").trim();
            if (!launchedPackage.isEmpty()
                    && launchedPackage.equals(observationVerificationController.latestObservation().packageName)) {
                runtimeVerified = true;
            }
        }
        JSONObject verification = result == null ? null : result.optJSONObject("verification");
        if (verification != null) {
            String state = verification.optString("state", "");
            runtimeVerified = runtimeVerified || "VERIFIED".equals(state) || "LIKELY".equals(state);
        }
        boolean delayed = "launch_app".equals(name)
                || "search_current_app".equals(name)
                || "commit_search".equals(name)
                || (("tap_screen".equals(name) || "tap_element".equals(name))
                    && GoogleMapsRuntimeAdapter.PACKAGE_NAME.equals(observationVerificationController.latestObservation().packageName));
        return new ExecutionEvidence(
                result != null && result.optBoolean("success", false),
                runtimeVerified,
                blocked,
                cancelled,
                delayed,
                result == null ? "NO_RESULT" : result.optString("error", ""));
    }

    private void applyV2VerificationContract(JSONObject result,
                                             ActionVerificationResult verification) {
        if (result == null || verification == null) return;
        try {
            result.put("verificationStatus", verification.status.name());
            result.put("verificationCode", verification.code);
            if (verification.committed()) {
                result.put("success", true).put("stepResult", "STEP_OK");
            } else if (verification.pending()) {
                result.put("success", true).put("stepResult", "STEP_PENDING")
                        .put("taskState", "IN_PROGRESS")
                        .put("verification", "PENDING")
                        .put("nextRequirement", "INSPECT_UI");
            } else {
                result.put("success", false).put("stepResult", "STEP_FAILED");
            }
        } catch (Exception ignored) {}
    }

    /** Internal control turn: do not pollute the user-facing live transcript. */
    private boolean sendInternalAgentDirective(String text) {
        try {
            if (!liveConnection.isAvailable()) return false;
            JSONObject part = new JSONObject().put("text", text);
            JSONObject turn = new JSONObject()
                    .put("role", "user")
                    .put("parts", new JSONArray().put(part));
            String payload = new JSONObject()
                    .put("clientContent", new JSONObject()
                            .put("turns", new JSONArray().put(turn))
                            .put("turnComplete", true))
                    .toString();
            int outboundBytes =
                    ContextPayloadBudget.utf8Bytes(payload);
            contextPayloadAudit.logInternalDirective(
                    userIntentGeneration,
                    ContextPayloadBudget.utf8Bytes(text),
                    outboundBytes);
            contextPayloadAudit.logBudget(
                    "internal_directive",
                    outboundBytes,
                    ContextPayloadBudget.INTERNAL_DIRECTIVE_BYTES);
            boolean sent = liveConnection.send(payload);
            if (!sent) {
                Log.w(TAG, "Internal directive send failed: websocket unavailable or closed");
            }
            return sent;
        } catch (Exception error) {
            Log.w(TAG, "Agent 結論指令傳送失敗：" + error.getMessage());
            return false;
        }
    }

    private boolean sendConversationWakeDirective(
            String text) {
        markPendingInternalDirectiveTurn(
                userIntentGeneration);
        boolean sent = sendInternalAgentDirective(text);
        if (!sent) {
            clearPendingInternalDirectiveTurn();
        }
        return sent;
    }

    private void markPendingInternalDirectiveTurn(
            long generation) {
        synchronized (internalDirectiveTurnLock) {
            pendingInternalDirectiveGeneration = generation;
            pendingInternalDirectiveUntilMs =
                    System.currentTimeMillis()
                            + INTERNAL_DIRECTIVE_TOOL_TTL_MS;
        }
    }

    private boolean consumePendingInternalDirectiveToolFrame(
            long generation) {
        synchronized (internalDirectiveTurnLock) {
            long now = System.currentTimeMillis();
            if (pendingInternalDirectiveGeneration != generation
                    || now > pendingInternalDirectiveUntilMs) {
                if (now > pendingInternalDirectiveUntilMs) {
                    pendingInternalDirectiveGeneration = -1L;
                    pendingInternalDirectiveUntilMs = 0L;
                }
                return false;
            }
            pendingInternalDirectiveGeneration = -1L;
            pendingInternalDirectiveUntilMs = 0L;
            return true;
        }
    }

    private void clearPendingInternalDirectiveTurn() {
        synchronized (internalDirectiveTurnLock) {
            pendingInternalDirectiveGeneration = -1L;
            pendingInternalDirectiveUntilMs = 0L;
        }
    }

    private void clearExpiredInternalDirectiveTurn() {
        synchronized (internalDirectiveTurnLock) {
            if (pendingInternalDirectiveUntilMs > 0L
                    && System.currentTimeMillis()
                            > pendingInternalDirectiveUntilMs) {
                pendingInternalDirectiveGeneration = -1L;
                pendingInternalDirectiveUntilMs = 0L;
            }
        }
    }

    private void closeOperationalGenerationIfIdle() {
        AgentTaskRecord active =
                agentTaskCoordinator.active();
        if (active == null
                || active.finished
                || active.cancelled
                || active.suspended) {
            liveTurnCoordinator.closeOperationalGeneration(
                    userIntentGeneration);
        }
    }







    private void appendAgentFinalText(String text) {
        agentTaskCoordinator.appendFinalText(text);
    }

    private void markCurrentModelTurnToolCall(
            boolean allowsDeckNarrationAdvance) {
        synchronized (agentLock) {
            currentModelTurnHadToolCall = true;
            if (!allowsDeckNarrationAdvance) {
                currentModelTurnBlocksDeckAutoAdvance = true;
            }
            // Any speech before a later tool call was intermediate, not final.
            currentModelTurnProducedSpeech = false;
        }
    }

    private boolean toolCallsAllowDeckNarrationAdvance(JSONArray calls) {
        if (calls == null || calls.length() == 0) return false;
        for (int i = 0; i < calls.length(); i++) {
            JSONObject call = calls.optJSONObject(i);
            if (call == null) return false;
            String name = call.optString("name", "").trim();
            if (!deckRuntimeController.handles(name)) {
                return false;
            }
        }
        return true;
    }

    private void noteCurrentModelTurnAudioReceived(int bytes) {
        synchronized (agentLock) {
            currentModelTurnReceivedAudio = true;
            liveAudioController.notePcmReceived(bytes);
        }
        Log.d(TAG, "0047 Gemini PCM received: " + bytes + " bytes");
    }

    private void markCurrentModelTurnSpeech() {
        synchronized (agentLock) {
            currentModelTurnProducedSpeech = true;
        }
    }

    /**
     * Consume whole-turn state exactly at server turnComplete.
     *
     * A tool-call turn with no later visible speech must not be mistaken for
     * a silent final answer just because turnComplete arrived in another frame.
     */
    private boolean shouldEvaluateAgentTaskAtTurnComplete() {
        boolean hadToolCall;
        boolean producedSpeech;
        synchronized (agentLock) {
            hadToolCall = currentModelTurnHadToolCall;
            producedSpeech = currentModelTurnProducedSpeech;
            currentModelTurnHadToolCall = false;
            currentModelTurnBlocksDeckAutoAdvance = false;
            currentModelTurnProducedSpeech = false;
        }
        if (hadToolCall && !producedSpeech) {
            Log.d(TAG, "0046 tool-call turn complete; defer Agent completion");
            return false;
        }
        return true;
    }

    private void resetCurrentModelTurnState() {
        synchronized (agentLock) {
            currentModelTurnHadToolCall = false;
            currentModelTurnBlocksDeckAutoAdvance = false;
            currentModelTurnProducedSpeech = false;
            currentModelTurnReceivedAudio = false;
        }
    }

    private void markAgentUserVisibleReplyProduced() {
        AgentTaskCoordinator.TaskIdentity identity =
                agentTaskCoordinator.markUserVisibleReplyProduced();
        if (identity.available()) {
            PerformanceMetrics.markAgentFinalSpeech(
                    identity.taskId, identity.intentGeneration);
        }
    }

    private boolean shouldWithholdUnverifiedAgentReply() {
        return agentTaskCoordinator.shouldWithholdUnverifiedReply();
    }

    private boolean isAgentAwaitingIncompleteAction() {
        AgentTaskRecord task = agentTaskCoordinator.active();
        if (task == null
                || !task.awaitingModel
                || task.finished
                || task.cancelled) {
            return false;
        }
        return !AgentTaskLifecyclePolicy.canFinishAfterModelReply(
                task.lastTaskState,
                task.lastToolName,
                task.requiresPostActionInspection,
                task.blockedReason != null,
                task.mutationActions);
    }

    private boolean isTrustedMediaElementReferenceFallback(
            String requestedName,
            JSONObject requestedArgs) {
        if (!isElementReferenceOpenToolRequest(
                requestedName, requestedArgs)) {
            return false;
        }

        JSONObject args = requestedArgs == null
                ? new JSONObject()
                : requestedArgs;
        String target = args.optString("target", "");
        if (!ElementReferenceCommand.isModelMarker(target)) {
            return false;
        }

        JSONObject progress = workingContext.toProgressJson();
        String packageName = currentForegroundPackageName();
        if (packageName.isEmpty()) {
            ActionObservation latest =
                    observationVerificationController
                            .latestObservation();
            packageName = latest == null
                    ? ""
                    : latest.packageName;
        }

        return ElementReferenceFallbackPolicy.allowModelRecovery(
                packageName,
                progress.optString("goalIntent", ""),
                target,
                agentTaskCoordinator.activeRunning() != null);
    }

    private boolean isElementReferenceOpenToolRequest(
            String requestedName,
            JSONObject requestedArgs) {
        if (!SemanticPhoneAction.TOOL_NAME.equals(
                requestedName)) {
            return false;
        }
        JSONObject args = requestedArgs == null
                ? new JSONObject()
                : requestedArgs;
        if (!"TAP".equalsIgnoreCase(
                args.optString("action", ""))) {
            return false;
        }
        return ElementReferenceCommand.isOpenRequest(
                args.optString("target", ""));
    }

    private java.util.ArrayList<MediaTapRecoveryPolicy.Candidate>
            mediaRecoveryCandidates(JSONObject semanticScreen) {
        java.util.ArrayList<MediaTapRecoveryPolicy.Candidate> out =
                new java.util.ArrayList<MediaTapRecoveryPolicy.Candidate>();
        if (semanticScreen == null
                || !semanticScreen.optBoolean("success", false)) {
            return out;
        }
        JSONArray elements = semanticScreen.optJSONArray("elements");
        if (elements == null) return out;

        for (int i = 0; i < elements.length(); i++) {
            JSONObject item = elements.optJSONObject(i);
            if (item == null) continue;
            out.add(new MediaTapRecoveryPolicy.Candidate(
                    item.optString("role", ""),
                    item.optString("label", ""),
                    item.optString("semanticHint", ""),
                    item.optBoolean("clickable", false),
                    item.optBoolean("enabled", true),
                    item.optBoolean("sensitive", false),
                    item.optDouble("confidence", 0.0)));
        }
        return out;
    }

    private String latestActivatedTargetForMediaRecovery() {
        JSONObject progress =
                workingContext.toProgressJson();
        JSONArray steps =
                progress.optJSONArray("recentSteps");
        if (steps == null) return "";
        for (int i = steps.length() - 1; i >= 0; i--) {
            JSONObject step = steps.optJSONObject(i);
            if (step == null
                    || !"UI_ACTIVATED".equals(
                            step.optString("effect", ""))) {
                continue;
            }
            String target =
                    step.optString("target", "").trim();
            if (!target.isEmpty()) return target;
        }
        return "";
    }

    private JSONObject recoverMediaPlayTapArgs(
            String requestedName,
            JSONObject requestedArgs,
            String goalIntent,
            String goalText) {
        JSONObject original =
                requestedArgs == null
                        ? new JSONObject()
                        : requestedArgs;
        String requestedAction =
                original.optString("action", "").trim();
        if (!SemanticPhoneAction.TOOL_NAME.equals(requestedName)) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "NOT_PHONE_ACTION", goalIntent, goalText,
                    requestedAction, false, false, null, "");
            return original;
        }
        if (!MediaGoalUiPolicy.isMediaPlayGoal(goalIntent)) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "NO_MEDIA_GOAL", goalIntent, goalText,
                    requestedAction, false, false, null, "");
            return original;
        }
        String foregroundPackage = currentForegroundPackageName();
        boolean foregroundTrusted =
                MediaPlaybackCompletionPolicy.isDefaultTrustedPackage(
                        foregroundPackage);
        boolean unsupportedPlayAction =
                MediaPlayFlowRecoveryPolicy.isUnsupportedPlayAction(
                        requestedAction,
                        goalIntent,
                        foregroundPackage);
        if (!"TAP".equalsIgnoreCase(requestedAction)
                && !unsupportedPlayAction) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "ACTION_NOT_RECOVERABLE", goalIntent, goalText,
                    requestedAction, foregroundTrusted, false, null, "");
            return original;
        }

        String elementId =
                original.optString("element_id", "").trim();
        String visualLeaseId =
                original.optString("visual_lease_id", "").trim();
        if (!elementId.isEmpty() || !visualLeaseId.isEmpty()) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "EXPLICIT_ELEMENT_HINT", goalIntent, goalText,
                    requestedAction, foregroundTrusted, false, null, "");
            return original;
        }

        String target =
                original.optString("target", "").trim();
        boolean numericTarget =
                MediaGoalUiPolicy
                        .looksLikeNumericOrdinalTarget(target);
        // A correctly formed TAP target needs no recovery. Unsupported
        // PLAY verbs must still be normalized even if Gemini supplied a
        // human-readable target such as the artist name.
        if (!unsupportedPlayAction
                && !target.isEmpty()
                && !numericTarget) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "SEMANTIC_TAP_ALREADY_VALID", goalIntent, goalText,
                    requestedAction, foregroundTrusted, false, null, target);
            return original;
        }

        boolean elementReferenceActive =
                ElementReferenceRuntime.isActive();
        if (elementReferenceActive) {
            // An explicit numbered overlay is owned by the human, not by
            // the model's media recovery or an unsupported PLAY alias.
            MediaFlowDiagnostic.recoveryWithGoal(
                    "ELEMENT_REFERENCE_ACTIVE", goalIntent, goalText,
                    requestedAction, foregroundTrusted, false, null, "");
            return original;
        }

        JSONObject current =
                observationVerificationController
                        .readSemanticScreenQuietly();
        boolean screenSuccess = current != null
                && current.optBoolean("success", false);
        boolean trustedPackage = screenSuccess
                && MediaPlaybackCompletionPolicy.isDefaultTrustedPackage(
                        current.optString("package", ""));
        if (unsupportedPlayAction
                && (!screenSuccess || !trustedPackage)) {
            MediaFlowDiagnostic.recoveryWithGoal(
                    "TRUSTED_SCREEN_UNAVAILABLE", goalIntent, goalText,
                    requestedAction, trustedPackage, screenSuccess,
                    mediaRecoveryCandidates(current), "");
            return original;
        }
        java.util.ArrayList<MediaTapRecoveryPolicy.Candidate> candidates =
                mediaRecoveryCandidates(current);
        String completedTarget =
                latestActivatedTargetForMediaRecovery();
        MediaFlowDiagnostic.continuation(
                MediaPlayFlowRecoveryPolicy.isSearchAndPlayGoal(goalText),
                !completedTarget.isEmpty());
        String recovered =
                MediaPlayFlowRecoveryPolicy.safeNextTarget(
                        goalText,
                        completedTarget,
                        candidates);

        try {
            JSONObject out =
                    new JSONObject(original.toString());
            if (!recovered.isEmpty()) {
                MediaFlowDiagnostic.recoveryWithGoal(
                        "REPAIRED", goalIntent, goalText,
                        requestedAction, trustedPackage, screenSuccess,
                        candidates, recovered);
                if (unsupportedPlayAction) {
                    // Preserve only the canonical semantic TAP. All mutations
                    // still pass existing Runtime authorization and verification.
                    out.put("action", "TAP");
                    out.remove("element_id");
                    out.remove("visual_lease_id");
                    out.remove("visual_x");
                    out.remove("visual_y");
                    out.put("runtime_media_action_repaired", true);
                }
                out.put("target", recovered)
                        .put("runtime_media_target_recovered", true);
                return out;
            }

            MediaFlowDiagnostic.recoveryWithGoal(
                    "NO_UNAMBIGUOUS_CANDIDATE", goalIntent, goalText,
                    requestedAction, trustedPackage, screenSuccess,
                    candidates, "");

            // A bare ordinal is not a semantic media target. Without an
            // explicit element-reference session, fail as TARGET_REQUIRED
            // instead of guessing a numbered label on screen.
            if (MediaGoalUiPolicy.shouldRejectNumericTarget(
                    target, elementReferenceActive)) {
                out.remove("target");
                out.put(
                        "runtime_media_numeric_target_rejected",
                        true);
            }
            return out;
        } catch (Exception ignored) {
            return original;
        }
    }

    private void reconcileMediaTransportCompletionAfterV2(
            JSONObject result,
            SemanticPhoneAction.Resolution semantic,
            String runtimeName,
            ActionVerificationResult verification) {
        if (result == null
                || semantic == null
                || verification == null
                || !verification.committed()
                || (!"tap_screen".equals(runtimeName)
                    && !"tap_element".equals(runtimeName))) {
            return;
        }

        String goalIntent =
                workingContext.toProgressJson()
                        .optString("goalIntent", "");
        if (!MediaPlaybackCompletionPolicy.isMediaTransportGoal(
                goalIntent)) {
            return;
        }

        String targetMetadata =
                semantic.runtimeArgs
                        .optString("label", "")
                        .trim();
        if (targetMetadata.isEmpty()) {
            targetMetadata =
                    semantic.runtimeArgs
                            .optString(
                                    "semantic_target", "")
                            .trim();
        }
        boolean observableEffect =
                verification.screenChanged
                        || verification.stableScreenChanged
                        || verification.focusChanged
                        || verification.code.startsWith(
                                "TAP_EFFECT_OBSERVED");
        if (!MediaPlaybackCompletionPolicy
                .shouldCompleteFromVerifiedEffect(
                        goalIntent,
                        targetMetadata,
                        verification.committed(),
                        observableEffect)) {
            return;
        }

        try {
            String existingEvidence =
                    result.optString("completionEvidence", "");
            if ("DONE".equals(
                    result.optString("taskState", ""))
                    && existingEvidence.startsWith("MEDIA_")) {
                return;
            }
            boolean playGoal =
                    "MEDIA:PLAY".equals(goalIntent);
            result.put("taskState", "DONE")
                    .put(
                            "completionEvidence",
                            playGoal
                                    ? "MEDIA_PLAY_CONTROL_VERIFIED"
                                    : "MEDIA_TRANSPORT_CONTROL_VERIFIED")
                    .put("nextRequirement", "NONE")
                    .put("mediaPlaybackAccepted", playGoal)
                    .put("mediaTransportAccepted", true)
                    .put("verified", true)
                    .put(
                            "instruction",
                            "Verified media control effect. Do not call more tools; finish this goal once.");
        } catch (Exception ignored) {}
    }

    private JSONObject applyMediaPlaybackCompletion(
            JSONObject observed,
            String targetMetadata,
            String currentPackage,
            boolean mediaPlayCandidate,
            boolean musicActiveBefore) {
        if (observed == null || !mediaPlayCandidate) {
            return observed == null ? new JSONObject() : observed;
        }

        JSONObject after = observed.optJSONObject("after");
        String afterPackage =
                after == null
                        ? currentPackage
                        : after.optString(
                                "package",
                                currentPackage);
        String goalIntent =
                workingContext.toProgressJson()
                        .optString("goalIntent", "");
        boolean musicActiveAfter =
                waitForMusicActiveAfterTap(
                        musicActiveBefore);
        boolean uiPlaying =
                MediaPlaybackCompletionPolicy
                        .uiIndicatesPlaying(
                                after == null
                                        ? ""
                                        : after.toString());
        boolean actionSucceeded =
                observed.optBoolean("success", false);
        boolean screenChanged =
                observed.optBoolean("screenChanged", false);

        boolean playbackVerified = MediaPlaybackCompletionPolicy.shouldComplete(
                afterPackage,
                targetMetadata,
                actionSucceeded,
                musicActiveBefore,
                musicActiveAfter,
                uiPlaying,
                goalIntent,
                screenChanged);
        if (!playbackVerified
                && actionSucceeded
                && MediaPlaybackCompletionPolicy.isDefaultTrustedPackage(afterPackage)
                && MediaPlaybackCompletionPolicy.isPlayControl(targetMetadata)) {
            MediaFlowDiagnostic.playbackVerificationPending(
                    musicActiveBefore, musicActiveAfter, uiPlaying);
        }
        if (playbackVerified) {
            try {
                // shouldComplete now requires an explicit playing state from
                // Apple Music's own UI. The device-wide AudioManager signal is
                // diagnostic only and is not sufficient completion evidence.
                String completionEvidence = "MEDIA_PLAYBACK_BECAME_ACTIVE";

                observed.put("taskState", "DONE")
                        .put(
                                "completionEvidence",
                                completionEvidence)
                        .put("nextRequirement", "NONE")
                        .put("mediaPlaybackAccepted", true)
                        .put(
                                "mediaPlaybackActive",
                                musicActiveAfter || uiPlaying)
                        .put("verified", true);
                MediaFlowDiagnostic.playbackCompletion(
                        completionEvidence,
                        musicActiveBefore,
                        musicActiveAfter,
                        uiPlaying);
            } catch (Exception ignored) {}
        }
        return observed;
    }

    private boolean isMusicActive() {
        if (appContext == null) return false;
        try {
            android.media.AudioManager audio =
                    (android.media.AudioManager)
                            appContext.getSystemService(
                                    Context.AUDIO_SERVICE);
            return audio != null && audio.isMusicActive();
        } catch (Exception ignored) {
            return false;
        }
    }

    private boolean waitForMusicActiveAfterTap(
            boolean activeBefore) {
        if (activeBefore) return isMusicActive();
        long[] delays = new long[] {120L, 220L, 360L};
        for (long delay : delays) {
            try {
                Thread.sleep(delay);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return false;
            }
            if (isMusicActive()) return true;
        }
        return false;
    }

    /**
     * 0045 Final Speech Contract.
     * Silent termination is rejected: either speak one short final result or
     * continue with exactly one next tool.
     */
    private void finishAgentTask(
            AgentTaskRecord task,
            String reason,
            String finalReply) {
        String learningGoalIntent =
                task == null
                        ? ""
                        : workingContext.toProgressJson().optString(
                                "goalIntent",
                                GoalIntentKey.derive(task.recipeGoal));
        boolean strongTerminalLearningEvidence =
                task != null
                        && RefinedMemoryEvidencePolicy
                                .hasStrongTerminalEvidence(
                                        learningGoalIntent,
                                        task.lastTaskState,
                                        task.lastCompletionEvidence,
                                        task.refinedMemoryTerminalVerified,
                                        task.refinedMemoryMediaPlaybackActive);
        boolean shouldLearnRecipe =
                AgentTaskEndReason.COMPLETED.equals(reason)
                        && task != null
                        && task.blockedReason == null
                        && strongTerminalLearningEvidence
                        && task.canSaveRecipe();

        agentResponseCoordinator.clear();
        if (!agentTaskCoordinator.finish(task, reason, finalReply)) {
            return;
        }
        if (helperCoachBridge != null && task != null) {
            helperCoachBridge.recordTaskOutcome(
                    task.taskId,
                    currentCoachAppPackage(),
                    GoalIntentKey.derive(task.recipeGoal),
                    Math.max(0L, System.currentTimeMillis() - task.startedAt),
                    task.lastTaskState,
                    task.lastCompletionEvidence,
                    AgentTaskEndReason.COMPLETED.equals(reason));
            helperCoachBridge.clearActiveTask(task.taskId);
        }
        CrewDebugTrace.record("TASK_FINISHED", task.intentGeneration,
                "", "NONE", "NONE",
                AgentTaskEndReason.COMPLETED.equals(reason)
                        ? "COMPLETED" : "OTHER");
        if (AgentTaskEndReason.COMPLETED.equals(reason)) {
            liveHumanTurnBoundary.noteTaskCompleted(
                    task.intentGeneration,
                    System.currentTimeMillis());
        }
        liveTurnCoordinator.closeOperationalGeneration(
                task.intentGeneration);
        conversationGoalTouchedAt = System.currentTimeMillis();

        long memoryTaskFinishedAt = System.currentTimeMillis();
        RefinedMemoryUseTrace.Snapshot memoryTaskTrace =
                refinedMemoryUseTrace.snapshot();
        boolean memoryTraceMatched =
                task.taskId.equals(memoryTaskTrace.taskId);
        boolean memoryTraceMismatch =
                !memoryTraceMatched
                        && !memoryTaskTrace.taskId.isEmpty()
                        && !memoryTaskTrace.usedMemoryIds.isEmpty();
        java.util.List<String> memoryIdsUsedByTask =
                memoryTraceMatched
                        ? memoryTaskTrace.usedMemoryIds
                        : java.util.Collections.<String>emptyList();
        if (memoryTraceMismatch) {
            refinedMemoryStore.recordTraceMismatch(
                    task.taskId,
                    memoryTaskTrace.taskId,
                    learningGoalIntent);
        }
        String actualMemoryPattern =
                RefinedMemoryPolicy.patternFor(
                        learningGoalIntent,
                        task.recipeGoal,
                        task.refinedMemoryStepsSnapshot());
        refinedMemoryStore.recordTaskResult(
                task.taskId,
                learningGoalIntent,
                memoryIdsUsedByTask,
                actualMemoryPattern,
                task.steps + task.observationActions,
                Math.max(
                        0L,
                        memoryTaskFinishedAt
                                - task.effectiveStartedAt(
                                        memoryTaskFinishedAt)),
                AgentTaskEndReason.COMPLETED.equals(reason),
                strongTerminalLearningEvidence,
                !memoryTraceMismatch);

        if (AgentTaskEndReason.COMPLETED.equals(reason)
                && task != null
                && task.blockedReason == null) {
            JSONObject progress = workingContext.toProgressJson();
            RefinedMemoryStore.Entry learned =
                    refinedMemoryRefinery.observeCompletedTask(
                            task.recipeGoal,
                            learningGoalIntent,
                            task.primaryExecutionPackage(),
                            task.recipeStartPackage,
                            task.refinedMemoryStepsSnapshot(),
                            task.lastTaskState,
                            task.lastCompletionEvidence,
                            task.refinedMemoryTerminalVerified,
                            task.refinedMemoryMediaPlaybackActive,
                            task.taskId);
            if (learned != null) {
                refinedMemoryUseTrace.recordLearned(
                        task.taskId,
                        task.intentGeneration,
                        learned.id,
                        System.currentTimeMillis());
                Log.i(TAG, "RefinedMemory learned scope="
                        + learned.scope
                        + " state=" + learned.state
                        + " success=" + learned.successCount);
            }
        }

        if (shouldLearnRecipe) {
            JSONObject saved = taskRecipeStore.rememberSuccessful(
                    task.recipeGoal,
                    task.recipeStartPackage,
                    task.recipeStepsJson());
            if (saved.optBoolean("success", false)) {
                Log.i(TAG, "TaskRecipe learned steps="
                        + saved.optInt("stepCount", 0)
                        + " total=" + saved.optInt("recipeCount", 0));
            }
        }

        PerformanceMetrics.markAgentTaskFinished(
                task.taskId, task.intentGeneration, "FINISHED");
        PerformanceMetrics.recordAgentTask(
                Math.max(0L, System.currentTimeMillis() - task.startedAt));
        reportStage(task.status);
    }

    private JSONObject teachUiElement(JSONObject args) throws Exception {
        String role = args.optString("role", "COMPOSER_SEND").trim().toUpperCase(Locale.ROOT);
        JSONObject reply = phoneRuntimeExecutor.post("/teach_ui", new JSONObject().put("role", role));
        reply.put("role", role);
        reply.put("instruction", "已啟動畫面教導遮罩。請以語音引導使用者直接在螢幕上點擊該「" + role + "」按鈕以完成學習。");
        return reply;
    }


    private JSONObject startScreenMonitor(JSONObject args) throws Exception {
        int interval = (int) args.optDouble("interval_seconds", 60);
        int duration = (int) args.optDouble("duration_minutes", 10);
        String cond = args.optString("target_condition", "");
        String lbl = args.optString("label", "畫面巡檢");
        ScheduledTaskManager mgr =
                ScheduledTaskManager.getInstance(appContext);
        ScheduledTaskManager.ScheduledTask task =
                mgr.startScreenMonitor(
                        lbl, interval, duration, cond, true);
        return new JSONObject()
                .put("success", true)
                .put("task", task.toJson())
                .put("message", "已啟動畫面監控：" + lbl);
    }

    private JSONObject startConversationLoop(JSONObject args)
            throws Exception {
        JSONObject safe = args == null ? new JSONObject() : args;
        int maxReplies = safe.optInt("max_replies", 10);
        int timeoutMinutes = safe.optInt("timeout_minutes", 15);

        JSONObject chat = verifyCurrentChatOnScreen();
        if (!chat.optBoolean("success", false)) {
            return chat.put(
                    "instruction",
                    "請先停留在要聊天的聊天室畫面，再啟動自動聊天。Runtime 不會搜尋或切換對象。");
        }

        AgentTaskRecord ownerTask =
                agentTaskCoordinator.active();
        if (ownerTask == null
                || ownerTask.finished
                || ownerTask.cancelled) {
            return runtimeBlocked(
                    "DELEGATED_TASK_MISSING",
                    "目前沒有可綁定的 Agent task；不要送訊息，重新從使用者目前目標建立任務。");
        }

        ConversationLoopRecipe.StartResult started =
                conversationLoopRecipe.start(
                        "",
                        userIntentGeneration,
                        maxReplies,
                        timeoutMinutes);
        if (!started.success) {
            return runtimeBlocked(
                    started.code,
                    "無法建立目前聊天室的持續對話模式。");
        }
        delegatedSendLease.start(
                ownerTask.taskId,
                ownerTask.intentGeneration,
                maxReplies,
                timeoutMinutes);

        workingContext.setPendingTask("CONVERSATION_LOOP");
        setConversationWaitingVisual(false);
        workingContext.recordAction(
                "conversation_loop",
                "model_started_current_chat");
        reportStage("✓ 已啟動目前聊天室自動聊天");
        try {
            FloatingBubbleManager.getInstance(appContext)
                    .showRuntimeUiState(
                            RuntimeUiState.success(
                                    "自動聊天已啟動",
                                    "目前聊天室 · "
                                            + timeoutMinutes
                                            + " 分鐘 / 最多 "
                                            + maxReplies
                                            + " 則"));
        } catch (Exception ignored) {}
        return conversationLoopStatusJson()
                .put("success", true)
                .put("taskState", "IN_PROGRESS")
                .put("nextRequirement", "CONTINUE_GOAL")
                .put("conversationLoop", "READY_TO_SEND")
                .put("instruction",
                        "持續對話已綁定目前聊天視窗。不要搜尋聯絡人或切換聊天室；ACTIVE lease 已授權在目前聊天室後續回覆。");
    }

    private JSONObject continueConversationLoop(JSONObject args)
            throws Exception {
        AgentTaskRecord ownerTask = agentTaskCoordinator.active();
        String ownerTaskId = ownerTask == null ? "" : ownerTask.taskId;
        if (!conversationLoopRecipe.isActive()
                || !delegatedSendLease.canSend(ownerTaskId)) {
            return runtimeBlocked(
                    "DELEGATED_SESSION_REQUIRED",
                    "目前沒有有效的 delegated chat lease。若使用者的當前目標仍是持續代聊，呼叫 start_conversation_loop 建立 task-scoped lease；不要要求使用者重複授權。");
        }

        JSONObject semantic =
                phoneRuntimeExecutor.get("/semantic_screen");
        String fingerprint = semantic == null
                ? "" : semantic.optString("fingerprint", "");
        if (!conversationLoopRecipe.rearmWait(fingerprint)) {
            return runtimeBlocked(
                    "CONVERSATION_LOOP_CANNOT_WAIT",
                    "對話租約已停止或到期。");
        }

        setConversationWaitingVisual(true);
        armConversationLoopWaitAsync();
        return conversationLoopStatusJson()
                .put("success", true)
                .put("taskState", "WAITING_BACKGROUND")
                .put("conversationLoop", "WAITING_FOR_MESSAGE")
                .put("instruction",
                        "Runtime 已重新掛上 Accessibility event wait。不要 poll/inspect，等 Runtime 喚醒。");
    }

    private JSONObject stopConversationLoop(JSONObject args)
            throws Exception {
        boolean wasActive =
                conversationLoopRecipe.isActive()
                        || delegatedSendLease.isActive();
        stopConversationDelegation("MODEL_OR_USER_STOP");
        return conversationLoopStatusJson()
                .put("success", true)
                .put("taskState", "DONE")
                .put("conversationLoop", "STOPPED")
                .put("message",
                        wasActive
                                ? "已停止持續對話模式"
                                : "目前沒有進行中的持續對話模式");
    }

    private JSONObject conversationLoopStatusJson() {
        JSONObject out = new JSONObject();
        try {
            out.put(
                            "state",
                            conversationLoopRecipe.state().name())
                    .put(
                            "scope",
                            "CURRENT_CHAT")
                    .put(
                            "sentReplies",
                            conversationLoopRecipe.sentReplies())
                    .put(
                            "maxReplies",
                            conversationLoopRecipe.maxReplies())
                    .put(
                            "expiresAtMs",
                            conversationLoopRecipe.expiresAtMs())
                    .put(
                            "sendLeaseActive",
                            delegatedSendLease.isActive())
                    .put(
                            "sendLeaseSent",
                            delegatedSendLease.sentSends())
                    .put(
                            "sendLeaseMax",
                            delegatedSendLease.maxSends());
        } catch (Exception ignored) {}
        return out;
    }

    private void armConversationLoopWaitAsync() {
        final long epoch = conversationLoopRecipe.epoch();
        new Thread(new Runnable() {
            @Override public void run() {
                long revision = 0L;
                try {
                    JSONObject initial =
                            phoneRuntimeExecutor.post(
                                    "/wait_ui_change",
                                    new JSONObject()
                                            .put("after_revision", -1L)
                                            .put("timeout_ms", 0L),
                                    2500);
                    revision = initial.optLong("revision", 0L);
                } catch (Exception ignored) {}

                while (running
                        && conversationLoopRecipe.isActive()
                        && conversationLoopRecipe.isWaiting()
                        && conversationLoopRecipe.epoch() == epoch) {
                    JSONObject event = null;
                    try {
                        event = phoneRuntimeExecutor.post(
                                "/wait_ui_change",
                                new JSONObject()
                                        .put("after_revision", revision)
                                        .put("timeout_ms", 5000L),
                                7000);
                    } catch (Exception ignored) {}

                    if (conversationLoopRecipe.epoch() != epoch
                            || !conversationLoopRecipe.isWaiting()) {
                        return;
                    }
                    if (event == null) continue;
                    revision = event.optLong("revision", revision);
                    if (!event.optBoolean("changed", false)) continue;

                    if (event.optBoolean("humanTextEdit", false)) {
                        releaseConversationLoopForHumanTakeover(
                                "USER_MANUAL_TEXT_EDIT",
                                true);
                        return;
                    }

                    try { Thread.sleep(350L); }
                    catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }

                    JSONObject semantic = null;
                    try {
                        semantic =
                                phoneRuntimeExecutor.get(
                                        "/semantic_screen");
                    } catch (Exception ignored) {}
                    if (semantic == null
                            || !semantic.optBoolean("success", false)) {
                        continue;
                    }

                    String fingerprint =
                            semantic.optString("fingerprint", "");
                    if (!conversationLoopRecipe
                            .markMessagePending(fingerprint)) {
                        continue;
                    }

                    setConversationWaitingVisual(false);
                    dispatchConversationLoopWakeWhenAgentAvailable();
                    return;
                }

                if (!conversationLoopRecipe.isActive()) {
                    setConversationWaitingVisual(false);
                }
            }
        }, "crew-conversation-loop-wait").start();
    }

    private void dispatchConversationLoopWakeWhenAgentAvailable() {
        while (running
                && conversationLoopRecipe.isActive()
                && conversationLoopRecipe.state()
                        == ConversationLoopRecipe.State.MESSAGE_PENDING) {
            AgentTaskRecord active =
                    agentTaskCoordinator.activeRunning();
            ConversationLoopWakePolicy.Decision wakeDecision =
                    ConversationLoopWakePolicy.decide(
                            active != null,
                            isConversationLoopOwnedTask(active));

            // Do not hijack an unrelated foreground task. The incoming-message
            // event is already retained as MESSAGE_PENDING, so simply wait for
            // that task to finish instead of dropping the event.
            if (wakeDecision
                    == ConversationLoopWakePolicy.Decision
                            .DEFER_FOR_FOREGROUND_TASK) {
                try {
                    Thread.sleep(250L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }

            AgentTaskRecord task = active;
            if (wakeDecision
                    == ConversationLoopWakePolicy.Decision
                            .CREATE_BACKGROUND_TASK) {
                if (isFinishedIntentGeneration(userIntentGeneration)) {
                    advanceRuntimeGenerationForConversationWake();
                }

                synchronized (agentTaskCoordinator.monitor()) {
                    task = agentTaskCoordinator.activeRunning();
                    if (task == null) {
                        touchConversationGoal("Conversation Loop wake");
                        conversationGoalTaskIndex++;

                        JSONObject context = workingContext.toJson();
                        AgentTaskCoordinator.StartResult started =
                                agentTaskCoordinator.ensureActive(
                                        userIntentGeneration,
                                        conversationGoalId,
                                        conversationGoalTaskIndex,
                                        "CONVERSATION_LOOP_WAKE",
                                        context.optString("currentApp", ""));
                        task = started.task;
                        if (task != null && started.created) {
                            if (helperCoachBridge != null) {
                                helperCoachBridge.recordTaskReceived(
                                        task.taskId,
                                        currentCoachAppPackage(),
                                        GoalIntentKey.derive(task.recipeGoal));
                            }
                            task.recipeEligible = false;
                            task.recipeIneligibleReason =
                                    "BACKGROUND_CONVERSATION_WAKE";
                            reportStage(
                                    "對話模式：建立背景喚醒任務");
                        }
                    }
                }
            }

            if (task == null || task.finished || task.cancelled) {
                try {
                    Thread.sleep(100L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return;
                }
                continue;
            }

            AgentTaskRecord resumed =
                    agentTaskCoordinator.resumeExternalWait(
                            "對話模式：外部回覆已到，恢復同一 Agent 任務");
            if (resumed != null) {
                task = resumed;
            } else {
                synchronized (agentTaskCoordinator.monitor()) {
                    if (task.finished || task.cancelled) continue;
                    task.awaitingModel = true;
                    task.watchdogPrompted = false;
                    task.userVisibleReplyProducedSinceLastAction = false;
                    task.finalSpeechRetryCount = 0;
                    task.status =
                            "對話模式：偵測到聊天室變化，等待檢查新訊息";
                }
            }

            reportStage(task.status);
            boolean sent = sendConversationWakeDirective(
                    "【CONVERSATION LOOP WAKE】Runtime 偵測到目前聊天視窗有新的 Accessibility 變化。"
                            + "ACTIVE Conversation Loop lease 已授權在目前聊天室持續回覆；不要說無法發送，不要要求新的 user turn，也不要逐則詢問確認。"
                            + "現在只呼叫一次 inspect_ui；它已同時提供 fresh screenshot 與 semantic fallback。"
                            + "若確實有新的對方訊息，自行理解上下文、自然組一則簡短回覆並直接用 send_text 送出；"
                            + "send_text 會完成輸入與送出，不要先 TYPE、不要另外點送出按鈕。"
                            + "若只是自己的訊息、typing indicator 或其他 UI noise，呼叫 continue_conversation_loop 重新等待。"
                            + "若 Runtime 擋下一個工具，依回傳提示改用 send_text 或 continue_conversation_loop，不要把 guard code 告訴使用者。"
                            + "不要搜尋聯絡人、不要切換聊天室、不要輪詢。");
            if (sent) {
                agentResponseCoordinator.scheduleWatchdog(task);
                return;
            }

            // Keep the loop alive if Live temporarily cannot accept the wake.
            String fingerprint =
                    conversationLoopRecipe.baselineFingerprint();
            if (conversationLoopRecipe.rearmWait(fingerprint)) {
                setConversationWaitingVisual(true);
                agentTaskCoordinator.suspendForExternalWait(
                        task,
                        "WAKE_DIRECTIVE_FAILED",
                        "對話模式：喚醒失敗，重新等待外部回覆");
                reportStage("對話模式：喚醒失敗，已重新等待");
                armConversationLoopWaitAsync();
            }
            return;
        }
    }

    private boolean isConversationLoopOwnedTask(AgentTaskRecord task) {
        if (task == null || task.finished || task.cancelled) return false;
        if (task.status != null
                && task.status.contains("對話模式")) {
            return true;
        }
        return "WAITING_BACKGROUND".equals(task.lastTaskState)
                && ("send_text".equals(task.lastToolName)
                        || "continue_conversation_loop".equals(
                                task.lastToolName));
    }

    private void advanceRuntimeGenerationForConversationWake() {
        JSONArray cancelledToolCalls;
        synchronized (agentLock) {
            userIntentGeneration++;
            contextPayloadAudit.beginTurn(userIntentGeneration);
            cancelledToolCalls = toolCallDispatcher.resetForNewIntent();
        }
        sendCancelledToolCalls(cancelledToolCalls);
        shadowAgentRuntime.onUserIntent(
                userIntentGeneration,
                conversationGoalId,
                "",
                false);
        agentRuntimeV2.onUserIntent(
                userIntentGeneration,
                conversationGoalId,
                "",
                false);
        Log.d(
                TAG,
                "Conversation Loop background wake generation="
                        + userIntentGeneration);
    }

    private JSONObject waitThenAction(JSONObject args) throws Exception {
        if (!userActionScope.canStartFutureWait()) {
            JSONObject fallback = runtimeBlocked(
                    "FUTURE_WAIT_NOT_REQUESTED",
                    "wait_then_action 只能在使用者明確要求等待未來條件、通知或後續動作時建立。"
                            + "目前是一般即時任務；Runtime 已決定下一步為一次 fresh inspect_ui。"
                            + "不要建立背景等待、不要詢問使用者，直接觀察目前 UI 後繼續 goal。");
            return fallback
                    .put("taskState", "IN_PROGRESS")
                    .put("nextRequirement", "INSPECT_UI")
                    .put("completionEvidence",
                            "WAIT_NOT_REQUESTED_INSPECT_CURRENT_UI")
                    .put("deterministicFallback", "INSPECT_UI");
        }

        String condition = args.optString("condition", "");
        String conditionText = args.optString("condition_text", "");
        String action = args.optString("action", "");
        String target = args.optString("target", "");
        String text = args.optString("text", "");
        String label = args.optString("label", "");
        int interval = args.optInt("interval_seconds", 5);
        int timeout = args.optInt("timeout_minutes", 10);

        PendingActionPolicy.Validation validation =
                PendingActionPolicy.validate(
                        condition,
                        conditionText,
                        action,
                        target,
                        text);
        if (!validation.allowed) {
            return new JSONObject()
                    .put("success", false)
                    .put("blockedByRuntime", true)
                    .put("error", validation.code)
                    .put("instruction", validation.message);
        }

        // One explicit user request creates at most one background watcher.
        userActionScope.consumeFutureWaitAuthorization();

        ScheduledTaskManager manager =
                ScheduledTaskManager.getInstance(appContext);
        final ScheduledTaskManager.ScheduledTask task;
        try {
            task = manager.startPendingAction(
                    label,
                    validation.conditionType,
                    conditionText,
                    validation.action,
                    target,
                    text,
                    interval,
                    timeout,
                    PendingActionPolicy.ACTION_NOTIFY.equals(
                            validation.action)
                            ? null
                            : new ScheduledTaskManager.PendingActionExecutor() {
                                @Override public JSONObject execute(
                                        String scheduledAction,
                                        String scheduledTarget,
                                        String scheduledText)
                                        throws Exception {
                                    return executePendingActionDeterministically(
                                            scheduledAction,
                                            scheduledTarget,
                                            scheduledText);
                                }
                            });
        } catch (Exception error) {
            return new JSONObject()
                    .put("success", false)
                    .put("error", "PENDING_WAIT_SETUP_FAILED")
                    .put(
                            "instruction",
                            error.getMessage() == null
                                    ? "無法建立等待任務"
                                    : error.getMessage());
        }

        return new JSONObject()
                .put("success", true)
                .put("task", task.toJson())
                .put("taskState", "WAITING_BACKGROUND")
                .put(
                        "message",
                        PendingActionPolicy.CONDITION_APP_OPENED.equals(
                                validation.conditionType)
                                ? "已建立 App 開啟監控；Runtime 會用 Accessibility 事件即時偵測，5 秒輪詢只作為 fallback。"
                                : "已建立等待後續操作；Runtime 會用 Accessibility 事件優先監控，不需要 Gemini 持續等待。")
                .put(
                        "instruction",
                        "等待任務已交給 Runtime。不要輪詢畫面、不要重複建立相同任務；直接告知使用者已開始等待。");
    }

    private JSONObject executePendingActionDeterministically(
            String action,
            String target,
            String text) throws Exception {
        JSONObject result;

        if (PendingActionPolicy.ACTION_TAP.equals(action)) {
            if (UserActionScope.looksLikeSendTarget(target)
                    || PendingActionPolicy.looksLikeHighRiskCommit(target)) {
                return new JSONObject()
                        .put("success", false)
                        .put("blockedByRuntime", true)
                        .put("error", "HIGH_RISK_PENDING_ACTION_BLOCKED");
            }
            result = phoneRuntimeExecutor.tap(
                    new JSONObject().put("label", target));
            return observationVerificationController
                    .autoObserveAfterMutation(
                            result,
                            "pending_tap");
        }

        if (PendingActionPolicy.ACTION_TYPE.equals(action)) {
            result = phoneRuntimeExecutor.typeText(text);
            return observationVerificationController
                    .autoObserveAfterMutation(
                            result,
                            "pending_type");
        }

        if (PendingActionPolicy.ACTION_COMMIT_SEARCH.equals(action)) {
            result = phoneRuntimeExecutor.commitSearch();
            return observationVerificationController
                    .autoObserveAfterMutation(
                            result,
                            "pending_commit_search");
        }

        if (PendingActionPolicy.ACTION_BACK.equals(action)
                || PendingActionPolicy.ACTION_HOME.equals(action)) {
            result = phoneRuntimeExecutor.pressKey(action);
            return observationVerificationController
                    .autoObserveAfterMutation(
                            result,
                            "pending_" + action.toLowerCase(Locale.ROOT));
        }

        return new JSONObject()
                .put("success", false)
                .put("error", "UNSUPPORTED_PENDING_ACTION");
    }



    private JSONObject swipe(JSONObject args) throws Exception {
        String latestUserTurn =
                workingContext.toJson()
                        .optString("latestUserTurn", "");
        JSONObject effectiveArgs =
                args == null
                        ? new JSONObject()
                        : new JSONObject(args.toString());

        String explicitSemanticDirection =
                ScrollDirectionPolicy
                        .explicitSemanticFromUserText(
                                latestUserTurn);
        if (!explicitSemanticDirection.isEmpty()) {
            effectiveArgs.put(
                    "semantic_direction",
                    explicitSemanticDirection);
            effectiveArgs.put(
                    "direction",
                    ScrollDirectionPolicy.toPhysical(
                            explicitSemanticDirection));
            effectiveArgs.put(
                    "direction_source",
                    "USER_EXPLICIT");
        }

        JSONObject reply =
                phoneRuntimeExecutor.swipe(effectiveArgs);
        if (!explicitSemanticDirection.isEmpty()) {
            reply.put(
                    "semanticDirection",
                    explicitSemanticDirection)
                    .put(
                            "directionSource",
                            "USER_EXPLICIT");
        }
        if (!reply.has("direction")) return reply;

        JSONObject visual = new JSONObject();
        try {
            visual = runtimeToolExecutor.execute(
                    "take_screenshot", new JSONObject());
        } catch (Exception error) {
            visual.put("success", false).put("error", error.getMessage());
        }

        // Screenshot capture intentionally removes Crew overlays so Vision sees
        // a clean frame. Replay the swipe trace only after capture completes,
        // giving the human a clear ~1 second confirmation without contaminating
        // model perception or delaying the actual gesture.
        if (reply.optBoolean("success", false)) {
            if (reply.has("x1")
                    && reply.has("y1")
                    && reply.has("x2")
                    && reply.has("y2")) {
                ActionVisualOverlay.showSwipeFeedback(
                        appContext,
                        (float) reply.optDouble("x1"),
                        (float) reply.optDouble("y1"),
                        (float) reply.optDouble("x2"),
                        (float) reply.optDouble("y2"),
                        320L);
            } else {
                ActionVisualOverlay.showSwipeFeedback(
                        appContext,
                        reply.optString("direction", "up"),
                        reply.optString("distance", "normal"));
            }
        }

        boolean changed = reply.optBoolean("screenChanged", false);
        reply.put("screenFrameSent", visual.optBoolean("success"));
        reply.put(
                "verification",
                changed
                        ? "UI 節點位置或內容已變更；最新螢幕影格已送達，請分析新畫面"
                        : (visual.optBoolean("success")
                                ? "文字節點未變，但最新螢幕影格已送達；請依畫面判斷是否已滑動"
                                : "UI 節點與最新螢幕影格皆無法確認變化，請改用另一方向或尋找按鈕"));
        workingContext.recordAction(
                "swipe:" + reply.optString("direction", "up"),
                reply.optBoolean("success", false)
                        ? "submitted" : "failed");

        JSONObject observed =
                observationVerificationController.autoObserveAfterMutation(
                        reply,
                        "swipe_screen");

        String semanticDirection =
                effectiveArgs.optString(
                        "semantic_direction",
                        "").trim();
        if (semanticDirection.isEmpty()) {
            semanticDirection =
                    ScrollDirectionPolicy.fromPhysical(
                            effectiveArgs.optString(
                                    "direction",
                                    ""));
        }
        boolean gestureEffectVerified =
                observed.optBoolean(
                        "effectVerified",
                        false);
        if (DirectGestureCompletionPolicy.shouldFinish(
                latestUserTurn,
                semanticDirection,
                gestureEffectVerified)) {
            observed.put("taskState", "DONE")
                    .put("completionEvidence", "DIRECT_GESTURE_EFFECT_VERIFIED")
                    .put("nextRequirement", "NONE")
                    .put(
                            "instruction",
                            "使用者要求的是單一步驟滑動，而且 Runtime 已確認畫面效果。不要重複 swipe，直接結束本次任務。");
        }
        return observed;
    }



    private JSONObject tap(JSONObject args) throws Exception {
        String label = args.optString(
                "label",
                args.optString("text", args.optString("name", ""))).trim();
        String id = args.optString("id", "").trim();
        String tapMeta = label + " " + id;

        if (UserActionScope.looksLikeSendTarget(tapMeta)) {
            JSONObject routedSend = sendTextToPhone(new JSONObject());
            routedSend.put("remappedFrom", "TAP_SEND_CONTROL");
            if (routedSend.optBoolean("success", false)) {
                routedSend.put(
                        "instruction",
                        "TAP Send 已由 Runtime 轉成單次 SEND_CURRENT 並完成；不要再呼叫 Send/TAP。");
            }
            return routedSend;
        }

        String currentPackage =
                observationVerificationController
                        .latestObservation().packageName;
        boolean lowRiskTap =
                !ActionSafetyPolicy.blocks(tapMeta)
                        && !UserActionScope.looksLikeSendTarget(tapMeta);

        if (!pendingChoiceExecuting
                && userActionScope.shouldBlockTapForSearch(
                        tapMeta,
                        label.isEmpty() && id.isEmpty(),
                        lowRiskTap)) {
            return runtimeBlocked(
                    "SEARCH_SCOPE_RESULT_OPEN_NOT_AUTHORIZED",
                    "這個搜尋後操作碰到高風險或提交邊界；一般低風險 TAP 不受 search-only scope 限制。");
        }

        boolean mediaPlayCandidate =
                MediaPlaybackCompletionPolicy
                        .isDefaultTrustedPackage(currentPackage)
                        && MediaPlaybackCompletionPolicy
                                .isPlayControl(tapMeta);
        boolean musicActiveBefore =
                mediaPlayCandidate && isMusicActive();

        JSONObject reply = phoneRuntimeExecutor.tap(args);
        String arbitrationEventId =
                phoneRuntimeExecutor.consumeCandidateArbitrationEventId();
        workingContext.recordAction(
                "tap_screen",
                reply.optBoolean("success", false)
                        ? "submitted" : "failed");

        JSONObject observed =
                observationVerificationController
                        .autoObserveAfterMutation(
                                reply, "tap_screen");
        if (!arbitrationEventId.isEmpty()) {
            try {
                observed.put(
                        "_candidateArbitrationEventId",
                        arbitrationEventId);
            } catch (Exception ignored) {}
        }
        return applyMediaPlaybackCompletion(
                observed,
                tapMeta,
                currentPackage,
                mediaPlayCandidate,
                musicActiveBefore);
    }

    /**
     * 0037: only a committed Google Maps search with explicit result-selection
     * intent may enter the human-choice path.
     */
    private JSONObject resolveCommittedSearchSelection(
            String query, JSONObject observed) throws Exception {
        if (!userActionScope.shouldSelectSearchResult()) return observed;

        JSONObject analysis = null;
        long[] delays = new long[]{0L, 300L, 550L, 850L};
        for (int i = 0; i < delays.length; i++) {
            if (delays[i] > 0L) {
                try { Thread.sleep(delays[i]); }
                catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
            try {
                analysis = phoneRuntimeExecutor.post("/search_result_candidates",
                        new JSONObject().put("query", query == null ? "" : query));
            } catch (Exception error) {
                analysis = new JSONObject()
                        .put("success", true)
                        .put("state", "WAITING_RESULTS")
                        .put("reason", "BRIDGE_ERROR");
            }
            String state = analysis.optString("state", "");
            if ("READY".equals(state) || "UNSUPPORTED".equals(state)
                    || "UNAVAILABLE".equals(state)) break;
        }

        if (analysis == null) return observed;

        String state = analysis.optString("state", "");
        if ("UNSUPPORTED".equals(state)) {
            return observed.put("searchSelectionRuntime", "UNSUPPORTED_FOR_PACKAGE");
        }

        if (!"READY".equals(state)) {
            return observed
                    .put("searchSelection", "WAITING_RESULTS")
                    .put("taskState", "IN_PROGRESS")
                    .put("completionEvidence", "SEARCH_COMMITTED_RESULTS_NOT_READY")
                    .put("nextRequirement", "INSPECT_UI")
                    .put("instruction",
                            "Runtime 尚未看到可信的 Maps 結果列。可以等待畫面更新；不要重複搜尋或盲點座標。");
        }

        JSONArray rawOptions = analysis.optJSONArray("options");
        int count = rawOptions == null ? 0 : rawOptions.length();
        if (count <= 0) {
            return observed
                    .put("searchSelection", "WAITING_RESULTS")
                    .put("taskState", "IN_PROGRESS");
        }

        ArrayList<SearchResultAutonomyPolicy.Candidate>
                autonomyCandidates =
                        new ArrayList<SearchResultAutonomyPolicy.Candidate>();
        for (int i = 0; i < rawOptions.length(); i++) {
            JSONObject option = rawOptions.optJSONObject(i);
            autonomyCandidates.add(
                    new SearchResultAutonomyPolicy.Candidate(
                            option == null
                                    ? ""
                                    : option.optString("label", ""),
                            option != null
                                    && option.optBoolean("exactMatch", false),
                            option != null
                                    && option.optBoolean("strongMatch", false)));
        }

        SearchResultAutonomyPolicy.Decision autonomy =
                SearchResultAutonomyPolicy.decide(
                        query,
                        userActionScope.searchContinuation(),
                        autonomyCandidates);
        if (autonomy.autoSelect
                && autonomy.index >= 0
                && autonomy.index < rawOptions.length()) {
            JSONObject candidate =
                    rawOptions.optJSONObject(autonomy.index);
            if (candidate != null) {
                return selectCommittedSearchCandidate(
                        query,
                        candidate,
                        autonomy.reason);
            }
        }

        if (count == 1) {
            JSONObject only = rawOptions.optJSONObject(0);
            return observed
                    .put("searchSelection", "RESULT_NOT_CONFIDENT_ENOUGH")
                    .put("taskState", "BLOCKED")
                    .put("candidate",
                            only == null ? "" : only.optString("label", ""))
                    .put("instruction",
                            "唯一結果與查詢缺乏足夠文字吻合；請簡短請使用者確認或說更完整名稱。");
        }

        ArrayList<PendingUiChoice.Option> options =
                new ArrayList<PendingUiChoice.Option>();
        for (int i = 0; i < rawOptions.length() && options.size() < 4; i++) {
            JSONObject option = rawOptions.optJSONObject(i);
            if (option == null) continue;
            String elementId = option.optString("elementId", "");
            String label = option.optString("label", "").trim();
            if (elementId.isEmpty() || label.isEmpty()) continue;
            options.add(new PendingUiChoice.Option(
                    elementId,
                    label,
                    "search_result",
                    option.optString("rowSignature", "")));
        }

        if (options.size() < 2) {
            return observed
                    .put("searchSelection", "RESULTS_NOT_AMBIGUOUS")
                    .put("taskState", "IN_PROGRESS");
        }

        String pkg = analysis.optString("package",
                GoogleMapsRuntimeAdapter.PACKAGE_NAME);
        String fingerprint = "";
        try {
            JSONObject screen = observationVerificationController.readSemanticScreenQuietly();
            if (screen != null) fingerprint = screen.optString("fingerprint", "");
        } catch (Exception ignored) {}

        final PendingUiChoice pending = new PendingUiChoice(
                userIntentGeneration,
                pkg,
                query,
                userActionScope.searchContinuation(),
                fingerprint,
                options);
        synchronized (pendingChoiceLock) {
            pendingUiChoice = pending;
            pendingChoiceExecuting = false;
        }
        workingContext.setPendingTask("WAITING_USER_CHOICE");

        // 0104: choice state is headless. Gemini speaks the compact choices;
        // the next user utterance is resolved deterministically by PendingUiChoice.

        JSONArray compact = new JSONArray();
        for (int i = 0; i < options.size(); i++) {
            compact.put((i + 1) + ". " + options.get(i).label);
        }

        return observed
                .put("success", true)
                .put("stepResult", "STEP_OK")
                .put("taskState", "WAITING_USER")
                .put("searchSelection", "USER_CHOICE_PENDING")
                .put("choices", compact)
                .put("choiceReason", autonomy.reason)
                .put("instruction",
                        "只有因搜尋結果與查詢缺乏足夠文字吻合才進入人工選擇。不要顯示額外 Crew 選項 UI；用語音簡短列出 choices 並詢問使用者。等待期間禁止任何手機 mutation。");
    }

    private JSONObject selectCommittedSearchCandidate(
            String query,
            JSONObject candidate,
            String autonomyReason) throws Exception {
        String elementId =
                candidate == null
                        ? ""
                        : candidate.optString("elementId", "");
        String label =
                candidate == null
                        ? ""
                        : candidate.optString("label", "");
        if (elementId.isEmpty()) {
            return new JSONObject()
                    .put("success", false)
                    .put("searchSelection", "SELECTION_FAILED")
                    .put("taskState", "BLOCKED")
                    .put("error", "SEARCH_RESULT_ELEMENT_MISSING");
        }

        JSONObject beforeSelection =
                observationVerificationController
                        .readSemanticScreenQuietly();
        String beforeFingerprint =
                beforeSelection == null
                        ? ""
                        : beforeSelection.optString(
                                "fingerprint", "");

        JSONObject selected = tapSemanticElement(
                new JSONObject().put(
                        "element_id", elementId));

        boolean dispatched =
                selected.optBoolean("success", false);
        if (dispatched) {
            userActionScope
                    .markSearchResultSelectionDispatched(label);
        }
        boolean opened =
                dispatched
                        && verifySearchResultOpened(
                                query,
                                elementId,
                                label,
                                beforeFingerprint,
                                selected);
        if (opened) {
            userActionScope.markSearchResultSelected(label);
        }

        selected.put(
                        "searchSelection",
                        opened
                                ? "RESULT_OPEN_VERIFIED"
                                : (dispatched
                                    ? "SELECTION_DISPATCHED"
                                    : "SELECTION_FAILED"))
                .put("selectedSearchResult", label)
                .put(
                        "selectionAuthority",
                        "LOW_RISK_AUTO")
                .put(
                        "selectionReason",
                        autonomyReason == null
                                ? ""
                                : autonomyReason)
                .put(
                        "continuation",
                        userActionScope.searchContinuation())
                .put(
                        "taskState",
                        dispatched
                                ? "IN_PROGRESS"
                                : "BLOCKED")
                .put(
                        "instruction",
                        opened
                                ? "Runtime 已自動選定可信的低風險搜尋結果並驗證結果頁開啟；直接繼續原目標，不要詢問使用者或重新搜尋。"
                                : (dispatched
                                    ? "可信搜尋結果點擊已送出，但尚未證明結果頁開啟。不要重新搜尋；依目前畫面確認後繼續。"
                                    : "可信搜尋結果無法安全點開；停止重試並回報卡點。"));
        return selected;
    }

    private boolean verifySearchResultOpened(
            String query,
            String elementId,
            String label,
            String beforeFingerprint,
            JSONObject tapResult) {
        if (tapResult == null || !tapResult.optBoolean("success", false)) return false;

        boolean changed = tapResult.optBoolean("screenChanged", false);
        String verification = tapResult.optString("verification", "");
        if ("PENDING".equals(verification) || !changed) {
            try {
                Thread.sleep(420L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }

        JSONObject latest = observationVerificationController.readSemanticScreenQuietly();
        if (latest == null || !latest.optBoolean("success", false)) return false;
        if (!GoogleMapsRuntimeAdapter.PACKAGE_NAME.equals(
                latest.optString("package", ""))) return false;

        String latestFingerprint = latest.optString("fingerprint", "");
        if (!beforeFingerprint.isEmpty() && !latestFingerprint.isEmpty()
                && !beforeFingerprint.equals(latestFingerprint)) {
            changed = true;
        }
        if (!changed) return false;

        if (containsElement(latest.optJSONArray("elements"), elementId)) return false;

        try {
            JSONObject analysis = phoneRuntimeExecutor.post(
                    "/search_result_candidates",
                    new JSONObject().put("query", query == null ? "" : query));
            if ("READY".equals(analysis.optString("state", ""))) {
                JSONArray options = analysis.optJSONArray("options");
                String wanted = normalizeSearchLabel(label);
                if (options != null && !wanted.isEmpty()) {
                    for (int i = 0; i < options.length(); i++) {
                        JSONObject option = options.optJSONObject(i);
                        if (option == null) continue;
                        String candidate = normalizeSearchLabel(
                                option.optString("label", ""));
                        if (wanted.equals(candidate)) return false;
                    }
                }
            }
        } catch (Exception ignored) {}

        observationVerificationController.setLatestFingerprint(
                latestFingerprint);
        workingContext.observe(
                latest.optString("package", ""),
                latestFingerprint,
                latest.optString("stableScreenKey", ""));
        return true;
    }

    private String normalizeSearchLabel(String value) {
        return TextMatch.caseFold(value == null ? "" : value)
                .replaceAll("[\\s，,。！？!「」『』\\\"'：:；;（）()\\-_/]+", "")
                .trim();
    }

    private boolean hasPendingUiChoice() {
        synchronized (pendingChoiceLock) {
            if (pendingUiChoice == null) return false;
            if (pendingUiChoice.expired()) {
                pendingUiChoice = null;
                workingContext.setPendingTask("");
                return false;
            }
            return true;
        }
    }

    private void clearPendingUiChoiceSilently() {
        synchronized (pendingChoiceLock) {
            pendingUiChoice = null;
        }
        workingContext.setPendingTask("");
    }

    /**
     * Runtime-owned element reference command.
     *
     * The explicit phrase and the numbered answer never need a Gemini tool
     * round-trip. This prevents Live turn supersede/stale-tool races from
     * making the overlay appear unresponsive.
     */
    private boolean tryHandleRuntimeElementReferenceTurn(
            String utterance) {
        String input = utterance == null
                ? ""
                : utterance.trim();
        if (input.isEmpty()) return false;

        if (ElementReferenceRuntime.isActive()) {
            if (ElementReferenceWaitPolicy
                    .isCancelUtterance(input)) {
                ElementReferenceRuntime.cancel();
                workingContext.setPendingTask("");
                resumeAgentAfterUserChoice(
                        "使用者取消元素選擇");
                reportStage("已取消元素選擇");
                return true;
            }

            if (ElementReferenceChoice.looksLikeChoice(input)) {
                ElementReferenceRuntime.Decision choice =
                        ElementReferenceRuntime.resolveChoice(input);
                if (choice.selected) {
                    executeRuntimeElementReferenceChoice(
                            choice.elementId);
                } else {
                    reportStage(
                            "元素編號無效，請說畫面上的有效編號");
                }
                return true;
            }

            reportStage(
                    "正在等待元素編號；請說編號或取消");
            return true;
        }

        if (!ElementReferenceCommand.isUserOpenRequest(input)) {
            return false;
        }

        JSONObject opened =
                ElementReferenceRuntime.startExplicit();
        if ("ELEMENT_REFERENCE_WAITING".equals(
                opened.optString("error", ""))) {
            workingContext.setPendingTask(
                    "WAITING_ELEMENT_REFERENCE");
            AgentTaskRecord task =
                    agentTaskCoordinator.activeRunning();
            if (task != null) {
                synchronized (agentTaskCoordinator.monitor()) {
                    if (agentTaskCoordinator.isActive(task)
                            && !task.finished
                            && !task.cancelled) {
                        task.lastTaskState = "WAITING_USER";
                        task.awaitingModel = false;
                        task.status =
                                "等待使用者選擇畫面元素";
                    }
                }
            }
            reportStage(
                    "已顯示可點元素，請直接說編號");
        } else {
            reportStage(
                    "顯示元素失敗："
                            + opened.optString(
                                    "instruction",
                                    opened.optString(
                                            "error",
                                            "ELEMENT_REFERENCE_UNAVAILABLE")));
        }
        return true;
    }

    private void executeRuntimeElementReferenceChoice(
            final String elementId) {
        if (elementId == null
                || elementId.trim().isEmpty()) {
            return;
        }

        workingContext.setPendingTask(
                "SELECTING_ELEMENT_REFERENCE");
        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    JSONObject current =
                            observationVerificationController
                                    .readSemanticScreenQuietly();
                    if (current != null
                            && current.optBoolean(
                                    "success", false)) {
                        observationVerificationController
                                .recordSemanticObservation(
                                        current);
                    }

                    JSONObject result =
                            tapSemanticElement(
                                    new JSONObject()
                                            .put(
                                                    "element_id",
                                                    elementId));

                    String taskState =
                            result.optString(
                                    "taskState",
                                    "IN_PROGRESS");
                    String evidence =
                            result.optString(
                                    "completionEvidence",
                                    "");
                    workingContext.setPendingTask("");

                    boolean submitted =
                            result.optBoolean("success", false);
                    String clickError =
                            result.optString("error", "");
                    ElementReferenceRuntime.noteTapOutcome(
                            submitted, clickError);
                    if (!submitted
                            && ("ELEMENT_STALE_OR_NOT_FOUND".equals(clickError)
                                || "ELEMENT_NOT_CLICKABLE".equals(clickError))) {
                        // Screen may have re-rendered since we numbered it.
                        // Do not retry a stale id or guess coordinates.
                        JSONObject refreshed =
                                ElementReferenceRuntime.startExplicit();
                        if ("ELEMENT_REFERENCE_WAITING".equals(
                                refreshed.optString("error", ""))) {
                            workingContext.setPendingTask(
                                    "WAITING_ELEMENT_REFERENCE");
                            reportStage(
                                    "畫面元素已變動，已重新編號，請再選一次");
                            return;
                        }
                    }

                    if (agentTaskCoordinator
                            .activeRunning() != null) {
                        resumeAgentAfterUserChoice(
                                submitted
                                        ? "元素編號點擊已送出，仍需驗證"
                                        : "元素編號點擊未成功");
                        sendInternalAgentDirective(
                                submitted
                                        ? "【Runtime 元素編號點擊已送出】"
                                            + "taskState=" + taskState
                                            + "；evidence=" + evidence
                                            + "。這不代表播放成功；只可依新的畫面／播放狀態繼續原始目標，"
                                            + "不要重複盲點同一元素。"
                                        : "【Runtime 元素編號點擊失敗】error="
                                            + clickError
                                            + "。未點擊成功。不要宣告播放完成，"
                                            + "也不要盲目重試；請求新的 UI 證據或說明卡點。");
                    } else {
                        reportStage(
                                submitted
                                        ? "元素點擊已送出，待確認畫面效果"
                                        : "元素點擊失敗：" + clickError);
                    }
                } catch (Exception error) {
                    workingContext.setPendingTask("");
                    resumeAgentAfterUserChoice(
                            "元素編號點擊失敗");
                    sendInternalAgentDirective(
                            "【Runtime 元素編號點擊失敗】"
                                    + "不要重複點擊；依目前畫面回報卡點。");
                }
            }
        }, "CrewElementReferenceChoice").start();
    }

    private boolean consumePendingUiChoiceInput(String utterance) {
        PendingUiChoice pending;
        synchronized (pendingChoiceLock) {
            pending = pendingUiChoice;
        }
        if (pending == null) return false;
        if (pending.expired()) {
            clearPendingUiChoiceSilently();
            return false;
        }
        if (pending.isCancel(utterance)) {
            cancelPendingUiChoice("使用者取消");
            return true;
        }
        PendingUiChoice.Option option = pending.resolveVoice(utterance);
        return option != null && selectPendingUiChoice(option.elementId);
    }

    boolean selectPendingUiChoice(final String elementId) {
        final PendingUiChoice pending;
        final PendingUiChoice.Option chosen;
        synchronized (pendingChoiceLock) {
            pending = pendingUiChoice;
            if (pending == null || pending.expired()) {
                pendingUiChoice = null;
                return false;
            }
            PendingUiChoice.Option found = null;
            for (PendingUiChoice.Option option : pending.options) {
                if (option.elementId.equals(elementId)) {
                    found = option;
                    break;
                }
            }
            if (found == null) return false;
            chosen = found;
            pendingUiChoice = null;
            pendingChoiceExecuting = true;
        }

        workingContext.setPendingTask("SELECTING_SEARCH_RESULT");

        new Thread(new Runnable() {
            @Override public void run() {
                try {
                    if (pending.taskGeneration >= 0L
                            && !isCurrentUserIntent(pending.taskGeneration)) {
                        sendInternalAgentDirective(
                                "【Runtime 選擇已失效】使用者已有新指令，沒有點擊舊搜尋結果。");
                        return;
                    }

                    JSONObject screen = observationVerificationController.readSemanticScreenQuietly();
                    String currentPackage =
                            screen == null ? "" : screen.optString("package", "");
                    if (!pending.packageName.isEmpty()
                            && !pending.packageName.equals(currentPackage)) {
                        sendInternalAgentDirective(
                                "【Runtime 選擇已失效】目前 App 已改變，沒有點擊舊搜尋結果。");
                        return;
                    }

                    String beforeFingerprint =
                            screen == null ? "" : screen.optString("fingerprint", "");
                    JSONObject result = tapSemanticElement(
                            new JSONObject().put("element_id", chosen.elementId));

                    boolean dispatched = result.optBoolean("success", false);
                    if (dispatched) {
                        userActionScope.markSearchResultSelectionDispatched(chosen.label);
                    }
                    boolean opened = dispatched && verifySearchResultOpened(
                            pending.query,
                            chosen.elementId,
                            chosen.label,
                            beforeFingerprint,
                            result);
                    if (opened) {
                        userActionScope.markSearchResultSelected(chosen.label);
                    }

                    workingContext.setPendingTask(
                            dispatched && !opened ? "VERIFY_SEARCH_RESULT_OPEN" : "");
                    String continuation = pending.continuation.isEmpty()
                            ? "CONTINUE"
                            : pending.continuation;
                    JSONObject latestAfter = result.optJSONObject("after");
                    String afterSummary = latestAfter == null
                            ? "{}" : latestAfter.toString();
                    if (afterSummary.length() > 2600) {
                        afterSummary = afterSummary.substring(0, 2600);
                    }
                    resumeAgentAfterUserChoice(opened
                            ? "搜尋結果頁已驗證開啟"
                            : (dispatched
                                ? "搜尋結果點擊已送出，等待確認結果頁"
                                : "搜尋結果點擊未成功"));
                    sendInternalAgentDirective(
                            opened
                            ? "【Runtime 搜尋結果已驗證】使用者選了「"
                                + chosen.label + "」；continuation=" + continuation
                                + "；latestAfter=" + afterSummary
                                + "。結果頁已證明開啟，依目前畫面繼續；不要重新搜尋。"
                            : "【Runtime 搜尋結果點擊狀態】使用者選了「"
                                + chosen.label + "」。點擊="
                                + (dispatched ? "已送出但未證明結果頁開啟" : "未成功")
                                + "；latestAfter=" + afterSummary
                                + "。不要重新 SEARCH/TYPE；若目前畫面可確認結果頁，依畫面繼續，否則回報卡點。");
                } catch (Exception ignored) {
                    workingContext.setPendingTask("");
                    sendInternalAgentDirective(
                            "【Runtime 搜尋結果選擇失敗】沒有重複點擊；請依目前畫面回報卡點。");
                } finally {
                    pendingChoiceExecuting = false;
                }
            }
        }, "CrewPendingUiChoice").start();
        return true;
    }

    void cancelPendingUiChoice(String reason) {
        synchronized (pendingChoiceLock) {
            pendingUiChoice = null;
        }
        pendingChoiceExecuting = false;
        workingContext.setPendingTask("");
        resumeAgentAfterUserChoice("使用者取消搜尋結果選擇");
        sendInternalAgentDirective(
                "【使用者取消搜尋結果選擇】"
                + (reason == null ? "" : reason)
                + "；停止目前結果選擇，不要繼續點擊。");
    }

    private JSONObject tapSemanticElement(JSONObject args) throws Exception {
        String elementId = args == null
                ? "" : args.optString("element_id", "").trim();
        if (elementId.isEmpty()) {
            return new JSONObject()
                    .put("success", false)
                    .put("error", "MISSING_ELEMENT_ID");
        }

        String elementMeta = semanticElementMeta(elementId);
        if (UserActionScope.looksLikeSendTarget(elementMeta)) {
            JSONObject routedSend = sendTextToPhone(new JSONObject());
            routedSend.put("remappedFrom", "TAP_SEND_CONTROL");
            if (routedSend.optBoolean("success", false)) {
                routedSend.put(
                        "instruction",
                        "TAP Send 已由 Runtime 轉成單次 SEND_CURRENT 並完成；不要再呼叫 Send/TAP。");
            }
            return routedSend;
        }

        String currentPackage =
                observationVerificationController
                        .latestObservation().packageName;
        boolean lowRiskTap =
                !ActionSafetyPolicy.blocks(elementMeta)
                        && !UserActionScope.looksLikeSendTarget(elementMeta);

        if (!pendingChoiceExecuting
                && userActionScope.shouldBlockTapForSearch(
                        elementMeta,
                        false,
                        lowRiskTap)) {
            return runtimeBlocked(
                    "SEARCH_SCOPE_RESULT_OPEN_NOT_AUTHORIZED",
                    "這個搜尋後操作碰到高風險或提交邊界；一般低風險 semantic TAP 不受 search-only scope 限制。");
        }

        boolean mediaPlayCandidate =
                MediaPlaybackCompletionPolicy
                        .isDefaultTrustedPackage(currentPackage)
                        && MediaPlaybackCompletionPolicy
                                .isPlayControl(elementMeta);
        boolean musicActiveBefore =
                mediaPlayCandidate && isMusicActive();

        JSONObject reply = phoneRuntimeExecutor.semanticTap(elementId);
        workingContext.recordAction(
                "tap:" + elementId,
                reply.optBoolean("success", false)
                        ? "submitted"
                        : reply.optString("error", "failed"));
        JSONObject observed =
                observationVerificationController
                        .autoObserveAfterMutation(
                                reply, "tap_element");
        return applyMediaPlaybackCompletion(
                observed,
                elementMeta,
                currentPackage,
                mediaPlayCandidate,
                musicActiveBefore);
    }

    private JSONObject waitForCondition(JSONObject args) throws Exception {
        String condition = args == null
                ? "" : args.optString("condition", "screen_change").trim();
        String elementId = args == null
                ? "" : args.optString("element_id", "").trim();
        long timeoutMs = args == null
                ? 5000L : args.optLong("timeout_ms", 5000L);
        timeoutMs = Math.max(250L, Math.min(15000L, timeoutMs));

        PendingCondition.Type type = PendingCondition.Type.SCREEN_CHANGE;
        if ("element_appears".equals(condition)) {
            type = PendingCondition.Type.ELEMENT_APPEARS;
        } else if ("element_disappears".equals(condition)) {
            type = PendingCondition.Type.ELEMENT_DISAPPEARS;
        }

        JSONObject revisionState = phoneRuntimeExecutor.post(
                "/wait_ui_change",
                new JSONObject()
                        .put("after_revision", -1L)
                        .put("timeout_ms", 0L),
                2500);
        long revision = revisionState.optLong("revision", 0L);

        pendingCondition = new PendingCondition(
                type,
                elementId,
                observationVerificationController.latestFingerprint(),
                timeoutMs);
        workingContext.setPendingTask("WAIT_" + type.name());

        long deadline = System.currentTimeMillis()
                + pendingCondition.timeoutMs;
        JSONObject last = null;

        while (System.currentTimeMillis() < deadline
                && pendingCondition != null
                && !Thread.currentThread().isInterrupted()) {
            long remaining =
                    Math.max(1L, deadline - System.currentTimeMillis());
            long eventWaitMs = Math.min(5000L, remaining);

            JSONObject event = null;
            try {
                event = phoneRuntimeExecutor.post(
                        "/wait_ui_change",
                        new JSONObject()
                                .put("after_revision", revision)
                                .put("timeout_ms", eventWaitMs),
                        (int) Math.min(8000L, eventWaitMs + 1800L));
            } catch (Exception ignored) {}

            if (event != null) {
                revision = event.optLong("revision", revision);
            }

            // Accessibility events are timing hints only. Always perform a
            // fresh semantic verification after wake/timeout.
            try {
                last = phoneRuntimeExecutor.get("/semantic_screen");
            } catch (Exception ignored) {}
            if (last == null
                    || !last.optBoolean("success", false)) {
                continue;
            }

            String fp = last.optString("fingerprint", "");
            boolean met = false;
            if (type == PendingCondition.Type.SCREEN_CHANGE) {
                met = !fp.isEmpty()
                        && !fp.equals(
                                pendingCondition.baselineFingerprint);
            } else if (type == PendingCondition.Type.ELEMENT_APPEARS) {
                met = containsElement(
                        last.optJSONArray("elements"),
                        elementId);
            } else if (type == PendingCondition.Type.ELEMENT_DISAPPEARS) {
                met = !containsElement(
                        last.optJSONArray("elements"),
                        elementId);
            }

            if (met) {
                observationVerificationController
                        .recordFingerprintOnly(last);
                workingContext.setPendingTask("");
                pendingCondition = null;

                JSONObject compact =
                        ModelScreenView.compact(
                                last, "WAIT_CONDITION");
                compact.put("conditionMet", true)
                        .put("condition", type.name())
                        .put("wakeSource", "ACCESSIBILITY_EVENT");
                return compact;
            }
        }

        JSONObject raw = last == null
                ? new JSONObject() : last;
        pendingCondition = null;
        workingContext.setPendingTask("");

        JSONObject out =
                ModelScreenView.compact(raw, "WAIT_TIMEOUT");
        out.put("success", true)
                .put("conditionMet", false)
                .put("condition", type.name())
                .put("timeout", true)
                .put("wakeSource", "ACCESSIBILITY_EVENT_WITH_FALLBACK");
        return out;
    }

    private String semanticElementMeta(String elementId) {
        if (elementId == null || elementId.isEmpty()) return "";
        JSONObject screen = observationVerificationController.readSemanticScreenQuietly();
        if (screen == null) return "";
        JSONArray elements = screen.optJSONArray("elements");
        if (elements == null) return "";
        for (int i = 0; i < elements.length(); i++) {
            JSONObject e = elements.optJSONObject(i);
            if (e == null || !elementId.equals(e.optString("id", ""))) continue;
            return e.optString("label", "") + " "
                    + e.optString("viewId", "") + " "
                    + e.optString("semanticHint", "") + " "
                    + e.optString("role", "");
        }
        return "";
    }

    private JSONObject runtimeBlocked(String error, String instruction) {
        JSONObject out = new JSONObject();
        try {
            workingContext.updateLastResult("STEP_FAILED");
            out.put("success", false)
                    .put("stepResult", "STEP_FAILED")
                    .put("blockedByRuntime", true)
                    .put("error", error)
                    .put("instruction", instruction)
                    .put("runtimeContext", workingContext.toModelJson());
        } catch (Exception ignored) {}
        return out;
    }

    private boolean containsElement(JSONArray elements, String elementId) {
        if (elements == null || elementId == null || elementId.isEmpty()) return false;
        for (int i = 0; i < elements.length(); i++) {
            JSONObject e = elements.optJSONObject(i);
            if (e != null && elementId.equals(e.optString("id", ""))) return true;
        }
        return false;
    }



    /**
     * Some Android Accessibility / gesture APIs can report false even though the
     * requested UI transition actually happened. Do not make Gemini reason about
     * that contradiction. Runtime reconciles the raw execution result against the
     * immediate semantic screen and returns one authoritative STEP_OK/STEP_FAILED.
     *
     * This is intentionally conservative:
     * - raw success is never downgraded merely because the fingerprint is unchanged;
     * - raw failure is upgraded only when a real post-action screen change is seen;
     * - validation/policy/not-found/cancelled failures are never upgraded.
     */











    private boolean tryHandleRuntimeAppTeaching(String input) {
        boolean armedBefore = isAppTeachModeArmed();
        AppTeachIntent intent = AppTeachIntent.parse(input, armedBefore);
        if (intent.kind == AppTeachIntent.Kind.NONE) return false;

        runtimeAppTeachHandledGeneration = userIntentGeneration;
        userActionScope.consumeAppLearningAuthorization();

        if (intent.kind == AppTeachIntent.Kind.CANCEL) {
            clearAppTeachModeState();
            PerformanceMetrics.recordAppTeachCancelled();
            runtimeAppTeachHandledMessage =
                    "App 教學已取消；不要呼叫工具，只要簡短確認已取消。";
            NativeLiveService.notifyAppTeachFeedback("已取消 App 教學", "");
            reportStage("已取消 App 教學");
            return true;
        }

        if (intent.kind == AppTeachIntent.Kind.ARM) {
            appTeachModeArmed = true;
            appTeachModeUntilMs = System.currentTimeMillis() + APP_TEACH_MODE_TTL_MS;
            PerformanceMetrics.recordAppTeachArmed();
            runtimeAppTeachHandledMessage =
                    "Runtime 已進入 App 教學模式；不要呼叫工具，只要請使用者說出要記住的一條操作規則。";
            NativeLiveService.notifyAppTeachFeedback(
                    "正在學習目前 App",
                    "說一句你要 Crew 記住的操作規則");
            reportStage("等待 App 教學規則");
            return true;
        }

        String packageName = currentForegroundPackageName();
        clearAppTeachModeState();
        if (packageName.isEmpty()) {
            runtimeAppTeachHandledMessage =
                    "Runtime 無法確認目前前景 App；不要呼叫其他工具，請簡短請使用者回到 App 後再教一次。";
            NativeLiveService.notifyAppTeachFeedback(
                    "無法記住 App 經驗",
                    "目前無法確認前景 App");
            reportStage("App 教學失敗：找不到前景 App");
            return true;
        }

        JSONObject saved = appPlaybookStore.remember(
                packageName,
                AppRuntimeRegistry.displayName(appContext, packageName),
                "",
                intent.guidance,
                AppPlaybookStore.SOURCE_VOICE);
        if (saved.optBoolean("success", false)) {
            synchronized (injectedAppPlaybooks) { injectedAppPlaybooks.remove(packageName); }
            PerformanceMetrics.recordAppTeachSaved();
            runtimeAppTeachHandledMessage =
                    "App 經驗已由 Runtime 保存；不要再呼叫工具，只要簡短確認已記住。";
            NativeLiveService.notifyAppTeachFeedback(
                    "已記住 App 經驗",
                    AppRuntimeRegistry.displayName(appContext, packageName));
            reportStage("✓ 已記住 App 經驗");
        } else {
            runtimeAppTeachHandledMessage =
                    "Runtime 無法保存這條 App 經驗；不要改用 Notebook 或其他工具，請簡短告知使用者。";
            NativeLiveService.notifyAppTeachFeedback(
                    "無法記住 App 經驗",
                    saved.optString("error", "儲存失敗"));
            reportStage("App 教學儲存失敗");
        }
        return true;
    }

    private JSONObject rememberCurrentAppGuidance(JSONObject args) {
        if (!userActionScope.consumeAppLearningAuthorization()) {
            return runtimeBlocked(
                    "APP_LEARNING_NOT_AUTHORIZED",
                    "只有使用者在最新一句明確要求記住／學會目前 App 的操作方式時才能儲存。一般記事請用 Crew Notebook。");
        }
        String packageName = currentForegroundPackageName();
        if (packageName.isEmpty()) {
            return runtimeBlocked(
                    "APP_CONTEXT_UNAVAILABLE",
                    "目前無法確認前景 App；不要猜 package，也不要把內容改存到 Notebook。");
        }
        String guidance = args == null ? "" : args.optString("guidance", "").trim();
        String title = args == null ? "" : args.optString("title", "").trim();
        if (guidance.isEmpty()) {
            return runtimeBlocked("EMPTY_APP_GUIDANCE", "沒有可儲存的 App 操作經驗。");
        }
        JSONObject saved = appPlaybookStore.remember(
                packageName,
                AppRuntimeRegistry.displayName(appContext, packageName),
                title,
                guidance,
                AppPlaybookStore.SOURCE_VOICE);
        if (saved.optBoolean("success", false)) {
            synchronized (injectedAppPlaybooks) { injectedAppPlaybooks.remove(packageName); }
            try {
                saved.put("instruction",
                        "已存為目前 App 的局部操作經驗。這不是可執行腳本，也不增加任何操作授權。");
            } catch (Exception ignored) {}
        }
        return saved;
    }


    private JSONObject listCurrentAppGuidance() {
        String packageName = currentForegroundPackageName();
        if (packageName.isEmpty()) {
            return runtimeBlocked("APP_CONTEXT_UNAVAILABLE", "目前無法確認前景 App。");
        }
        JSONObject context = appPlaybookStore.modelContext(packageName);
        JSONObject out = new JSONObject();
        try {
            out.put("success", true)
                    .put("package", packageName)
                    .put("app", AppRuntimeRegistry.displayName(appContext, packageName));
            if (context.length() > 0) out.put("appPlaybook", context);
            else out.put("message", "目前這個 App 還沒有內建或自訂經驗。");
        } catch (Exception ignored) {}
        return out;
    }
    private JSONObject listAppCapabilities(JSONObject args) {
        JSONObject safe = args == null ? new JSONObject() : args;
        return appCapabilityExecutor.list(
                safe.optString("package", ""),
                safe.optString("app", ""),
                currentForegroundPackageName());
    }

    private JSONObject runAppCapability(JSONObject args) {
        JSONObject result =
                appCapabilityExecutor.execute(
                        args,
                        currentForegroundPackageName());
        if (!result.optBoolean("success", false)) {
            return result;
        }

        String capability =
                result.optString("capability", "");
        workingContext.recordAction(
                "app_capability:" + capability,
                "submitted");

        JSONObject observed =
                observationVerificationController
                        .autoObserveAfterMutation(
                                result,
                                "run_app_capability");
        JSONObject after = observed.optJSONObject("after");
        String expectedPackage =
                observed.optString("package", "");
        String actualPackage = after == null
                ? ""
                : after.optString("package", "");

        if (!expectedPackage.isEmpty()
                && expectedPackage.equals(actualPackage)) {
            try {
                observed.put("verified", true)
                        .put(
                                "verification",
                                "TARGET_APP_FOREGROUND")
                        .put(
                                "completionEvidence",
                                "APP_CAPABILITY_TARGET_APP_VERIFIED")
                        .put(
                                "nextRequirement",
                                "CONTINUE_GOAL");
            } catch (Exception ignored) {}
        }
        return observed;
    }

    private String currentForegroundPackageName() {
        // App learning must bind to the app that is actually foreground NOW.
        // Prefer a fresh local semantic read; only fall back to the last action
        // observation if Accessibility is temporarily unavailable.
        JSONObject screen = observationVerificationController.readSemanticScreenQuietly();
        String current = screen == null ? "" : screen.optString("package", "").trim();
        if (!current.isEmpty()) return current;
        ActionObservation observation = observationVerificationController.latestObservation();
        if (observation != null && observation.packageName != null
                && !observation.packageName.trim().isEmpty()) {
            return observation.packageName.trim();
        }
        return "";
    }

    private String currentAppPlaybookInstruction() {
        if (appPlaybookStore == null
                || deckRuntimeController.hasStartupMode()) {
            return "";
        }
        try {
            String packageName = currentForegroundPackageName();
            if (packageName.isEmpty()) return "";
            String playbook =
                    appPlaybookStore
                            .systemInstructionForStartup(
                                    packageName);
            String capabilities =
                    appCapabilityRegistry
                            .systemInstruction(
                                    packageName);
            String instruction =
                    playbook.isEmpty()
                            ? capabilities
                            : (capabilities.isEmpty()
                                    ? playbook
                                    : playbook + "\n" + capabilities);
            if (!instruction.isEmpty()) {
                synchronized (injectedAppPlaybooks) {
                    injectedAppPlaybooks.add(packageName + "|builtin");
                }
            }
            return instruction;
        } catch (Exception ignored) {
            return "";
        }
    }

    private boolean isPhoneContextTool(String name) {
        return "inspect_ui".equals(name)
                || "get_selected_region".equals(name)
                || "wait".equals(name)
                || "launch_app".equals(name)
                || "run_app_capability".equals(name)
                || "swipe_screen".equals(name)
                || "tap_element".equals(name)
                || "tap_screen".equals(name)
                || "type_text".equals(name)
                || "search_current_app".equals(name)
                || "commit_search".equals(name)
                || "press_key".equals(name)
                || "take_photo".equals(name)
                || "take_screenshot".equals(name);
    }

    private void attachCurrentAppPlaybook(JSONObject result) {
        if (result == null || appPlaybookStore == null) return;
        String packageName = result.optString("package", "").trim();
        JSONObject after = result.optJSONObject("after");
        if (packageName.isEmpty() && after != null) {
            packageName = after.optString("package", "").trim();
        }
        JSONObject fallback = result.optJSONObject("semanticFallback");
        if (packageName.isEmpty() && fallback != null) {
            packageName = fallback.optString("package", "").trim();
        }
        if (packageName.isEmpty()) packageName = currentForegroundPackageName();
        if (packageName.isEmpty()) return;

        JSONObject context = appPlaybookStore.modelContextForTask(
                packageName,
                workingContext.toProgressJson(),
                result);
        JSONObject capabilityContext =
                appCapabilityRegistry.modelContext(
                        packageName);
        if (context.length() == 0
                && capabilityContext.length() == 0) return;

        String retrievalKey =
                context.length() == 0
                        ? "capabilities"
                        : context.optString("retrievalKey", "builtin");
        String injectedKey = packageName + "|" + retrievalKey;
        synchronized (injectedAppPlaybooks) {
            if (injectedAppPlaybooks.contains(injectedKey)) return;
        }

        try {
            context.remove("retrievalKey");
            result.put("appPlaybook", context);
            if (capabilityContext.length() > 0) {
                result.put(
                        "appCapabilities",
                        capabilityContext);
            }
            synchronized (injectedAppPlaybooks) {
                injectedAppPlaybooks.add(injectedKey);
            }
        } catch (Exception ignored) {}
    }




    private JSONObject getSelectedRegionContext() throws Exception {
        SelectedRegionContext selected = latestSelectedRegion;
        if (selected == null) {
            return new JSONObject()
                    .put("success", false)
                    .put("error", "NO_SELECTED_REGION")
                    .put(
                            "message",
                            "使用者目前沒有有效的框選區域。");
        }

        if (!selected.isFresh()) {
            latestSelectedRegion = null;
            workingContext.clearSelectedReference();
            return new JSONObject()
                    .put("success", false)
                    .put("error", "SELECTED_REGION_EXPIRED")
                    .put(
                            "message",
                            "先前框選已過期，請使用者重新框選。");
        }

        if (selected.hardSensitive) {
            return new JSONObject()
                    .put("success", false)
                    .put("error", "SELECTED_REGION_SENSITIVE");
        }

        return selected.toModelJson();
    }

    /**
     * 0080 Visual Observe.
     *
     * Accessibility remains Runtime's structural source for execution and
     * verification. Gemini receives a fresh screenshot so it can understand
     * what the user actually sees (prices, charts, WebView/custom UI, etc.).
     * The compact semantic view is retained internally only as fallback/debug.
     */
    private JSONObject inspectUi(JSONObject args) throws Exception {
        JSONObject semantic = phoneRuntimeExecutor.get("/semantic_screen");
        if (semantic == null) semantic = new JSONObject();

        if (semantic.optBoolean("success", false)) {
            observationVerificationController
                    .recordSemanticObservation(semantic);
        }

        JSONObject reverification =
                observationVerificationController
                        .consumeReverificationSummary();

        final boolean pendingSearch =
                reverification != null
                        && reverification.optInt("pending", 0) > 0
                        && "COMMIT_DISPATCHED".equals(
                                userActionScope.modelSearchPhase());
        final JSONObject inspectProgress =
                workingContext.toProgressJson();
        final boolean pendingMediaSearch =
                pendingSearch
                        && MediaGoalUiPolicy.isMediaPlayGoal(
                                inspectProgress.optString(
                                        "goalIntent", ""));

        ObservationLoopPolicy.Decision observationLoopDecision = null;
        AgentTaskRecord observationTask =
                agentTaskCoordinator.activeRunning();
        if (observationTask != null
                && semantic.optBoolean("success", false)) {
            boolean semanticProgress =
                    reverification != null
                            && ObservationLoopPolicy.hasSemanticProgress(
                                    reverification.optInt("committed", 0),
                                    reverification.optInt("failed", 0),
                                    reverification.optInt("pending", 0));
            synchronized (agentTaskCoordinator.monitor()) {
                if (agentTaskCoordinator.isActive(observationTask)
                        && !observationTask.finished
                        && !observationTask.cancelled) {
                    observationLoopDecision =
                            ObservationLoopPolicy.evaluate(
                                    observationTask
                                            .visualObservationFingerprint,
                                    observationTask
                                            .sameScreenVisualObservations,
                                    semantic.optString(
                                            "fingerprint", ""),
                                    semanticProgress);
                    observationTask.applyVisualObservationDecision(
                            observationLoopDecision);
                    if (observationLoopDecision.blocked) {
                        observationTask.recordBlockedAttempt(
                                ObservationLoopPolicy.BLOCK_CODE);
                    }
                }
            }
        }

        if (MediaGoalUiPolicy.isMediaPlayGoal(
                inspectProgress.optString("goalIntent", ""))) {
            MediaFlowDiagnostic.observationLoop(
                    pendingMediaSearch,
                    observationLoopDecision != null
                            && observationLoopDecision.blocked,
                    observationLoopDecision == null
                            ? 0
                            : observationLoopDecision.nextSameScreenCount);
        }

        JSONObject out = new JSONObject();
        out.put("success", semantic.optBoolean("success", false))
                .put("visualSent", false)
                .put("semanticFallback",
                        ModelScreenView.compact(semantic, "EXPLICIT_INSPECT"));

        if (semantic.has("package")) {
            out.put("package", semantic.optString("package", ""));
        }
        if (semantic.has("fingerprint")) {
            out.put("fingerprint", semantic.optString("fingerprint", ""));
        }
        if (semantic.has("stableScreenKey")) {
            out.put("stableScreenKey", semantic.optString("stableScreenKey", ""));
        }

        if (reverification != null) {
            out.put("previousActionReverification", reverification);
            boolean lateSearchResults =
                    reverification.optBoolean(
                            "searchResultsCommitted", false);
            if (lateSearchResults) {
                userActionScope.markSearchResultsObserved();
                out.put("searchTransaction", "RESULTS_OBSERVED")
                        .put("taskState", "EVIDENCE_AVAILABLE")
                        .put(
                                "completionEvidence",
                                "SEARCH_RESULT_SURFACE_OBSERVED_LATE")
                        .put("nextRequirement", "CONTINUE_GOAL")
                        .put(
                                "instruction",
                                "搜尋結果已在稍後畫面被 Runtime 驗證。不要重新搜尋或再次提交 Search；直接依目前結果繼續原始目標，例如點選歌手/歌曲後播放。");
            } else if (reverification.optInt("failed", 0) > 0) {
                out.put("taskState", "IN_PROGRESS")
                        .put(
                                "completionEvidence",
                                "PREVIOUS_ACTION_FAILED_AFTER_OBSERVE")
                        .put("nextRequirement", "TRY_ALTERNATIVE")
                        .put(
                                "message",
                                "上一個操作已由最新畫面確認沒有生效；不要把它當成功，也不要原樣重試。請改用不同 locator 或不同語意方法。");
            } else if (pendingSearch) {
                out.put("searchTransaction", "PENDING_RESULTS")
                        .put("taskState", "IN_PROGRESS")
                        .put(
                                "completionEvidence",
                                "SEARCH_RESULTS_STILL_PENDING")
                        .put(
                                "instruction",
                                pendingMediaSearch
                                        ? "搜尋提交仍待驗證。這次 inspect 只允許一次視覺接管：不要重送 SEARCH/COMMIT_SEARCH；請依 fresh screenshot 的結果直接繼續播放目標。"
                                        : "搜尋仍在短暫等待驗證；不要重送 SEARCH/COMMIT_SEARCH。");
            }
        }

                if (observationLoopDecision != null
                && observationLoopDecision.blocked) {
            visualTapLease.clear();

            // MEDIA:PLAY gets exactly one autonomous visual recovery attempt.
            // If Gemini asks to inspect the same unresolved search screen again,
            // stop burning observation budget and restore the numbered
            // Accessibility element overlay as a bounded human assist.
            if (pendingMediaSearch) {
                JSONObject reference =
                        openPendingMediaElementReferenceFallback(out);
                MediaFlowDiagnostic.elementFallback(reference != null);
                if (reference != null) {
                    return reference;
                }
            }

            out.put("success", false)
                    .put("stepResult", "STEP_FAILED")
                    .put("blockedByRuntime", true)
                    .put("error", ObservationLoopPolicy.BLOCK_CODE)
                    .put("taskState", "IN_PROGRESS")
                    .put("recoverable", true)
                    .put("nextRequirement", "TRY_ALTERNATIVE")
                    .put(
                            "completionEvidence",
                            "UNCHANGED_SCREEN_OBSERVED_TWICE")
                    .put(
                            "message",
                            "Runtime 已確認同一 semantic screen 連續兩次沒有進展。"
                                    + "這次不再傳送重複 screenshot；禁止再次 inspect_ui。"
                                    + "請改用不同 semantic action、返回/重新聚焦，"
                                    + "或以目前證據簡短說明唯一卡點。");
            return out;
        }

        if (semanticScreenContainsSensitiveElement(semantic)) {
            visualTapLease.clear();
            out.put("success", true)
                    .put("visualBlocked", "SENSITIVE_SCREEN")
                    .put("message",
                            "目前畫面含敏感輸入，未傳送截圖；使用已遮蔽的語意畫面作為 fallback。");
            return out;
        }

        JSONObject visual;
        try {
            visual = runtimeToolExecutor.execute(
                    "take_screenshot", new JSONObject());
        } catch (Exception error) {
            visual = new JSONObject()
                    .put("success", false)
                    .put("error",
                            error.getMessage() == null
                                    ? "VISUAL_CAPTURE_FAILED"
                                    : error.getMessage());
        }

        if (visual.optBoolean("success", false)) {
            out.put("success", true)
                    .put("visualSent", true)
                    .put("visualSource", "FRESH_SCREENSHOT");

            if (pendingMediaSearch) {
                out.put("taskState", "IN_PROGRESS")
                        .put(
                                "completionEvidence",
                                "SEARCH_VISUAL_RECOVERY_AVAILABLE")
                        .put("nextRequirement", "CONTINUE_GOAL")
                        .put(
                                "instruction",
                                "搜尋的語意驗證仍 pending，但 fresh screenshot 已可用。禁止再次 inspect_ui。"
                                        + "若畫面已看到目標歌手/歌曲或 Play，立即用 phone_action(TAP) 繼續；"
                                        + "優先使用 screen.items 的 target/element_id，只有節點不足時才使用本次 visualTapLease。");
            }

            JSONObject afterVisual =
                    observationVerificationController
                            .readSemanticScreenQuietly();
            String beforePackage =
                    semantic.optString("package", "");
            String beforeFingerprint =
                    semantic.optString("fingerprint", "");
            String afterPackage =
                    afterVisual == null
                            ? ""
                            : afterVisual.optString("package", "");
            String afterFingerprint =
                    afterVisual == null
                            ? ""
                            : afterVisual.optString("fingerprint", "");

            boolean sameVisualScreen =
                    afterVisual != null
                            && afterVisual.optBoolean("success", false)
                            && !beforePackage.isEmpty()
                            && beforePackage.equals(afterPackage)
                            && !beforeFingerprint.isEmpty()
                            && beforeFingerprint.equals(afterFingerprint);

            if (sameVisualScreen) {
                VisualTapLease.Snapshot lease =
                        visualTapLease.arm(
                                afterPackage,
                                afterFingerprint,
                                System.currentTimeMillis());
                JSONObject leaseJson = new JSONObject()
                        .put("id", lease.id)
                        .put("coordinateSpace", "normalized_1000")
                        .put("expiresInMs", VisualTapLease.TTL_MS);
                out.put("visualTapLease", leaseJson)
                        .put("message",
                                "最新畫面已傳送。優先使用 screen.items 的 element_id/target；"
                                        + "只有看得到但節點不足的低風險目標，才可使用這次 visualTapLease。");
            } else {
                visualTapLease.clear();
                out.put("visualTapUnavailable", "SCREEN_CHANGED_DURING_CAPTURE")
                        .put("message",
                                "截圖期間畫面已改變；可用於理解，但不可拿舊畫面做 visual TAP。請再 inspect_ui 一次。");
            }
        } else {
            visualTapLease.clear();

            if (pendingMediaSearch) {
                JSONObject reference =
                        openPendingMediaElementReferenceFallback(out);
                MediaFlowDiagnostic.elementFallback(reference != null);
                if (reference != null) {
                    reference.put(
                            "visualError",
                            visual.optString(
                                    "error",
                                    "VISUAL_CAPTURE_FAILED"));
                    return reference;
                }
            }

            out.put("visualSent", false)
                    .put("visualError",
                            visual.optString("error", "VISUAL_CAPTURE_FAILED"))
                    .put("message",
                            "截圖不可用；改用 Runtime 的語意畫面 fallback。");
        }

        return out;
    }

    private JSONObject openPendingMediaElementReferenceFallback(
            JSONObject base) {
        JSONObject reference =
                ElementReferenceRuntime.startExplicit();
        if (!"ELEMENT_REFERENCE_WAITING".equals(
                reference.optString("error", ""))) {
            return null;
        }

        try {
            reference.put(
                            "automaticFallback",
                            "PENDING_MEDIA_SEARCH")
                    .put(
                            "completionEvidence",
                            "SEARCH_PENDING_ELEMENT_REFERENCE_FALLBACK")
                    .put(
                            "message",
                            "搜尋後仍無法自動辨識下一個播放目標。已把目前可點元素標上編號；直接說編號即可繼續，不會再重複 inspect。");

            if (base != null) {
                if (base.has("semanticFallback")) {
                    reference.put(
                            "semanticFallback",
                            base.optJSONObject(
                                    "semanticFallback"));
                }
                if (base.has("package")) {
                    reference.put(
                            "package",
                            base.optString(
                                    "package", ""));
                }
                if (base.has("fingerprint")) {
                    reference.put(
                            "fingerprint",
                            base.optString(
                                    "fingerprint", ""));
                }
                reference.put(
                        "searchTransaction",
                        "PENDING_RESULTS");
            }
        } catch (Exception ignored) {}

        return reference;
    }

    private boolean semanticScreenContainsSensitiveElement(JSONObject semantic) {
        if (semantic == null) return false;
        JSONArray elements = semantic.optJSONArray("elements");
        if (elements == null) return false;
        for (int i = 0; i < elements.length(); i++) {
            JSONObject element = elements.optJSONObject(i);
            if (element != null && element.optBoolean("sensitive", false)) {
                return true;
            }
        }
        return false;
    }

    private JSONObject inspectUiLegacy() throws Exception {
        JSONObject raw = phoneRuntimeExecutor.get("/screen_state");
        if (!raw.optBoolean("success")) return raw;
        String fingerprint = raw.optString("fingerprint", "");
        if (!fingerprint.isEmpty()) {
            observationVerificationController.recordLegacyScreen(
                    fingerprint,
                    raw.optString("package", ""));
        }
        JSONArray nodes = raw.optJSONArray("nodes");
        JSONArray actions = raw.optJSONArray("actions");
        JSONArray visible = new JSONArray();
        if (nodes != null) {
            for (int i = 0; i < nodes.length() && visible.length() < 80; i++) {
                JSONObject node = nodes.optJSONObject(i);
                if (node == null) continue;
                String text = node.optString("text", "").trim();
                String desc = node.optString("desc", "").trim();
                if (text.isEmpty() && desc.isEmpty()) continue;
                JSONObject item = new JSONObject().put("text", text).put("desc", desc).put("clickable", node.optBoolean("clickable"));
                if (node.has("bounds")) item.put("bounds", node.optJSONObject("bounds"));
                visible.put(item);
            }
        }
        JSONObject result = new JSONObject().put("success", true).put("nodeCount", nodes == null ? 0 : nodes.length()).put("visible", visible)
                .put("message", "已讀取目前真實 UI 節點；請務必只根據此 visible 內容向使用者作答，切勿自行腦補。");
        if (actions != null) result.put("actions", actions);
        if (!fingerprint.isEmpty()) result.put("fingerprint", fingerprint);
        return result;
    }

    /**
     * 🛡️ Automatic Post-Action Verification Engine:
     * Immediately captures the real UI state after any action (launch/tap/type/press_key),
     * embedding actual visible nodes and package name into the tool response.
     * This physically eliminates premature hallucination by giving Gemini the ground-truth result.
     */


    /**
     * Disabled phone-control is an actionable WAITING_USER boundary.
     * Never spin on inspect_ui, retry a blind launch, or count this as a
     * model failure. Notification entry preserves the existing disclosure.
     */
    private JSONObject screenActionUnavailableResult() throws Exception {
        ScreenActionCapabilityNotice.show(appContext);
        reportStage(I18n.get(appContext,
                "螢幕操作尚未啟用 · 請點通知前往設定",
                "Screen actions disabled · Open settings from the notification"));
        AgentTaskRecord active = agentTaskCoordinator.activeRunning();
        if (active != null) active.capabilityUnavailable = true;
        return new JSONObject()
                .put("success", false)
                .put("blockedByRuntime", true)
                .put("stepResult", "STEP_FAILED")
                .put("error", ScreenActionCapabilityPolicy.UNAVAILABLE)
                .put("taskState", "WAITING_USER")
                .put("nextRequirement", "ENABLE_SCREEN_ACTIONS")
                .put("needsUser", true)
                .put("recoverable", false)
                .put("completionEvidence", ScreenActionCapabilityPolicy.UNAVAILABLE)
                .put("message", I18n.get(appContext,
                        "螢幕操作尚未啟用。請點通知，或在 Crew Helper 首頁點「螢幕操作」前往設定。",
                        "Screen actions are disabled. Tap the notification, or open Screen actions on the Crew Helper home page."))
                .put("instruction", I18n.get(appContext,
                        "螢幕操作權限尚未開啟，所以無法替使用者開啟 App 或操作畫面。"
                                + "請提醒使用者點擊 Crew Helper 的螢幕操作通知；若未顯示通知，"
                                + "可在 Crew Helper 首頁點「螢幕操作」。"
                                + "按照說明啟用 Android 無障礙服務；啟用後請使用者重新說一次指令。"
                                + "禁止再呼叫任何螢幕操作工具，也不可宣稱已完成。",
                        "Screen actions are disabled. Ask the user to tap the Crew Helper "
                                + "screen-actions notification (or the Screen actions card on the home page) "
                                + "and enable Accessibility in Settings. "
                                + "After enabling it, ask the user to repeat the command. "
                                + "Do not retry screen tools or claim success."));
    }

    private void sendScreenActionCapabilityUnavailable(
            String id, String requestedName, String runtimeName) {
        try {
            JSONObject blocked = screenActionUnavailableResult();
            AgentTaskRecord task = agentTaskCoordinator.activeRunning();
            if (task != null) {
                task.recordBlockedAttempt(ScreenActionCapabilityPolicy.UNAVAILABLE);
                task.lastTaskState = "WAITING_USER";
                task.lastCompletionEvidence =
                        ScreenActionCapabilityPolicy.UNAVAILABLE;
                task.requiresPostActionInspection = false;
                task.addStep(runtimeName, blocked);
                task.awaitingModel = true;
            }
            sendToolResponse(id, requestedName, blocked);
            if (task != null) agentResponseCoordinator.scheduleWatchdog(task);
        } catch (Exception error) {
            Log.w(TAG, "Failed to surface screen-action capability gate", error);
        }
    }

    private JSONObject launchApp(JSONObject args) throws Exception {
        // Fast paths and deterministic recipes can call here without the
        // semantic tool gate. Always re-check immediately before mutation.
        if (!CrewAccessibilityService.isServiceRunning()) {
            return screenActionUnavailableResult();
        }
        PhoneRuntimeExecutor.MutationResult execution;
        try {
            execution = phoneRuntimeExecutor.launchApp(args);
        } catch (java.io.IOException transportFailure) {
            // The user can turn Accessibility off after the initial gate.
            // Do not confuse that with a broken live bridge.
            if (!CrewAccessibilityService.isServiceRunning()) {
                return screenActionUnavailableResult();
            }
            return new JSONObject()
                    .put("success", false)
                    .put("stepResult", "STEP_FAILED")
                    .put("error", ScreenActionCapabilityPolicy.launchTransportError(
                            true, transportFailure));
        }
        JSONObject reply = execution.result;
        if (!execution.actionKey.isEmpty()) {
            workingContext.recordAction(
                    execution.actionKey,
                    reply.optBoolean("success", false)
                            ? "submitted" : "failed");
        }
        return execution.observeAfter
                ? observationVerificationController.autoObserveAfterMutation(reply, "launch_app")
                : reply;
    }









    private JSONObject typeText(JSONObject args) throws Exception {
        String text = args.optString("text", "").trim();
        if (text.isEmpty()) return new JSONObject().put("success", false).put("error", "輸入文字不可為空");
        // TYPE is a reversible draft operation. Never block it merely because
        // the same user turn may later commit the message. Commit policy runs
        // only after text entry succeeds and immediately before SEND_CURRENT.

        // Older/weak Live turns may still choose TYPE for a search request.
        // Never let that write into a random editable field: use the same
        // Runtime-owned search transaction as the semantic SEARCH action.
        if (userActionScope.shouldAutoCommitSearch()) return searchCurrentApp(args);

        // 1. If target or coordinates provided, tap to focus first
        String target = args.optString("target", args.optString("label", "")).trim();
        double x = args.optDouble("x", -1);
        double y = args.optDouble("y", -1);

        if (!target.isEmpty() || (x >= 0 && y >= 0)) {
            try {
                JSONObject tapArgs = new JSONObject();
                if (!target.isEmpty()) tapArgs.put("label", target);
                if (x >= 0) tapArgs.put("x", x);
                if (y >= 0) tapArgs.put("y", y);
                tap(tapArgs);
                Thread.sleep(300);
            } catch (Exception ignored) {}
        }

        // 2. Send text to Accessibility Service.
        // Preserve the bridge result; Runtime reconciliation below decides the final outcome.
        PerformanceMetrics.recordTextRouteType();
        JSONObject reply = phoneRuntimeExecutor.typeText(text);
        if (reply.optBoolean("success", false)) {
            reply.put("message", "已在輸入框輸入文字");
        }
        workingContext.recordAction("type", reply.optBoolean("success", false) ? "submitted" : "failed");

        // 0036 Search Transaction:
        // Query entry is not the end of a search. If the latest user intent is
        // actually SEARCH, Runtime commits the focused search field itself so
        // a weak model does not need another tool call for the keyboard Search.
        if (reply.optBoolean("success", false) && userActionScope.shouldAutoCommitSearch()) {
            String transactionPackage = observationVerificationController.latestObservation() == null
                    ? "" : observationVerificationController.latestObservation().packageName;
            userActionScope.markSearchQueryEntered(
                    text, transactionPackage, userIntentGeneration);

            JSONObject commit;
            try {
                commit = phoneRuntimeExecutor.commitSearch();
            } catch (Exception error) {
                commit = new JSONObject().put("success", false)
                        .put("action", "SEARCH_COMMIT")
                        .put("error", "SEARCH_COMMIT_BRIDGE_FAILED");
            }

            if (commit.optBoolean("success", false)) {
                workingContext.recordAction("search_commit", "submitted");
                JSONObject observed = observationVerificationController.autoObserveAfterMutation(commit, "search_commit");
                boolean searchOnlyBoundary =
                        commit.optBoolean("resultsObserved", false)
                                ? userActionScope.markSearchResultsObserved()
                                : userActionScope.markSearchCommitted();

                observed.put("searchTransaction",
                                commit.optBoolean("resultsObserved", false)
                                        ? "RESULTS_OBSERVED"
                                        : "COMMIT_DISPATCHED")
                        .put("typed", true)
                        .put("committed", true)
                        .put("searchCommitMethod", commit.optString("method", "RUNTIME"));

                if (userActionScope.shouldSelectSearchResult()) {
                    return resolveCommittedSearchSelection(text, observed);
                }

                if (searchOnlyBoundary) {
                    observed.put("taskBoundary", "SEARCH_RESULTS_ONLY");
                    observed.put("instruction",
                            "Runtime 已提交搜尋。最新任務只要求搜尋：使用 fresh after 回報結果並停止；"
                            + "不要再按搜尋鍵、不要任意打開另一個結果/群組/聊天室，也不要傳訊息。");
                }
                return observed;
            }

            // Text entry succeeded but the search itself did not. Keep the task
            // explicitly IN_PROGRESS instead of treating TYPE as whole-task completion.
            workingContext.recordAction("search_commit", "failed");
            JSONObject observed = observationVerificationController.autoObserveAfterMutation(reply, "type_text");
            observed.put("searchTransaction", "PENDING_COMMIT")
                    .put("searchCommitError",
                            commit.optString("error", "SEARCH_COMMIT_FAILED"))
                    .put("taskState", "IN_PROGRESS")
                    .put("completionEvidence", "SEARCH_QUERY_TYPED_NOT_COMMITTED")
                    .put("nextRequirement", "COMMIT_SEARCH")
                    .put("instruction",
                            "不要把 autocomplete suggestion 當成已完成搜尋，也不要因為搜尋而進聊天室或傳訊息。");
            return observed;
        }

        JSONObject observed =
                observationVerificationController.autoObserveAfterMutation(
                        reply, "type_text");
        if (observed.optBoolean("success", false)
                && currentTurnIsExplicitTypeOnly()) {
            observed.put("taskState", "DONE")
                    .put("completionEvidence", "TYPE_ONLY_USER_INTENT_SATISFIED")
                    .put("nextRequirement", "NONE")
                    .put("message", "已輸入文字，未送出")
                    .put("instruction",
                            "使用者只要求輸入文字；TYPE 已完成。禁止再點 Send、提交或呼叫 send_text。");
            return observed;
        }

        // If this turn also explicitly requested SEND, TYPE still happens
        // first. Only after the draft exists do we cross the guarded commit
        // boundary. Passing no text prevents a second insertion.
        if (observed.optBoolean("success", false)
                && userActionScope.canSend()) {
            PerformanceMetrics.recordTextRouteTypeRemappedToSend();
            JSONObject committed = sendTextToPhone(new JSONObject());
            committed.put("draftTypedBeforeCommit", true);
            return committed;
        }
        return observed;
    }

    private boolean currentTurnIsExplicitTypeOnly() {
        LiveTurnCoordinator.FinalizedTurn finalized =
                liveTurnCoordinator.latest();
        return finalized.generation == userIntentGeneration
                && SendAuthorization.isExplicitTypeOnlyRequest(
                        finalized.text);
    }

    private JSONObject executeTypeOnlyFromSendMisroute(
            String text) throws Exception {
        PerformanceMetrics.recordTextRouteSendRemappedToType();
        PerformanceMetrics.recordTextRouteType();

        JSONObject reply = phoneRuntimeExecutor.typeText(text);
        workingContext.recordAction(
                "type_from_send_misroute",
                reply.optBoolean("success", false)
                        ? "submitted" : "failed");

        JSONObject observed =
                observationVerificationController.autoObserveAfterMutation(
                        reply, "type_text");
        observed.put("remappedFrom", "send_text")
                .put("sendSuppressed", true);

        if (observed.optBoolean("success", false)) {
            observed.put("taskState", "DONE")
                    .put("completionEvidence",
                            "TYPE_ONLY_USER_INTENT_SATISFIED")
                    .put("nextRequirement", "NONE")
                    .put("message", "已輸入文字，未送出")
                    .put("instruction",
                            "Runtime 已把誤選的 send_text 降級為 TYPE。使用者只要求打字；禁止送出。");
        }
        return observed;
    }

    private JSONObject searchCurrentApp(JSONObject args) throws Exception {
        String text = args == null ? "" : args.optString("text", "").trim();
        if (text.isEmpty()) return new JSONObject().put("success", false)
                .put("error", "EMPTY_SEARCH_QUERY");

        // A trustworthy result has already been opened for this same spoken
        // request. Weak models often repeat SEARCH after seeing a fresh Maps
        // page; never let that erase the successful state with a new query.
        if (userActionScope.hasSelectedSearchResult()) {
            return new JSONObject()
                    .put("success", true)
                    .put("action", "APP_SEARCH")
                    .put("searchTransaction", "RESULT_ALREADY_SELECTED")
                    .put("selectedSearchResult", userActionScope.selectedSearchResult())
                    .put("continuation", userActionScope.searchContinuation())
                    .put("taskState", "IN_PROGRESS")
                    .put("instruction",
                            "Runtime 已成功選定搜尋結果；禁止重新搜尋或再次輸入查詢。"
                            + "請依目前 Maps 畫面執行 continuation（例如導航）。");
        }

        if (userActionScope.hasDispatchedSearchResultSelection()) {
            return new JSONObject()
                    .put("success", true)
                    .put("action", "APP_SEARCH")
                    .put("searchTransaction", "RESULT_SELECTION_PENDING_VERIFICATION")
                    .put("candidate", userActionScope.dispatchedSearchResult())
                    .put("taskState", "IN_PROGRESS")
                    .put("instruction",
                            "搜尋結果點擊已送出但尚未由 Runtime 證明結果頁已開啟。"
                            + "禁止重新 SEARCH/TYPE；請依目前畫面確認或繼續觀察。");
        }

        String currentSearchPackage = observationVerificationController.latestObservation() == null
                ? "" : observationVerificationController.latestObservation().packageName;
        if (currentSearchPackage.isEmpty()) {
            JSONObject screen = observationVerificationController.readSemanticScreenQuietly();
            if (screen != null) {
                currentSearchPackage = screen.optString("package", "");
            }
        }

        if (userActionScope.shouldSuppressDuplicateSearch(
                text, currentSearchPackage, userIntentGeneration)) {
            PerformanceMetrics.recordDuplicateSearchSuppressed();
            return new JSONObject()
                    .put("success", true)
                    .put("stepResult", "STEP_OK")
                    .put("action", "APP_SEARCH")
                    .put("searchTransaction", "ALREADY_SUBMITTED")
                    .put("duplicateSuppressed", true)
                    .put("taskState", "IN_PROGRESS")
                    .put("completionEvidence", "SEARCH_DUPLICATE_SUPPRESSED")
                    .put("instruction",
                            "Runtime 已經提交同一筆搜尋；不要重新 SEARCH/TYPE/COMMIT_SEARCH。"
                            + "請先 inspect_ui 一次確認目前結果畫面，再繼續選結果或導航。");
        }

        PerformanceMetrics.recordSearchExecution();
        JSONObject reply = phoneRuntimeExecutor.post("/search_in_app", new JSONObject().put("query", text));
        workingContext.recordAction("app_search",
                reply.optBoolean("success", false) ? "submitted" : "failed");
        JSONObject observed = observationVerificationController.autoObserveAfterMutation(reply, "search_current_app");
        if (!reply.optBoolean("success", false)) {
            observed.put("instruction",
                    "Runtime 沒有確認文字輸入成功；請依 after 最新畫面改用不同方法，不要宣稱已搜尋。");
            return observed;
        }

        // Only now can Runtime truthfully say the query entered a proven
        // search field. Completion requires query-excluding result-surface
        // evidence from AppSearchRuntime.
        String observedSearchPackage = observationVerificationController.latestObservation() == null
                ? currentSearchPackage : observationVerificationController.latestObservation().packageName;
        if (observedSearchPackage == null || observedSearchPackage.isEmpty()) {
            observedSearchPackage = currentSearchPackage;
        }
        userActionScope.markSearchQueryEntered(
                text, observedSearchPackage, userIntentGeneration);

        boolean resultsObserved = reply.optBoolean("resultsObserved", false);
        boolean commitDispatched = reply.optBoolean("commitDispatched", false);
        String searchState = reply.optString("state", "QUERY_ENTERED");

        observed.put("searchTransaction", searchState)
                .put("typed", true)
                .put("commitDispatched", commitDispatched)
                .put("committed", resultsObserved)
                .put("resultsObserved", resultsObserved)
                .put("searchCommitMethod",
                        reply.optString("commitMethod", "NONE"));

        if (resultsObserved) {
            userActionScope.markSearchResultsObserved();
            observed.put("taskState", "EVIDENCE_AVAILABLE")
                    .put("completionEvidence",
                            reply.optString("resultEvidence",
                                    "SEARCH_RESULT_SURFACE_OBSERVED"))
                    .put("nextRequirement", "CONTINUE_GOAL")
                    .put("instruction",
                            "搜尋結果畫面已可用。禁止再呼叫 commit_search、SEARCH 或重新輸入查詢；"
                            + "直接依目前結果繼續使用者目標，例如點選結果、播放或導航。");
            if (userActionScope.shouldSelectSearchResult()) {
                return resolveCommittedSearchSelection(text, observed);
            }
            return observed;
        }

        if (commitDispatched) {
            // The physical Search/IME submit has already left Runtime. Even if
            // result evidence is one frame late, repeating the same SEARCH would
            // overwrite a successful transaction and destabilize Maps.
            userActionScope.markSearchSubmissionDispatched();
            return observed
                    .put("searchTransaction", "PENDING_RESULTS")
                    .put("taskState", "IN_PROGRESS")
                    .put("completionEvidence",
                            "SEARCH_COMMIT_DISPATCHED_RESULTS_NOT_CONFIRMED")
                    .put("nextRequirement", "INSPECT_UI")
                    .put("instruction",
                            "Runtime 已送出搜尋提交，但尚未觀察到結果內容。請先 wait(screen_change) 或依 fresh after 觀察；不要重複 SEARCH/COMMIT_SEARCH，也不要盲點結果。");
        }

        return observed
                .put("searchTransaction", "QUERY_ENTERED")
                .put("taskState", "IN_PROGRESS")
                .put("completionEvidence", "SEARCH_QUERY_TYPED_NO_RESULT_EVIDENCE")
                .put("instruction",
                        "搜尋文字已確認輸入，但尚未觀察到結果且沒有可用提交鍵。依 fresh after 判斷 live-filter 結果；若沒有，回報目前卡點，不要宣稱搜尋完成。");
    }

    /**
     * Current-chat SEND boundary.
     *
     * Crew never resolves or verifies a recipient name. The user chooses the
     * chat by opening it; Runtime only proves that the current screen exposes a
     * non-search message composer and a semantic Send surface.
     */
    private JSONObject verifyCurrentChatOnScreen()
            throws Exception {
        JSONObject semantic = phoneRuntimeExecutor.get("/semantic_screen");
        if (semantic == null || !semantic.optBoolean("success", false)) {
            return runtimeBlocked(
                    "CURRENT_CHAT_UNAVAILABLE",
                    "Runtime 目前無法讀取聊天畫面；這不是收件人或隱私限制。");
        }

        JSONArray elements = semantic.optJSONArray("elements");
        if (elements == null || elements.length() == 0) {
            return runtimeBlocked(
                    "CURRENT_CHAT_NOT_VERIFIED",
                    "目前沒有足夠的 Accessibility 結構證明這是聊天畫面。");
        }

        boolean composerFound = false;
        boolean composerLooksChatLike = false;
        boolean sendControlVisible = false;

        for (int i = 0; i < elements.length(); i++) {
            JSONObject element = elements.optJSONObject(i);
            if (element == null || element.optBoolean("sensitive", false)) {
                continue;
            }

            String role = element.optString("role", "");
            String label = element.optString("label", "");
            String hint = element.optString("semanticHint", "");
            String viewId = element.optString("viewId", "");
            String metadata = label + " " + hint + " " + viewId;

            if ("send".equalsIgnoreCase(hint)
                    || UserActionScope.looksLikeSendTarget(metadata)) {
                sendControlVisible = true;
            }

            if (!element.optBoolean("editable", false)
                    && !"text_field".equals(role)) {
                continue;
            }
            if (isSearchLikeMessagingField(element)) continue;

            composerFound = true;
            if (looksLikeChatComposer(element)) {
                composerLooksChatLike = true;
            }
        }

        if (!composerFound
                || (!composerLooksChatLike && !sendControlVisible)) {
            return runtimeBlocked(
                    "CURRENT_CHAT_NOT_VERIFIED",
                    "目前畫面尚未證明是可傳訊息的聊天室。Crew 不會搜尋或猜聊天對象；請停留在聊天視窗。");
        }

        return new JSONObject()
                .put("success", true)
                .put("currentChatVerified", true)
                .put("verificationSource", "ACCESSIBILITY_CURRENT_SCREEN");
    }

    private boolean isSearchLikeMessagingField(JSONObject element) {
        if (element == null) return false;
        String metadata = TextMatch.caseFold(
                element.optString("semanticHint", "") + " "
                        + element.optString("label", "") + " "
                        + element.optString("viewId", ""));
        return metadata.contains("search")
                || metadata.contains("query")
                || metadata.contains("filter")
                || metadata.contains("搜尋")
                || metadata.contains("搜索")
                || metadata.contains("查找");
    }

    private boolean looksLikeChatComposer(JSONObject element) {
        if (element == null) return false;
        String metadata = TextMatch.caseFold(
                element.optString("label", "") + " "
                        + element.optString("semanticHint", "") + " "
                        + element.optString("viewId", ""));
        return metadata.contains("message")
                || metadata.contains("chat")
                || metadata.contains("composer")
                || metadata.contains("reply")
                || metadata.contains("訊息")
                || metadata.contains("消息")
                || metadata.contains("回覆")
                || metadata.contains("回复")
                || metadata.contains("輸入訊息")
                || metadata.contains("输入消息");
    }

    private JSONObject delegatedSessionRequiredResult() {
        JSONObject required = runtimeBlocked(
                "DELEGATED_SESSION_REQUIRED",
                "目前沒有單次 SEND authorization 或 task-scoped delegated chat lease。若使用者的當前目標是持續代聊、等待對方回覆後繼續處理，立刻呼叫 start_conversation_loop 一次，成功後再重試 send_text；不要要求使用者重複說『授權』。若使用者從未要求送訊息或代聊，則不要送。");
        try {
            required.put("taskState", "IN_PROGRESS")
                    .put("recoverable", true)
                    .put(
                            "nextRequirement",
                            "START_CONVERSATION_LOOP_IF_CURRENT_GOAL_IS_DELEGATED_CHAT");
        } catch (Exception ignored) {}
        return required;
    }

    private JSONObject sendTextToPhone(JSONObject args) throws Exception {
        String text = args == null ? "" : args.optString("text", "");
        AgentTaskRecord activeTask = agentTaskCoordinator.active();
        String activeTaskId =
                activeTask == null ? "" : activeTask.taskId;
        boolean loopSend =
                conversationLoopRecipe.canSend()
                        && delegatedSendLease.canSend(activeTaskId);
        LiveTurnCoordinator.FinalizedTurn finalized =
                liveTurnCoordinator.latest();

        // Weak Live models sometimes mistake "在聊天框打字" for SEND because
        // the destination is a messaging app. Runtime owns this distinction:
        // explicit type-only intent is a reversible draft action. Preserve the
        // model-generated exact text, but suppress submission entirely.
        if (!loopSend
                && !text.isEmpty()
                && finalized.generation == userIntentGeneration
                && SendAuthorization.isExplicitTypeOnlyRequest(
                        finalized.text)) {
            return executeTypeOnlyFromSendMisroute(text);
        }

        if (!loopSend && !userActionScope.canSend()) {
            ensureSendAuthorizationFromFinalized(finalized, args);
        }

        // Duplicate suppression is a commit concern, not a TYPE concern.
        if (!loopSend && userActionScope.isMessageCommitDispatched()) {
            return new JSONObject()
                    .put("success", true)
                    .put("action", "SEND_CURRENT")
                    .put("sendMode", "ALREADY_DISPATCHED")
                    .put("stepResult", "STEP_OK")
                    .put("taskState", "DONE")
                    .put("completionEvidence", "COMMIT_ALREADY_DISPATCHED")
                    .put("instruction",
                            "這一輪 SEND 已經 dispatch；不要再次送出。草稿操作本身不受此限制。");
        }

        boolean delegatedSendAuthorized =
                ConversationLoopPolicy.hasDelegatedSendAuthority(
                        loopSend, userActionScope.canSend());
        if (!delegatedSendAuthorized) {
            return delegatedSessionRequiredResult();
        }

        // Preparation stays reversible. If send_text carries new text, insert
        // the draft first; a TYPE failure does NOT consume SEND permission.
        if (!text.isEmpty()) {
            JSONObject typed = phoneRuntimeExecutor.typeText(text);
            workingContext.recordAction(
                    "type_for_send",
                    typed.optBoolean("success", false) ? "submitted" : "failed");

            if (!typed.optBoolean("success", false)) {
                JSONObject failure = new JSONObject()
                        .put("success", false)
                        .put("action", "SEND_CURRENT")
                        .put("stage", "TYPE")
                        .put("error", typed.optString("error", "TYPE_FAILED"))
                        .put("textLength", text.length())
                        .put("sendMode", "TYPE_THEN_SEND_CURRENT")
                        .put("taskState", "IN_PROGRESS")
                        .put("completionEvidence", "DRAFT_TYPE_FAILED")
                        .put("instruction",
                                "草稿尚未輸入成功；SEND 尚未 dispatch。可以重新聚焦或改用其他 TYPE 方法，但不要假裝已送出。");
                workingContext.recordAction("type_for_send", "failed");
                if (loopSend) {
                    stopConversationDelegation("TYPE_FAILED");
                    failure.put("conversationLoop", "STOPPED");
                }
                return failure;
            }
        }

        boolean targetVerified = false;
        boolean targetVerificationRequired = true;

        JSONObject chatVerification = verifyCurrentChatOnScreen();
        if (!chatVerification.optBoolean("success", false)) {
            if (loopSend) {
                stopConversationDelegation(
                        "CURRENT_CHAT_VERIFICATION_FAILED");
                chatVerification.put("conversationLoop", "STOPPED");
            }
            return chatVerification.put(
                    "instruction",
                    "草稿可以保留，但目前畫面不是可驗證的聊天視窗，因此不送出。");
        }
        targetVerified = true;

        CommitGuard.Result commitDecision = CommitGuard.evaluate(
                delegatedSendAuthorized,
                !loopSend && userActionScope.isMessageCommitDispatched(),
                targetVerificationRequired,
                targetVerified,
                false);
        if (!commitDecision.allowed()) {
            if (commitDecision.decision
                    == CommitGuard.Decision.SUPPRESS_DUPLICATE) {
                return new JSONObject()
                        .put("success", true)
                        .put("action", "SEND_CURRENT")
                        .put("sendMode", "ALREADY_DISPATCHED")
                        .put("stepResult", "STEP_OK")
                        .put("taskState", "DONE")
                        .put("completionEvidence", commitDecision.code);
            }
            return runtimeBlocked(
                    commitDecision.code,
                    "CommitGuard 未允許 SEND；草稿仍可編輯，但不得提交。");
        }

        PerformanceMetrics.recordTextRouteSend();

        // This is the irreversible edge. Mark it BEFORE bridge dispatch so an
        // ambiguous bridge/network result can never cause a blind duplicate.
        if (!loopSend) {
            userActionScope.markMessageCommitDispatched();
        }

        JSONObject reply = phoneRuntimeExecutor.post("/send_current", new JSONObject());
        JSONObject sendVerification = reply.optJSONObject("verification");
        Log.i(TAG, "RuntimeSend SEND_CURRENT_RESULT success="
                + reply.optBoolean("success", false)
                + " stage=" + reply.optString("stage", "")
                + " submitMethod=" + reply.optString("submitMethod", "")
                + " verification=" + (sendVerification == null ? "" : sendVerification.optString("state", ""))
                + " composerCleared=" + (sendVerification != null && sendVerification.optBoolean("composerCleared", false))
                + " conversationChanged=" + (sendVerification != null && sendVerification.optBoolean("conversationChanged", false))
                + " matchingMessageAppeared=" + (sendVerification != null && sendVerification.optBoolean("matchingMessageAppeared", false))
                + " error=" + reply.optString("error", ""));
        reply.put("sendMode",
                text.isEmpty() ? "CURRENT_COMPOSER" : "TYPE_THEN_SEND_CURRENT");
        if (!text.isEmpty()) {
            reply.put("textLength", text.length());
        }

        if (!reply.optBoolean("success", false)) {
            String stage = reply.optString("stage", "UNKNOWN");
            String detail = reply.optString("error", "SEND_FAILED");
            reportStage("訊息未送出：" + stage + " · " + detail);
            reply.put("instruction",
                    "Runtime 沒有確認送出；不要重送，等待使用者下一個指令。");
        }

        workingContext.recordAction(
                "send_current",
                reply.optBoolean("success", false) ? "submitted" : "failed");

        if (loopSend) {
            if (!reply.optBoolean("success", false)) {
                stopConversationDelegation("SEND_FAILED");
                reply.put("conversationLoop", "STOPPED")
                        .put("instruction",
                                "持續對話送出失敗，Runtime 已停止 loop，避免自動重試造成重複訊息。");
                return reply;
            }

            String baseline = "";
            try {
                JSONObject semantic =
                        phoneRuntimeExecutor.get("/semantic_screen");
                if (semantic != null
                        && semantic.optBoolean("success", false)) {
                    baseline = semantic.optString("fingerprint", "");
                }
            } catch (Exception ignored) {}

            boolean leaseKeepWaiting =
                    delegatedSendLease.recordSend(activeTaskId);
            boolean loopKeepWaiting =
                    conversationLoopRecipe.markSent(baseline);
            boolean keepWaiting =
                    leaseKeepWaiting && loopKeepWaiting;
            if (keepWaiting) {
                workingContext.setPendingTask("CONVERSATION_LOOP_WAIT");
                setConversationWaitingVisual(true);
                reply.put("taskState", "WAITING_BACKGROUND")
                        .put("conversationLoop", "WAITING_FOR_MESSAGE")
                        .put("loopStatus", conversationLoopStatusJson())
                        .put("instruction",
                                "訊息已送出。Runtime 已接手等待下一個聊天室 Accessibility 事件；不要輪詢、不要再次 send_text，直到 Runtime 喚醒。");
                armConversationLoopWaitAsync();
            } else {
                stopConversationDelegation("DELEGATED_REPLY_LIMIT_REACHED");
                reply.put("conversationLoop", "STOPPED")
                        .put("loopStatus", conversationLoopStatusJson())
                        .put("message",
                                "已達持續對話回覆上限，Runtime 自動停止。");
            }
        }

        return reply;
    }

    private JSONObject pressKey(JSONObject args) throws Exception {
        String key = args.optString("key", "").toUpperCase();
        JSONObject reply = phoneRuntimeExecutor.pressKey(key);
        workingContext.recordAction(
                "key:" + key,
                reply.optBoolean("success", false)
                        ? "submitted" : "failed");
        return observationVerificationController.autoObserveAfterMutation(reply, "press_key");
    }

    private JSONObject takePhoto(JSONObject args) throws Exception {
        String camera = args == null
                ? "BACK"
                : args.optString("camera", "BACK").trim().toUpperCase(Locale.ROOT);
        String purpose = args == null
                ? "CAPTURE"
                : args.optString("purpose", "CAPTURE").trim().toUpperCase(Locale.ROOT);
        JSONObject reply =
                phoneRuntimeExecutor.takePhoto(camera, purpose);
        workingContext.recordAction(
                "take_photo:"
                        + camera.toLowerCase(Locale.ROOT)
                        + ":"
                        + purpose.toLowerCase(Locale.ROOT),
                reply.optBoolean("success", false)
                        ? ("INSPECT".equals(purpose)
                                ? "evidence_ready"
                                : "verified")
                        : "failed");
        return reply;
    }

    /** Explicitly commits the currently focused search field via the IME key. */
    private JSONObject commitSearch() throws Exception {
        if (userActionScope.shouldSuppressSearchCommit()) {
            String phase = userActionScope.modelSearchPhase();
            JSONObject suppressed = new JSONObject()
                    .put("success", true)
                    .put("stepResult", "STEP_OK")
                    .put("action", "SEARCH_COMMIT")
                    .put("duplicateSuppressed", true)
                    .put("searchTransaction", phase)
                    .put("taskState", "IN_PROGRESS")
                    .put("completionEvidence",
                            "SEARCH_COMMIT_ALREADY_DISPATCHED");
            if ("RESULTS_OBSERVED".equals(phase)
                    || "RESULT_SELECTED".equals(phase)) {
                suppressed.put("nextRequirement", "CONTINUE_GOAL")
                        .put("instruction",
                                "這一輪搜尋結果已經可用；不要再次提交搜尋，直接繼續目前目標。");
            } else {
                suppressed.put("nextRequirement", "INSPECT_UI")
                        .put("instruction",
                                "這一輪搜尋提交已經送出；不要再次 COMMIT_SEARCH，先依目前畫面確認結果。");
            }
            return suppressed;
        }

        JSONObject reply = phoneRuntimeExecutor.post("/commit_search", new JSONObject());
        workingContext.recordAction("search_commit",
                reply.optBoolean("success", false) ? "submitted" : "failed");
        if (reply.optBoolean("success", false)) {
            if (reply.optBoolean("resultsObserved", false)) {
                userActionScope.markSearchResultsObserved();
            } else {
                userActionScope.markSearchCommitted();
            }
        }
        if (!reply.optBoolean("success", false)) {
            reply.put("instruction",
                    "目前沒有可確認的搜尋輸入框或搜尋鍵；不要改點搜尋結果，請先回到搜尋欄。" );
        } else if (!reply.optBoolean("resultsObserved", false)) {
            reply.put("taskState", "IN_PROGRESS")
                    .put("completionEvidence",
                            "SEARCH_COMMIT_DISPATCHED_RESULTS_NOT_CONFIRMED")
                    .put("instruction",
                            "Search/Enter 已送出，但結果尚未被 Runtime 觀察到。請等待畫面變化；不要再次提交搜尋。");
        }
        return observationVerificationController.autoObserveAfterMutation(reply, "commit_search");
    }








    private void sendToolResponse(String id, String name, JSONObject result) throws Exception {
        boolean shadowSuccess = result != null && result.optBoolean("success", false);
        String shadowCode = result == null ? "NO_RESULT" : result.optString("error", "");
        if (shadowCode.isEmpty() && result != null) {
            shadowCode = result.optString("stepResult", shadowSuccess ? "OK" : "FAILED");
        }
        String shadowFingerprint = result == null ? "" : result.optString("fingerprint", "");
        shadowAgentRuntime.onToolResult(
                id, name, shadowSuccess, shadowCode, shadowFingerprint);
        recordCoachResponseObservation(name, result);
        HelperCoachRuntimePolicy.Advice coachAdvice = id == null ? null
                : internalCoachAdviceByToolId.remove(id);
        if (coachAdvice != null) {
            recordCoachActionResult(coachAdvice, null, null, result);
        }
        if (id != null && internalCoachToolIds.remove(id)) {
            // Pocket suggestions use the same Runtime executor and task ledger,
            // but they do not correspond to a Gemini functionCall ID.
            return;
        }
        if (deckRuntimeController.hasActiveDeck()
                && name.contains("deck")) {
            result.put("modeInstructions", LivePrompt.DECK);
        }

        // Keep the complete Runtime result for logs/task history, but give Live
        // only a stable phone-control contract plus a compact goal-progress
        // projection. Fingerprints, authorization state and other debug fields
        // remain Runtime-internal.
        JSONObject progressContext = workingContext.toProgressJson();
        String memoryPackage =
                progressContext.optString("currentApp", "");
        JSONObject afterForMemory =
                result == null ? null : result.optJSONObject("after");
        if (afterForMemory != null
                && !afterForMemory.optString("package", "").trim().isEmpty()) {
            memoryPackage =
                    afterForMemory.optString("package", "").trim();
        }

        AgentTaskRecord refinedMemoryTask =
                agentTaskCoordinator.activeRunning();
        RefinedMemoryStore.Selection refinedSelection = null;
        JSONArray refinedMemory = new JSONArray();
        String goalIntent =
                progressContext.optString("goalIntent", "");
        if (refinedMemoryTask != null
                && !goalIntent.isEmpty()) {
            RefinedMemoryStore.Selection candidate =
                    refinedMemoryStore.selectForModel(
                            goalIntent,
                            memoryPackage,
                            refinedMemoryTask.recipeStartPackage,
                            2);
            if (!candidate.isEmpty()
                    && !refinedMemoryUseTrace.alreadyInjected(
                            refinedMemoryTask.taskId,
                            candidate.ids)) {
                refinedSelection = candidate;
                refinedMemory = candidate.modelLines;
                progressContext.put(
                        "refinedMemory",
                        refinedMemory);
            }
        }

        String searchPhase = userActionScope.modelSearchPhase();
        if (!searchPhase.isEmpty()) {
            JSONObject searchProgress =
                    new JSONObject().put("phase", searchPhase);
            String continuation =
                    userActionScope.searchContinuation();
            if (continuation != null
                    && continuation.matches("[A-Z0-9:_-]{1,64}")) {
                searchProgress.put(
                        "continuation",
                        continuation);
            }
            progressContext.put("search", searchProgress);
        }
        final JSONObject modelResult =
                ModelToolResponseAdapter.forModel(
                        name, result, progressContext);
        // Every dual-engine intent has an explicit completion contract, but
        // only the foreground Live + Runtime may perform and verify actions.
        // Think is asynchronous, has no phone tools, and cannot override this.
        AgentTaskRecord supervisorTask = agentTaskCoordinator.activeRunning();
        if (liveModel.usesBackgroundPlanner()
                && supervisorTask != null
                && supervisorTask.intentGeneration == userIntentGeneration
                && !goalIntent.isEmpty()) {
            backgroundThinkingPlanner.onToolOutcome(
                    userIntentGeneration, goalIntent, name, result);
            JSONObject contract = new JSONObject()
                    .put("source", "runtime_verified_goal")
                    .put("completionRequirement",
                            DualEngineSupervisorPolicy.completionRequirement(goalIntent))
                    .put("actionAuthority", "Live executor via Runtime only")
                    .put("planAuthority", "Think advice is optional, never executable");
            if (ContextPayloadBudget.utf8Bytes(modelResult.toString())
                    + ContextPayloadBudget.utf8Bytes(contract.toString()) + 26
                    <= ContextPayloadBudget.toolBudget(name)) {
                modelResult.put("supervisor", contract);
            }
        }
        // Optional and only once per current intent. Never sacrifice current
        // screen evidence or exceed the existing model-facing byte budget.
        // Runtime goal.next/requiredTool and action verification always win.
        if ("phone_action".equals(name) || "inspect_ui".equals(name)) {
            JSONObject plan = backgroundThinkingPlanner.peekIfReady(
                    userIntentGeneration, goalIntent);
            JSONObject goalJson = modelResult.optJSONObject("goal");
            if (plan != null && goalJson != null
                    && !"FINISH".equals(goalJson.optString("next"))
                    && !"DONE".equals(goalJson.optString("state"))) {
                int projected = ContextPayloadBudget.utf8Bytes(
                        modelResult.toString())
                        + ContextPayloadBudget.utf8Bytes(plan.toString()) + 24;
                if (projected <= ContextPayloadBudget.toolBudget(name)) {
                    modelResult.put("thinkingAdvice", plan);
                    backgroundThinkingPlanner.markDelivered(userIntentGeneration);
                }
            }
        }
        // Error-only nudge; ordinary successful calls incur zero extra model
        // requests or additional diagnostic payload.
        if (!shadowSuccess
                && !"inspect_runtime_trace".equals(name)
                && !"get_recovery_options".equals(name)
                && result != null
                && !result.optBoolean("needsUser", false)) {
            modelResult.put("runtimeDiagnosis",
                    "Use inspect_runtime_trace to check current evidence; "
                            + "use get_recovery_options only if a safe retry "
                            + "is justified. Never bypass Runtime.");
        }
        JSONObject modelAction = modelResult.optJSONObject("action");
        if (modelAction != null) {
            workingContext.recordModelStep(
                    modelAction.optString("type", ""),
                    modelAction.optString("target", ""),
                    modelAction.optString("effect", ""));
        }
        int coreModelBytes =
                ContextPayloadBudget.utf8Bytes(modelResult.toString());

        JSONObject appPlaybook =
                result == null ? null : result.optJSONObject("appPlaybook");
        if (appPlaybook != null && appPlaybook.length() > 0) {
            modelResult.put("appPlaybook", appPlaybook);
        }

        JSONArray responses =
                toolCallDispatcher.expandResponses(id, name, modelResult);
        String payload = new JSONObject()
                .put("toolResponse", new JSONObject()
                        .put("functionResponses", responses))
                .toString();

        int rawBytes = ContextPayloadBudget.utf8Bytes(
                result == null ? "" : result.toString());
        int modelBytes =
                ContextPayloadBudget.utf8Bytes(modelResult.toString());
        int progressBytes =
                ContextPayloadBudget.utf8Bytes(progressContext.toString());
        JSONObject projectedContext =
                modelResult.optJSONObject("context");
        JSONArray injectedRefinedMemory =
                projectedContext == null
                        ? null
                        : projectedContext.optJSONArray(
                                "refinedMemory");
        int refinedMemoryBytes =
                ContextPayloadBudget.utf8Bytes(
                        injectedRefinedMemory == null
                                ? ""
                                : injectedRefinedMemory.toString());
        int refinedMemoryCount =
                injectedRefinedMemory == null
                        ? 0
                        : injectedRefinedMemory.length();
        int screenItemsBefore =
                sourceScreenItemCount(result);
        int screenItemsAfter =
                projectedScreenItemCount(modelResult);
        int playbookBytes = ContextPayloadBudget.utf8Bytes(
                appPlaybook == null ? "" : appPlaybook.toString());
        int outboundBytes =
                ContextPayloadBudget.utf8Bytes(payload);

        contextPayloadAudit.logTool(
                userIntentGeneration,
                name,
                rawBytes,
                modelBytes,
                progressBytes,
                playbookBytes,
                outboundBytes);
        contextPayloadAudit.logBudget(
                "tool:" + name,
                coreModelBytes,
                ContextPayloadBudget.toolBudget(name));
        if (playbookBytes > 0) {
            contextPayloadAudit.logBudget(
                    "app_playbook",
                    playbookBytes,
                    ContextPayloadBudget.APP_PLAYBOOK_BYTES);
        }
        if (refinedMemoryBytes > 0) {
            contextPayloadAudit.logBudget(
                    "refined_memory",
                    refinedMemoryBytes,
                    ContextPayloadBudget.REFINED_MEMORY_BYTES);
        }

        if (!liveConnection.isAvailable()
                || !liveConnection.send(payload)) {
            CrewDebugTrace.record("TOOL_RESPONSE_FAILED", userIntentGeneration,
                    id, name, "NONE", "SOCKET_CLOSED");
            throw new Exception("工具結果無法傳回 Gemini");
        }
        LivePipelineDiagnostic.onToolResponse();
        String diagnosticCode = result == null ? "FAILED"
                : result.optBoolean("success", false) ? "SENT"
                : result.optString("verificationCode",
                        result.optString("error", "FAILED"));
        // Only a successfully delivered result becomes a model-visible
        // diagnosis. Raw error text is reduced to a fixed enum by the policy.
        liveSelfDiagnosis.toolResponse(id, userIntentGeneration,
                shadowSuccess, diagnosticCode);
        if (result != null && result.optBoolean("blockedByRuntime", false)) {
            CrewDebugTrace.record("RUNTIME_GATE", userIntentGeneration,
                    id, name, "NONE", diagnosticCode);
        }
        JSONArray delivered = responses;
        for (int i = 0; i < delivered.length(); i++) {
            JSONObject recipient = delivered.optJSONObject(i);
            if (recipient == null) continue;
            CrewDebugTrace.record("TOOL_RESPONSE", userIntentGeneration,
                    recipient.optString("id", ""),
                    recipient.optString("name", name),
                    "NONE", diagnosticCode);
        }

        if (refinedSelection != null
                && refinedMemoryTask != null
                && refinedMemoryCount > 0) {
            java.util.ArrayList<String> actualIds =
                    new java.util.ArrayList<String>();
            int count = Math.min(
                    refinedMemoryCount,
                    refinedSelection.ids.size());
            for (int i = 0; i < count; i++) {
                actualIds.add(refinedSelection.ids.get(i));
            }
            refinedMemoryUseTrace.record(
                    refinedMemoryTask.taskId,
                    refinedMemoryTask.intentGeneration,
                    actualIds,
                    System.currentTimeMillis());
            refinedMemoryStore.recordUsed(
                    refinedMemoryTask.taskId,
                    goalIntent,
                    actualIds);
        }
        RefinedMemoryUseTrace.Snapshot memoryTrace =
                refinedMemoryUseTrace.snapshot();
        int currentTaskInjectionCount =
                refinedMemoryTask != null
                        && refinedMemoryTask.taskId.equals(
                                memoryTrace.taskId)
                                ? memoryTrace.injectionCount
                                : 0;
        contextPayloadAudit.logRefinedMemory(
                userIntentGeneration,
                refinedMemoryBytes,
                refinedMemoryCount,
                currentTaskInjectionCount,
                screenItemsBefore,
                screenItemsAfter);
    }

    private static int sourceScreenItemCount(JSONObject result) {
        if (result == null) return 0;
        JSONObject source = result.optJSONObject("after");
        if (source == null) source = result.optJSONObject("screen");
        if (source == null) source = result;
        JSONArray items = source.optJSONArray("items");
        return items == null ? 0 : items.length();
    }

    private static int projectedScreenItemCount(JSONObject modelResult) {
        if (modelResult == null) return 0;
        JSONObject screen = modelResult.optJSONObject("screen");
        if (screen == null) return 0;
        JSONArray items = screen.optJSONArray("items");
        return items == null ? 0 : items.length();
    }














    // Voice-turn tuning: preserve natural Mandarin pauses and enough onset context.
    // Change these only with recorded A/B evidence from a real device.
    private static final int SERVER_VAD_PREFIX_PADDING_MS = 120;
    private static final int SERVER_VAD_SILENCE_DURATION_MS = 700;

    // 0101: while Gemini is audibly speaking, keep a tiny Android-side admission
    // gate in front of server VAD. Runtime does NOT decide the turn and does NOT
    // call triggerLocalInterruption(); it only withholds likely speaker echo until
    // several consecutive frames look like close-range human speech. Gemini
    // remains the authoritative interruption/turn detector once audio is admitted.
    // 0121: residual playback/room noise can occasionally look speech-like for
    // one or two frames. When output is still audible, require a lower-ZCR voiced
    // component as well as persistence before allowing Gemini to interrupt.



    /** 0099 hot-path encoding retained; 0101 reuses it for buffered barge-in frames. */






    private void reportStage(String text) { stage = text; listener.onStatus(text); Log.d(TAG, text); }
    private synchronized void fail(String message, Throwable error) {
        if (!running) return;
        CrewDebugTrace.record("TRANSPORT_ERROR", userIntentGeneration,
                "", "NONE", "NONE", "SOCKET_FAILURE");
        contextPayloadAudit.flushTurn();
        stopConversationDelegation("LIVE_SESSION_FAILED");
        if (error != null) Log.e(TAG, message, error); else Log.e(TAG, message);
        running = false;
        interruptionHandler.removeCallbacks(clearInterruptedFallback);
        liveAudioController.stop(); listener.onStopped(message);
    }

}
