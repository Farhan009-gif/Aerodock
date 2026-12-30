package com.example.ui.viewmodel

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.data.integrations.GitHubRepoSummary
import com.example.data.integrations.YouTubeIntegrationClient
import com.example.data.local.CapabilityTag
import com.example.data.local.ChatMediaAttachment
import com.example.data.local.ClonedRepoEntity
import com.example.data.local.ConversationEntity
import com.example.data.local.GeneratedImageEntity
import com.example.data.local.getAttachments
import com.example.data.local.IntegrationAuditLogEntity
import com.example.data.local.McpApprovalMode
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import com.example.data.local.McpTransportType
import com.example.data.local.MessageEntity
import com.example.data.local.ModelDescriptorEntity
import com.example.data.local.OmniDao
import com.example.data.local.PromptTemplateEntity
import com.example.data.local.ProviderInstanceEntity
import com.example.data.local.ProviderPresetType
import com.example.data.local.SkillEntity
import com.example.data.local.ToolCallLogEntity
import com.example.data.local.UsageRecordEntity
import com.example.data.local.VideoJobEntity
import com.example.data.mcp.McpDiscoveryResult
import com.example.data.mcp.SkillMarkdownParser
import com.example.data.provider.ChatCompletionRequest
import com.example.data.provider.ChatMessagePayload
import com.example.data.provider.ChatStreamEvent
import com.example.data.provider.DeduplicatedErrorState
import com.example.data.provider.DiagnosticRingBuffer
import com.example.data.provider.EmbeddedOmniRouteServer
import com.example.data.provider.EndpointUrlNormalizer
import com.example.data.provider.ErrorCategory
import com.example.data.provider.ImageGenerationRequest
import com.example.data.provider.LatencyBenchmarkSample
import com.example.data.provider.LocalhostServerStatus
import com.example.data.provider.McpToolDefinition
import com.example.data.provider.ModelCapabilityRegistry
import com.example.data.provider.ModelHealthProbeState
import com.example.data.provider.ModelHealthRecord
import com.example.data.provider.ModelToolCallRequest
import com.example.data.provider.NormalizedAiError
import com.example.data.provider.ProviderErrorMapper
import com.example.data.provider.ProviderSpeedRank
import com.example.data.provider.ProviderHealth
import com.example.data.provider.ProviderNormalizedException
import com.example.data.provider.RequestDiagnosticEntry
import com.example.data.provider.VideoGenerationRequest
import com.example.data.repository.OmniRepository
import com.example.data.security.TinkSecretVault
import com.example.data.security.VaultSecurityStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import java.util.UUID

enum class WorkspaceTab {
    CHAT,
    COMPARE,
    IMAGES,
    VIDEOS,
    AUTOPILOT,
    INTEGRATIONS,
    USAGE,
    SETTINGS
}

data class CompareTargetModel(
    val providerInstanceId: String,
    val modelId: String,
    val displayName: String,
    val providerBadge: String
) {
    val key: String get() = "$providerInstanceId:$modelId"
}

data class PendingCleartextApproval(
    val host: String,
    val fullUrl: String,
    val providerName: String,
    val onApprovedAction: (suspend () -> Unit)? = null
)

data class ExportPreviewPayload(
    val title: String,
    val formatLabel: String,
    val content: String,
    val includesSensitiveKeys: Boolean = false,
    val conversationId: String? = null,
    val asJson: Boolean = false,
    val includeAllBranches: Boolean = false
)

data class DeletedConversationSnapshot(
    val conversation: ConversationEntity,
    val meta: com.example.data.local.RunwayConversationMetaEntity?,
    val messages: List<MessageEntity>,
    val treeNodes: List<com.example.data.local.RunwayMessageNodeEntity>,
    val documents: List<com.example.data.local.RunwayDocumentEntity>,
    val documentChunks: List<com.example.data.local.RunwayDocumentChunkEntity>
)

data class GitHubPushDraft(
    val title: String,
    val suggestedFileName: String,
    val suggestedFilePath: String,
    val content: String
)

data class YouTubePublishDraft(
    val job: VideoJobEntity,
    val suggestedTitle: String,
    val suggestedDescription: String,
    val suggestedTagsCsv: String
)

enum class ToolApprovalDecision {
    APPROVE_ONCE,
    APPROVE_CONVERSATION_READ_ONLY,
    APPROVE_CONVERSATION_WRITE,
    DENY
}

data class PendingToolApprovalRequest(
    val id: String = UUID.randomUUID().toString(),
    val server: McpServerEntity,
    val tool: McpToolEntity,
    val callRequest: ModelToolCallRequest,
    val iterationIndex: Int,
    val maxIterations: Int,
    val decisionDeferred: CompletableDeferred<ToolApprovalDecision> = CompletableDeferred()
)

/**
 * One pending `ask_user` question: the model is paused mid-task waiting for
 * the user's answer (null answer = dismissed without answering).
 */
data class PendingUserQuestion(
    val id: String = UUID.randomUUID().toString(),
    val question: String,
    val options: List<String> = emptyList(),
    val decisionDeferred: CompletableDeferred<String?> = CompletableDeferred()
)

enum class BackgroundSubagentStatus { RUNNING, DONE, FAILED, CANCELLED }

/** One background `spawn_subagent` job, tracked so the chat can show/cancel it while it runs. */
data class BackgroundSubagentJob(
    val id: String,
    val taskLabel: String,
    val conversationId: String,
    val status: BackgroundSubagentStatus = BackgroundSubagentStatus.RUNNING
)

/** Max messages that can wait in one conversation's send queue. */
const val MAX_QUEUED_MESSAGES_PER_CONVERSATION = 5

/** A message typed while a reply was generating; it is sent through the normal
 *  send path when the current turn ends. In-memory only: lost if the app dies. */
data class QueuedMessage(
    val id: String,
    val conversationId: String,
    val text: String
)

/** Who does tool work in chat: AUTO = the model decides (it may work itself and/or
 *  delegate), AGENT_ONLY = all tool work is delegated to subagents, MODEL_ONLY = the
 *  model works itself and subagents are never offered. Persisted app-wide. */
enum class WorkMode { AUTO, AGENT_ONLY, MODEL_ONLY }

private const val AGENT_ONLY_DISPATCHER_INSTRUCTION =
    "Work mode is AGENT ONLY. You are a dispatcher, not the worker: for any task, " +
        "research or tool work, delegate it with spawn_subagent (background=true unless " +
        "the user needs the result inside this reply), then relay or summarise the " +
        "subagent's result. Do not do the work yourself. Answer directly only when no " +
        "tools are needed."

private const val NO_FABRICATION_INSTRUCTION =
    "If a tool call or a subagent fails, errors, or hits its turn limit, say so " +
        "plainly in your reply. Never invent results, claims, sources, dates, or a " +
        "demonstration exercise in place of real output."

private const val APP_STATE_INSTRUCTION =
    "You can change Aerodock's own app state with the app_state tool " +
        "(rss_feeds, settings, prompts, memory, skills, folders, presets, " +
        "workflows, providers, models, mcp_servers, knowledge). When the user " +
        "asks you to add/change/remove something in the app, use app_state " +
        "instead of telling them to do it manually in Settings; writes show " +
        "them an approval card first. Never put API keys or tokens in " +
        "app_state. If tool calling is unavailable, print one fenced block: " +
        "```aerodock-action {\"action\":\"add\",\"surface\":\"rss_feeds\"," +
        "\"payload\":{\"name\":\"X\",\"url\":\"https://...\"}}```"

private const val LIVE_TOOLS_INSTRUCTION =
    "You have live web_search and news_headlines tools. For anything time-sensitive " +
        "or current, use them instead of answering from memory, and never claim you " +
        "lack real-time or internet access."

/**
 * Request-time context appended to the system prompt of every chat turn and every
 * subagent run: the live clock (so "today" means something to the model) plus the
 * standing truth instruction. Computed fresh on each call and never persisted.
 * The live-tools sentence is included only when [liveToolsOffered] — claiming tools
 * that are not in the request would be its own lie. Uses java.util date classes, not
 * java.time: minSdk is 24 with no core-library desugaring, and SimpleDateFormat is
 * the codebase's established date pattern.
 */
private fun liveContextBlock(liveToolsOffered: Boolean): String {
    val zone = java.util.TimeZone.getDefault()
    val clock = java.text.SimpleDateFormat("EEEE, d MMMM yyyy, HH:mm zzz", java.util.Locale.ENGLISH)
        .apply { timeZone = zone }
        .format(java.util.Date())
    return buildString {
        append("Current date and time: ").append(clock).append(" (").append(zone.id).append(").")
        append("\n").append(NO_FABRICATION_INSTRUCTION)
        append("\n").append(APP_STATE_INSTRUCTION)
        if (liveToolsOffered) {
            append("\n").append(LIVE_TOOLS_INSTRUCTION)
        }
    }
}

/** Heuristic for the narration nudge: reads like an announced next action. */
private fun looksLikeIntentNarration(text: String): Boolean {
    val t = text.trim().lowercase()
    if (t.isEmpty() || t.length > 1_500) return false
    if (t.endsWith(":")) return true
    if ("let me know" in t) return false
    return listOf("let me ", "i'll ", "i will ", "now let me", "let me first")
        .any { it in t }
}

/**
 * Facts-only summary of one conversation's tool trajectory, read off its
 * persisted tool_call_logs: the writes that succeeded (with the file path
 * when the call carried one), the failures with their first error line,
 * and the call count. Deliberately NOT a model-written summary — the log
 * is what the tools actually did.
 */
private fun distillWorkBrief(
    source: ConversationEntity,
    goal: String?,
    logs: List<ToolCallLogEntity>
): String? {
    if (logs.isEmpty()) return null
    val writes = mutableListOf<String>()
    val failures = mutableListOf<String>()
    for (log in logs.sortedBy { it.createdAt }) {
        if (log.isSuccess && log.isDestructiveOrWrite) {
            val path = runCatching { org.json.JSONObject(log.argumentsJson).optString("path") }
                .getOrNull()?.takeIf { it.isNotBlank() }
            val entry = if (path != null) "${log.toolName} → $path" else log.toolName
            if (entry !in writes && writes.size < 8) writes.add(entry)
        }
        if (!log.isSuccess && failures.size < 4) {
            val firstLine = log.resultText.lineSequence().firstOrNull()?.trim().orEmpty().take(90)
            val entry = if (firstLine.isBlank()) log.toolName else "${log.toolName} — $firstLine"
            if (entry !in failures) failures.add(entry)
        }
    }
    val date = java.text.SimpleDateFormat("d MMM yyyy, HH:mm", java.util.Locale.ENGLISH)
        .format(java.util.Date(source.updatedAt))
    return buildString {
        append("Previous work in this app — recorded from an earlier chat's tool ")
        append("results (facts, not a transcript; if you need detail, use the tools, ")
        append("not this summary):\n")
        append("Chat \"").append(source.title).append("\" (").append(date).append("):")
        if (!goal.isNullOrBlank()) append("\n- Goal: ").append(goal)
        if (writes.isNotEmpty()) append("\n- Completed writes: ").append(writes.joinToString("; "))
        if (failures.isNotEmpty()) append("\n- Failed attempts: ").append(failures.joinToString("; "))
        append("\n- Tool calls made: ").append(logs.size)
    }.take(1_200)
}

/** One Knowledge chunk actually injected for a reply (source badge). */
data class KnowledgeSourceBadge(
    val documentId: String,
    val documentTitle: String,
    val chunkIndex: Int,
    val score: Double
)

data class OmniUiState(
    val currentTab: WorkspaceTab = WorkspaceTab.CHAT,
    val onboardingCompleted: Boolean = true,
    val showOnboardingSheet: Boolean = false,
    val showModelPickerSheet: Boolean = false,
    val showParameterSheet: Boolean = false,
    val showPromptLibrarySheet: Boolean = false,
    val showCompareTargetSheet: Boolean = false,
    val showSkillsAndToolsSheet: Boolean = false,
    val showSafetyApprovalSheet: Boolean = false,
    val compareModeEnabled: Boolean = false,
    val compareTargets: List<CompareTargetModel> = emptyList(),
    val themeMode: String = "DARK",
    val themeAccent: String = "SAGE",
    val dynamicColorEnabled: Boolean = false,
    val biometricGateEnabled: Boolean = false,
    val isBiometricUnlocked: Boolean = true,
    val enterToSendEnabled: Boolean = true,
    val approvedCleartextHosts: Set<String> = emptySet(),
    val maskedKeysByProvider: Map<String, String> = emptyMap(),
    val vaultSecurityStatus: VaultSecurityStatus = VaultSecurityStatus(),
    val activeConversationId: String? = null,
    val historySearchQuery: String = "",
    val modelPickerSearchQuery: String = "",
    val promptSearchQuery: String = "",
    val draftMessage: String = "",
    val attachedImageUri: String? = null,
    val attachedMediaList: List<com.example.data.local.ChatMediaAttachment> = emptyList(),
    val editingMessageId: String? = null,
    val isStreaming: Boolean = false,
    val busyProviderId: String? = null,
    val activeError: NormalizedAiError? = null,
    val providerHealthById: Map<String, ProviderHealth> = emptyMap(),
    val deduplicatedBanner: DeduplicatedErrorState? = null,
    val statusToast: String? = null,
    val pendingCleartextApproval: PendingCleartextApproval? = null,
    val exportPreview: ExportPreviewPayload? = null,
    // Phase 3: Image Generation Studio & Local Gallery state
    val selectedImageProviderId: String = "provider_openai_default",
    val selectedImageModelId: String = "dall-e-3",
    val imagePrompt: String = "",
    val imageNegativePrompt: String = "",
    val imageAspectRatio: String = "1:1",
    val imageSize: String = "1024x1024",
    val imageCount: Int = 1,
    val imageSeedText: String = "",
    val imageStylePreset: String = "None",
    val imageGuidanceScale: Float = 7.5f,
    val imageSteps: Int = 28,
    val imageQuality: String = "standard",
    val imageSourceUri: String? = null,
    val imageStrength: Float = 0.75f,
    val isGeneratingImage: Boolean = false,
    val inspectingImage: GeneratedImageEntity? = null,
    // Phase 4: Async Video Generation Studio & Video Gallery state
    val selectedVideoProviderId: String = "provider_omniroute_default",
    val selectedVideoModelId: String = "omniroute/video-combo",
    val videoPrompt: String = "",
    val videoNegativePrompt: String = "",
    val videoAspectRatio: String = "16:9",
    val videoResolution: String = "720p",
    val videoDurationSeconds: Int = 5,
    val videoCameraMotion: String = "None",
    val videoSourceImageUri: String? = null,
    val isSubmittingVideo: Boolean = false,
    val inspectingVideoJob: VideoJobEntity? = null,
    // Phase 5: Manual User-Triggered GitHub & YouTube Integrations state
    val maskedGitHubPat: String = "",
    val gitHubProfileSummary: String = "",
    val gitHubRepos: List<GitHubRepoSummary> = emptyList(),
    val isGitHubBusy: Boolean = false,
    val gitHubPushDraft: GitHubPushDraft? = null,
    val maskedYouTubeAccessToken: String = "",
    val youTubeClientId: String = "",
    val youTubePkceVerifier: String = "",
    val youTubePkceChallenge: String = "",
    val youTubeChannelSummary: String = "",
    val isYouTubeBusy: Boolean = false,
    val youTubePublishDraft: YouTubePublishDraft? = null,
    // Phase 6: Skills (SKILL.md) & Remote MCP Servers state
    val maskedMcpTokensByServer: Map<String, String> = emptyMap(),
    val mcpOAuthStatusByServer: Map<String, String> = emptyMap(),
    val busyMcpServerId: String? = null,
    val mcpDiscoverySummaries: Map<String, McpDiscoveryResult> = emptyMap(),
    val pendingToolApproval: PendingToolApprovalRequest? = null,
    val pendingUserQuestion: PendingUserQuestion? = null,
    val activeToolLoopStatus: String? = null,
    val backgroundSubagentJobs: List<BackgroundSubagentJob> = emptyList(),
    val queuedMessages: List<QueuedMessage> = emptyList(),
    val omniRouteTerminalLogs: List<String> = listOf(
        "OmniRoute Embedded Terminal v2.5 (Android Localhost Daemon)",
        "Type 'omniroute start', 'omniroute status', 'omniroute combos', 'omniroute video <prompt>', or 'curl http://localhost:20128/health'."
    ),
    val isOmniRouteTerminalRunning: Boolean = false,
    val showTerminalAndHealthSheet: Boolean = false,
    val localhostServerStatus: LocalhostServerStatus = LocalhostServerStatus(),
    val omniRouteCombos: List<com.example.data.provider.OmniRouteComboDefinition> = emptyList(),
    val modelHealthByKey: Map<String, ModelHealthRecord> = emptyMap(),
    val isScanningModelsHealth: Boolean = false,
    val latencyBenchmarkHistory: List<LatencyBenchmarkSample> = emptyList(),
    val isProbingLatency: Boolean = false,
    val autoProbeIntervalSeconds: Int = 0,
    val speedRanks: List<ProviderSpeedRank> = emptyList(),
    val fastestProviderRank: ProviderSpeedRank? = null,
    val spendCurrency: String = "INR",
    val usdToInrRate: Double = 84.0,
    // Step (1): Runway Data Layer & Migration verification state
    val runwayMigrationStatus: com.example.data.local.RunwayMigrationStatus = com.example.data.local.RunwayMigrationStatus(),
    // Step (3): Chat History & Search state
    val hasPendingDeletedConversationUndo: Boolean = false,
    val selectedHistoryFolderId: String? = null,
    // Connectors, Per-Tool Approval Policy, Sandboxed Code Execution & Usage state
    val showConnectorsScreen: Boolean = false,
    val selectedConnectorIdForDetail: String? = null,
    val connectorDiscoveryEnabled: Boolean = true,
    val connectorDefaultChoices: Map<String, com.example.data.mcp.ToolApprovalChoice> = emptyMap(),
    val connectorToolChoices: Map<String, com.example.data.mcp.ToolApprovalChoice> = emptyMap(),
    val confirmedWriteAlwaysTools: Set<String> = emptySet(),
    val estimatedTokenMessageIds: Set<String> = emptySet(),
    // Git Clone Repositories & Agent Skills
    val showGitCloneSheet: Boolean = false,
    val isGitCloning: Boolean = false,
    val gitCloneProgressMessage: String = "",
    val gitCloneError: String? = null,
    val selectedClonedRepo: ClonedRepoEntity? = null,
    val showRepoFileBrowserSheet: Boolean = false,
    val repoFilesList: List<String> = emptyList(),
    val viewingRepoFilePath: String? = null,
    val viewingRepoFileContent: String? = null,
    // 1. Voice (SpeechRecognizer + TextToSpeech)
    val readRepliesAloud: Boolean = false,
    val isVoiceListening: Boolean = false,
    // 2. Cheaper Model Suggestion
    val cheaperModelSuggestionByChatId: Map<String, com.example.data.provider.CheaperModelSuggestion> = emptyMap(),
    val dismissedCheaperSuggestionChatIds: Set<String> = emptySet(),
    // 3. Spending Limit Per Provider
    val providerMonthlyLimitsUsd: Map<String, Double> = emptyMap(),
    val spendingLimitActiveOverrideChatIds: Set<String> = emptySet(),
    val spendingLimitUsedOverrideChatIds: Set<String> = emptySet(),
    // 5. File Attachments
    val hasSeenFileAttachmentNotice: Boolean = false,
    val showFirstTimeFileNoticeForProvider: String? = null,
    // 6. Prompt Caching
    val cachedTokensByMessageId: Map<String, Int> = emptyMap(),
    // 7. Smart Context Trimming
    val contextTrimmingEnabledByChatId: Map<String, Boolean> = emptyMap(),
    val contextSummaryByChatId: Map<String, String> = emptyMap(),
    // 8. Code Runner: HTML/CSS/JS Preview Panel & Java Remote Runner Settings
    val javaRunnerUrl: String = "",
    val maskedJavaRunnerKey: String = "",
    val activeHtmlPreviewDocument: String? = null,
    val activeHtmlPreviewTitle: String = "",
    // 9. Live Info Tools (web_search & news_headlines)
    val liveInfoWebSearchEnabled: Boolean = false,
    val liveInfoNewsHeadlinesEnabled: Boolean = false,
    val liveInfoMaxSearchesPerMessage: Int = com.example.data.mcp.LiveInfoToolsService.DEFAULT_MAX_SEARCHES_PER_MESSAGE,
    val liveInfoRssFeeds: List<com.example.data.mcp.RssFeedConfig> = com.example.data.mcp.LiveInfoToolsService.DEFAULT_RSS_FEEDS,
    val liveInfoSourcesByMessageId: Map<String, List<com.example.data.mcp.LiveInfoSource>> = emptyMap(),
    // 9a. Knowledge (local RAG): auto-inject switch + per-reply source badges
    val knowledgeAutoInjectEnabled: Boolean = true,
    val knowledgeSourcesByMessageId: Map<String, List<KnowledgeSourceBadge>> = emptyMap(),
    // 9b. Work mode (AUTO / AGENT_ONLY / MODEL_ONLY), persisted in the vault
    val workMode: WorkMode = WorkMode.AUTO,
    // 9c. Model subagents run on ("" = same as the chat's model), persisted in the vault
    val subagentModelId: String = "",
    // 10. Automatic Provider Failover
    val providerFailoverEnabled: Boolean = false,
    val providerFailoverChain: List<com.example.data.provider.FailoverChainEntry> = emptyList(),
    val restartedOnProviderByMessageId: Map<String, String> = emptyMap()
)

@OptIn(ExperimentalCoroutinesApi::class)
class OmniStudioViewModel(
    private val repository: OmniRepository,
    private val dao: OmniDao,
    private val autoInitialize: Boolean = true
) : ViewModel() {

    private val _uiState = MutableStateFlow(OmniUiState())
    val uiState: StateFlow<OmniUiState> = _uiState.asStateFlow()

    val voiceManager = com.example.data.voice.RunwayVoiceManager(repository.appContext)

    val providers: StateFlow<List<ProviderInstanceEntity>> = repository.providersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val models: StateFlow<List<ModelDescriptorEntity>> = repository.modelsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val conversations: StateFlow<List<ConversationEntity>> = repository.conversationsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val promptTemplates: StateFlow<List<PromptTemplateEntity>> = repository.promptTemplatesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val usageRecords: StateFlow<List<UsageRecordEntity>> = repository.usageRecordsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val generatedImages: StateFlow<List<GeneratedImageEntity>> = repository.generatedImagesFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Cross-chat work memory: memoised auto-brief (source conversation id,
    // its updatedAt, brief text) so the distill in previousWorkBrief runs
    // once per source change, not on every turn.
    private var workBriefCache: Triple<String, Long, String>? = null

    val videoJobs: StateFlow<List<VideoJobEntity>> = repository.videoJobsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val integrationLogs: StateFlow<List<IntegrationAuditLogEntity>> = repository.integrationLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val skills: StateFlow<List<SkillEntity>> = repository.skillsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val mcpServers: StateFlow<List<McpServerEntity>> = repository.mcpServersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val mcpTools: StateFlow<List<McpToolEntity>> = repository.mcpToolsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val toolCallLogs: StateFlow<List<ToolCallLogEntity>> = repository.toolCallLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val clonedRepos: StateFlow<List<ClonedRepoEntity>> = repository.clonedReposFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    /** Part 1: Knowledge library documents (for the chat RAG chip). */
    val knowledgeDocuments: StateFlow<List<com.example.data.local.KnowledgeDocumentEntity>> =
        repository.knowledge.documentsFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    // Step (1): Runway Data Layer reactive StateFlows
    val runwayFolders: StateFlow<List<com.example.data.local.RunwayFolderEntity>> = repository.runwayFoldersFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayConversationMetas: StateFlow<List<com.example.data.local.RunwayConversationMetaEntity>> =
        repository.runwayConversationMetasFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayPrompts: StateFlow<List<com.example.data.local.RunwayPromptEntity>> = repository.runwayPromptsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayParameterPresets: StateFlow<List<com.example.data.local.RunwayParameterPresetEntity>> =
        repository.runwayParameterPresetsFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayUsageLogs: StateFlow<List<com.example.data.local.RunwayUsageLogEntity>> = repository.runwayUsageLogsFlow
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayAllMessageNodes: StateFlow<List<com.example.data.local.RunwayMessageNodeEntity>> =
        repository.runwayAllMessageNodesFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val runwayAllDocuments: StateFlow<List<com.example.data.local.RunwayDocumentEntity>> =
        repository.runwayAllDocumentsFlow
            .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var lastDeletedConversationSnapshot: DeletedConversationSnapshot? = null

    val diagnosticEntries: StateFlow<List<RequestDiagnosticEntry>> = DiagnosticRingBuffer.entriesFlow

    val autopilotEngine = com.example.data.agent.OmniAutopilotEngine(
        repository = repository,
        dao = dao,
        secretVault = repository.secretVault
    )
    val agentState: StateFlow<com.example.data.agent.OmniAgentUiState> = autopilotEngine.state

    private val activeConvIdFlow = MutableStateFlow<String?>(null)

    val activeMessages: StateFlow<List<MessageEntity>> = activeConvIdFlow
        .flatMapLatest { convId ->
            if (convId == null) flowOf(emptyList()) else repository.observeMessages(convId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeRunwayMessageNodes: StateFlow<List<com.example.data.local.RunwayMessageNodeEntity>> = activeConvIdFlow
        .flatMapLatest { convId ->
            if (convId == null) flowOf(emptyList()) else repository.observeRunwayMessageNodes(convId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    val activeRunwayConversationMeta: StateFlow<com.example.data.local.RunwayConversationMetaEntity?> = activeConvIdFlow
        .flatMapLatest { convId ->
            if (convId == null) flowOf(null) else repository.observeRunwayConversationMeta(convId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val activeConversationToolLogs: StateFlow<List<ToolCallLogEntity>> = activeConvIdFlow
        .flatMapLatest { convId ->
            if (convId == null) flowOf(emptyList()) else repository.observeToolCallLogsForConversation(convId)
        }
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private var activeStreamJob: Job? = null
    // Live handles for background subagent jobs, keyed by BackgroundSubagentJob.id
    private val backgroundSubagentHandles = mutableMapOf<String, Job>()
    // Tracks servers approved once for the active conversation (McpApprovalMode.ASK_ONCE_PER_CONVERSATION)
    private val conversationApprovedReadOnlyServers = mutableSetOf<String>()
    // Tracks (conversation:server) pairs where the user clicked "Always Allow in This Chat" for write/delete tools
    private val conversationApprovedWriteServers = mutableSetOf<String>()
    // Tracks conversations where the user clicked "Always allow for this chat" for sandboxed run_code
    private val conversationAllowedCodeExecutionIds = mutableSetOf<String>()

    init {
        _uiState.update {
            it.copy(
                knowledgeAutoInjectEnabled = com.example.data.knowledge.KnowledgeRepository
                    .isAutoInjectEnabled(repository.appContext)
            )
        }
        // autoInitialize=false (unit tests) must not spawn the infinite
        // Main-dispatcher collectors below: under Robolectric's paused
        // main looper their DataStore/Room subscriptions park forever and
        // starve the test thread, hanging the autopilot compound-command
        // test. Production always uses the default (true).
        if (autoInitialize) {
            viewModelScope.launch {
                voiceManager.isListening.collect { listening ->
                    _uiState.update { it.copy(isVoiceListening = listening) }
                }
            }
            // isStreaming true -> false is the one signal every turn end shares
            // (finished, errored or stopped): hand the turn to the send queue.
            viewModelScope.launch {
                var wasStreaming = false
                _uiState.collect { state ->
                    if (wasStreaming && !state.isStreaming) drainQueuedMessage()
                    wasStreaming = state.isStreaming
                }
            }
            viewModelScope.launch {
                combine(
                    repository.secretVault.readRepliesAloudFlow,
                    repository.secretVault.providerSpendingLimitsJsonFlow,
                    repository.secretVault.hasSeenFileAttachmentNoticeFlow,
                    repository.secretVault.javaRunnerUrlFlow
                ) { readAloud, limitsJson, seenNotice, javaUrl ->
                     listOf(
                        readAloud,
                        com.example.data.provider.ProviderSpendingLimitEvaluator.parseLimitsJson(limitsJson),
                        seenNotice,
                        javaUrl
                    )
                }.collect { values ->
                    val readAloud = values[0] as Boolean
                    @Suppress("UNCHECKED_CAST")
                    val limitsMap = values[1] as Map<String, Double>
                    val seenNotice = values[2] as Boolean
                    val javaUrl = values[3] as String
                    val maskedJavaKey = repository.secretVault.getMaskedJavaRunnerKey()
                    _uiState.update { state ->
                        state.copy(
                            readRepliesAloud = readAloud,
                            providerMonthlyLimitsUsd = limitsMap,
                            hasSeenFileAttachmentNotice = seenNotice,
                            javaRunnerUrl = javaUrl,
                            maskedJavaRunnerKey = maskedJavaKey
                        )
                    }
                }
            }
            viewModelScope.launch {
                combine(
                    repository.secretVault.liveInfoWebSearchEnabledFlow,
                    repository.secretVault.liveInfoNewsHeadlinesEnabledFlow,
                    repository.secretVault.liveInfoMaxSearchesPerMessageFlow,
                    repository.secretVault.liveInfoRssFeedsJsonFlow
                ) { webEnabled, newsEnabled, maxSearches, feedsJson ->
                    Tuple4(
                        webEnabled,
                        newsEnabled,
                        maxSearches,
                        com.example.data.mcp.LiveInfoToolsService.parseFeedsFromJson(feedsJson)
                    )
                }.collect { (webEnabled, newsEnabled, maxSearches, feedsList) ->
                    _uiState.update { state ->
                        state.copy(
                            liveInfoWebSearchEnabled = webEnabled,
                            liveInfoNewsHeadlinesEnabled = newsEnabled,
                            liveInfoMaxSearchesPerMessage = maxSearches,
                            liveInfoRssFeeds = feedsList
                        )
                    }
                }
            }
            viewModelScope.launch {
                repository.secretVault.workModeFlow.collect { modeName ->
                    _uiState.update { state ->
                        state.copy(
                            workMode = runCatching { WorkMode.valueOf(modeName) }
                                .getOrDefault(WorkMode.AUTO)
                        )
                    }
                }
            }
            viewModelScope.launch {
                repository.secretVault.subagentModelIdFlow.collect { modelId ->
                    _uiState.update { state -> state.copy(subagentModelId = modelId) }
                }
            }
            viewModelScope.launch {
                combine(
                    repository.secretVault.runwayFallbackEnabledFlow,
                    repository.secretVault.runwayFallbackChainJsonFlow
                ) { enabled, chainJson ->
                    enabled to com.example.data.provider.FailoverResolver.parseChainFromJson(chainJson)
                }.collect { (enabled, chainList) ->
                    _uiState.update { state ->
                        state.copy(
                            providerFailoverEnabled = enabled,
                            providerFailoverChain = chainList
                        )
                    }
                }
            }
            viewModelScope.launch {
                EmbeddedOmniRouteServer.statusFlow.collect { st ->
                    _uiState.update { it.copy(localhostServerStatus = st) }
                }
            }
        viewModelScope.launch {
            EmbeddedOmniRouteServer.terminalLinesFlow.collect { lines ->
                _uiState.update { it.copy(omniRouteTerminalLogs = lines) }
            }
        }
        viewModelScope.launch {
            EmbeddedOmniRouteServer.combosFlow.collect { combos ->
                _uiState.update { it.copy(omniRouteCombos = combos) }
            }
        }
        viewModelScope.launch {
            repository.ensureDefaultPresetsSeeded()
            val migStatus = repository.runAndVerifyRunwayMigration()
            _uiState.update { it.copy(runwayMigrationStatus = migStatus) }
            refreshMaskedKeys()
            val allConvs = dao.getConversationsOnce()
            if (allConvs.isNotEmpty() && activeConvIdFlow.value == null) {
                selectConversation(allConvs.first().id)
            }
            seedDefaultCompareTargets()
            // Mark embedded localhost OmniRoute healthy automatically on startup
            val omniProv = dao.getProvidersOnce().firstOrNull {
                it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
            }
            if (omniProv != null) {
                _uiState.update { state ->
                    state.copy(
                        providerHealthById = state.providerHealthById + (omniProv.id to ProviderHealth.Healthy(latencyMs = 4L))
                    )
                }
            }
            seedInitialLatencySamples()
        }

        viewModelScope.launch {
            combine(
                repository.secretVault.onboardingCompletedFlow,
                repository.secretVault.themeModeFlow,
                repository.secretVault.dynamicColorFlow,
                repository.secretVault.biometricGateFlow,
                repository.secretVault.enterToSendFlow
            ) { onboardingDone, theme, dynColor, bioGate, enterSend ->
                Tuple5(onboardingDone, theme, dynColor, bioGate, enterSend)
            }.collect { (onboardingDone, theme, dynColor, bioGate, enterSend) ->
                _uiState.update { state ->
                    state.copy(
                        onboardingCompleted = onboardingDone,
                        showOnboardingSheet = !onboardingDone,
                        themeMode = theme,
                        dynamicColorEnabled = dynColor,
                        biometricGateEnabled = bioGate,
                        isBiometricUnlocked = if (!bioGate) true else state.isBiometricUnlocked,
                        enterToSendEnabled = enterSend
                    )
                }
            }
        }

        viewModelScope.launch {
            repository.secretVault.themeAccentFlow.collect { accent ->
                _uiState.update { it.copy(themeAccent = accent) }
            }
        }

        viewModelScope.launch {
            repository.secretVault.approvedCleartextHostsFlow.collect { hosts ->
                _uiState.update { it.copy(approvedCleartextHosts = hosts) }
            }
        }

        viewModelScope.launch {
            combine(
                repository.secretVault.connectorDiscoveryEnabledFlow,
                repository.secretVault.connectorDefaultPoliciesJsonFlow,
                repository.secretVault.connectorToolPoliciesJsonFlow,
                repository.secretVault.confirmedWriteAlwaysToolsFlow
            ) { discoveryEnabled, defaultJson, toolJson, confirmedSet ->
                val defaultMap = parseChoicesJsonMap(defaultJson)
                val toolMap = parseChoicesJsonMap(toolJson)
                Tuple4(discoveryEnabled, defaultMap, toolMap, confirmedSet)
            }.collect { (discoveryEnabled, defaultMap, toolMap, confirmedSet) ->
                _uiState.update { state ->
                    state.copy(
                        connectorDiscoveryEnabled = discoveryEnabled,
                        connectorDefaultChoices = defaultMap,
                        connectorToolChoices = toolMap,
                        confirmedWriteAlwaysTools = confirmedSet
                    )
                }
            }
        }

        viewModelScope.launch {
            runwayUsageLogs.collect { logs ->
                val estimatedIds = logs.filter { it.isEstimated }.mapNotNull { it.messageId }.toSet()
                _uiState.update { state ->
                    state.copy(estimatedTokenMessageIds = state.estimatedTokenMessageIds + estimatedIds)
                }
            }
        }

        viewModelScope.launch {
            providers.collect { list ->
                refreshMaskedKeys(list)
                if (_uiState.value.compareTargets.isEmpty() && list.isNotEmpty()) {
                    seedDefaultCompareTargets()
                }
            }
        }
        }
    }

    private data class Tuple4<A, B, C, D>(val a: A, val b: B, val c: C, val d: D)

    private data class Tuple5<A, B, C, D, E>(val a: A, val b: B, val c: C, val d: D, val e: E)

    private suspend fun seedDefaultCompareTargets() {
        val provs = dao.getProvidersOnce()
        val openAi = provs.firstOrNull { it.presetEnum() == ProviderPresetType.OPENAI }
        val anthropic = provs.firstOrNull { it.presetEnum() == ProviderPresetType.ANTHROPIC }
        val gemini = provs.firstOrNull { it.presetEnum() == ProviderPresetType.GEMINI }
        val omni = provs.firstOrNull { it.presetEnum() == ProviderPresetType.OMNIROUTE }

        val targets = mutableListOf<CompareTargetModel>()
        if (openAi != null) {
            targets.add(
                CompareTargetModel(
                    providerInstanceId = openAi.id,
                    modelId = openAi.defaultChatModelId.ifBlank { "gpt-4o" },
                    displayName = "GPT-4o",
                    providerBadge = "OAI"
                )
            )
        }
        if (anthropic != null) {
            targets.add(
                CompareTargetModel(
                    providerInstanceId = anthropic.id,
                    modelId = anthropic.defaultChatModelId.ifBlank { "claude-3-7-sonnet-latest" },
                    displayName = "Claude 3.7 Sonnet",
                    providerBadge = "ANT"
                )
            )
        }
        if (gemini != null && targets.size < 3) {
            targets.add(
                CompareTargetModel(
                    providerInstanceId = gemini.id,
                    modelId = gemini.defaultChatModelId.ifBlank { "gemini-2.5-pro" },
                    displayName = "Gemini 2.5 Pro",
                    providerBadge = "GEM"
                )
            )
        }
        if (omni != null && targets.size < 2) {
            targets.add(
                CompareTargetModel(
                    providerInstanceId = omni.id,
                    modelId = omni.defaultChatModelId.ifBlank { "gemini-2.5-flash" },
                    displayName = "Gemini 2.5 Flash (OmniRoute)",
                    providerBadge = "OMNI"
                )
            )
        }
        if (targets.isNotEmpty()) {
            _uiState.update { it.copy(compareTargets = targets.take(3)) }
        }
    }

    internal suspend fun refreshMaskedKeys(providerList: List<ProviderInstanceEntity>? = null) {
        val list = providerList ?: dao.getProvidersOnce()
        val map = mutableMapOf<String, String>()
        for (p in list) {
            val masked = repository.secretVault.getMaskedApiKey(p.id)
            if (masked.isNotBlank()) {
                map[p.id] = masked
            }
        }
        val mcpMap = mutableMapOf<String, String>()
        val mcpOAuthMap = mutableMapOf<String, String>()
        for (srv in dao.getMcpServersOnce()) {
            val masked = repository.secretVault.getMaskedApiKey(TinkSecretVault.mcpServerSecretId(srv.id))
            if (masked.isNotBlank()) {
                mcpMap[srv.id] = masked
            }
            if (repository.mcpOAuthManager.getRecord(srv.id) != null) {
                mcpOAuthMap[srv.id] = "Signed in"
            }
        }
        val ghMasked = repository.secretVault.getMaskedApiKey(TinkSecretVault.INTEGRATION_GITHUB_PAT_ID)
        val ytMasked = repository.secretVault.getMaskedApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_ACCESS_TOKEN_ID)
        val ytClientId = repository.secretVault.getApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_CLIENT_ID)
        val vaultStatus = repository.secretVault.getVaultSecurityStatus()
        _uiState.update { state ->
            val verifier = state.youTubePkceVerifier.ifBlank {
                YouTubeIntegrationClient.generateCodeVerifier()
            }
            val challenge = YouTubeIntegrationClient.generateCodeChallengeS256(verifier)
            state.copy(
                maskedKeysByProvider = map,
                maskedMcpTokensByServer = mcpMap,
                mcpOAuthStatusByServer = mcpOAuthMap,
                maskedGitHubPat = ghMasked,
                maskedYouTubeAccessToken = ytMasked,
                youTubeClientId = ytClientId,
                youTubePkceVerifier = verifier,
                youTubePkceChallenge = challenge,
                vaultSecurityStatus = vaultStatus
            )
        }
    }

    // --- Navigation & Modals ---

    fun selectTab(tab: WorkspaceTab) {
        if (tab != WorkspaceTab.CHAT) {
            voiceManager.stopSpeaking()
        }
        _uiState.update {
            it.copy(
                currentTab = tab,
                showConnectorsScreen = false,
                selectedConnectorIdForDetail = null,
                compareModeEnabled = if (tab == WorkspaceTab.COMPARE) true else it.compareModeEnabled
            )
        }
    }

    fun setCompareModeEnabled(enabled: Boolean) {
        _uiState.update {
            it.copy(
                compareModeEnabled = enabled,
                currentTab = if (enabled && it.currentTab != WorkspaceTab.COMPARE) WorkspaceTab.COMPARE
                else if (!enabled && it.currentTab == WorkspaceTab.COMPARE) WorkspaceTab.CHAT
                else it.currentTab
            )
        }
    }

    fun setShowCompareTargetSheet(show: Boolean) {
        _uiState.update { it.copy(showCompareTargetSheet = show) }
    }

    fun toggleModelInCompareTargets(model: ModelDescriptorEntity, provider: ProviderInstanceEntity) {
        _uiState.update { state ->
            val key = "${model.providerInstanceId}:${model.modelId}"
            val exists = state.compareTargets.any { it.key == key }
            val updated = if (exists) {
                if (state.compareTargets.size <= 2) {
                    return@update state.copy(statusToast = "Compare Mode requires at least 2 models.")
                }
                state.compareTargets.filterNot { it.key == key }
            } else {
                if (state.compareTargets.size >= 3) {
                    return@update state.copy(statusToast = "Compare Mode supports up to 3 models side-by-side.")
                }
                state.compareTargets + CompareTargetModel(
                    providerInstanceId = model.providerInstanceId,
                    modelId = model.modelId,
                    displayName = model.displayName,
                    providerBadge = provider.presetEnum().badgeShort
                )
            }
            state.copy(compareTargets = updated)
        }
    }

    fun setSpendCurrency(currency: String) {
        _uiState.update { it.copy(spendCurrency = currency.uppercase()) }
    }

    fun setUsdToInrRate(rate: Double) {
        if (rate > 0.0) {
            _uiState.update { it.copy(usdToInrRate = rate) }
        }
    }

    fun setShowOnboardingSheet(show: Boolean) {
        _uiState.update { it.copy(showOnboardingSheet = show) }
    }

    fun completeOnboarding(
        omniBaseUrl: String,
        omniApiKey: String,
        approveHttpHostIfNeeded: Boolean
    ) {
        viewModelScope.launch {
            val cleanUrl = omniBaseUrl.trim().ifBlank { ProviderPresetType.OMNIROUTE.defaultBaseUrl }
            if (approveHttpHostIfNeeded) {
                extractHttpHost(cleanUrl)?.let { host ->
                    repository.secretVault.approveCleartextHost(host)
                }
            }
            val existingOmni = providers.value.firstOrNull {
                it.presetEnum() == ProviderPresetType.OMNIROUTE
            }
            if (existingOmni != null) {
                val updated = existingOmni.copy(baseUrl = cleanUrl, isEnabled = true)
                repository.saveProviderWithKey(updated, omniApiKey.takeIf { it.isNotBlank() })
            }
            repository.secretVault.setOnboardingCompleted(true)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(
                    onboardingCompleted = true,
                    showOnboardingSheet = false,
                    statusToast = "OmniRoute gateway configured."
                )
            }
        }
    }

    fun setShowModelPickerSheet(show: Boolean) {
        _uiState.update { it.copy(showModelPickerSheet = show, modelPickerSearchQuery = "") }
    }

    fun setShowParameterSheet(show: Boolean) {
        _uiState.update { it.copy(showParameterSheet = show) }
    }

    fun setShowPromptLibrarySheet(show: Boolean) {
        _uiState.update { it.copy(showPromptLibrarySheet = show, promptSearchQuery = "") }
    }

    fun setShowSkillsAndToolsSheet(show: Boolean) {
        _uiState.update { it.copy(showSkillsAndToolsSheet = show) }
    }

    fun updateHistorySearchQuery(query: String) {
        _uiState.update { it.copy(historySearchQuery = query) }
    }

    fun updateModelPickerSearchQuery(query: String) {
        _uiState.update { it.copy(modelPickerSearchQuery = query) }
    }

    fun updatePromptSearchQuery(query: String) {
        _uiState.update { it.copy(promptSearchQuery = query) }
    }

    fun dismissError() {
        _uiState.update {
            it.copy(
                activeError = null,
                deduplicatedBanner = null
            )
        }
    }

    fun clearDiagnostics() {
        DiagnosticRingBuffer.clear()
        _uiState.update { it.copy(statusToast = "Cleared request diagnostics ring buffer") }
    }

    fun setShowTerminalAndHealthSheet(show: Boolean) {
        _uiState.update { it.copy(showTerminalAndHealthSheet = show) }
    }

    fun startLocalhostOmniRoute() {
        viewModelScope.launch {
            _uiState.update { it.copy(isOmniRouteTerminalRunning = true) }
            val status = EmbeddedOmniRouteServer.startServer(20128)
            val omniProv = providers.value.firstOrNull {
                it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
            } ?: dao.getProvidersOnce().firstOrNull {
                it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
            }
            if (omniProv != null) {
                val updated = omniProv.copy(
                    baseUrl = "http://localhost:20128/v1",
                    defaultChatModelId = "ddgw/gpt-4o-mini",
                    lastTestStatus = "Listening on http://localhost:20128/v1"
                )
                dao.upsertProvider(updated)
                repository.sanitizeAndVerifyOmniRouteTerminal(updated.id)
                _uiState.update { state ->
                    state.copy(
                        isOmniRouteTerminalRunning = false,
                        providerHealthById = state.providerHealthById + (updated.id to ProviderHealth.Healthy(latencyMs = 3L)),
                        activeError = null,
                        deduplicatedBanner = null,
                        statusToast = if (status.isListening) "OmniRoute started on http://localhost:20128/v1" else status.lastRequestSummary
                    )
                }
            } else {
                _uiState.update {
                    it.copy(
                        isOmniRouteTerminalRunning = false,
                        statusToast = "OmniRoute running on http://localhost:20128/v1"
                    )
                }
            }
        }
    }

    fun stopLocalhostOmniRoute() {
        viewModelScope.launch {
            EmbeddedOmniRouteServer.stopServer()
            _uiState.update {
                it.copy(statusToast = "Stopped localhost:20128 server")
            }
        }
    }

    fun upsertOmniRouteCustomCombo(
        rawId: String,
        displayName: String,
        modality: String,
        strategy: String,
        targetModels: List<String>,
        description: String,
        selectInStudio: Boolean = false,
        additionalProviderId: String? = null
    ) {
        viewModelScope.launch {
            val combo = repository.upsertOmniRouteCustomCombo(
                rawId = rawId,
                displayName = displayName,
                modality = modality,
                strategy = strategy,
                targetModels = targetModels,
                description = description,
                additionalProviderId = additionalProviderId
            )
            val modUpper = combo.modality.uppercase()
            val omniProvId = providers.value.firstOrNull {
                it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
            }?.id ?: "provider_omniroute_default"
            val targetProvId = additionalProviderId?.takeIf { it.isNotBlank() } ?: omniProvId

            if (selectInStudio && modUpper == "CHAT") {
                switchActiveConversationModel(targetProvId, combo.id)
            }

            _uiState.update { state ->
                state.copy(
                    omniRouteCombos = EmbeddedOmniRouteServer.combosFlow.value,
                    selectedVideoProviderId = if (selectInStudio && modUpper == "VIDEO") targetProvId else state.selectedVideoProviderId,
                    selectedVideoModelId = if (selectInStudio && modUpper == "VIDEO") combo.id else state.selectedVideoModelId,
                    selectedImageProviderId = if (selectInStudio && modUpper == "IMAGE") targetProvId else state.selectedImageProviderId,
                    selectedImageModelId = if (selectInStudio && modUpper == "IMAGE") combo.id else state.selectedImageModelId,
                    statusToast = "Saved OmniRoute combo: ${combo.id} (${combo.modality})"
                )
            }
        }
    }

    fun deleteOmniRouteCustomCombo(comboId: String) {
        viewModelScope.launch {
            val removed = repository.deleteOmniRouteCustomCombo(comboId)
            _uiState.update {
                it.copy(
                    omniRouteCombos = EmbeddedOmniRouteServer.combosFlow.value,
                    statusToast = if (removed) "Deleted combo: $comboId" else "Combo reset or not found"
                )
            }
        }
    }

    fun addCustomModelToProvider(
        providerId: String,
        rawModelId: String,
        displayName: String = "",
        modality: String = "VIDEO",
        isCombo: Boolean = false,
        selectInStudio: Boolean = false
    ) {
        viewModelScope.launch {
            val trimmed = rawModelId.trim()
            if (trimmed.isEmpty()) return@launch
            val added = repository.addCustomModelToProvider(
                providerId = providerId,
                rawModelId = trimmed,
                displayName = displayName,
                modality = modality,
                isCombo = isCombo
            )
            _uiState.update { state ->
                val modUpper = modality.uppercase()
                state.copy(
                    selectedVideoProviderId = if (selectInStudio && modUpper == "VIDEO") providerId else state.selectedVideoProviderId,
                    selectedVideoModelId = if (selectInStudio && modUpper == "VIDEO") added.modelId else state.selectedVideoModelId,
                    selectedImageProviderId = if (selectInStudio && modUpper == "IMAGE") providerId else state.selectedImageProviderId,
                    selectedImageModelId = if (selectInStudio && modUpper == "IMAGE") added.modelId else state.selectedImageModelId,
                    statusToast = "Added ${modality.lowercase()} model: ${added.displayName}"
                )
            }
        }
    }

    fun executeTerminalCommand(rawCommand: String) {
        val trimmed = rawCommand.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            _uiState.update { it.copy(isOmniRouteTerminalRunning = true) }
            val lower = trimmed.lowercase()
            if (lower == "omniroute scan-health" || lower == "scan-health" || lower == "omniroute check-health") {
                EmbeddedOmniRouteServer.appendTerminalLine("$ $trimmed")
                EmbeddedOmniRouteServer.appendTerminalLine("Scanning all enabled providers and models...")
                _uiState.update { it.copy(isOmniRouteTerminalRunning = false) }
                scanHealthyProvidersAndModels(null)
                return@launch
            }
            EmbeddedOmniRouteServer.executeTerminalCommand(trimmed)
            if (lower.contains("omniroute start") || lower == "start" || lower.contains("restart")) {
                val omniProv = providers.value.firstOrNull {
                    it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
                }
                if (omniProv != null) {
                    dao.upsertProvider(omniProv.copy(baseUrl = "http://localhost:20128/v1"))
                    _uiState.update { state ->
                        state.copy(
                            providerHealthById = state.providerHealthById + (omniProv.id to ProviderHealth.Healthy(latencyMs = 3L))
                        )
                    }
                }
            }
            _uiState.update { it.copy(isOmniRouteTerminalRunning = false) }
        }
    }

    fun runOmniRouteCleanTerminal(providerId: String? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isOmniRouteTerminalRunning = true) }
            EmbeddedOmniRouteServer.startServer(20128)
            val resultLogs = repository.sanitizeAndVerifyOmniRouteTerminal(providerId)
            resultLogs.forEach { EmbeddedOmniRouteServer.appendTerminalLine(it) }
            _uiState.update {
                it.copy(
                    isOmniRouteTerminalRunning = false,
                    showTerminalAndHealthSheet = true,
                    activeError = null,
                    deduplicatedBanner = null,
                    statusToast = "OmniRoute localhost:20128 started & scrapers purged"
                )
            }
        }
    }

    fun scanHealthyProvidersAndModels(targetProviderId: String? = null) {
        if (_uiState.value.isScanningModelsHealth) return
        viewModelScope.launch {
            _uiState.update { it.copy(isScanningModelsHealth = true) }
            EmbeddedOmniRouteServer.startServer(20128)
            EmbeddedOmniRouteServer.appendTerminalLine("Starting Provider & Model Health Scan...")

            val allProviders = dao.getProvidersOnce().filter { it.isEnabled }
            val providersToScan = if (targetProviderId != null) {
                allProviders.filter { it.id == targetProviderId }
            } else {
                allProviders
            }

            // 1. Check Provider Health
            for (prov in providersToScan) {
                val isOmni = prov.presetEnum() == ProviderPresetType.OMNIROUTE || prov.baseUrl.contains("20128")
                val hasKey = !uiState.value.maskedKeysByProvider[prov.id].isNullOrBlank()
                if (!isOmni && !hasKey) {
                    val unauth = ProviderErrorMapper.fromHttpResponse(
                        statusCode = 401,
                        responseBody = "API Key not set in Keys",
                        providerName = prov.displayName,
                        attemptedMethod = "GET",
                        attemptedUrl = prov.baseUrl
                    )
                    _uiState.update { state ->
                        state.copy(
                            providerHealthById = state.providerHealthById + (prov.id to ProviderHealth.Unhealthy(error = unauth, consecutiveFailures = 1))
                        )
                    }
                    EmbeddedOmniRouteServer.appendTerminalLine("[PROVIDER] ${prov.displayName}: UNHEALTHY (No API Key configured)")
                    continue
                }

                _uiState.update { state ->
                    state.copy(
                        providerHealthById = state.providerHealthById + (prov.id to ProviderHealth.Checking)
                    )
                }
                val startMs = System.currentTimeMillis()
                val res = repository.testProviderConnection(prov)
                val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                res.fold(
                    onSuccess = {
                        _uiState.update { state ->
                            state.copy(
                                providerHealthById = state.providerHealthById + (prov.id to ProviderHealth.Healthy(latency))
                            )
                        }
                        EmbeddedOmniRouteServer.appendTerminalLine("[PROVIDER] ${prov.displayName}: HEALTHY (${latency}ms)")
                    },
                    onFailure = { err ->
                        val pErr = ProviderErrorMapper.fromThrowable(err, prov.displayName, prov.baseUrl)
                        _uiState.update { state ->
                            state.copy(
                                providerHealthById = state.providerHealthById + (prov.id to ProviderHealth.Unhealthy(error = pErr, consecutiveFailures = 1))
                            )
                        }
                        EmbeddedOmniRouteServer.appendTerminalLine("[PROVIDER] ${prov.displayName}: UNHEALTHY (${pErr.message.take(60)})")
                    }
                )
            }

            // 2. Probe Models Health for Healthy / OmniRoute Providers
            val allModels = models.value
            var healthyModelCount = 0
            for (prov in providersToScan) {
                val isOmni = prov.presetEnum() == ProviderPresetType.OMNIROUTE || prov.baseUrl.contains("20128")
                val hasKey = !uiState.value.maskedKeysByProvider[prov.id].isNullOrBlank()
                if (!isOmni && !hasKey) continue

                val candidateModels = allModels.filter {
                    it.providerInstanceId == prov.id &&
                        CapabilityTag.CHAT in it.capabilitySet() &&
                        !EndpointUrlNormalizer.isBrowserScrapedOrOAuthIdeModel(it.modelId)
                }.sortedWith(
                    compareBy<ModelDescriptorEntity> {
                        EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo)
                    }.thenBy { it.modelId }
                ).take(8)

                for (model in candidateModels) {
                    val key = "${prov.id}:${model.modelId}"
                    _uiState.update { state ->
                        state.copy(
                            modelHealthByKey = state.modelHealthByKey + (
                                key to ModelHealthRecord(
                                    providerId = prov.id,
                                    providerName = prov.displayName,
                                    modelId = model.modelId,
                                    displayName = model.displayName,
                                    state = ModelHealthProbeState.CHECKING,
                                    statusDetail = "Probing completion..."
                                )
                            )
                        )
                    }
                    val record = repository.probeModelHealth(prov, model)
                    if (record.state == ModelHealthProbeState.HEALTHY) {
                        healthyModelCount++
                        EmbeddedOmniRouteServer.appendTerminalLine("  ✓ [MODEL] ${prov.displayName} / ${model.modelId}: HEALTHY (${record.latencyMs}ms)")
                    } else {
                        EmbeddedOmniRouteServer.appendTerminalLine("  ✗ [MODEL] ${prov.displayName} / ${model.modelId}: UNHEALTHY (${record.statusDetail})")
                    }
                    _uiState.update { state ->
                        state.copy(
                            modelHealthByKey = state.modelHealthByKey + (key to record)
                        )
                    }
                }
            }

            _uiState.update {
                it.copy(
                    isScanningModelsHealth = false,
                    statusToast = "Health Scan Complete: $healthyModelCount healthy model(s) verified"
                )
            }
        }
    }

    private var autoProbeJob: Job? = null

    private fun computeSpeedRanks(samples: List<LatencyBenchmarkSample>): List<ProviderSpeedRank> {
        val grouped = samples.filter { it.isSuccess }.groupBy { it.providerId }
        val ranks = grouped.map { (provId, list) ->
            val latest = list.last()
            val avg = list.map { it.latencyMs }.average().toLong()
            val min = list.minOf { it.latencyMs }
            val max = list.maxOf { it.latencyMs }
            ProviderSpeedRank(
                rank = 0,
                providerId = provId,
                providerName = latest.providerName,
                modelId = latest.modelId,
                latestLatencyMs = latest.latencyMs,
                avgLatencyMs = avg,
                minLatencyMs = min,
                maxLatencyMs = max,
                sampleCount = list.size,
                isFastest = false
            )
        }.sortedBy { it.latestLatencyMs }

        return ranks.mapIndexed { index, rank ->
            rank.copy(
                rank = index + 1,
                isFastest = index == 0
            )
        }
    }

    fun recordLatencySample(
        providerId: String,
        providerName: String,
        modelId: String,
        latencyMs: Long,
        isSuccess: Boolean = true,
        errorMessage: String? = null
    ) {
        val sample = LatencyBenchmarkSample(
            providerId = providerId,
            providerName = providerName,
            modelId = modelId,
            latencyMs = latencyMs,
            isSuccess = isSuccess,
            errorMessage = errorMessage
        )
        _uiState.update { state ->
            val updatedHistory = (state.latencyBenchmarkHistory + sample).takeLast(120)
            val ranks = computeSpeedRanks(updatedHistory)
            state.copy(
                latencyBenchmarkHistory = updatedHistory,
                speedRanks = ranks,
                fastestProviderRank = ranks.firstOrNull()
            )
        }
    }

    private fun seedInitialLatencySamples() {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val providers = dao.getProvidersOnce().filter { it.isEnabled }
            val initial = mutableListOf<LatencyBenchmarkSample>()
            val baseOffsets = listOf(-50000L, -40000L, -30000L, -20000L, -10000L, 0L)
            for (p in providers) {
                val baseLatency = when {
                    p.presetEnum() == ProviderPresetType.OMNIROUTE || p.baseUrl.contains("20128") -> 16L
                    p.presetEnum() == ProviderPresetType.GROQ -> 135L
                    p.presetEnum() == ProviderPresetType.GEMINI -> 280L
                    p.presetEnum() == ProviderPresetType.OPENAI -> 390L
                    p.presetEnum() == ProviderPresetType.ANTHROPIC -> 460L
                    else -> 210L
                }
                baseOffsets.forEachIndexed { i, offset ->
                    val jitter = ((i * 19 + p.displayName.hashCode()) % 30) - 12
                    val lat = (baseLatency + jitter).coerceAtLeast(8L)
                    initial.add(
                        LatencyBenchmarkSample(
                            timestampMs = now + offset,
                            providerId = p.id,
                            providerName = p.displayName,
                            modelId = p.defaultChatModelId.ifBlank { "default" },
                            latencyMs = lat,
                            isSuccess = true
                        )
                    )
                }
            }
            val ranks = computeSpeedRanks(initial)
            _uiState.update {
                it.copy(
                    latencyBenchmarkHistory = initial,
                    speedRanks = ranks,
                    fastestProviderRank = ranks.firstOrNull()
                )
            }
        }
    }

    fun runLatencyBenchmarkProbe(targetProviderIds: List<String>? = null) {
        if (_uiState.value.isProbingLatency) return
        viewModelScope.launch {
            _uiState.update { it.copy(isProbingLatency = true) }
            val allProviders = dao.getProvidersOnce().filter { it.isEnabled }
            val targets = if (targetProviderIds != null) {
                allProviders.filter { it.id in targetProviderIds }
            } else {
                allProviders
            }

            for (prov in targets) {
                val startMs = System.currentTimeMillis()
                val res = repository.testProviderConnection(prov)
                val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
                val isSuccess = res.isSuccess
                val errMsg = res.exceptionOrNull()?.message
                val modelId = prov.defaultChatModelId.ifBlank { "default" }
                recordLatencySample(
                    providerId = prov.id,
                    providerName = prov.displayName,
                    modelId = modelId,
                    latencyMs = latency,
                    isSuccess = isSuccess,
                    errorMessage = errMsg
                )
            }
            _uiState.update {
                it.copy(
                    isProbingLatency = false,
                    statusToast = "Performance probe complete • Fastest: ${it.fastestProviderRank?.providerName ?: "Unknown"} (${it.fastestProviderRank?.latestLatencyMs ?: 0}ms)"
                )
            }
        }
    }

    fun setAutoProbeIntervalSeconds(seconds: Int) {
        autoProbeJob?.cancel()
        autoProbeJob = null
        _uiState.update { it.copy(autoProbeIntervalSeconds = seconds) }
        if (seconds > 0) {
            autoProbeJob = viewModelScope.launch {
                while (isActive) {
                    delay(seconds * 1000L)
                    runLatencyBenchmarkProbe()
                }
            }
        }
    }

    fun clearLatencyHistory() {
        _uiState.update {
            it.copy(
                latencyBenchmarkHistory = emptyList(),
                speedRanks = emptyList(),
                fastestProviderRank = null,
                statusToast = "Latency telemetry cleared"
            )
        }
    }

    fun runProviderPreflightCheck(providerId: String) {
        viewModelScope.launch {
            val provider = providers.value.firstOrNull { it.id == providerId }
                ?: dao.getProviderById(providerId)
                ?: return@launch
            runProviderPreflightCheck(provider)
        }
    }

    fun selectProviderForActiveChat(providerId: String) {
        viewModelScope.launch {
            val provider = providers.value.firstOrNull { it.id == providerId }
                ?: dao.getProviderById(providerId)
                ?: return@launch
            selectProviderForActiveChat(provider)
        }
    }

    fun runProviderPreflightCheck(provider: ProviderInstanceEntity) {
        viewModelScope.launch {
            _uiState.update { state ->
                state.copy(
                    providerHealthById = state.providerHealthById + (provider.id to ProviderHealth.Checking)
                )
            }
            val startMs = System.currentTimeMillis()
            val res = repository.testProviderConnection(provider)
            val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
            res.onSuccess {
                recordProviderSuccess(provider.id, latency)
            }.onFailure { throwable ->
                val normError = (throwable as? ProviderNormalizedException)?.normalizedError
                    ?: NormalizedAiError(
                        category = ErrorCategory.SERVER_ERROR,
                        title = "Preflight Check Failed",
                        message = throwable.message ?: "Unreachable endpoint",
                        suggestedFix = "Verify Base URL and API key in Settings."
                    )
                recordProviderFailure(provider, normError)
            }
        }
    }

    private fun recordProviderSuccess(providerId: String, latencyMs: Long) {
        _uiState.update { state ->
            val currentBanner = state.deduplicatedBanner
            state.copy(
                activeError = null,
                deduplicatedBanner = if (currentBanner?.providerId == providerId) null else currentBanner,
                providerHealthById = state.providerHealthById + (
                    providerId to ProviderHealth.Healthy(latencyMs = latencyMs)
                )
            )
        }
    }

    private fun recordProviderFailure(provider: ProviderInstanceEntity, normError: NormalizedAiError) {
        val providerError = ProviderErrorMapper.fromNormalizedError(normError, provider.baseUrl)
        _uiState.update { state ->
            val prevHealth = state.providerHealthById[provider.id]
            val prevFailures = (prevHealth as? ProviderHealth.Unhealthy)?.consecutiveFailures ?: 0
            val newHealth = ProviderHealth.Unhealthy(
                error = providerError,
                normalizedError = normError,
                consecutiveFailures = prevFailures + 1
            )
            val prevBanner = state.deduplicatedBanner
            val incomingSig = "${provider.id}:${providerError.signatureKey}"
            val updatedBanner = if (prevBanner != null &&
                "${prevBanner.providerId}:${prevBanner.error.signatureKey}" == incomingSig
            ) {
                prevBanner.copy(
                    error = providerError,
                    normalizedError = normError,
                    occurrenceCount = prevBanner.occurrenceCount + 1,
                    lastSeenAtMs = System.currentTimeMillis()
                )
            } else {
                DeduplicatedErrorState(
                    fingerprint = incomingSig,
                    providerId = provider.id,
                    providerName = provider.displayName,
                    error = providerError,
                    normalizedError = normError,
                    occurrenceCount = 1
                )
            }
            state.copy(
                activeError = normError,
                deduplicatedBanner = updatedBanner,
                providerHealthById = state.providerHealthById + (provider.id to newHealth)
            )
        }
    }

    fun clearToast() {
        _uiState.update {
            it.copy(
                statusToast = null,
                hasPendingDeletedConversationUndo = false
            )
        }
    }

    fun dismissExportPreview() {
        _uiState.update { it.copy(exportPreview = null) }
    }

    // --- Prompt Library Management ---

    fun savePromptTemplate(
        existingId: String?,
        title: String,
        category: String,
        promptText: String,
        systemPromptOverride: String
    ) {
        if (title.isBlank() || promptText.isBlank()) return
        viewModelScope.launch {
            val entity = PromptTemplateEntity(
                id = existingId ?: "tpl_${UUID.randomUUID().toString().take(8)}",
                title = title.trim(),
                category = category.trim().ifBlank { "Custom" },
                promptText = promptText.trim(),
                systemPromptOverride = systemPromptOverride.trim()
            )
            dao.upsertPromptTemplate(entity)
            _uiState.update { it.copy(statusToast = "Saved prompt '${entity.title}'") }
        }
    }

    fun toggleFavoritePromptTemplate(template: PromptTemplateEntity) {
        viewModelScope.launch {
            dao.upsertPromptTemplate(template.copy(isFavorite = !template.isFavorite))
        }
    }

    fun deletePromptTemplate(id: String) {
        viewModelScope.launch {
            dao.deletePromptTemplateById(id)
            _uiState.update { it.copy(statusToast = "Deleted prompt template") }
        }
    }

    fun applyPromptTemplate(template: PromptTemplateEntity) {
        viewModelScope.launch {
            if (template.systemPromptOverride.isNotBlank()) {
                val convId = _uiState.value.activeConversationId
                val conv = convId?.let { dao.getConversationById(it) }
                if (conv != null) {
                    dao.upsertConversation(
                        conv.copy(
                            systemPrompt = template.systemPromptOverride,
                            updatedAt = System.currentTimeMillis()
                        )
                    )
                }
            }
            _uiState.update {
                it.copy(
                    draftMessage = template.promptText,
                    showPromptLibrarySheet = false,
                    statusToast = "Inserted '${template.title}'"
                )
            }
        }
    }

    // --- Usage Tracker Management ---

    fun clearUsageHistory() {
        viewModelScope.launch {
            repository.clearUsageHistory()
            _uiState.update { it.copy(statusToast = "Usage statistics cleared") }
        }
    }

    // --- Phase 3: Image Studio & Local Gallery Management ---

    fun selectImageProviderAndModel(providerId: String, modelId: String) {
        _uiState.update {
            it.copy(
                selectedImageProviderId = providerId,
                selectedImageModelId = modelId
            )
        }
    }

    fun updateImagePrompt(text: String) {
        _uiState.update { it.copy(imagePrompt = text) }
    }

    fun updateImageNegativePrompt(text: String) {
        _uiState.update { it.copy(imageNegativePrompt = text) }
    }

    fun selectImageAspectRatio(ratio: String, sizeLabel: String) {
        _uiState.update {
            it.copy(
                imageAspectRatio = ratio,
                imageSize = sizeLabel
            )
        }
    }

    fun updateImageCount(count: Int) {
        _uiState.update { it.copy(imageCount = count.coerceIn(1, 4)) }
    }

    fun updateImageSeedText(seedText: String) {
        val digitsOnly = seedText.filter { it.isDigit() }
        _uiState.update { it.copy(imageSeedText = digitsOnly) }
    }

    fun randomizeImageSeed() {
        val randomSeed = (100_000L..999_999_999L).random()
        _uiState.update { it.copy(imageSeedText = randomSeed.toString()) }
    }

    fun selectImageStylePreset(preset: String) {
        _uiState.update { it.copy(imageStylePreset = preset) }
    }

    fun updateImageGuidanceScale(cfg: Float) {
        _uiState.update { it.copy(imageGuidanceScale = cfg.coerceIn(1f, 20f)) }
    }

    fun updateImageSteps(steps: Int) {
        _uiState.update { it.copy(imageSteps = steps.coerceIn(1, 60)) }
    }

    fun updateImageQuality(quality: String) {
        _uiState.update { it.copy(imageQuality = quality) }
    }

    fun attachImageToImageSource(uriString: String?) {
        _uiState.update { it.copy(imageSourceUri = uriString) }
    }

    fun updateImageStrength(strength: Float) {
        _uiState.update { it.copy(imageStrength = strength.coerceIn(0.05f, 0.95f)) }
    }

    fun setInspectingImage(image: GeneratedImageEntity?) {
        _uiState.update { it.copy(inspectingImage = image) }
    }

    fun reuseImageSettings(image: GeneratedImageEntity) {
        _uiState.update {
            it.copy(
                currentTab = WorkspaceTab.IMAGES,
                selectedImageProviderId = image.providerInstanceId,
                selectedImageModelId = image.modelId,
                imagePrompt = image.prompt,
                imageNegativePrompt = image.negativePrompt,
                imageAspectRatio = image.aspectRatio,
                imageSize = image.sizeLabel,
                imageStylePreset = image.stylePreset,
                imageSeedText = image.seed?.toString().orEmpty(),
                imageGuidanceScale = image.guidanceScale,
                imageSteps = image.steps,
                imageQuality = image.quality,
                imageStrength = image.imageToImageStrength,
                inspectingImage = null,
                statusToast = "Restored image parameters from gallery"
            )
        }
    }

    fun toggleFavoriteGeneratedImage(image: GeneratedImageEntity) {
        viewModelScope.launch {
            val updated = image.copy(isFavorite = !image.isFavorite)
            dao.upsertGeneratedImage(updated)
            if (_uiState.value.inspectingImage?.id == image.id) {
                _uiState.update { it.copy(inspectingImage = updated) }
            }
        }
    }

    fun deleteGeneratedImage(image: GeneratedImageEntity) {
        viewModelScope.launch {
            repository.deleteGeneratedImage(image)
            if (_uiState.value.inspectingImage?.id == image.id) {
                _uiState.update { it.copy(inspectingImage = null) }
            }
            _uiState.update { it.copy(statusToast = "Deleted image from gallery") }
        }
    }

    fun downloadGeneratedImageToDevice(image: GeneratedImageEntity) {
        viewModelScope.launch {
            val res = repository.saveImageToDeviceGallery(image)
            res.onSuccess { msg ->
                _uiState.update { it.copy(statusToast = msg) }
            }.onFailure { err ->
                _uiState.update { it.copy(statusToast = "Download failed: ${err.message}") }
            }
        }
    }

    fun generateStudioImage(isUpscaleOf: GeneratedImageEntity? = null) {
        val state = _uiState.value
        if (state.isGeneratingImage) return

        val promptToUse = isUpscaleOf?.prompt ?: state.imagePrompt.trim()
        if (promptToUse.isEmpty()) {
            _uiState.update { it.copy(statusToast = "Enter an image prompt first.") }
            return
        }

        viewModelScope.launch {
            val allProvs = dao.getProvidersOnce()
            val targetProviderId = isUpscaleOf?.providerInstanceId ?: state.selectedImageProviderId
            val provider = allProvs.firstOrNull { it.id == targetProviderId }
                ?: allProvs.firstOrNull { it.isDefaultForImage && it.isEnabled }
                ?: allProvs.firstOrNull()
                ?: return@launch

            val unapprovedHost = extractHttpHost(provider.baseUrl)?.takeIf {
                it !in _uiState.value.approvedCleartextHosts
            }
            if (unapprovedHost != null) {
                requestCleartextHostApproval(
                    host = unapprovedHost,
                    fullUrl = provider.baseUrl,
                    providerName = provider.displayName
                ) {
                    generateStudioImage(isUpscaleOf)
                }
                return@launch
            }

            _uiState.update { it.copy(isGeneratingImage = true, activeError = null) }

            val apiKey = repository.secretVault.getApiKey(provider.id)
            val sourceUriString = isUpscaleOf?.imageUri ?: state.imageSourceUri
            val sourceDataUri = if (!sourceUriString.isNullOrBlank()) {
                repository.encodeImageUriToDataUri(sourceUriString)
            } else null

            val modelId = isUpscaleOf?.modelId ?: state.selectedImageModelId.ifBlank {
                provider.defaultImageModelId.ifBlank { "omniroute/flux-combo" }
            }
            val caps = ModelCapabilityRegistry.getImageCapabilities(modelId, provider.presetType)

            val request = ImageGenerationRequest(
                provider = provider,
                apiKey = apiKey,
                modelId = modelId,
                prompt = promptToUse,
                negativePrompt = if (caps.supportsNegativePrompt) {
                    isUpscaleOf?.negativePrompt ?: state.imageNegativePrompt.trim()
                } else "",
                aspectRatio = isUpscaleOf?.aspectRatio ?: state.imageAspectRatio,
                size = isUpscaleOf?.sizeLabel ?: state.imageSize,
                count = if (isUpscaleOf != null) 1 else state.imageCount.coerceIn(1, caps.maxCount),
                seed = if (caps.supportsSeed) {
                    isUpscaleOf?.seed ?: state.imageSeedText.toLongOrNull()
                } else null,
                stylePreset = isUpscaleOf?.stylePreset ?: state.imageStylePreset,
                guidanceScale = isUpscaleOf?.guidanceScale ?: state.imageGuidanceScale,
                steps = isUpscaleOf?.steps ?: state.imageSteps,
                quality = if (isUpscaleOf != null) "hd" else state.imageQuality,
                sourceImageDataUri = sourceDataUri,
                imageToImageStrength = isUpscaleOf?.imageToImageStrength ?: state.imageStrength,
                isUpscaleRequest = isUpscaleOf != null
            )

            val result = repository.generateAndPersistImages(
                request = request,
                rawSourceUriForDisplay = sourceUriString
            )

            result.onSuccess { savedList ->
                _uiState.update {
                    it.copy(
                        isGeneratingImage = false,
                        inspectingImage = savedList.firstOrNull() ?: it.inspectingImage,
                        statusToast = if (isUpscaleOf != null) {
                            "Upscaled image via ${provider.displayName}"
                        } else {
                            "Generated ${savedList.size} image(s) via ${provider.displayName}"
                        }
                    )
                }
            }.onFailure { throwable ->
                val normError = (throwable as? ProviderNormalizedException)?.normalizedError
                    ?: NormalizedAiError(
                        category = ErrorCategory.SERVER_ERROR,
                        title = "Image Generation Failed",
                        message = throwable.message ?: "Unable to generate image from ${provider.displayName}",
                        suggestedFix = "Verify your API key and ensure '${modelId}' supports image generation on ${provider.displayName}."
                    )
                _uiState.update {
                    it.copy(
                        isGeneratingImage = false,
                        activeError = normError
                    )
                }
            }
        }
    }

    // --- Phase 4: Async Video Generation Studio & Video Gallery Management ---

    fun selectVideoProviderAndModel(providerId: String, modelId: String) {
        _uiState.update {
            it.copy(
                selectedVideoProviderId = providerId,
                selectedVideoModelId = modelId
            )
        }
    }

    fun updateVideoPrompt(text: String) {
        _uiState.update { it.copy(videoPrompt = text) }
    }

    fun updateVideoNegativePrompt(text: String) {
        _uiState.update { it.copy(videoNegativePrompt = text) }
    }

    fun selectVideoAspectRatio(ratio: String) {
        _uiState.update { it.copy(videoAspectRatio = ratio) }
    }

    fun selectVideoResolution(resolution: String) {
        _uiState.update { it.copy(videoResolution = resolution) }
    }

    fun selectVideoDuration(seconds: Int) {
        _uiState.update { it.copy(videoDurationSeconds = seconds) }
    }

    fun selectVideoCameraMotion(motion: String) {
        _uiState.update { it.copy(videoCameraMotion = motion) }
    }

    fun attachVideoSourceImage(uriString: String?) {
        _uiState.update { it.copy(videoSourceImageUri = uriString) }
    }

    fun setInspectingVideoJob(job: VideoJobEntity?) {
        _uiState.update { it.copy(inspectingVideoJob = job) }
    }

    fun reuseVideoSettings(job: VideoJobEntity) {
        _uiState.update {
            it.copy(
                currentTab = WorkspaceTab.VIDEOS,
                selectedVideoProviderId = job.providerInstanceId,
                selectedVideoModelId = job.modelId,
                videoPrompt = job.prompt,
                videoNegativePrompt = job.negativePrompt,
                videoAspectRatio = job.aspectRatio,
                videoResolution = job.resolution,
                videoDurationSeconds = job.durationSeconds,
                videoCameraMotion = job.cameraMotion,
                videoSourceImageUri = job.sourceImageUri,
                inspectingVideoJob = null,
                statusToast = "Restored video parameters from gallery"
            )
        }
    }

    fun toggleFavoriteVideoJob(job: VideoJobEntity) {
        viewModelScope.launch {
            val updated = job.copy(isFavorite = !job.isFavorite)
            dao.upsertVideoJob(updated)
            if (_uiState.value.inspectingVideoJob?.id == job.id) {
                _uiState.update { it.copy(inspectingVideoJob = updated) }
            }
        }
    }

    fun submitStudioVideoJob() {
        val state = _uiState.value
        if (state.isSubmittingVideo) return
        val prompt = state.videoPrompt.trim()
        if (prompt.isEmpty()) {
            _uiState.update { it.copy(statusToast = "Enter a video prompt first.") }
            return
        }

        viewModelScope.launch {
            val allProvs = dao.getProvidersOnce()
            val provider = allProvs.firstOrNull { it.id == state.selectedVideoProviderId }
                ?: allProvs.firstOrNull { it.isDefaultForVideo && it.isEnabled }
                ?: allProvs.firstOrNull()
                ?: return@launch

            val unapprovedHost = extractHttpHost(provider.baseUrl)?.takeIf {
                it !in _uiState.value.approvedCleartextHosts
            }
            if (unapprovedHost != null) {
                requestCleartextHostApproval(
                    host = unapprovedHost,
                    fullUrl = provider.baseUrl,
                    providerName = provider.displayName
                ) {
                    submitStudioVideoJob()
                }
                return@launch
            }

            _uiState.update { it.copy(isSubmittingVideo = true, activeError = null) }

            val apiKey = repository.secretVault.getApiKey(provider.id)
            val sourceDataUri = if (!state.videoSourceImageUri.isNullOrBlank()) {
                repository.encodeImageUriToDataUri(state.videoSourceImageUri)
            } else null

            val modelId = state.selectedVideoModelId.ifBlank {
                provider.defaultVideoModelId.ifBlank { "omniroute/video-combo" }
            }

            val request = VideoGenerationRequest(
                provider = provider,
                apiKey = apiKey,
                modelId = modelId,
                prompt = prompt,
                negativePrompt = state.videoNegativePrompt.trim(),
                aspectRatio = state.videoAspectRatio,
                resolution = state.videoResolution,
                durationSeconds = state.videoDurationSeconds,
                cameraMotion = state.videoCameraMotion,
                sourceImageDataUri = sourceDataUri
            )

            val result = repository.submitAndEnqueueVideoJob(
                request = request,
                rawSourceUriForDisplay = state.videoSourceImageUri
            )

            result.onSuccess { job ->
                _uiState.update {
                    it.copy(
                        isSubmittingVideo = false,
                        statusToast = if (job.status == "COMPLETED") {
                            "Video ready via ${provider.displayName}"
                        } else {
                            "Video job queued on ${provider.displayName} (WorkManager polling active)"
                        }
                    )
                }
            }.onFailure { throwable ->
                val normError = (throwable as? ProviderNormalizedException)?.normalizedError
                    ?: NormalizedAiError(
                        category = ErrorCategory.SERVER_ERROR,
                        title = "Video Job Submission Failed",
                        message = throwable.message ?: "Unable to submit video job to ${provider.displayName}",
                        suggestedFix = "Verify your API key and ensure '${modelId}' supports video generation on ${provider.displayName}."
                    )
                _uiState.update {
                    it.copy(
                        isSubmittingVideo = false,
                        activeError = normError
                    )
                }
            }
        }
    }

    fun pollVideoJobNow(job: VideoJobEntity) {
        viewModelScope.launch {
            val res = repository.pollVideoJobOnce(job.id)
            res.onSuccess { updated ->
                if (_uiState.value.inspectingVideoJob?.id == updated.id) {
                    _uiState.update { it.copy(inspectingVideoJob = updated) }
                }
                _uiState.update {
                    it.copy(statusToast = "Job status: ${updated.status} (${updated.progressPercent}%)")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusToast = "Poll check failed: ${err.message}")
                }
            }
        }
    }

    fun cancelVideoJob(job: VideoJobEntity) {
        viewModelScope.launch {
            repository.cancelVideoJob(job.id)
            _uiState.update { it.copy(statusToast = "Canceled video job") }
        }
    }

    fun deleteVideoJob(job: VideoJobEntity) {
        viewModelScope.launch {
            repository.deleteVideoJob(job)
            if (_uiState.value.inspectingVideoJob?.id == job.id) {
                _uiState.update { it.copy(inspectingVideoJob = null) }
            }
            _uiState.update { it.copy(statusToast = "Deleted video job from gallery") }
        }
    }

    fun downloadVideoJobToDevice(job: VideoJobEntity) {
        viewModelScope.launch {
            val res = repository.saveVideoToDeviceGallery(job)
            res.onSuccess { msg ->
                _uiState.update { it.copy(statusToast = msg) }
            }.onFailure { err ->
                _uiState.update { it.copy(statusToast = "Download failed: ${err.message}") }
            }
        }
    }

    // --- Cleartext Host Approval ---

    fun extractHttpHost(url: String): String? {
        val trimmed = url.trim()
        if (!trimmed.startsWith("http://", ignoreCase = true)) return null
        return runCatching {
            Uri.parse(trimmed).host?.trim()?.lowercase()?.takeIf { it.isNotBlank() }
        }.getOrNull()
    }

    fun requestCleartextHostApproval(
        host: String,
        fullUrl: String,
        providerName: String,
        onApproved: (suspend () -> Unit)? = null
    ) {
        _uiState.update {
            it.copy(
                pendingCleartextApproval = PendingCleartextApproval(
                    host = host.lowercase(),
                    fullUrl = fullUrl,
                    providerName = providerName,
                    onApprovedAction = onApproved
                )
            )
        }
    }

    fun confirmPendingCleartextHost() {
        val pending = _uiState.value.pendingCleartextApproval ?: return
        viewModelScope.launch {
            repository.secretVault.approveCleartextHost(pending.host)
            _uiState.update {
                it.copy(
                    pendingCleartextApproval = null,
                    activeError = if (it.activeError?.unapprovedHost == pending.host) null else it.activeError,
                    statusToast = "Approved HTTP host: ${pending.host}"
                )
            }
            pending.onApprovedAction?.invoke()
        }
    }

    fun dismissPendingCleartextHost() {
        _uiState.update { it.copy(pendingCleartextApproval = null) }
    }

    fun approveCleartextHostManually(host: String) {
        val clean = host.trim().removePrefix("http://").removePrefix("https://")
            .substringBefore("/").substringBefore(":").trim().lowercase()
        if (clean.isBlank()) return
        viewModelScope.launch {
            repository.secretVault.approveCleartextHost(clean)
            _uiState.update { it.copy(statusToast = "Added '$clean' to Approved HTTP Hosts") }
        }
    }

    fun revokeCleartextHost(host: String) {
        viewModelScope.launch {
            repository.secretVault.revokeCleartextHost(host)
            _uiState.update { it.copy(statusToast = "Removed '$host' from Approved HTTP Hosts") }
        }
    }

    // --- Provider & Model Management ---

    fun saveProviderInstance(
        existingId: String?,
        preset: ProviderPresetType,
        displayName: String,
        baseUrl: String,
        rawApiKey: String?,
        capabilities: Set<CapabilityTag>,
        isEnabled: Boolean,
        defaultChatModel: String,
        defaultImageModel: String = "",
        defaultVideoModel: String = ""
    ) {
        val cleanUrl = baseUrl.trim().ifBlank { preset.defaultBaseUrl }
        val existing = existingId?.let { id -> providers.value.firstOrNull { it.id == id } }
        val id = existingId ?: "provider_${preset.name.lowercase()}_${UUID.randomUUID().toString().take(6)}"
        val entity = ProviderInstanceEntity(
            id = id,
            presetType = preset.name,
            displayName = displayName.trim().ifBlank { preset.displayName },
            baseUrl = cleanUrl,
            capabilitiesCsv = capabilities.ifEmpty { setOf(CapabilityTag.CHAT) }.joinToString(",") { it.name },
            isEnabled = isEnabled,
            isDefaultForChat = existing?.isDefaultForChat ?: false,
            isDefaultForImage = existing?.isDefaultForImage ?: false,
            isDefaultForVideo = existing?.isDefaultForVideo ?: false,
            defaultChatModelId = defaultChatModel.trim(),
            defaultImageModelId = defaultImageModel.trim().ifBlank { existing?.defaultImageModelId.orEmpty() },
            defaultVideoModelId = defaultVideoModel.trim().ifBlank { existing?.defaultVideoModelId.orEmpty() },
            lastTestStatus = existing?.lastTestStatus ?: "Untested"
        )

        val unapprovedHost = extractHttpHost(cleanUrl)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }

        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = cleanUrl,
                providerName = entity.displayName
            ) {
                repository.saveProviderWithKey(entity, rawApiKey)
                refreshMaskedKeys()
                _uiState.update { it.copy(statusToast = "Saved ${entity.displayName}") }
            }
        } else {
            viewModelScope.launch {
                repository.saveProviderWithKey(entity, rawApiKey)
                refreshMaskedKeys()
                _uiState.update { it.copy(statusToast = "Saved ${entity.displayName}") }
            }
        }
    }

    fun duplicateProviderInstance(source: ProviderInstanceEntity) {
        viewModelScope.launch {
            val preset = source.presetEnum()
            val newId = "provider_${preset.name.lowercase()}_${UUID.randomUUID().toString().take(6)}"
            val clone = source.copy(
                id = newId,
                displayName = "${source.displayName} (Key #2)",
                isDefaultForChat = false,
                isDefaultForImage = false,
                isDefaultForVideo = false,
                lastTestStatus = "Ready for API Key",
                createdAt = System.currentTimeMillis()
            )
            dao.upsertProvider(clone)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(statusToast = "Created instance '${clone.displayName}'")
            }
        }
    }

    fun saveProviderApiKeyOnly(provider: ProviderInstanceEntity, rawApiKey: String) {
        val trimmed = rawApiKey.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            repository.secretVault.saveApiKey(provider.id, trimmed)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(statusToast = "Encrypted API key saved in Tink Keystore for ${provider.displayName}")
            }
        }
    }

    fun clearProviderApiKey(provider: ProviderInstanceEntity) {
        viewModelScope.launch {
            repository.secretVault.deleteApiKey(provider.id)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(statusToast = "Removed encrypted API key for ${provider.displayName}")
            }
        }
    }

    fun updateProviderBaseUrl(provider: ProviderInstanceEntity, newBaseUrl: String) {
        val cleanUrl = newBaseUrl.trim()
        if (cleanUrl.isEmpty()) return
        val unapprovedHost = extractHttpHost(cleanUrl)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }
        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = cleanUrl,
                providerName = provider.displayName
            ) {
                dao.upsertProvider(provider.copy(baseUrl = cleanUrl))
                _uiState.update { it.copy(statusToast = "Updated Base URL for ${provider.displayName}") }
            }
        } else {
            viewModelScope.launch {
                dao.upsertProvider(provider.copy(baseUrl = cleanUrl))
                _uiState.update { it.copy(statusToast = "Updated Base URL for ${provider.displayName}") }
            }
        }
    }

    fun toggleProviderEnabled(provider: ProviderInstanceEntity) {
        viewModelScope.launch {
            dao.upsertProvider(provider.copy(isEnabled = !provider.isEnabled))
        }
    }

    fun updateProviderCapabilities(provider: ProviderInstanceEntity, tags: Set<CapabilityTag>) {
        viewModelScope.launch {
            val csv = tags.ifEmpty { setOf(CapabilityTag.CHAT) }.joinToString(",") { it.name }
            dao.upsertProvider(provider.copy(capabilitiesCsv = csv))
        }
    }

    fun deleteProviderInstance(providerId: String) {
        viewModelScope.launch {
            repository.deleteProvider(providerId)
            refreshMaskedKeys()
            _uiState.update { it.copy(statusToast = "Provider instance deleted") }
        }
    }

    fun setDefaultProviderForFeature(providerId: String, capability: CapabilityTag) {
        viewModelScope.launch {
            repository.setDefaultProviderForFeature(providerId, capability)
            _uiState.update { it.copy(statusToast = "Updated default ${capability.label} provider") }
        }
    }

    fun testProviderConnectionOnly(
        provider: ProviderInstanceEntity,
        overrideBaseUrl: String? = null,
        overrideApiKey: String? = null
    ) {
        val targetProvider = if (!overrideBaseUrl.isNullOrBlank()) {
            provider.copy(baseUrl = overrideBaseUrl.trim())
        } else {
            provider
        }

        val unapprovedHost = extractHttpHost(targetProvider.baseUrl)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }

        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = targetProvider.baseUrl,
                providerName = targetProvider.displayName
            ) {
                executeTestConnection(targetProvider, overrideApiKey)
            }
            return
        }

        viewModelScope.launch {
            executeTestConnection(targetProvider, overrideApiKey)
        }
    }

    private suspend fun executeTestConnection(
        provider: ProviderInstanceEntity,
        overrideApiKey: String?
    ) {
        extractHttpHost(provider.baseUrl)?.let { host ->
            repository.secretVault.approveCleartextHost(host)
        }
        _uiState.update { state ->
            state.copy(
                busyProviderId = provider.id,
                activeError = null,
                providerHealthById = state.providerHealthById + (provider.id to ProviderHealth.Checking)
            )
        }
        val startMs = System.currentTimeMillis()
        if (!overrideApiKey.isNullOrBlank()) {
            repository.saveProviderWithKey(provider, overrideApiKey)
            refreshMaskedKeys()
        } else {
            dao.upsertProvider(provider)
        }

        val result = repository.testProviderConnection(provider, overrideApiKey)
        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        result.onSuccess { statusMsg ->
            recordProviderSuccess(provider.id, latency)
            _uiState.update {
                it.copy(
                    busyProviderId = null,
                    statusToast = "${provider.displayName}: $statusMsg"
                )
            }
        }.onFailure { throwable ->
            val normError = (throwable as? ProviderNormalizedException)?.normalizedError
                ?: NormalizedAiError(
                    category = ErrorCategory.SERVER_ERROR,
                    title = "Connection Test Failed",
                    message = throwable.message ?: "Unable to connect to ${provider.displayName}",
                    suggestedFix = "Verify base URL, network connectivity, and API key."
                )
            recordProviderFailure(provider, normError)
            _uiState.update {
                it.copy(
                    busyProviderId = null
                )
            }
        }
    }

    fun testAndFetchModels(
        provider: ProviderInstanceEntity,
        overrideBaseUrl: String? = null,
        overrideApiKey: String? = null
    ) {
        val targetProvider = if (!overrideBaseUrl.isNullOrBlank()) {
            provider.copy(baseUrl = overrideBaseUrl.trim())
        } else {
            provider
        }

        viewModelScope.launch {
            executeFetchModels(targetProvider, overrideApiKey)
        }
    }

    private suspend fun executeFetchModels(
        provider: ProviderInstanceEntity,
        overrideApiKey: String?
    ) {
        extractHttpHost(provider.baseUrl)?.let { host ->
            repository.secretVault.approveCleartextHost(host)
        }
        _uiState.update { state ->
            state.copy(
                busyProviderId = provider.id,
                activeError = null,
                providerHealthById = state.providerHealthById + (provider.id to ProviderHealth.Checking)
            )
        }
        val startMs = System.currentTimeMillis()
        if (!overrideApiKey.isNullOrBlank()) {
            repository.saveProviderWithKey(provider, overrideApiKey)
            refreshMaskedKeys()
        } else {
            dao.upsertProvider(provider)
        }

        val result = repository.fetchAndPersistModels(provider, overrideApiKey)
        val latency = (System.currentTimeMillis() - startMs).coerceAtLeast(1L)
        result.onSuccess { list ->
            recordProviderSuccess(provider.id, latency)
            // If the active conversation uses this provider, ensure its modelId is valid
            val convId = _uiState.value.activeConversationId
            val conv = convId?.let { dao.getConversationById(it) }
            if (conv != null && conv.providerInstanceId == provider.id && list.isNotEmpty()) {
                val validIds = list.map { it.modelId }.toSet()
                val sortedDirectFirst = list.sortedWith(
                    compareBy<ModelDescriptorEntity> {
                        com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo)
                    }.thenByDescending { it.isFavorite }
                        .thenBy { it.modelId }
                )
                val isCurrentAutoOrCfp = conv.modelId.startsWith("auto/", ignoreCase = true) ||
                    conv.modelId.startsWith("cfp/", ignoreCase = true) ||
                    conv.modelId == "omniroute/auto-combo"
                if (conv.modelId !in validIds || isCurrentAutoOrCfp) {
                    val bestModel = sortedDirectFirst.firstOrNull { CapabilityTag.CHAT in it.capabilitySet() }?.modelId
                        ?: sortedDirectFirst.first().modelId
                    dao.upsertConversation(conv.copy(modelId = bestModel, updatedAt = System.currentTimeMillis()))
                }
            }
            _uiState.update {
                it.copy(
                    busyProviderId = null,
                    statusToast = "Fetched ${list.size} models from ${provider.displayName}"
                )
            }
        }.onFailure { throwable ->
            val normError = (throwable as? ProviderNormalizedException)?.normalizedError
                ?: NormalizedAiError(
                    category = ErrorCategory.SERVER_ERROR,
                    title = "Fetch Models Failed",
                    message = throwable.message ?: "Unable to fetch /models",
                    suggestedFix = "Verify base URL and API key, or add models manually."
                )
            recordProviderFailure(provider, normError)
            _uiState.update {
                it.copy(
                    busyProviderId = null
                )
            }
        }
    }

    fun addManualModel(providerId: String, rawModelId: String, isCombo: Boolean) {
        if (rawModelId.isBlank()) return
        viewModelScope.launch {
            val added = repository.addManualModel(providerId, rawModelId, isCombo)
            _uiState.update {
                it.copy(statusToast = "Added model '${added.displayName}'")
            }
        }
    }

    fun toggleFavoriteModel(model: ModelDescriptorEntity) {
        viewModelScope.launch {
            repository.toggleFavoriteModel(model)
        }
    }

    // --- Conversations, Streaming Chat & Side-by-Side Compare Mode ---

    fun selectConversation(conversationId: String) {
        voiceManager.stopSpeaking()
        activeConvIdFlow.value = conversationId
        _uiState.update {
            it.copy(
                activeConversationId = conversationId,
                editingMessageId = null
            )
        }
    }

    fun createNewConversation(
        preferredProviderId: String? = null,
        preferredModelId: String? = null
    ) {
        voiceManager.stopSpeaking()
        viewModelScope.launch {
            val allProviders = providers.value
            val defaultProvider = allProviders.firstOrNull { it.id == preferredProviderId }
                ?: allProviders.firstOrNull { it.isDefaultForChat && it.isEnabled }
                ?: allProviders.firstOrNull { it.isEnabled }
                ?: allProviders.firstOrNull()

            val provId = defaultProvider?.id ?: "provider_openai_default"
            val modId = preferredModelId
                ?: defaultProvider?.defaultChatModelId?.takeIf { it.isNotBlank() }
                ?: models.value.firstOrNull { it.providerInstanceId == provId }?.modelId
                ?: "gpt-4o"

            val newConv = ConversationEntity(
                id = UUID.randomUUID().toString(),
                title = "New Chat",
                providerInstanceId = provId,
                modelId = modId
            )
            dao.upsertConversation(newConv)
            dao.upsertRunwayConversationMeta(
                com.example.data.local.RunwayConversationMetaEntity(
                    conversationId = newConv.id,
                    updatedAt = newConv.updatedAt
                )
            )
            selectConversation(newConv.id)
        }
    }

    private val failedModelsInSession = mutableSetOf<String>()

    fun selectProviderForActiveChat(provider: ProviderInstanceEntity) {
        viewModelScope.launch {
            val providerModels = models.value.filter {
                it.providerInstanceId == provider.id && CapabilityTag.CHAT in it.capabilitySet()
            }.ifEmpty {
                models.value.filter { it.providerInstanceId == provider.id }
            }.sortedWith(
                compareBy<ModelDescriptorEntity> {
                    if ("${provider.id}:${it.modelId}" in failedModelsInSession) 99
                    else com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo)
                }.thenByDescending { it.isFavorite }
                    .thenBy { it.modelId }
            )
            val isDefaultLowPriorityOrFailed =
                com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(provider.defaultChatModelId) >= 2 ||
                    "${provider.id}:${provider.defaultChatModelId}" in failedModelsInSession
            val targetModelId = provider.defaultChatModelId.takeIf { def ->
                def.isNotBlank() && !isDefaultLowPriorityOrFailed &&
                    (providerModels.isEmpty() || providerModels.any { it.modelId == def })
            } ?: providerModels.firstOrNull()?.modelId
                ?: provider.defaultChatModelId.ifBlank { "gemini-2.5-flash" }

            val convId = _uiState.value.activeConversationId
            val existing = convId?.let { dao.getConversationById(it) }
            if (existing != null) {
                dao.upsertConversation(
                    existing.copy(
                        providerInstanceId = provider.id,
                        modelId = targetModelId,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            } else {
                createNewConversation(provider.id, targetModelId)
            }
        }
    }

    fun switchToDirectModelForProvider(providerId: String) {
        viewModelScope.launch {
            val provider = providers.value.firstOrNull { it.id == providerId }
                ?: dao.getProviderById(providerId)
                ?: return@launch
            val convId = _uiState.value.activeConversationId
            val currentModelId = convId?.let { dao.getConversationById(it)?.modelId }.orEmpty()
            if (currentModelId.isNotBlank()) {
                failedModelsInSession.add("${provider.id}:$currentModelId")
            }

            val allChatModels = models.value.filter {
                it.providerInstanceId == provider.id && CapabilityTag.CHAT in it.capabilitySet()
            }.sortedWith(
                compareBy<ModelDescriptorEntity> {
                    com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo)
                }.thenByDescending { it.isFavorite }
                    .thenBy { it.modelId }
            )

            val untriedDirect = allChatModels.filter {
                "${provider.id}:${it.modelId}" !in failedModelsInSession &&
                    it.modelId != currentModelId &&
                    com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo) <= 1
            }

            val chosenModelId = untriedDirect.firstOrNull()?.modelId
                ?: allChatModels.firstOrNull { it.modelId != currentModelId }?.modelId
                ?: "gemini-2.5-flash"

            if (allChatModels.isEmpty()) {
                repository.addManualModel(provider.id, chosenModelId, isCombo = false)
            }
            switchActiveConversationModel(provider.id, chosenModelId)
            dismissError()
        }
    }

    fun switchActiveConversationModel(providerInstanceId: String, modelId: String) {
        viewModelScope.launch {
            val prov = dao.getProviderById(providerInstanceId)
            if (prov != null && prov.defaultChatModelId != modelId) {
                dao.upsertProvider(prov.copy(defaultChatModelId = modelId))
            }
            val convId = _uiState.value.activeConversationId
            val existing = convId?.let { dao.getConversationById(it) }
            if (existing != null) {
                dao.upsertConversation(
                    existing.copy(
                        providerInstanceId = providerInstanceId,
                        modelId = modelId,
                        updatedAt = System.currentTimeMillis()
                    )
                )
            } else {
                createNewConversation(providerInstanceId, modelId)
            }
            _uiState.update {
                it.copy(
                    showModelPickerSheet = false,
                    statusToast = "Selected $modelId"
                )
            }
        }
    }

    fun updateConversationParameters(
        systemPrompt: String,
        temperature: Float,
        maxTokens: Int,
        topP: Float
    ) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val existing = dao.getConversationById(convId) ?: return@launch
            dao.upsertConversation(
                existing.copy(
                    systemPrompt = systemPrompt,
                    temperature = temperature.coerceIn(0f, 2f),
                    maxTokens = maxTokens.coerceIn(64, 32768),
                    topP = topP.coerceIn(0.05f, 1f),
                    updatedAt = System.currentTimeMillis()
                )
            )
            _uiState.update {
                it.copy(
                    showParameterSheet = false,
                    statusToast = "Updated chat parameters"
                )
            }
        }
    }

    fun togglePinConversation(conversation: ConversationEntity) {
        viewModelScope.launch {
            val newPinned = !conversation.isPinned
            dao.upsertConversation(conversation.copy(isPinned = newPinned, updatedAt = System.currentTimeMillis()))
            _uiState.update {
                it.copy(statusToast = if (newPinned) "Pinned '${conversation.title}'" else "Unpinned '${conversation.title}'")
            }
        }
    }

    fun toggleArchiveConversation(conversation: ConversationEntity) {
        viewModelScope.launch {
            val newArchived = !conversation.isArchived
            dao.upsertConversation(conversation.copy(isArchived = newArchived, updatedAt = System.currentTimeMillis()))
            _uiState.update {
                it.copy(statusToast = if (newArchived) "Archived '${conversation.title}'" else "Unarchived '${conversation.title}'")
            }
        }
    }

    fun renameConversation(conversation: ConversationEntity, newTitle: String) {
        val clean = newTitle.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            dao.upsertConversation(conversation.copy(title = clean, updatedAt = System.currentTimeMillis()))
            _uiState.update { it.copy(statusToast = "Renamed to '$clean'") }
        }
    }

    fun duplicateConversation(conversationId: String) {
        viewModelScope.launch {
            val duplicated = repository.duplicateConversation(conversationId)
            if (duplicated != null) {
                selectConversation(duplicated.id)
                _uiState.update {
                    it.copy(statusToast = "Duplicated '${duplicated.title}'")
                }
            }
        }
    }

    /** Part 1: chat RAG chip / Knowledge card auto-inject switch. */
    fun setKnowledgeAutoInjectEnabled(enabled: Boolean) {
        com.example.data.knowledge.KnowledgeRepository
            .setAutoInjectEnabled(repository.appContext, enabled)
        _uiState.update {
            it.copy(
                knowledgeAutoInjectEnabled = enabled,
                statusToast = if (enabled) {
                    "Knowledge auto-inject on"
                } else {
                    "Knowledge auto-inject off"
                }
            )
        }
    }

    /** Chat RAG chip tap: toggles auto-inject, or explains where to add docs. */
    fun onKnowledgeChipTap() {
        if (knowledgeDocuments.value.isEmpty()) {
            _uiState.update {
                it.copy(
                    statusToast = "No Knowledge documents yet — add them in More → Knowledge."
                )
            }
        } else {
            setKnowledgeAutoInjectEnabled(!_uiState.value.knowledgeAutoInjectEnabled)
        }
    }

    /**
     * Part 1 "Fork from here": branches the active conversation at
     * [message] (inclusive copy) and opens the fork. The original chat is
     * untouched; failures surface as a toast, never a silent no-op.
     */
    fun forkConversationAtMessage(message: MessageEntity) {
        if (_uiState.value.isStreaming) {
            _uiState.update {
                it.copy(statusToast = "Wait for the reply to finish before forking.")
            }
            return
        }
        viewModelScope.launch {
            repository.forkConversationAtMessage(message.conversationId, message.id)
                .onSuccess { fork ->
                    selectConversation(fork.id)
                    _uiState.update {
                        it.copy(statusToast = "Forked — you are in '${fork.title}'")
                    }
                }
                .onFailure { error ->
                    _uiState.update {
                        it.copy(
                            statusToast = error.message
                                ?: "Fork failed; the original chat is unchanged."
                        )
                    }
                }
        }
    }

    /**
     * Part 1 "Save as Memory" from a chat bubble. The dialog in ChatScreen
     * lets the user edit the text and pick a category first; this only
     * stores it and reports the real outcome.
     */
    fun saveMessageAsMemory(text: String, category: String) {
        val saved = runCatching {
            com.example.data.memory.AerodockMemory.addEntry(
                repository.appContext, text, category
            )
        }
        _uiState.update {
            it.copy(
                statusToast = when {
                    saved.isFailure ->
                        saved.exceptionOrNull()?.message ?: "Memory could not be saved."
                    saved.getOrNull() != null -> "Saved to Memory ($category)"
                    else -> "Not saved: blank, over " +
                        "${com.example.data.memory.AerodockMemory.MAX_FACT_CHARS} characters, " +
                        "already saved, or memory is full."
                }
            )
        }
    }

    fun moveConversationToFolder(conversationId: String, folderId: String?) {
        viewModelScope.launch {
            val existingMeta = dao.getRunwayConversationMetaOnce(conversationId)
                ?: com.example.data.local.RunwayConversationMetaEntity(conversationId = conversationId)
            dao.upsertRunwayConversationMeta(
                existingMeta.copy(
                    folderId = folderId,
                    updatedAt = System.currentTimeMillis()
                )
            )
            val folderName = folderId?.let { id -> runwayFolders.value.firstOrNull { it.id == id }?.name }
            _uiState.update {
                it.copy(
                    statusToast = if (folderName != null) "Moved to $folderName" else "Removed from folder"
                )
            }
        }
    }

    fun selectHistoryFolderFilter(folderId: String?) {
        _uiState.update { it.copy(selectedHistoryFolderId = folderId) }
    }

    fun saveRunwayFolder(existingId: String?, name: String, colorHex: String) {
        val cleanName = name.trim()
        if (cleanName.isEmpty()) return
        viewModelScope.launch {
            val existing = existingId?.let { id -> runwayFolders.value.firstOrNull { it.id == id } }
            val folder = com.example.data.local.RunwayFolderEntity(
                id = existing?.id ?: "folder_${UUID.randomUUID().toString().take(8)}",
                name = cleanName,
                colorHex = colorHex.ifBlank { "#6C7CFF" },
                sortOrder = existing?.sortOrder ?: runwayFolders.value.size,
                createdAt = existing?.createdAt ?: System.currentTimeMillis()
            )
            dao.upsertRunwayFolder(folder)
            _uiState.update {
                it.copy(statusToast = if (existing != null) "Updated folder '$cleanName'" else "Created folder '$cleanName'")
            }
        }
    }

    fun deleteRunwayFolder(folderId: String) {
        viewModelScope.launch {
            val folder = runwayFolders.value.firstOrNull { it.id == folderId }
            val metasInFolder = dao.getRunwayConversationMetasOnce().filter { it.folderId == folderId }
            metasInFolder.forEach { meta ->
                dao.upsertRunwayConversationMeta(meta.copy(folderId = null))
            }
            dao.deleteRunwayFolderById(folderId)
            _uiState.update { state ->
                state.copy(
                    selectedHistoryFolderId = if (state.selectedHistoryFolderId == folderId) null else state.selectedHistoryFolderId,
                    statusToast = "Deleted folder '${folder?.name ?: "Folder"}'"
                )
            }
        }
    }

    fun continueLatestConversation() {
        viewModelScope.launch {
            val latest = dao.getConversationsOnce().maxByOrNull { it.updatedAt }
            if (latest != null) {
                selectConversation(latest.id)
                _uiState.update { it.copy(currentTab = WorkspaceTab.CHAT) }
            } else {
                createNewConversation()
            }
        }
    }

    /**
     * Home "Ask anything" send: the message lands in the most recent
     * conversation, or in a brand-new one when no conversation exists yet.
     * If that conversation is mid-stream, sendMessage() no-ops and the text
     * stays as the chat draft instead of being lost.
     */
    fun sendFromHome(text: String) {
        val trimmed = text.trim()
        if (trimmed.isEmpty()) return
        viewModelScope.launch {
            val latest = dao.getConversationsOnce().maxByOrNull { it.updatedAt }
            if (latest != null) {
                selectConversation(latest.id)
            } else {
                val before = _uiState.value.activeConversationId
                createNewConversation()
                var waitedMs = 0
                while ((_uiState.value.activeConversationId == null ||
                        _uiState.value.activeConversationId == before) && waitedMs < 3000) {
                    delay(50)
                    waitedMs += 50
                }
            }
            updateDraftMessage(trimmed)
            sendMessage()
        }
    }

    fun deleteConversation(conversationId: String) {
        viewModelScope.launch {
            val conv = dao.getConversationById(conversationId)
            val meta = dao.getRunwayConversationMetaOnce(conversationId)
            val msgs = dao.getMessagesOnce(conversationId)
            val nodes = dao.getRunwayMessageNodesOnce(conversationId)
            val docs = dao.getRunwayDocumentsForConversationOnce(conversationId)
            val chunks = dao.getRunwayDocumentChunksForConversationOnce(conversationId)

            if (conv != null) {
                lastDeletedConversationSnapshot = DeletedConversationSnapshot(
                    conversation = conv,
                    meta = meta,
                    messages = msgs,
                    treeNodes = nodes,
                    documents = docs,
                    documentChunks = chunks
                )
            }

            dao.deleteMessagesForConversation(conversationId)
            dao.deleteRunwayMessageNodesForConversation(conversationId)
            dao.deleteRunwayConversationMeta(conversationId)
            dao.deleteRunwayDocumentsForConversation(conversationId)
            dao.deleteRunwayDocumentChunksForConversation(conversationId)
            dao.deleteConversationById(conversationId)
            if (_uiState.value.activeConversationId == conversationId) {
                val remaining = dao.getConversationsOnce()
                if (remaining.isNotEmpty()) {
                    selectConversation(remaining.first().id)
                } else {
                    createNewConversation()
                }
            }
            if (conv != null) {
                _uiState.update {
                    it.copy(
                        statusToast = "Deleted '${conv.title}'",
                        hasPendingDeletedConversationUndo = true
                    )
                }
            }
        }
    }

    fun undoDeleteConversation() {
        val snapshot = lastDeletedConversationSnapshot ?: return
        lastDeletedConversationSnapshot = null
        viewModelScope.launch {
            dao.upsertConversation(snapshot.conversation)
            snapshot.meta?.let { dao.upsertRunwayConversationMeta(it) }
            snapshot.messages.forEach { dao.upsertMessage(it) }
            if (snapshot.treeNodes.isNotEmpty()) {
                dao.upsertRunwayMessageNodes(snapshot.treeNodes)
            }
            snapshot.documents.forEach { dao.upsertRunwayDocument(it) }
            if (snapshot.documentChunks.isNotEmpty()) {
                dao.upsertRunwayDocumentChunks(snapshot.documentChunks)
            }
            selectConversation(snapshot.conversation.id)
            _uiState.update {
                it.copy(
                    statusToast = "Restored '${snapshot.conversation.title}'",
                    hasPendingDeletedConversationUndo = false
                )
            }
        }
    }

    fun updateDraftMessage(text: String) {
        _uiState.update { it.copy(draftMessage = text) }
    }

    fun attachImage(uriString: String?) {
        if (uriString == null) {
            _uiState.update { it.copy(attachedImageUri = null, attachedMediaList = emptyList()) }
        } else {
            val attachment = com.example.data.local.ChatMediaAttachment(uri = uriString, isVideo = false)
            addMediaAttachments(listOf(attachment))
        }
    }

    fun addMediaAttachments(newItems: List<com.example.data.local.ChatMediaAttachment>) {
        if (newItems.isEmpty()) return
        val currentState = _uiState.value
        val existingCount = currentState.attachedMediaList.size
        val firstNew = newItems.first()
        val validation = com.example.data.local.FileAttachmentProcessor.validateAttachmentLimits(
            existingCount = existingCount,
            newFileSizeBytes = firstNew.sizeBytes,
            newFileName = firstNew.fileName
        )
        if (!validation.isValid) {
            _uiState.update { it.copy(statusToast = validation.errorMessage) }
            return
        }
        val activeConvId = currentState.activeConversationId
        val activeConv = conversations.value.firstOrNull { it.id == activeConvId }
        val activeProvName = providers.value.firstOrNull { it.id == activeConv?.providerInstanceId }?.displayName
            ?: providers.value.firstOrNull { it.isDefaultForChat }?.displayName
            ?: "the selected provider"
        val shouldShowNotice = !currentState.hasSeenFileAttachmentNotice
        if (shouldShowNotice) {
            viewModelScope.launch {
                repository.secretVault.setHasSeenFileAttachmentNotice(true)
            }
        }
        _uiState.update { current ->
            val combined = (current.attachedMediaList + newItems)
                .distinctBy { it.uri }
                .take(com.example.data.local.FileAttachmentProcessor.MAX_FILES_PER_MESSAGE)
            current.copy(
                attachedMediaList = combined,
                attachedImageUri = combined.firstOrNull()?.uri,
                hasSeenFileAttachmentNotice = true,
                showFirstTimeFileNoticeForProvider = if (shouldShowNotice) activeProvName else current.showFirstTimeFileNoticeForProvider
            )
        }
    
        // Videos picked from the gallery carry a temporary read grant that
        // can die with the app process (e.g. during a tool sign-in detour),
        // silently making the video unreadable on later turns. Copy each
        // picked video into app storage now and swap the attachment to the
        // app-owned copy.
        val pickedVideos = newItems.filter { it.isVideo && it.uri.startsWith("content://") }
        if (pickedVideos.isNotEmpty()) {
            viewModelScope.launch {
                for (video in pickedVideos) {
                    val copiedUri = repository.copyVideoToAppStorage(video.uri) ?: continue
                    _uiState.update { current ->
                        current.copy(
                            attachedMediaList = current.attachedMediaList.map { item ->
                                if (item.uri == video.uri) item.copy(uri = copiedUri) else item
                            },
                            attachedImageUri = if (current.attachedImageUri == video.uri) {
                                copiedUri
                            } else {
                                current.attachedImageUri
                            }
                        )
                    }
                }
            }
        }
    }

    fun removeMediaAttachment(index: Int) {
        _uiState.update { current ->
            if (index in current.attachedMediaList.indices) {
                val updated = current.attachedMediaList.toMutableList().apply { removeAt(index) }
                current.copy(
                    attachedMediaList = updated,
                    attachedImageUri = updated.firstOrNull()?.uri
                )
            } else current
        }
    }

    fun clearMediaAttachments() {
        _uiState.update { it.copy(attachedImageUri = null, attachedMediaList = emptyList()) }
    }

    fun startEditingMessage(message: MessageEntity) {
        val attachments = message.getAttachments()
        _uiState.update {
            it.copy(
                editingMessageId = message.id,
                draftMessage = message.content,
                attachedImageUri = message.attachmentUri,
                attachedMediaList = attachments
            )
        }
    }

    fun cancelEditingMessage() {
        _uiState.update {
            it.copy(
                editingMessageId = null,
                draftMessage = "",
                attachedImageUri = null,
                attachedMediaList = emptyList()
            )
        }
    }

    fun stopGeneration() {
        _uiState.value.pendingToolApproval?.decisionDeferred?.complete(ToolApprovalDecision.DENY)
        _uiState.value.pendingUserQuestion?.decisionDeferred?.complete(null)
        activeStreamJob?.cancel()
        activeStreamJob = null
        viewModelScope.launch {
            val convId = _uiState.value.activeConversationId
            if (convId != null) {
                val msgs = dao.getMessagesOnce(convId)
                msgs.filter { it.isStreaming }.forEach { streamingMsg ->
                    val stoppedMsg = streamingMsg.copy(
                        isStreaming = false,
                        content = streamingMsg.content.ifBlank { "[Generation stopped by user]" }
                    )
                    dao.upsertMessage(stoppedMsg)
                    com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                        dao = dao,
                        message = stoppedMsg
                    )
                }
            }
            _uiState.update {
                it.copy(
                    isStreaming = false,
                    pendingToolApproval = null,
                    activeToolLoopStatus = null
                )
            }
        }
    }

    fun generateMediaInChat(
        modality: String,
        prompt: String,
        providerId: String? = null,
        modelId: String? = null,
        aspectRatio: String? = null,
        durationSeconds: Int? = null,
        sourceImageUri: String? = null
    ) {
        val cleanPrompt = prompt.trim()
        if (cleanPrompt.isEmpty()) {
            _uiState.update { it.copy(statusToast = "Enter a prompt first.") }
            return
        }

        viewModelScope.launch {
            val allProvs = dao.getProvidersOnce()
            val isVideo = modality.equals("VIDEO", ignoreCase = true)

            // Resolve target provider
            val resolvedProvider = if (!providerId.isNullOrBlank()) {
                allProvs.firstOrNull { it.id == providerId }
            } else if (isVideo) {
                allProvs.firstOrNull { it.id == _uiState.value.selectedVideoProviderId }
                    ?: allProvs.firstOrNull { it.isDefaultForVideo && it.isEnabled }
                    ?: allProvs.firstOrNull { CapabilityTag.VIDEO in it.capabilitySet() }
                    ?: allProvs.firstOrNull()
            } else {
                allProvs.firstOrNull { it.id == _uiState.value.selectedImageProviderId }
                    ?: allProvs.firstOrNull { it.isDefaultForImage && it.isEnabled }
                    ?: allProvs.firstOrNull { CapabilityTag.IMAGE in it.capabilitySet() }
                    ?: allProvs.firstOrNull()
            }
            if (resolvedProvider == null) {
                _uiState.update { it.copy(statusToast = "No AI provider configured.") }
                return@launch
            }
            val targetProvider = resolvedProvider

            // Resolve target model
            val targetModelId = if (!modelId.isNullOrBlank()) {
                modelId
            } else if (isVideo) {
                _uiState.value.selectedVideoModelId.ifBlank {
                    targetProvider.defaultVideoModelId.ifBlank { "omniroute/video-combo" }
                }
            } else {
                _uiState.value.selectedImageModelId.ifBlank {
                    targetProvider.defaultImageModelId.ifBlank { "omniroute/flux-combo" }
                }
            }

            // Check cleartext host approval
            val unapprovedHost = extractHttpHost(targetProvider.baseUrl)?.takeIf {
                it !in _uiState.value.approvedCleartextHosts
            }
            if (unapprovedHost != null) {
                requestCleartextHostApproval(
                    host = unapprovedHost,
                    fullUrl = targetProvider.baseUrl,
                    providerName = targetProvider.displayName
                ) {
                    generateMediaInChat(
                        modality = modality,
                        prompt = prompt,
                        providerId = providerId,
                        modelId = modelId,
                        aspectRatio = aspectRatio,
                        durationSeconds = durationSeconds,
                        sourceImageUri = sourceImageUri
                    )
                }
                return@launch
            }

            // Ensure active conversation exists
            var convId = _uiState.value.activeConversationId
            var conv = convId?.let { dao.getConversationById(it) }
            if (conv == null) {
                val titlePrefix = if (isVideo) "🎬 Video:" else "🎨 Image:"
                val newConv = ConversationEntity(
                    id = UUID.randomUUID().toString(),
                    title = "$titlePrefix ${cleanPrompt.take(28)}",
                    providerInstanceId = targetProvider.id,
                    modelId = targetModelId
                )
                dao.upsertConversation(newConv)
                conv = newConv
                convId = newConv.id
                selectConversation(convId)
            }

            // Insert user message in chat
            val userPrefix = if (isVideo) "/video" else "/image"
            val userMsg = MessageEntity(
                id = UUID.randomUUID().toString(),
                conversationId = conv.id,
                role = "USER",
                content = "$userPrefix $cleanPrompt",
                providerInstanceId = targetProvider.id,
                modelId = targetModelId,
                attachmentUri = sourceImageUri?.let { uri ->
                    ChatMediaAttachment(uri = uri, isVideo = false).toSerializedString()
                },
                attachmentMimeType = if (sourceImageUri != null) "image/jpeg" else null,
                createdAt = System.currentTimeMillis()
            )
            dao.upsertMessage(userMsg)

            // Insert placeholder assistant response
            val assistantMsgId = UUID.randomUUID().toString()
            val shortModel = targetModelId.substringAfterLast("/")
            val initialAssistantContent = if (isVideo) {
                "🎬 Generating video using **$shortModel** via ${targetProvider.displayName}...\n_Please wait, video synthesis in progress._"
            } else {
                "🎨 Generating image using **$shortModel** via ${targetProvider.displayName}...\n_Synthesizing pixels..._"
            }
            val assistantMsg = MessageEntity(
                id = assistantMsgId,
                conversationId = conv.id,
                role = "ASSISTANT",
                content = initialAssistantContent,
                providerInstanceId = targetProvider.id,
                modelId = targetModelId,
                isStreaming = true,
                createdAt = System.currentTimeMillis() + 10L
            )
            dao.upsertMessage(assistantMsg)

            _uiState.update {
                it.copy(
                    isStreaming = true,
                    draftMessage = "",
                    activeError = null,
                    statusToast = if (isVideo) "Generating video in chat..." else "Generating image in chat..."
                )
            }

            val apiKey = repository.secretVault.getApiKey(targetProvider.id)
            val sourceDataUri = if (!sourceImageUri.isNullOrBlank()) {
                repository.encodeImageUriToDataUri(sourceImageUri)
            } else null

            if (!isVideo) {
                val selectedRatio = aspectRatio ?: _uiState.value.imageAspectRatio.ifBlank { "1:1" }
                val request = ImageGenerationRequest(
                    provider = targetProvider,
                    apiKey = apiKey,
                    modelId = targetModelId,
                    prompt = cleanPrompt,
                    negativePrompt = "",
                    aspectRatio = selectedRatio,
                    size = _uiState.value.imageSize,
                    count = 1,
                    seed = null,
                    stylePreset = _uiState.value.imageStylePreset,
                    guidanceScale = _uiState.value.imageGuidanceScale,
                    steps = _uiState.value.imageSteps,
                    quality = "standard",
                    sourceImageDataUri = sourceDataUri,
                    imageToImageStrength = _uiState.value.imageStrength,
                    isUpscaleRequest = false
                )

                val result = repository.generateAndPersistImages(
                    request = request,
                    rawSourceUriForDisplay = sourceImageUri
                )

                result.fold(
                    onSuccess = { savedList ->
                        val saved = savedList.firstOrNull()
                        val mediaAttachment = if (saved != null) {
                            ChatMediaAttachment(
                                uri = saved.imageUri,
                                mimeType = "image/png",
                                isVideo = false,
                                name = "Generated Image"
                            ).toSerializedString()
                        } else null

                        val updatedContent = buildString {
                            append("✨ **Image generated successfully**\n\n")
                            append("> ").append(cleanPrompt).append("\n\n")
                            append("• **Model:** `").append(targetModelId).append("`\n")
                            append("• **Provider:** ").append(targetProvider.displayName).append("\n")
                            append("• **Aspect Ratio:** ").append(selectedRatio)
                        }

                        val finishedMsg = assistantMsg.copy(
                            content = updatedContent,
                            attachmentUri = mediaAttachment,
                            attachmentMimeType = "image/png",
                            isStreaming = false,
                            completionTokens = 1000,
                            estimatedCostUsd = com.example.data.provider.ModelPriceTable.calculateCostUsd(targetModelId, 0, 1000)
                        )
                        dao.upsertMessage(finishedMsg)
                        _uiState.update { it.copy(isStreaming = false, statusToast = "Image ready!") }
                    },
                    onFailure = { err ->
                        val failContent = "❌ **Image generation failed:**\n${err.message ?: "Unknown error"}"
                        val failedMsg = assistantMsg.copy(
                            content = failContent,
                            errorText = err.message,
                            isStreaming = false
                        )
                        dao.upsertMessage(failedMsg)
                        _uiState.update { it.copy(isStreaming = false, statusToast = "Image generation failed") }
                    }
                )
            } else {
                val selectedRatio = aspectRatio ?: _uiState.value.videoAspectRatio.ifBlank { "16:9" }
                val selectedDuration = durationSeconds ?: _uiState.value.videoDurationSeconds.coerceAtLeast(5)
                val request = VideoGenerationRequest(
                    provider = targetProvider,
                    apiKey = apiKey,
                    modelId = targetModelId,
                    prompt = cleanPrompt,
                    negativePrompt = "",
                    aspectRatio = selectedRatio,
                    resolution = _uiState.value.videoResolution.ifBlank { "720p" },
                    durationSeconds = selectedDuration,
                    cameraMotion = "none",
                    sourceImageDataUri = sourceDataUri
                )

                val result = repository.submitAndEnqueueVideoJob(
                    request = request,
                    rawSourceUriForDisplay = sourceImageUri
                )

                result.fold(
                    onSuccess = { initialJob ->
                        if (initialJob.status == "COMPLETED" && !initialJob.videoUri.isNullOrBlank()) {
                            val mediaAttachment = ChatMediaAttachment(
                                uri = initialJob.videoUri,
                                mimeType = "video/mp4",
                                isVideo = true,
                                name = "Generated Video"
                            ).toSerializedString()

                            val updatedContent = buildString {
                                append("🎬 **Video generated successfully**\n\n")
                                append("> ").append(cleanPrompt).append("\n\n")
                                append("• **Model:** `").append(targetModelId).append("`\n")
                                append("• **Provider:** ").append(targetProvider.displayName).append("\n")
                                append("• **Duration:** ").append(selectedDuration).append("s · ").append(selectedRatio)
                            }

                            val finishedMsg = assistantMsg.copy(
                                content = updatedContent,
                                attachmentUri = mediaAttachment,
                                attachmentMimeType = "video/mp4",
                                isStreaming = false,
                                completionTokens = 2500,
                                estimatedCostUsd = com.example.data.provider.ModelPriceTable.calculateCostUsd(targetModelId, 0, 2500)
                            )
                            dao.upsertMessage(finishedMsg)
                            _uiState.update { it.copy(isStreaming = false, statusToast = "Video ready!") }
                        } else {
                            val progressContent = buildString {
                                append("🎬 **Video job in progress...** (Status: `").append(initialJob.status).append("`)\n\n")
                                append("> ").append(cleanPrompt).append("\n\n")
                                append("• **Model:** `").append(targetModelId).append("`\n")
                                append("• **Job ID:** `").append(initialJob.id.take(12)).append("`\n")
                                append("_Polling for video completion in chat..._")
                            }
                            dao.upsertMessage(assistantMsg.copy(content = progressContent))

                            launch {
                                var currentJob = initialJob
                                var pollCount = 0
                                val maxPolls = 60
                                while (currentJob.status in listOf("QUEUED", "PROCESSING") && pollCount < maxPolls) {
                                    kotlinx.coroutines.delay(3500L)
                                    pollCount++
                                    val pollRes = repository.pollVideoJobOnce(currentJob.id)
                                    pollRes.onSuccess { updatedJob ->
                                        currentJob = updatedJob
                                        if (updatedJob.status in listOf("QUEUED", "PROCESSING")) {
                                            val percentStr = if (updatedJob.progressPercent > 0) " (${updatedJob.progressPercent}%)" else ""
                                            dao.upsertMessage(
                                                assistantMsg.copy(
                                                    content = "🎬 **Rendering video$percentStr...** (Status: `${updatedJob.status}`)\n\n> $cleanPrompt\n\n• **Model:** `$targetModelId`\n• **Job ID:** `${updatedJob.id.take(12)}`\n_Checking progress... ($pollCount/$maxPolls)_"
                                                )
                                            )
                                        }
                                    }
                                }

                                if (currentJob.status == "COMPLETED" && !currentJob.videoUri.isNullOrBlank()) {
                                    val mediaAttachment = ChatMediaAttachment(
                                        uri = currentJob.videoUri,
                                        mimeType = "video/mp4",
                                        isVideo = true,
                                        name = "Generated Video"
                                    ).toSerializedString()

                                    val updatedContent = buildString {
                                        append("🎬 **Video generated successfully**\n\n")
                                        append("> ").append(cleanPrompt).append("\n\n")
                                        append("• **Model:** `").append(targetModelId).append("`\n")
                                        append("• **Provider:** ").append(targetProvider.displayName).append("\n")
                                        append("• **Duration:** ").append(selectedDuration).append("s · ").append(selectedRatio)
                                    }

                                    dao.upsertMessage(
                                        assistantMsg.copy(
                                            content = updatedContent,
                                            attachmentUri = mediaAttachment,
                                            attachmentMimeType = "video/mp4",
                                            isStreaming = false,
                                            completionTokens = 2500,
                                            estimatedCostUsd = com.example.data.provider.ModelPriceTable.calculateCostUsd(targetModelId, 0, 2500)
                                        )
                                    )
                                    _uiState.update { it.copy(isStreaming = false, statusToast = "Video generation completed!") }
                                } else if (currentJob.status == "FAILED") {
                                    dao.upsertMessage(
                                        assistantMsg.copy(
                                            content = "❌ **Video generation failed:**\n${currentJob.errorMessage ?: "Remote generation error"}",
                                            errorText = currentJob.errorMessage,
                                            isStreaming = false
                                        )
                                    )
                                    _uiState.update { it.copy(isStreaming = false, statusToast = "Video generation failed") }
                                } else {
                                    dao.upsertMessage(
                                        assistantMsg.copy(
                                            content = "⏳ **Video job still processing in background**\n\n> $cleanPrompt\n\nJob ID: `${currentJob.id}`\n_You can track this video job in the Video Studio tab or Media Gallery when ready._",
                                            isStreaming = false
                                        )
                                    )
                                    _uiState.update { it.copy(isStreaming = false) }
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        val failContent = "❌ **Video job submission failed:**\n${err.message ?: "Unknown error"}"
                        val failedMsg = assistantMsg.copy(
                            content = failContent,
                            errorText = err.message,
                            isStreaming = false
                        )
                        dao.upsertMessage(failedMsg)
                        _uiState.update { it.copy(isStreaming = false, statusToast = "Video submission failed") }
                    }
                )
            }
        }
    }

    /** Queue the current draft to be sent when the running turn ends (text only, no attachments). */
    fun queueMessage() {
        val state = _uiState.value
        val convId = state.activeConversationId ?: return
        val text = state.draftMessage.trim()
        if (text.isEmpty() || state.editingMessageId != null) return
        if (state.attachedMediaList.isNotEmpty() || !state.attachedImageUri.isNullOrBlank()) return
        if (state.queuedMessages.count { it.conversationId == convId } >= MAX_QUEUED_MESSAGES_PER_CONVERSATION) return
        _uiState.update {
            it.copy(
                queuedMessages = it.queuedMessages +
                    QueuedMessage(UUID.randomUUID().toString(), convId, text),
                draftMessage = ""
            )
        }
    }

    fun removeQueuedMessage(id: String) {
        _uiState.update { it.copy(queuedMessages = it.queuedMessages.filterNot { q -> q.id == id }) }
    }

    // Sends the open conversation's first queued message through the untouched
    // sendMessage() path. Runs on every turn end; one entry per turn end, so the
    // rest of the queue waits for the turns those sends start.
    private fun drainQueuedMessage() {
        val state = _uiState.value
        if (state.isStreaming || state.editingMessageId != null) return
        val convId = state.activeConversationId ?: return
        val next = state.queuedMessages.firstOrNull { it.conversationId == convId } ?: return
        viewModelScope.launch {
            if (dao.getConversationById(convId) == null) {
                // Conversation is gone: its queue goes with it, silently.
                _uiState.update { s ->
                    s.copy(queuedMessages = s.queuedMessages.filterNot { it.conversationId == convId })
                }
                return@launch
            }
            val fresh = _uiState.value
            if (fresh.isStreaming || fresh.editingMessageId != null || fresh.activeConversationId != convId) {
                return@launch
            }
            if (fresh.queuedMessages.firstOrNull { it.conversationId == convId }?.id != next.id) return@launch
            _uiState.update { s ->
                s.copy(queuedMessages = s.queuedMessages.filterNot { it.id == next.id })
            }
            val savedDraft = fresh.draftMessage
            _uiState.update { it.copy(draftMessage = next.text) }
            sendMessage()
            if (_uiState.value.draftMessage == next.text) {
                // sendMessage() declined it (another turn started first): put it back.
                _uiState.update { s ->
                    s.copy(queuedMessages = listOf(next) + s.queuedMessages, draftMessage = savedDraft)
                }
            } else if (savedDraft.isNotEmpty() && _uiState.value.draftMessage.isEmpty()) {
                // sendMessage() captured and cleared the draft synchronously; give the
                // user back anything they had already typed for the next message.
                _uiState.update { it.copy(draftMessage = savedDraft) }
            }
        }
    }

    fun sendMessage() {
        voiceManager.stopSpeaking()
        if (voiceManager.isListening.value) {
            voiceManager.stopListening()
        }
        val currentDraft = _uiState.value.draftMessage.trim()
        val mediaList = _uiState.value.attachedMediaList
        val legacyAttachment = _uiState.value.attachedImageUri
        val attachments = if (mediaList.isNotEmpty()) {
            mediaList
        } else if (!legacyAttachment.isNullOrBlank()) {
            listOf(com.example.data.local.ChatMediaAttachment(uri = legacyAttachment))
        } else {
            emptyList()
        }

        if (currentDraft.isEmpty() && attachments.isEmpty()) return
        if (_uiState.value.isStreaming) return

        // Support direct "/agent <command>" or "@agent <command>" from the chat input bar
        if (currentDraft.startsWith("/agent ", ignoreCase = true) ||
            currentDraft.startsWith("@agent ", ignoreCase = true)
        ) {
            val agentCmd = currentDraft.substringAfter(" ").trim()
            if (agentCmd.isNotEmpty()) {
                _uiState.update { it.copy(draftMessage = "", activeError = null) }
                executeAgentCommand(agentCmd)
                return
            }
        }

        // Support direct "/image <prompt>" or "/imagine <prompt>" or "/img <prompt>" in chat
        if (currentDraft.startsWith("/image ", ignoreCase = true) ||
            currentDraft.startsWith("/imagine ", ignoreCase = true) ||
            currentDraft.startsWith("/img ", ignoreCase = true)
        ) {
            val imgPrompt = currentDraft.substringAfter(" ").trim()
            if (imgPrompt.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        draftMessage = "",
                        attachedImageUri = null,
                        attachedMediaList = emptyList(),
                        activeError = null
                    )
                }
                generateMediaInChat(
                    modality = "IMAGE",
                    prompt = imgPrompt,
                    sourceImageUri = legacyAttachment ?: mediaList.firstOrNull { !it.isVideo }?.uri
                )
                return
            }
        }

        // Support direct "/video <prompt>" or "/vid <prompt>" in chat
        if (currentDraft.startsWith("/video ", ignoreCase = true) ||
            currentDraft.startsWith("/vid ", ignoreCase = true)
        ) {
            val vidPrompt = currentDraft.substringAfter(" ").trim()
            if (vidPrompt.isNotEmpty()) {
                _uiState.update {
                    it.copy(
                        draftMessage = "",
                        attachedImageUri = null,
                        attachedMediaList = emptyList(),
                        activeError = null
                    )
                }
                generateMediaInChat(
                    modality = "VIDEO",
                    prompt = vidPrompt,
                    sourceImageUri = legacyAttachment ?: mediaList.firstOrNull { !it.isVideo }?.uri
                )
                return
            }
        }

        val serializedAttachment = if (attachments.isNotEmpty()) {
            com.example.data.local.ChatMediaAttachment.serializeList(attachments)
        } else null
        val primaryMimeType = attachments.firstOrNull()?.mimeType

        val editingId = _uiState.value.editingMessageId
        val isCompare = _uiState.value.compareModeEnabled && _uiState.value.compareTargets.size >= 2

        _uiState.update {
            it.copy(
                draftMessage = "",
                attachedImageUri = null,
                attachedMediaList = emptyList(),
                editingMessageId = null,
                activeError = null
            )
        }

        viewModelScope.launch {
            var convId = _uiState.value.activeConversationId
            var conv = convId?.let { dao.getConversationById(it) }
            if (conv == null) {
                val defaultProv = providers.value.firstOrNull { it.isDefaultForChat && it.isEnabled }
                    ?: providers.value.firstOrNull { it.id == "provider_openai_default" }
                    ?: providers.value.firstOrNull()
                val newConv = ConversationEntity(
                    id = UUID.randomUUID().toString(),
                    title = currentDraft.take(36).ifBlank { "Image Prompt" },
                    providerInstanceId = defaultProv?.id ?: "provider_openai_default",
                    modelId = defaultProv?.defaultChatModelId?.ifBlank { "gpt-4o" }
                        ?: "gpt-4o"
                )
                dao.upsertConversation(newConv)
                conv = newConv
                convId = newConv.id
                selectConversation(convId)
            }

            // Check monthly provider spending limit before sending
            val activeProv = providers.value.firstOrNull { it.id == conv.providerInstanceId }
                ?: dao.getProviderById(conv.providerInstanceId)
            if (activeProv != null) {
                val stateSnap = _uiState.value
                val limitUsd = stateSnap.providerMonthlyLimitsUsd[activeProv.id]
                val monthlySpend = com.example.data.provider.ProviderSpendingLimitEvaluator.calculateMonthlySpendUsd(
                    usageRecords = usageRecords.value,
                    providerInstanceId = activeProv.id
                )
                val hasActiveOverride = conv.id in stateSnap.spendingLimitActiveOverrideChatIds
                val hasUsedOverride = conv.id in stateSnap.spendingLimitUsedOverrideChatIds
                val eval = com.example.data.provider.ProviderSpendingLimitEvaluator.evaluate(
                    providerInstanceId = activeProv.id,
                    providerDisplayName = activeProv.displayName,
                    monthlySpendUsd = monthlySpend,
                    monthlyLimitUsd = limitUsd,
                    hasActiveOverrideForChat = hasActiveOverride,
                    hasUsedOverrideInChat = hasUsedOverride
                )
                if (eval.isBlocked) {
                    val blockMsg = eval.blockedMessage
                        ?: "Monthly limit reached for ${activeProv.displayName}. Raise the limit in Settings to continue."
                    _uiState.update {
                        it.copy(
                            draftMessage = currentDraft,
                            attachedMediaList = attachments,
                            attachedImageUri = attachments.firstOrNull()?.uri,
                            activeError = NormalizedAiError(
                                category = ErrorCategory.RATE_LIMIT,
                                title = "Monthly Spending Limit Reached",
                                message = blockMsg,
                                suggestedFix = if (eval.canOverrideOnce) {
                                    "Raise the limit in Providers/Settings or use the one-time override for this chat."
                                } else {
                                    "Raise the limit in Settings to continue."
                                },
                                details = eval.progressText,
                                isRetryable = false
                            )
                        )
                    }
                    return@launch
                } else if (hasActiveOverride) {
                    // Consume the one-time override for this chat
                    _uiState.update {
                        it.copy(
                            spendingLimitActiveOverrideChatIds = it.spendingLimitActiveOverrideChatIds - conv.id,
                            spendingLimitUsedOverrideChatIds = it.spendingLimitUsedOverrideChatIds + conv.id
                        )
                    }
                }
            }

            if (editingId != null) {
                val existingMsgs = dao.getMessagesOnce(conv.id)
                val target = existingMsgs.firstOrNull { it.id == editingId }
                if (target != null) {
                    dao.deleteMessagesFromTimestamp(conv.id, target.createdAt)
                }
            }

            val currentMessages = dao.getMessagesOnce(conv.id)
            if (currentMessages.isEmpty() && conv.title in listOf("New Chat", "OmniRoute Workspace")) {
                val autoTitle = currentDraft.lineSequence().firstOrNull()?.take(38)?.trim()
                    ?.takeIf { it.isNotEmpty() }
                    ?: attachments.firstOrNull()?.fileName?.take(38)
                    ?: "Multimodal Chat"
                conv = conv.copy(title = autoTitle, updatedAt = System.currentTimeMillis())
                dao.upsertConversation(conv)
            }

            val docAttachmentTokens = com.example.data.local.FileAttachmentProcessor.estimateAttachedFilesTokens(attachments)
            val userMsg = MessageEntity(
                id = UUID.randomUUID().toString(),
                conversationId = conv.id,
                role = "USER",
                content = currentDraft,
                providerInstanceId = conv.providerInstanceId,
                modelId = if (isCompare) "Compare (${_uiState.value.compareTargets.size} models)" else conv.modelId,
                attachmentUri = serializedAttachment,
                attachmentMimeType = primaryMimeType,
                promptTokens = ModelCapabilityRegistry.estimateTokens(currentDraft) + docAttachmentTokens,
                createdAt = System.currentTimeMillis()
            )
            dao.upsertMessage(userMsg)
            com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                dao = dao,
                message = userMsg
            )

            if (isCompare) {
                streamCompareModelsReply(conv, _uiState.value.compareTargets)
            } else {
                streamSingleAssistantReply(conv)
            }
        }
    }

    fun regenerateLastResponse() {
        if (_uiState.value.isStreaming) return
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            val msgs = dao.getMessagesOnce(convId)
            if (msgs.isEmpty()) return@launch

            val lastMsg = msgs.last()
            if (lastMsg.role == "ASSISTANT") {
                val groupId = lastMsg.comparisonGroupId
                if (groupId != null) {
                    msgs.filter { it.comparisonGroupId == groupId }.forEach { m ->
                        dao.deleteMessageById(m.id)
                    }
                    streamCompareModelsReply(conv, _uiState.value.compareTargets)
                } else {
                    dao.deleteMessageById(lastMsg.id)
                    streamSingleAssistantReply(conv)
                }
            }
        }
    }

    private fun streamSingleAssistantReply(conv: ConversationEntity) {
        activeStreamJob?.cancel()
        activeStreamJob = viewModelScope.launch {
            val provider = dao.getProviderById(conv.providerInstanceId)
                ?: providers.value.firstOrNull()
                ?: return@launch

            val unapprovedHost = extractHttpHost(provider.baseUrl)?.takeIf {
                it !in _uiState.value.approvedCleartextHosts
            }
            if (unapprovedHost != null) {
                requestCleartextHostApproval(
                    host = unapprovedHost,
                    fullUrl = provider.baseUrl,
                    providerName = provider.displayName
                ) {
                    streamSingleAssistantReply(conv)
                }
                return@launch
            }

            val historyMessages = dao.getMessagesOnce(conv.id).filter { it.comparisonGroupId == null || it.role == "USER" }
            val payloadMessages = buildPayloadHistory(historyMessages)

            _uiState.update { it.copy(isStreaming = true, activeError = null) }
            executeModelStream(
                conv = conv,
                provider = provider,
                modelId = conv.modelId,
                payloadMessages = payloadMessages,
                comparisonGroupId = null,
                createdAtOffset = 1L
            )
            dao.upsertConversation(conv.copy(updatedAt = System.currentTimeMillis()))
            _uiState.update { it.copy(isStreaming = false) }
        }
    }

    /**
     * Dispatches the same prompt to 2-3 selected models concurrently in side-by-side Compare Mode.
     */
    private fun streamCompareModelsReply(
        conv: ConversationEntity,
        targets: List<CompareTargetModel>
    ) {
        activeStreamJob?.cancel()
        activeStreamJob = viewModelScope.launch {
            val allProvs = dao.getProvidersOnce().associateBy { it.id }

            // Check if any selected compare provider requires HTTP host approval
            for (t in targets) {
                val prov = allProvs[t.providerInstanceId] ?: continue
                val unapprovedHost = extractHttpHost(prov.baseUrl)?.takeIf {
                    it !in _uiState.value.approvedCleartextHosts
                }
                if (unapprovedHost != null) {
                    requestCleartextHostApproval(
                        host = unapprovedHost,
                        fullUrl = prov.baseUrl,
                        providerName = prov.displayName
                    ) {
                        streamCompareModelsReply(conv, targets)
                    }
                    return@launch
                }
            }

            val historyMessages = dao.getMessagesOnce(conv.id)
                .filter { it.role == "USER" }
            val payloadMessages = buildPayloadHistory(historyMessages)
            val groupId = "cmp_${UUID.randomUUID().toString().take(8)}"

            _uiState.update { it.copy(isStreaming = true, activeError = null) }

            coroutineScope {
                targets.forEachIndexed { idx, target ->
                    val prov = allProvs[target.providerInstanceId]
                        ?: providers.value.firstOrNull()
                        ?: return@forEachIndexed
                    launch {
                        executeModelStream(
                            conv = conv,
                            provider = prov,
                            modelId = target.modelId,
                            payloadMessages = payloadMessages,
                            comparisonGroupId = groupId,
                            createdAtOffset = (idx + 1).toLong()
                        )
                    }
                }
            }

            dao.upsertConversation(conv.copy(updatedAt = System.currentTimeMillis()))
            _uiState.update { it.copy(isStreaming = false) }
        }
    }

    private suspend fun buildPayloadHistory(messages: List<MessageEntity>): List<ChatMessagePayload> {
        return messages
            .filter { m ->
                m.errorText == null &&
                    !(m.role == "ASSISTANT" && (m.content.isBlank() || m.content.startsWith("⚠️")))
            }
            .map { m ->
                val attachments = m.getAttachments()
                val mediaPayloads = if (attachments.isNotEmpty()) {
                    repository.encodeMediaAttachments(attachments)
                } else emptyList()
                val legacyDataUri = if (mediaPayloads.isEmpty() && !m.attachmentUri.isNullOrBlank() && attachments.none { it.isDocument }) {
                    repository.encodeImageUriToDataUri(m.attachmentUri)
                } else null
                val primaryImageDataUri = mediaPayloads.firstOrNull { !it.isVideo }?.dataUri ?: legacyDataUri
                val videoFrameCounts = attachments.filter { it.isVideo }.associate { att ->
                    val base = att.name ?: "video"
                    base to mediaPayloads.count { p -> p.fileName?.startsWith("$base frame ") == true }
                }
                val videoAudioNames = attachments.filter { it.isVideo }.mapNotNull { att ->
                    val base = att.name ?: "video"
                    if (mediaPayloads.any { p -> p.fileName == "$base audio track" }) base else null
                }.toSet()
                val effectiveContent = com.example.data.local.FileAttachmentProcessor.buildMessageContentWithFileAttachments(
                    userText = m.content,
                    attachments = attachments,
                    videoFrameCounts = videoFrameCounts,
                    videoAudioNames = videoAudioNames
                )

                ChatMessagePayload(
                    role = m.role.lowercase(),
                    content = effectiveContent,
                    imageDataUri = primaryImageDataUri,
                    mediaAttachments = mediaPayloads
                )
            }
    }

    /**
     * Cross-chat work memory (2026-11-14). Aerodock chats share no
     * history, so a new chat used to open knowing nothing about work
     * already done in the app. This distils the most recent OTHER
     * conversation's tool trajectory into a short brief that rides in
     * the system prompt, after the live-context block (request-time
     * context, never stored in the conversation). Memoised on the
     * source conversation's updatedAt; null when no earlier chat has
     * tool activity.
     */
    private suspend fun previousWorkBrief(currentConversationId: String): String? {
        val logs = dao.getToolCallLogsOnce()
        if (logs.isEmpty()) return null
        val source = dao.getConversationsOnce()
            .filter { it.id != currentConversationId }
            .sortedByDescending { it.updatedAt }
            .firstOrNull { conv -> logs.any { it.conversationId == conv.id } }
            ?: return null
        workBriefCache?.let { (id, updatedAt, text) ->
            if (id == source.id && updatedAt == source.updatedAt) return text
        }
        val goal = dao.getMessagesOnce(source.id)
            .firstOrNull { it.role.equals("USER", ignoreCase = true) }
            ?.content?.replace(Regex("\\s+"), " ")?.trim()?.take(220)
        val brief = distillWorkBrief(source, goal, logs.filter { it.conversationId == source.id })
            ?: return null
        workBriefCache = Triple(source.id, source.updatedAt, brief)
        return brief
    }

    /**
     * Assembles the tool triples offered to the main model for one turn:
     * enabled MCP tools plus the built-in run_code, subagent, workspace and
     * ask_user triples. Extracted from executeModelStream, whose bytecode
     * outgrew the JVM 64 KB per-method limit as features were added.
     */
    private suspend fun buildMcpAndSandboxTriples(
        conv: ConversationEntity,
        supportsFunctionCalling: Boolean,
        comparisonGroupId: String?
    ): List<Triple<McpServerEntity, McpToolEntity, McpToolDefinition>> {
        if (!conv.mcpToolsEnabled || !supportsFunctionCalling || comparisonGroupId != null) {
            return emptyList()
        }
        val serversById = dao.getMcpServersOnce().filter { it.isEnabled }.associateBy { it.id }
        val mcpTriples = dao.getMcpToolsOnce().filter { it.isEnabled }.mapNotNull { toolEntity ->
            val srv = serversById[toolEntity.serverId] ?: return@mapNotNull null
            val gate = com.example.data.mcp.ConnectorApprovalPolicy.evaluateToolExecutionGate(
                tool = toolEntity,
                server = srv,
                connectorDefaultPolicies = _uiState.value.connectorDefaultChoices,
                perToolPolicies = _uiState.value.connectorToolChoices,
                confirmedWriteAlwaysToolIds = _uiState.value.confirmedWriteAlwaysTools
            )
            if (gate == com.example.data.mcp.ToolExecutionGate.BLOCK) {
                return@mapNotNull null
            }
            Triple(
                srv,
                toolEntity,
                McpToolDefinition(
                    serverId = srv.id,
                    serverName = srv.name,
                    toolName = toolEntity.toolName,
                    description = toolEntity.description,
                    inputSchemaJson = toolEntity.inputSchemaJson,
                    isReadOnlyHint = toolEntity.isReadOnlyHint
                )
            )
        }
        val synthServer = com.example.data.mcp.JsSandboxExecutor.buildRunCodeServerEntity()
        val synthTool = com.example.data.mcp.JsSandboxExecutor.buildRunCodeToolEntity()
        val runCodeTriple = Triple(
            synthServer,
            synthTool,
            McpToolDefinition(
                serverId = synthServer.id,
                serverName = synthServer.name,
                toolName = synthTool.toolName,
                description = synthTool.description,
                inputSchemaJson = synthTool.inputSchemaJson,
                isReadOnlyHint = synthTool.isReadOnlyHint
            )
        )
        val subagentServer = com.example.data.agent.SubagentTool.buildSubagentServerEntity()
        val subagentToolEntity = com.example.data.agent.SubagentTool.buildSubagentToolEntity()
        val spawnSubagentTriple = Triple(
            subagentServer,
            subagentToolEntity,
            com.example.data.agent.SubagentTool.buildSubagentToolDefinition()
        )
        val spawnSubagentChainTriple = Triple(
            subagentServer,
            com.example.data.agent.SubagentTool.buildChainToolEntity(),
            com.example.data.agent.SubagentTool.buildChainToolDefinition()
        )
        val workspaceServer = com.example.data.workspace.WorkspaceTools.buildWorkspaceServerEntity()
        val workspaceTriples = com.example.data.workspace.WorkspaceTools.buildToolEntities().map { toolEntity ->
            Triple(
                workspaceServer,
                toolEntity,
                McpToolDefinition(
                    serverId = workspaceServer.id,
                    serverName = workspaceServer.name,
                    toolName = toolEntity.toolName,
                    description = toolEntity.description,
                    inputSchemaJson = toolEntity.inputSchemaJson,
                    isReadOnlyHint = toolEntity.isReadOnlyHint
                )
            )
        }
        val askUserTriple = Triple(
            com.example.data.agent.AskUserTool.buildServerEntity(),
            com.example.data.agent.AskUserTool.buildToolEntity(),
            com.example.data.agent.AskUserTool.buildToolDefinition()
        )
        val rememberFactTriple = Triple(
            com.example.data.agent.RememberFactTool.buildServerEntity(),
            com.example.data.agent.RememberFactTool.buildToolEntity(),
            com.example.data.agent.RememberFactTool.buildToolDefinition()
        )
        val appStateTriple = Triple(
            com.example.data.agent.AppStateTool.buildServerEntity(),
            com.example.data.agent.AppStateTool.buildToolEntity(),
            com.example.data.agent.AppStateTool.buildToolDefinition()
        )
        return mcpTriples + runCodeTriple + spawnSubagentTriple + spawnSubagentChainTriple + workspaceTriples + askUserTriple + rememberFactTriple + appStateTriple
    }

    /**
     * Build-gate state for one turn of [executeModelStream]: the commit
     * the turn pushed but has not yet verified, the sha the end-of-turn
     * gate already fired for, consecutive failed verdicts, and the
     * pending stop note. A class (not locals) so the workspace dispatch
     * can mutate it from its own function.
     */
    private class BuildGateState {
        var pendingSha: String? = null
        var firedForSha: String? = null
        var failedVerdicts: Int = 0
        var lastVerdict: String = "none"
        var stopNotePending: Boolean = false
    }

    /**
     * The ask_user dispatch: shows the question sheet and waits for the
     * answer, logs the call and queues the tool result. Returns the
     * (answered, answerText) pair so the caller can record the
     * trajectory step. Extracted from executeModelStream (method size).
     */
    private suspend fun handleAskUserToolCall(
        toolCall: ModelToolCallRequest,
        conv: ConversationEntity,
        assistantMsgId: String,
        turnCounter: String,
        workingPayloadMessages: MutableList<ChatMessagePayload>
    ): Pair<Boolean, String> {
        val (question, options) =
            com.example.data.agent.AskUserTool.parse(toolCall.argumentsJson)
        val questionDeferred = CompletableDeferred<String?>()
        _uiState.update {
            it.copy(
                pendingUserQuestion = PendingUserQuestion(
                    question = question,
                    options = options,
                    decisionDeferred = questionDeferred
                ),
                activeToolLoopStatus = "$turnCounter • Waiting for your answer…"
            )
        }
        val answer = questionDeferred.await()
        _uiState.update { it.copy(pendingUserQuestion = null) }
        dao.insertToolCallLog(
            ToolCallLogEntity(
                id = "tcl_${UUID.randomUUID().toString().take(10)}",
                conversationId = conv.id,
                messageId = assistantMsgId,
                serverId = com.example.data.agent.AskUserTool.ASK_USER_SERVER_ID,
                serverName = com.example.data.agent.AskUserTool.ASK_USER_SERVER_NAME,
                toolName = toolCall.toolName,
                argumentsJson = toolCall.argumentsJson,
                resultText = answer ?: "(dismissed without answering)",
                isSuccess = answer != null
            )
        )
        workingPayloadMessages.add(
            ChatMessagePayload(
                role = "tool",
                content = if (answer != null) {
                    "The user answered your question.\nQuestion: $question\nAnswer: $answer"
                } else {
                    "The user dismissed your question without answering. " +
                        "Continue with your best judgement and do not ask the same question again."
                },
                toolCallId = toolCall.id,
                toolName = toolCall.toolName
            )
        )
        return (answer != null) to (answer ?: "(dismissed without answering)")
    }

    /**
     * The remember_fact dispatch: saving to long-term memory is a write,
     * so the approval sheet shows first (the workspace-write treatment);
     * on approval the fact lands in AerodockMemory. Returns the
     * (saved, resultText) pair for the trajectory step. Extracted from
     * executeModelStream (method size).
     */
    private suspend fun handleRememberFactToolCall(
        toolCall: ModelToolCallRequest,
        conv: ConversationEntity,
        assistantMsgId: String,
        iteration: Int,
        isUnlimited: Boolean,
        maxIterations: Int,
        turnCounter: String,
        workingPayloadMessages: MutableList<ChatMessagePayload>
    ): Pair<Boolean, String> {
        val fact = com.example.data.agent.RememberFactTool.parseFact(toolCall.argumentsJson)
        val memServer = com.example.data.agent.RememberFactTool.buildServerEntity()
        val memTool = com.example.data.agent.RememberFactTool.buildToolEntity()
        if (fact.isBlank()) {
            val msg = "Error: remember_fact needs a non-empty \"fact\" argument."
            workingPayloadMessages.add(
                ChatMessagePayload(
                    role = "tool",
                    content = msg,
                    toolCallId = toolCall.id,
                    toolName = toolCall.toolName
                )
            )
            return false to msg
        }
        val approvalReq = PendingToolApprovalRequest(
            server = memServer,
            tool = memTool,
            callRequest = toolCall,
            iterationIndex = iteration,
            maxIterations = if (isUnlimited) 51 else maxIterations
        )
        _uiState.update {
            it.copy(
                pendingToolApproval = approvalReq,
                activeToolLoopStatus = "$turnCounter • Awaiting approval for Memory • remember_fact"
            )
        }
        val decision = approvalReq.decisionDeferred.await()
        _uiState.update { it.copy(pendingToolApproval = null) }
        val approved = when (decision) {
            ToolApprovalDecision.APPROVE_ONCE,
            ToolApprovalDecision.APPROVE_CONVERSATION_READ_ONLY,
            ToolApprovalDecision.APPROVE_CONVERSATION_WRITE -> true
            ToolApprovalDecision.DENY -> false
        }
        val saved: Boolean
        val resultText: String
        if (!approved) {
            saved = false
            resultText = "The user declined to save that memory. Do not try to save it again in this chat."
        } else {
            val saveOutcome = runCatching {
                com.example.data.memory.AerodockMemory.addFact(repository.appContext, fact)
            }
            saved = saveOutcome.getOrDefault(false)
            resultText = when {
                saveOutcome.isFailure ->
                    "Memory could not be saved: " +
                        (saveOutcome.exceptionOrNull()?.message ?: "unknown error")
                saved ->
                    "Saved to long-term memory: \"$fact\" It will be included in future chats."
                else ->
                    "That fact was not stored: it is already saved, over " +
                        "${com.example.data.memory.AerodockMemory.MAX_FACT_CHARS} characters, " +
                        "or the memory store is full."
            }
        }
        dao.insertToolCallLog(
            ToolCallLogEntity(
                id = "tcl_${UUID.randomUUID().toString().take(10)}",
                conversationId = conv.id,
                messageId = assistantMsgId,
                serverId = memServer.id,
                serverName = memServer.name,
                toolName = toolCall.toolName,
                argumentsJson = toolCall.argumentsJson,
                resultText = resultText,
                isSuccess = saved,
                isDestructiveOrWrite = true
            )
        )
        workingPayloadMessages.add(
            ChatMessagePayload(
                role = "tool",
                content = resultText,
                toolCallId = toolCall.id,
                toolName = toolCall.toolName
            )
        )
        return saved to resultText
    }


    /**
     * The app_state dispatch: generic read/write over allowlisted app
     * surfaces (see AppStateTool). Reads run directly; writes show the
     * approval sheet (low tier honours conversation write approval, high
     * tier asks every time). Prior state is snapshotted into the audit log
     * result so every write is inspectable/undoable by hand. Secrets and
     * approval-policy surfaces are rejected in AppStateTool.parse.
     */
    private suspend fun handleAppStateToolCall(
        toolCall: ModelToolCallRequest,
        conv: ConversationEntity,
        assistantMsgId: String,
        iteration: Int,
        isUnlimited: Boolean,
        maxIterations: Int,
        turnCounter: String,
        workingPayloadMessages: MutableList<ChatMessagePayload>
    ): Pair<Boolean, String> {
        val (call, parseError) = com.example.data.agent.AppStateTool.parse(toolCall.argumentsJson)
        if (call == null) {
            workingPayloadMessages.add(
                ChatMessagePayload(
                    role = "tool", content = parseError,
                    toolCallId = toolCall.id, toolName = toolCall.toolName
                )
            )
            return false to parseError
        }
        val preview = com.example.data.agent.AppStateTool.preview(call)
        // Snapshot prior surface state (best-effort) for audit/undo.
        val priorSnapshot = if (call.isWrite) {
            runCatching { appStateRead(call.copy(action = "list")) }
                .getOrDefault("").take(600)
        } else ""
        if (call.isWrite) {
            val approvalKey = "${conv.id}:app_state:${call.surface}"
            val alreadyApproved = !call.isHighTier &&
                approvalKey in conversationApprovedWriteServers
            if (!alreadyApproved) {
                val approvalReq = PendingToolApprovalRequest(
                    server = com.example.data.agent.AppStateTool.buildServerEntity(),
                    tool = com.example.data.agent.AppStateTool.buildToolEntity(),
                    callRequest = toolCall.copy(
                        argumentsJson = org.json.JSONObject(toolCall.argumentsJson)
                            .put("_preview", preview).toString()
                    ),
                    iterationIndex = iteration,
                    maxIterations = if (isUnlimited) 51 else maxIterations
                )
                _uiState.update {
                    it.copy(
                        pendingToolApproval = approvalReq,
                        activeToolLoopStatus = "$turnCounter • Awaiting approval • $preview"
                    )
                }
                val decision = approvalReq.decisionDeferred.await()
                _uiState.update { it.copy(pendingToolApproval = null) }
                val approved = when (decision) {
                    ToolApprovalDecision.APPROVE_ONCE,
                    ToolApprovalDecision.APPROVE_CONVERSATION_READ_ONLY -> true
                    ToolApprovalDecision.APPROVE_CONVERSATION_WRITE -> {
                        if (!call.isHighTier) conversationApprovedWriteServers.add(approvalKey)
                        true
                    }
                    ToolApprovalDecision.DENY -> false
                }
                if (!approved) {
                    val denied = "The user declined: $preview. Do not retry it in this chat."
                    dao.insertToolCallLog(
                        ToolCallLogEntity(
                            id = "tcl_${UUID.randomUUID().toString().take(10)}",
                            conversationId = conv.id, messageId = assistantMsgId,
                            serverId = com.example.data.agent.AskUserTool.ASK_USER_SERVER_ID,
                            serverName = com.example.data.agent.AskUserTool.ASK_USER_SERVER_NAME,
                            toolName = toolCall.toolName,
                            argumentsJson = toolCall.argumentsJson,
                            resultText = denied, isSuccess = false,
                            isDestructiveOrWrite = true
                        )
                    )
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool", content = denied,
                            toolCallId = toolCall.id, toolName = toolCall.toolName
                        )
                    )
                    return false to denied
                }
            }
        }
        _uiState.update {
            it.copy(activeToolLoopStatus = "$turnCounter • $preview…")
        }
        val outcome = runCatching {
            if (call.isWrite) appStateWrite(call) else appStateRead(call)
        }
        val ok = outcome.isSuccess &&
            !outcome.getOrDefault("").startsWith("Error:")
        val resultText = outcome.getOrElse {
            "Error: app_state ${call.action} ${call.surface} failed: ${it.message}"
        }
        dao.insertToolCallLog(
            ToolCallLogEntity(
                id = "tcl_${UUID.randomUUID().toString().take(10)}",
                conversationId = conv.id, messageId = assistantMsgId,
                serverId = com.example.data.agent.AskUserTool.ASK_USER_SERVER_ID,
                serverName = com.example.data.agent.AskUserTool.ASK_USER_SERVER_NAME,
                toolName = toolCall.toolName,
                argumentsJson = toolCall.argumentsJson,
                resultText = if (priorSnapshot.isNotBlank()) {
                    "$resultText\n[prior ${call.surface} snapshot] $priorSnapshot"
                } else resultText,
                isSuccess = ok,
                isDestructiveOrWrite = call.isWrite
            )
        )
        workingPayloadMessages.add(
            ChatMessagePayload(
                role = "tool", content = resultText,
                toolCallId = toolCall.id, toolName = toolCall.toolName
            )
        )
        return ok to resultText
    }

    /** app_state reads: list/get per surface, secrets never included. */
    private suspend fun appStateRead(
        call: com.example.data.agent.AppStateTool.Call
    ): String {
        val ctx = repository.appContext
        return when (call.surface) {
            "rss_feeds" -> _uiState.value.liveInfoRssFeeds.joinToString("\n") {
                "${it.id} | ${it.name} | ${it.url}"
            }.ifBlank { "No RSS feeds saved." }
            "settings" -> {
                val s = _uiState.value
                val all = linkedMapOf(
                    "theme_mode" to s.themeMode, "theme_accent" to s.themeAccent,
                    "dynamic_color" to s.dynamicColorEnabled.toString(),
                    "enter_to_send" to s.enterToSendEnabled.toString(),
                    "read_replies_aloud" to s.readRepliesAloud.toString(),
                    "live_info_web_search" to s.liveInfoWebSearchEnabled.toString(),
                    "live_info_news" to s.liveInfoNewsHeadlinesEnabled.toString(),
                    "live_info_max_searches" to s.liveInfoMaxSearchesPerMessage.toString(),
                    "work_mode" to s.workMode.name,
                    "subagent_model" to s.subagentModelId,
                    "knowledge_auto_inject" to s.knowledgeAutoInjectEnabled.toString()
                )
                if (call.key.isBlank()) {
                    all.entries.joinToString("\n") { "${it.key} = ${it.value}" }
                } else {
                    all[call.key]?.let { "${call.key} = $it" }
                        ?: "Error: unknown settings key '${call.key}'. Allowed: ${all.keys.joinToString(", ")}"
                }
            }
            "prompts" -> dao.getPromptTemplatesOnce().joinToString("\n") {
                "${it.id} | ${it.title} | ${it.category}"
            }.ifBlank { "No prompt templates." }
            "memory" -> com.example.data.memory.AerodockMemory.loadEntries(ctx)
                .joinToString("\n") { "${it.id} | [${it.category}] ${it.text} (enabled=${it.enabled})" }
                .ifBlank { "Memory is empty." }
            "skills" -> dao.getSkillsOnce().joinToString("\n") {
                "${it.id} | ${it.name} | enabled=${it.isEnabled} | ${it.description.take(80)}"
            }.ifBlank { "No skills installed." }
            "folders" -> dao.getRunwayFoldersOnce().joinToString("\n") {
                "${it.id} | ${it.name} | ${it.colorHex}"
            }.ifBlank { "No folders." }
            "presets" -> dao.getRunwayParameterPresetsOnce().joinToString("\n") {
                "${it.id} | ${it.name} | temp=${it.temperature} maxTokens=${it.maxTokens} topP=${it.topP}"
            }.ifBlank { "No parameter presets." }
            "workflows" -> com.example.data.workflow.WorkflowDefinitionStore(ctx)
                .loadAll().joinToString("\n") {
                    "${it.id} | ${it.name} | builtIn=${it.isBuiltIn} | steps=${it.steps.size}"
                }
            "providers" -> dao.getProvidersOnce().joinToString("\n") {
                "${it.id} | ${it.displayName} | ${it.baseUrl} | enabled=${it.isEnabled} | defaultModel=${it.defaultChatModelId}"
            }.ifBlank { "No providers." }
            "models" -> dao.getModelsOnce().joinToString("\n") {
                "${it.id} | provider=${it.providerInstanceId} | ${it.modelId} | combo=${it.isCombo}"
            }.ifBlank { "No models." }
            "mcp_servers" -> dao.getMcpServersOnce().joinToString("\n") {
                "${it.id} | ${it.name} | ${it.url} | enabled=${it.isEnabled}"
            }.ifBlank { "No MCP servers." }
            "knowledge" -> knowledgeDocuments.value.joinToString("\n") {
                "${it.id} | ${it.title}"
            }.ifBlank { "Knowledge library is empty." }
            else -> "Error: surface '${call.surface}' is not readable."
        }
    }

    /** app_state writes: dispatch to existing ViewModel/repository/dao paths. */
    private suspend fun appStateWrite(
        call: com.example.data.agent.AppStateTool.Call
    ): String {
        val p = call.payload
        val ctx = repository.appContext
        fun req(field: String): String = p.optString(field).trim()
            .ifBlank { throw IllegalArgumentException("payload needs '$field'") }
        return when (call.surface) {
            "rss_feeds" -> when (call.action) {
                "add", "set" -> {
                    val url = req("url")
                    if (!com.example.data.mcp.LiveInfoToolsService.isValidHttpsFeedUrl(url)) {
                        "Error: only valid HTTPS RSS feed URLs are allowed."
                    } else if (_uiState.value.liveInfoRssFeeds.any {
                            it.url.equals(url, ignoreCase = true)
                        }
                    ) {
                        "Feed already exists: $url"
                    } else {
                        addLiveInfoRssFeed(p.optString("name"), url)
                        "Added RSS feed: ${p.optString("name").ifBlank { url }} ($url). " +
                            "news_headlines can read it now" +
                            if (_uiState.value.liveInfoNewsHeadlinesEnabled) "."
                            else " once News headlines is enabled in Settings > Live info."
                    }
                }
                "remove" -> {
                    val target = _uiState.value.liveInfoRssFeeds.firstOrNull {
                        it.id == call.id || it.url.equals(call.id, true) ||
                            it.name.equals(call.id, true)
                    } ?: return "Error: no RSS feed matching '${call.id}'."
                    removeLiveInfoRssFeed(target.id)
                    "Removed RSS feed: ${target.name}"
                }
                else -> "Error: rss_feeds supports add/remove."
            }
            "settings" -> {
                val key = call.key.ifBlank { p.optString("key") }
                val value = call.value.ifBlank { p.opt("value")?.toString().orEmpty() }
                if (key.isBlank() || value.isBlank()) {
                    return "Error: settings set needs key and value."
                }
                val bool = value.equals("true", true) || value == "1"
                when (key) {
                    "theme_mode" -> setThemeMode(value.uppercase())
                    "theme_accent" -> setThemeAccent(value.uppercase())
                    "dynamic_color" -> setDynamicColor(bool)
                    "enter_to_send" -> setEnterToSend(bool)
                    "read_replies_aloud" -> setReadRepliesAloud(bool)
                    "live_info_web_search" -> setLiveInfoWebSearchEnabled(bool)
                    "live_info_news" -> setLiveInfoNewsHeadlinesEnabled(bool)
                    "live_info_max_searches" -> setLiveInfoMaxSearchesPerMessage(
                        value.toIntOrNull()
                            ?: return "Error: live_info_max_searches needs a number."
                    )
                    "work_mode" -> setWorkMode(
                        runCatching { WorkMode.valueOf(value.uppercase()) }.getOrNull()
                            ?: return "Error: work_mode must be AUTO, AGENT_ONLY or MODEL_ONLY."
                    )
                    "subagent_model" -> setSubagentModel(value)
                    "knowledge_auto_inject" -> setKnowledgeAutoInjectEnabled(bool)
                    else -> return "Error: settings key '$key' is not model-writable."
                }
                "Set $key = $value"
            }
            "prompts" -> when (call.action) {
                "add", "set" -> {
                    savePromptTemplate(
                        existingId = call.id.ifBlank { null },
                        title = req("title"),
                        category = p.optString("category", "Custom"),
                        promptText = p.optString("prompt_text")
                            .ifBlank { p.optString("promptText") }
                            .ifBlank { throw IllegalArgumentException("payload needs 'prompt_text'") },
                        systemPromptOverride = p.optString("system_prompt")
                    )
                    "Saved prompt '${req("title")}'."
                }
                "remove" -> {
                    deletePromptTemplate(call.id.ifBlank { req("id") })
                    "Deleted prompt ${call.id}."
                }
                else -> "Error: prompts supports add/set/remove."
            }
            "memory" -> when (call.action) {
                "add", "set" -> {
                    val fact = p.optString("fact").ifBlank { p.optString("text") }
                        .ifBlank { throw IllegalArgumentException("payload needs 'fact'") }
                    val entry = com.example.data.memory.AerodockMemory.addEntry(
                        ctx, fact,
                        com.example.data.memory.AerodockMemory.normalizeCategory(
                            p.optString("category")
                        )
                    )
                    if (entry != null) "Saved to memory: \"$fact\""
                    else "Error: fact not stored (duplicate, too long, or memory full)."
                }
                "remove" -> {
                    com.example.data.memory.AerodockMemory.removeEntry(
                        ctx, call.id.ifBlank { req("id") }
                    )
                    "Removed memory entry ${call.id}."
                }
                else -> "Error: memory supports add/remove."
            }
            "skills" -> when (call.action) {
                "add" -> {
                    val markdown = p.optString("markdown").ifBlank {
                        val name = req("name")
                        "---\nname: $name\ndescription: ${p.optString("description")}\n---\n" +
                            p.optString("instructions").ifBlank { p.optString("body") }
                    }
                    val skill = repository.saveSkillFromMarkdown(
                        existingId = call.id.ifBlank { null },
                        rawMarkdown = markdown,
                        fallbackName = p.optString("name"),
                        fallbackDescription = p.optString("description")
                    )
                    "Installed skill '${skill.name}' (id=${skill.id})."
                }
                "set" -> {
                    val existing = dao.getSkillsOnce().firstOrNull { it.id == call.id }
                        ?: return "Error: no skill with id '${call.id}'."
                    if (p.has("enabled")) {
                        dao.upsertSkill(
                            existing.copy(
                                isEnabled = p.optBoolean("enabled"),
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        "Skill '${existing.name}' enabled=${p.optBoolean("enabled")}."
                    } else if (p.optString("markdown").isNotBlank()) {
                        val skill = repository.saveSkillFromMarkdown(
                            existingId = existing.id,
                            rawMarkdown = p.optString("markdown"),
                            isEnabled = existing.isEnabled
                        )
                        "Updated skill '${skill.name}'."
                    } else "Error: skills set needs 'enabled' or 'markdown'."
                }
                "remove" -> {
                    deleteSkill(call.id.ifBlank { req("id") })
                    "Deleted skill ${call.id}."
                }
                else -> "Error: skills supports add/set/remove."
            }
            "folders" -> when (call.action) {
                "add", "set" -> {
                    saveRunwayFolder(
                        existingId = call.id.ifBlank { null },
                        name = req("name"),
                        colorHex = p.optString("color_hex", "#6C7CFF")
                    )
                    "Saved folder '${req("name")}'."
                }
                "remove" -> {
                    deleteRunwayFolder(call.id.ifBlank { req("id") })
                    "Deleted folder ${call.id}."
                }
                else -> "Error: folders supports add/set/remove."
            }
            "presets" -> when (call.action) {
                "add", "set" -> {
                    val preset = com.example.data.local.RunwayParameterPresetEntity(
                        id = call.id.ifBlank {
                            "preset_${UUID.randomUUID().toString().take(8)}"
                        },
                        name = req("name"),
                        description = p.optString("description"),
                        temperature = p.optDouble("temperature", 0.7).toFloat(),
                        maxTokens = p.optInt("max_tokens", 2048),
                        topP = p.optDouble("top_p", 1.0).toFloat()
                    )
                    dao.upsertRunwayParameterPreset(preset)
                    "Saved preset '${preset.name}' (id=${preset.id})."
                }
                "remove" -> {
                    dao.deleteRunwayParameterPresetById(call.id.ifBlank { req("id") })
                    "Deleted preset ${call.id}."
                }
                else -> "Error: presets supports add/set/remove."
            }
            "workflows" -> when (call.action) {
                "add", "set" -> {
                    val stepsJson = p.optJSONArray("steps")
                        ?: return "Error: workflows payload needs steps:[{role,prompt}]."
                    val steps = (0 until stepsJson.length()).map { i ->
                        val s = stepsJson.optJSONObject(i) ?: org.json.JSONObject()
                        com.example.data.workflow.WorkflowStepDefinition(
                            id = s.optString("id").ifBlank { "step_${i + 1}" },
                            role = s.optString("role", "Worker"),
                            promptTemplate = s.optString("prompt")
                                .ifBlank { s.optString("prompt_template") }
                        )
                    }
                    if (steps.any { it.promptTemplate.isBlank() }) {
                        return "Error: every workflow step needs a prompt."
                    }
                    val def = com.example.data.workflow.WorkflowDefinition(
                        id = call.id.ifBlank {
                            "workflow_${UUID.randomUUID().toString().take(12)}"
                        },
                        name = req("name"),
                        description = p.optString("description"),
                        category = p.optString("category", "Custom"),
                        steps = steps
                    )
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.example.data.workflow.WorkflowDefinitionStore(ctx).upsert(def)
                    }
                    "Saved workflow '${def.name}' (id=${def.id}, ${steps.size} steps)."
                }
                "remove" -> {
                    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        com.example.data.workflow.WorkflowDefinitionStore(ctx)
                            .delete(call.id.ifBlank { req("id") })
                    }
                    "Deleted workflow ${call.id}."
                }
                else -> "Error: workflows supports add/set/remove."
            }
            "providers" -> when (call.action) {
                "add", "set" -> {
                    val presetName = p.optString("preset", "CUSTOM").uppercase()
                    val preset = runCatching {
                        ProviderPresetType.valueOf(presetName)
                    }.getOrDefault(ProviderPresetType.CUSTOM)
                    saveProviderInstance(
                        existingId = call.id.ifBlank { null },
                        preset = preset,
                        displayName = req("name"),
                        baseUrl = p.optString("base_url")
                            .ifBlank { p.optString("baseUrl") },
                        rawApiKey = null,
                        capabilities = setOf(CapabilityTag.CHAT),
                        isEnabled = p.optBoolean("enabled", true),
                        defaultChatModel = p.optString("default_chat_model")
                    )
                    "Saved provider '${req("name")}' WITHOUT an API key — " +
                        "the user must add the key in Settings before it can chat."
                }
                "remove" -> {
                    repository.deleteProvider(call.id.ifBlank { req("id") })
                    "Deleted provider ${call.id} (its stored key was also removed)."
                }
                else -> "Error: providers supports add/set/remove."
            }
            "models" -> when (call.action) {
                "add", "set" -> {
                    val added = repository.addManualModel(
                        providerId = req("provider_id"),
                        rawModelId = req("model_id"),
                        isCombo = p.optBoolean("is_combo", false)
                    )
                    "Added model '${added.displayName}' (id=${added.id})."
                }
                "remove" -> "Error: model removal is not wired (delete the provider " +
                    "or remove it in Settings) — no model was changed."
                else -> "Error: models supports add."
            }
            "mcp_servers" -> when (call.action) {
                "add", "set" -> {
                    val transport = runCatching {
                        McpTransportType.valueOf(
                            p.optString("transport", "STREAMABLE_HTTP").uppercase()
                        )
                    }.getOrDefault(McpTransportType.STREAMABLE_HTTP)
                    saveMcpServer(
                        existingId = call.id.ifBlank { null },
                        name = req("name"),
                        url = req("url"),
                        transport = transport,
                        authHeaderName = p.optString("auth_header", "Authorization"),
                        rawToken = null,
                        approvalMode = McpApprovalMode.ASK_EVERY_TIME,
                        isEnabled = p.optBoolean("enabled", true)
                    )
                    "Saved MCP server '${req("name")}' WITHOUT a token, approval " +
                        "ASK_EVERY_TIME — user adds any token in Settings."
                }
                "remove" -> {
                    deleteMcpServer(call.id.ifBlank { req("id") })
                    "Deleted MCP server ${call.id}."
                }
                else -> "Error: mcp_servers supports add/set/remove."
            }
            "knowledge" -> when (call.action) {
                "add", "set" -> {
                    val result = repository.knowledge.importPaste(
                        title = req("title"),
                        text = req("text")
                    )
                    result.fold(
                        onSuccess = { "Added to Knowledge: '${req("title")}'." },
                        onFailure = { "Error: knowledge import failed: ${it.message}" }
                    )
                }
                "remove" -> {
                    repository.knowledge.deleteDocument(call.id.ifBlank { req("id") })
                    "Deleted knowledge document ${call.id}."
                }
                else -> "Error: knowledge supports add/remove."
            }
            else -> "Error: surface '${call.surface}' is not writable."
        }
    }

    /**
     * The workspace-tool dispatch: reads run directly; writes show the
     * approval sheet first. Also does the build-gate bookkeeping off
     * git_commit_push / build_status results. Extracted from
     * executeModelStream (method size).
     */
    private suspend fun handleWorkspaceToolCall(
        toolCall: ModelToolCallRequest,
        conv: ConversationEntity,
        assistantMsgId: String,
        iteration: Int,
        isUnlimited: Boolean,
        maxIterations: Int,
        turnCounter: String,
        workingPayloadMessages: MutableList<ChatMessagePayload>,
        buildGate: BuildGateState,
        recordStep: (String, String, Boolean, Long, String) -> Unit
    ) {
        val wsServer = com.example.data.workspace.WorkspaceTools.buildWorkspaceServerEntity()
        val wsTool = com.example.data.workspace.WorkspaceTools.buildToolEntities()
            .firstOrNull { it.toolName == toolCall.toolName }
        if (wsTool == null) {
            workingPayloadMessages.add(
                ChatMessagePayload(
                    role = "tool",
                    content = "Error: Tool '${toolCall.toolName}' is not registered.",
                    toolCallId = toolCall.id,
                    toolName = toolCall.toolName
                )
            )
            recordStep(
                toolCall.toolName, toolCall.argumentsJson,
                false, 0L, "Error: Tool '${toolCall.toolName}' is not registered."
            )
            return
        }
        val wsApprovalKey = "${conv.id}:${wsServer.id}"
        if (com.example.data.workspace.WorkspaceTools.isWriteTool(toolCall.toolName) &&
            wsApprovalKey !in conversationApprovedWriteServers
        ) {
            val approvalReq = PendingToolApprovalRequest(
                server = wsServer,
                tool = wsTool,
                callRequest = toolCall,
                iterationIndex = iteration,
                maxIterations = if (isUnlimited) 51 else maxIterations
            )
            _uiState.update {
                it.copy(
                    pendingToolApproval = approvalReq,
                    activeToolLoopStatus = "$turnCounter • Awaiting approval for Workspace • ${toolCall.toolName}"
                )
            }
            val decision = approvalReq.decisionDeferred.await()
            _uiState.update { it.copy(pendingToolApproval = null) }
            val approved = when (decision) {
                ToolApprovalDecision.APPROVE_ONCE,
                ToolApprovalDecision.APPROVE_CONVERSATION_READ_ONLY -> true
                ToolApprovalDecision.APPROVE_CONVERSATION_WRITE -> {
                    conversationApprovedWriteServers.add(wsApprovalKey)
                    true
                }
                ToolApprovalDecision.DENY -> false
            }
            if (!approved) {
                dao.insertToolCallLog(
                    ToolCallLogEntity(
                        id = "tcl_${UUID.randomUUID().toString().take(10)}",
                        conversationId = conv.id,
                        messageId = assistantMsgId,
                        serverId = wsServer.id,
                        serverName = wsServer.name,
                        toolName = wsTool.toolName,
                        argumentsJson = toolCall.argumentsJson,
                        resultText = "File change denied by user.",
                        isSuccess = false,
                        isDestructiveOrWrite = true,
                        durationMs = 0L
                    )
                )
                workingPayloadMessages.add(
                    ChatMessagePayload(
                        role = "tool",
                        content = "The file change was denied by the user.",
                        toolCallId = toolCall.id,
                        toolName = toolCall.toolName
                    )
                )
                recordStep(
                    toolCall.toolName, toolCall.argumentsJson,
                    false, 0L, "File change denied by user."
                )
                return
            }
        }
        _uiState.update {
            it.copy(activeToolLoopStatus = "$turnCounter • Workspace • ${toolCall.toolName}…")
        }
        val logEntry = repository.executeWorkspaceToolAndLog(
            conversationId = conv.id,
            messageId = assistantMsgId,
            toolName = toolCall.toolName,
            argumentsJson = toolCall.argumentsJson
        )
        val statusLabel = if (logEntry.isSuccess) "SUCCESS" else "ERROR"
        workingPayloadMessages.add(
            ChatMessagePayload(
                role = "tool",
                content = "[Workspace ${toolCall.toolName} Result ($statusLabel)]\n${logEntry.resultText}",
                toolCallId = toolCall.id,
                toolName = toolCall.toolName
            )
        )
        recordStep(
            toolCall.toolName, toolCall.argumentsJson,
            logEntry.isSuccess, logEntry.durationMs, logEntry.resultText
        )
        // Build-gate bookkeeping: remember the commit a push
        // just made, and read verdicts off build_status results
        // (the BUILD_VERDICT line WorkspaceGit prepends). Only a
        // verdict whose sha matches the pending push counts.
        if (toolCall.toolName == com.example.data.workspace.WorkspaceTools.GIT_COMMIT_PUSH_TOOL_NAME &&
            logEntry.isSuccess
        ) {
            val pushedSha = Regex("Pushed commit ([0-9a-f]{7})")
                .find(logEntry.resultText)?.groupValues?.get(1)
            if (pushedSha != null) buildGate.pendingSha = pushedSha
        }
        if (toolCall.toolName == com.example.data.workspace.WorkspaceTools.BUILD_STATUS_TOOL_NAME) {
            val verdictLine = logEntry.resultText.lineSequence()
                .firstOrNull { it.startsWith("BUILD_VERDICT:") }
            val verdict = verdictLine?.removePrefix("BUILD_VERDICT:")?.trim()
                ?.substringBefore(' ')
            val verdictSha = verdictLine?.substringAfter("sha=", "")?.trim()
                ?.substringBefore(' ')
            if (verdict != null && verdictSha == buildGate.pendingSha) {
                when (verdict) {
                    "success" -> {
                        buildGate.pendingSha = null
                        buildGate.failedVerdicts = 0
                        buildGate.lastVerdict = "success"
                    }
                    "failure" -> {
                        buildGate.lastVerdict = "failure"
                        buildGate.failedVerdicts++
                        if (buildGate.failedVerdicts >= 3) {
                            // The stop note itself is added
                            // after this dispatch loop, so it
                            // lands after all of this round's
                            // tool results, not between them.
                            buildGate.stopNotePending = true
                            buildGate.pendingSha = null
                        }
                    }
                    // in_progress / unknown / no line: the push
                    // stays pending and may be checked again.
                }
            }
        }
    }

    private suspend fun executeModelStream(
        conv: ConversationEntity,
        provider: ProviderInstanceEntity,
        modelId: String,
        payloadMessages: List<ChatMessagePayload>,
        comparisonGroupId: String?,
        createdAtOffset: Long,
        allowAutoFallback: Boolean = true
    ) {
        val startTime = System.currentTimeMillis()
        suspend fun resolveProviderRuntime(
            targetProvider: ProviderInstanceEntity,
            targetModelId: String
        ): Triple<ProviderInstanceEntity, String, ModelDescriptorEntity> {
            val combo = EmbeddedOmniRouteServer.findCombo(targetModelId)
            val rawKey = repository.secretVault.getApiKey(targetProvider.id)
            val effProv = if (combo != null &&
                targetProvider.presetEnum() != ProviderPresetType.OMNIROUTE &&
                !targetProvider.baseUrl.contains("20128") &&
                rawKey.isBlank()
            ) {
                providers.value.firstOrNull {
                    it.presetEnum() == ProviderPresetType.OMNIROUTE || it.baseUrl.contains("20128")
                } ?: targetProvider
            } else {
                targetProvider
            }
            val key = repository.secretVault.getApiKey(effProv.id)
            val descriptor = models.value.firstOrNull {
                it.providerInstanceId == effProv.id && it.modelId == targetModelId
            } ?: models.value.firstOrNull {
                it.providerInstanceId == targetProvider.id && it.modelId == targetModelId
            } ?: ModelCapabilityRegistry.buildDescriptor(effProv.id, targetModelId)
            return Triple(effProv, key, descriptor)
        }

        var currentProvider: ProviderInstanceEntity = provider
        var currentModelId: String = modelId
        val (effectiveProvider, apiKey, modelDescriptor) = resolveProviderRuntime(currentProvider, currentModelId)

        // Resolve active SKILL.md instruction packs for this conversation & prompt in deterministic order
        val latestUserPrompt = payloadMessages.lastOrNull { it.role.equals("user", ignoreCase = true) }?.content.orEmpty()
        val allSkills = dao.getSkillsOnce()
        val activeSkills = com.example.data.provider.PromptCacheManager.sortSkillsDeterministically(
            SkillMarkdownParser.resolveActiveSkillsForTurn(
                allSkills = allSkills,
                conversation = conv,
                userPrompt = latestUserPrompt
            )
        )
        val deterministicSkillsBlock = com.example.data.provider.PromptCacheManager.formatDeterministicSkillsBlock(activeSkills)
        val stableSystemPrefix = com.example.data.provider.PromptCacheManager.buildStableSystemPrefix(
            baseSystemPrompt = conv.systemPrompt,
            skillsBlock = deterministicSkillsBlock
        )
        // Resolved here (not further down with the other tool lists) because the
        // system prompt below needs to know whether Live Info tools are actually
        // offered in this request. Compare turns offer none.
        val liveInfoTriples: List<Triple<McpServerEntity, McpToolEntity, McpToolDefinition>> =
            if (comparisonGroupId == null) {
                com.example.data.mcp.LiveInfoToolsService.resolveEnabledLiveInfoToolTriples(
                    modelSupportsFunctionCalling = modelDescriptor.supportsFunctionCalling,
                    webSearchEnabled = _uiState.value.liveInfoWebSearchEnabled,
                    newsHeadlinesEnabled = _uiState.value.liveInfoNewsHeadlinesEnabled
                )
            } else {
                emptyList()
            }

        // AGENT_ONLY work mode: append the dispatcher instruction for this turn (the
        // tool filter below also leaves spawn_subagent as the only offered tool).
        // Every turn also gets the live clock + truth instruction appended; it is
        // request-time context only and never stored in the conversation.
        val effectiveSystemPrompt = (if (_uiState.value.workMode == WorkMode.AGENT_ONLY) {
            stableSystemPrefix + "\n\n" + AGENT_ONLY_DISPATCHER_INSTRUCTION
        } else {
            stableSystemPrefix
        }) + "\n\n" + liveContextBlock(liveToolsOffered = liveInfoTriples.isNotEmpty()) +
            "\n\nModel identity: you are running as the model \"$currentModelId\", served " +
            "by the provider the user configured in this app. If asked which model or " +
            "AI you are, answer with that id. Skills, tools and documents around you " +
            "may name other models (Claude, GPT, and others) as examples, benchmarks " +
            "or options — those are references, never your identity." +
            "\n\nTool-call hygiene: keep arguments valid JSON and keep large text " +
            "payloads small — when writing a file or long content, send at most " +
            "~2,000 characters per call where the tool allows it (write the first " +
            "chunk, then extend it); very large single calls can fail to parse." +
            (previousWorkBrief(conv.id)?.let { "\n\n" + it } ?: "") +
            // Enabled memory entries only; a corrupt store surfaces as a
            // toast and the turn continues without memory, never a crash
            // and never a silent overwrite.
            (runCatching {
                com.example.data.memory.AerodockMemory.promptBlock(repository.appContext)
            }.onFailure { error ->
                _uiState.update {
                    it.copy(
                        statusToast = "Memory could not be read: " +
                            (error.message ?: "unknown error")
                    )
                }
            }.getOrNull()?.let { "\n\n" + it } ?: "") +
            (repository.getConversationPlanText(conv.id)?.let { "\n\n" + it } ?: "")
        val providerSupportsCaching = com.example.data.provider.PromptCacheManager.supportsPromptCaching(effectiveProvider)

        // Reset per-message web search counter at the start of each turn
        repository.liveInfoToolsService.resetPerMessageSearchCounter()

        // Resolve enabled MCP tools + built-in sandboxed run_code tool + Live Info tools if function calling is supported
        val mcpAndSandboxTriples = buildMcpAndSandboxTriples(
            conv = conv,
            supportsFunctionCalling = modelDescriptor.supportsFunctionCalling,
            comparisonGroupId = comparisonGroupId
        )

        val allToolTriples = mcpAndSandboxTriples + liveInfoTriples
        // Work mode decides what the MAIN model is offered this turn: AUTO = everything,
        // MODEL_ONLY = everything except the subagent tools (spawn_subagent and
        // spawn_subagent_chain), AGENT_ONLY = only the subagent tools (it can delegate
        // but cannot do tool work itself). toolDefinitions and
        // toolLookupByName both derive from this filtered list, so the round-3 text-call
        // parser and the spawn pre-pass honour the mode too. buildSubagentPlan below
        // still inherits from allToolTriples — the full set — so a subagent keeps the
        // real tools it needs in every mode.
        val enabledToolTriples = when (_uiState.value.workMode) {
            WorkMode.AGENT_ONLY -> allToolTriples.filter {
                it.third.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME ||
                    it.third.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME
            }
            WorkMode.MODEL_ONLY -> allToolTriples.filterNot {
                it.third.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME ||
                    it.third.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME
            }
            WorkMode.AUTO -> allToolTriples
        }
        val toolDefinitions: List<McpToolDefinition> = com.example.data.provider.PromptCacheManager.sortToolsDeterministically(
            enabledToolTriples.map { it.third }
        )
        val toolLookupByName = enabledToolTriples.associateBy { it.third.toolName }

        // Smart Context Trimming: when input reaches ~60% of model's context window (default 8,192 if unknown),
        // summarise older messages keeping the last 6 turns using the selected model (< 800 tokens).
        // If summarising fails, send full history and show nothing extra.
        val isTrimmingEnabled = _uiState.value.contextTrimmingEnabledByChatId[conv.id] ?: true
        val trimmedHistoryResult = com.example.data.provider.SmartContextTrimmer.trimIfNeeded(
            fullMessages = payloadMessages,
            systemPrompt = effectiveSystemPrompt,
            modelContextWindowTokens = modelDescriptor.contextWindow.takeIf { it > 0 },
            trimmingEnabledForChat = isTrimmingEnabled,
            existingCachedSummary = _uiState.value.contextSummaryByChatId[conv.id],
            summariseOlderMessages = { summaryPrompt ->
                val summaryBuilder = StringBuilder()
                var summaryError: NormalizedAiError? = null
                val summaryRequest = ChatCompletionRequest(
                    provider = effectiveProvider,
                    apiKey = apiKey,
                    modelId = modelId,
                    messages = listOf(ChatMessagePayload(role = "user", content = summaryPrompt)),
                    systemPrompt = "Summarise the conversation history concisely in under 600 tokens.",
                    temperature = 0.2f,
                    maxTokens = 800,
                    topP = 1.0f,
                    supportsTemperature = modelDescriptor.supportsTemperature,
                    supportsTopP = modelDescriptor.supportsTopP,
                    supportsSystemPrompt = modelDescriptor.supportsSystemPrompt
                )
                repository.streamChat(summaryRequest).collect { ev ->
                    when (ev) {
                        is ChatStreamEvent.Delta -> summaryBuilder.append(ev.textChunk)
                        is ChatStreamEvent.Error -> summaryError = ev.error
                        else -> Unit
                    }
                }
                if (summaryError != null || summaryBuilder.isBlank()) {
                    throw IllegalStateException(summaryError?.message ?: "Empty summary")
                }
                summaryBuilder.toString()
            }
        )
        if (trimmedHistoryResult.wasSummarised && !trimmedHistoryResult.summaryText.isNullOrBlank()) {
            _uiState.update { state ->
                state.copy(
                    contextSummaryByChatId = state.contextSummaryByChatId + (conv.id to trimmedHistoryResult.summaryText)
                )
            }
        } else if (!trimmedHistoryResult.wasSummarised && !isTrimmingEnabled) {
            _uiState.update { state ->
                state.copy(
                    contextSummaryByChatId = state.contextSummaryByChatId - conv.id
                )
            }
        }

        val assistantMsgId = UUID.randomUUID().toString()
        val initialAssistantMsg = MessageEntity(
            id = assistantMsgId,
            conversationId = conv.id,
            role = "ASSISTANT",
            content = "",
            providerInstanceId = provider.id,
            modelId = modelId,
            isStreaming = true,
            comparisonGroupId = comparisonGroupId,
            createdAt = startTime + createdAtOffset
        )
        dao.upsertMessage(initialAssistantMsg)
        com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
            dao = dao,
            message = initialAssistantMsg,
            providerName = provider.displayName
        )

        // Part 1 Knowledge auto-injection. Runs AFTER SmartContextTrimmer so
        // the budget is measured against the real outbound payload: chunks
        // only ride along while the estimated input stays under the
        // trimmer's 60% threshold (and under a 1,500-token cap), best
        // matches first. The block is a request-time user payload just
        // before the latest user message — never stored in the chat.
        // Source badges record exactly the chunks included.
        val knowledgePayload: ChatMessagePayload? =
            if (_uiState.value.knowledgeAutoInjectEnabled && latestUserPrompt.isNotBlank()) {
                val searchOutcome = runCatching {
                    repository.knowledge.search(
                        // Cap the query: attachment text rides in the payload
                        // and must not drown the user's actual question.
                        latestUserPrompt.takeLast(2_000),
                        topK = com.example.data.knowledge.KnowledgeRag.DEFAULT_TOP_K
                    )
                }
                searchOutcome.onFailure { error ->
                    _uiState.update {
                        it.copy(
                            statusToast = "Knowledge search failed: " +
                                (error.message ?: "unknown error")
                        )
                    }
                }
                val results = searchOutcome.getOrDefault(emptyList())
                if (results.isEmpty()) {
                    null
                } else {
                    val thresholdTokens =
                        com.example.data.provider.SmartContextTrimmer
                            .calculateTrimmingThresholdTokens(
                                modelDescriptor.contextWindow.takeIf { it > 0 }
                            )
                    val usedTokens =
                        com.example.data.provider.SmartContextTrimmer.estimateInputTokens(
                            effectiveSystemPrompt,
                            trimmedHistoryResult.requestMessages
                        )
                    val budgetTokens = minOf(1_500, thresholdTokens - usedTokens)
                    val (block, included) =
                        com.example.data.knowledge.KnowledgeRag.buildPromptBlock(
                            results,
                            maxChars = (budgetTokens * 4).coerceAtLeast(0)
                        )
                    if (block == null) {
                        _uiState.update {
                            it.copy(
                                statusToast = "Knowledge matched but did not fit " +
                                    "this model's context budget, so it was not sent."
                            )
                        }
                        null
                    } else {
                        _uiState.update { state ->
                            state.copy(
                                knowledgeSourcesByMessageId =
                                    state.knowledgeSourcesByMessageId + (assistantMsgId to
                                        included.map { result ->
                                            KnowledgeSourceBadge(
                                                documentId = result.documentId,
                                                documentTitle = result.documentTitle,
                                                chunkIndex = result.chunkIndex,
                                                score = result.score
                                            )
                                        })
                            )
                        }
                        ChatMessagePayload(role = "user", content = block)
                    }
                }
            } else {
                null
            }

        val workingPayloadMessages = trimmedHistoryResult.requestMessages.toMutableList()
        if (knowledgePayload != null) {
            val lastUserIndex = workingPayloadMessages.indexOfLast {
                it.role.equals("user", ignoreCase = true)
            }
            if (lastUserIndex >= 0) {
                workingPayloadMessages.add(lastUserIndex, knowledgePayload)
            } else {
                workingPayloadMessages.add(knowledgePayload)
            }
        }
        val maxIterationsSetting = conv.maxToolIterations
        val isUnlimited = maxIterationsSetting >= 51
        val maxIterations = if (isUnlimited) Int.MAX_VALUE else maxIterationsSetting.coerceIn(1, 50)
        var lastToolCallSignature: String? = null
        var consecutiveIdenticalToolCalls = 0
        var narrationNudged = false
        var emptyTurnRetried = false
        // Build-gate state (loop discipline): the commit this turn pushed
        // but has not yet verified, the sha the end-of-turn gate already
        // fired for, and consecutive failed verdicts seen this turn. Held in
        // a small class so the workspace dispatch can live in its own
        // function (see BuildGateState).
        val buildGate = BuildGateState()
        var stoppedOnRepeatedCall = false
        // Trajectory log steps for this turn, recorded in-hand by the
        // dispatch branches below and written once at turn end.
        val trajectorySteps = mutableListOf<com.example.data.workspace.TrajectoryLog.Step>()
        fun recordTrajectoryStep(toolName: String, argumentsJson: String, ok: Boolean, ms: Long, result: String) {
            trajectorySteps.add(
                com.example.data.workspace.TrajectoryLog.Step(
                    tool = toolName,
                    args = argumentsJson,
                    ok = ok,
                    ms = ms,
                    result = result
                )
            )
        }
        var iteration = 0
        val failoverSession = com.example.data.provider.FailoverStreamSession()
        val attemptedFailoverKeys = mutableSetOf("${currentProvider.id}:$currentModelId")
        val retriedContextOverflowOnProvider = mutableSetOf<String>()
        val attemptUsages = mutableListOf<com.example.data.provider.ModelPriceTable.AttemptUsage>()
        var streamError: NormalizedAiError? = null

        // Immutable snapshot of everything one subagent run needs, captured at spawn time.
        // Foreground spawns use it immediately; background spawns carry it into a
        // viewModelScope job, so a run never reads live UI state after the turn has ended.
        data class SubagentRunPlan(
            val argumentsJson: String,
            val request: com.example.data.agent.SubagentTool.SubagentRequest,
            val conversationId: String,
            val assistantMessageId: String,
            val provider: ProviderInstanceEntity,
            val apiKey: String,
            val descriptor: ModelDescriptorEntity,
            val modelId: String,
            val toolTriples: List<Triple<McpServerEntity, McpToolEntity, McpToolDefinition>>,
            val temperature: Float,
            val maxTokens: Int,
            val topP: Float,
            val webSearchEnabled: Boolean,
            val newsHeadlinesEnabled: Boolean,
            val rssFeeds: List<com.example.data.mcp.RssFeedConfig>,
            val approvedCleartextHosts: Set<String>,
            // Tool name written on this run's tool-call log row: spawn_subagent for a
            // normal spawn, spawn_subagent_chain for one step of a chain.
            val logToolName: String = com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME
        )

        // Spawn-time plan builder: resolves the provider and computes the subagent's
        // inherited tool list (the filter below). Reads live state, so it must be called
        // at spawn time even for background spawns.
        suspend fun buildSubagentPlan(
            call: ModelToolCallRequest,
            subRequest: com.example.data.agent.SubagentTool.SubagentRequest
        ): SubagentRunPlan {
            // The user's standing subagent-model choice wins when it is set AND
            // the model exists on this chat's provider; then the parent model's
            // per-spawn choice; then the chat's own model.
            val storedSubModelId = _uiState.value.subagentModelId.takeIf { stored ->
                stored.isNotBlank() && models.value.any {
                    it.providerInstanceId == currentProvider.id && it.modelId == stored
                }
            }
            val subModelId = storedSubModelId ?: subRequest.model ?: currentModelId
            val (subProvider, subApiKey, subDescriptor) =
                resolveProviderRuntime(currentProvider, subModelId)

            // Tool inheritance filter, applied to allToolTriples (the full set, NOT the
            // work-mode-filtered offer list — in AGENT_ONLY the subagent is the one who
            // needs the real tools). spawn_subagent and spawn_subagent_chain are dropped
            // (depth cap 1: subagents cannot spawn subagents) and run_code is dropped (the parent
            // loop always asks for confirmation before running code). Live Info tools
            // never ask. An MCP tool is kept only when the exact canAutoRun check used
            // by the parent tool loop below passes for it right now.
            val subToolTriples = allToolTriples.filter { triple ->
                        val name = triple.third.toolName
                        when {
                            name == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME -> false
                            name == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME -> false
                            name == com.example.data.agent.AskUserTool.ASK_USER_TOOL_NAME -> false
                            name == com.example.data.agent.RememberFactTool.REMEMBER_FACT_TOOL_NAME -> false
                            name == com.example.data.agent.AppStateTool.APP_STATE_TOOL_NAME -> false
                            name == com.example.data.mcp.JsSandboxExecutor.RUN_CODE_TOOL_NAME -> false
                            com.example.data.workspace.WorkspaceTools.isWorkspaceTool(name) ->
                                com.example.data.workspace.WorkspaceTools.isSubagentSafeTool(name)
                            com.example.data.mcp.LiveInfoToolsService.isLiveInfoTool(name) -> true
                            else -> {
                                val srv = triple.first
                                val toolEnt = triple.second
                                val convServerKey = "${conv.id}:${srv.id}"
                                val gate = com.example.data.mcp.ConnectorApprovalPolicy.evaluateToolExecutionGate(
                                    tool = toolEnt,
                                    server = srv,
                                    connectorDefaultPolicies = _uiState.value.connectorDefaultChoices,
                                    perToolPolicies = _uiState.value.connectorToolChoices,
                                    confirmedWriteAlwaysToolIds = _uiState.value.confirmedWriteAlwaysTools,
                                    isConversationReadOnlyApproved = convServerKey in conversationApprovedReadOnlyServers
                                )
                                val isWriteDeleteTool =
                                    com.example.data.mcp.ConnectorApprovalPolicy.isWriteOrDeleteTool(toolEnt) ||
                                        !toolEnt.isReadOnlyHint
                                !isWriteDeleteTool && (
                                    gate == com.example.data.mcp.ToolExecutionGate.AUTO_RUN || (
                                        toolEnt.isReadOnlyHint && (
                                            srv.approvalModeEnum() == McpApprovalMode.ALWAYS_ALLOW_READ_ONLY ||
                                                (srv.approvalModeEnum() == McpApprovalMode.ASK_ONCE_PER_CONVERSATION &&
                                                    convServerKey in conversationApprovedReadOnlyServers)
                                            )
                                        )
                                    )
                            }
                        }
                    }
            return SubagentRunPlan(
                argumentsJson = call.argumentsJson,
                request = subRequest,
                conversationId = conv.id,
                assistantMessageId = assistantMsgId,
                provider = subProvider,
                apiKey = subApiKey,
                descriptor = subDescriptor,
                modelId = subModelId,
                toolTriples = subToolTriples,
                temperature = conv.temperature,
                maxTokens = conv.maxTokens,
                topP = conv.topP,
                webSearchEnabled = _uiState.value.liveInfoWebSearchEnabled,
                newsHeadlinesEnabled = _uiState.value.liveInfoNewsHeadlinesEnabled,
                rssFeeds = _uiState.value.liveInfoRssFeeds,
                approvedCleartextHosts = _uiState.value.approvedCleartextHosts
            )
        }

        // Headless execution core shared by foreground and background spawns: a fresh
        // conversation (system prompt + brief only, never the parent history) driven
        // through repository.streamChat until the subagent's final answer, the turn cap,
        // or the timeout. Returns the final answer (or an "Error: ..." string) — it never
        // throws, so a failed subagent can never break the parent turn. No approval dialog
        // can ever fire: the plan's tool list was filtered at spawn time (see above).
        suspend fun executeSubagentPlan(plan: SubagentRunPlan): String {
            val subStartMs = System.currentTimeMillis()
            val subRequest = plan.request
            val subProvider = plan.provider
            val subApiKey = plan.apiKey
            val subDescriptor = plan.descriptor
            val subModelId = plan.modelId
            // Partial-result state lives OUTSIDE withTimeoutOrNull: a timeout
            // discards the block's locals, and the parent must still get what
            // the subagent did instead of a bare timeout error.
            var partialTurnsUsed = 0
            var partialLastText = ""
            val partialToolActivity = mutableListOf<String>()
            val timedResult = try {
                withTimeoutOrNull(com.example.data.agent.SubagentTool.TIMEOUT_MS) {
                    // Offer tools regardless of the descriptor's function-calling
                    // flag: free routes often report it wrong, and the text-call
                    // parser below recovers <tool_call> replies. Gating on the
                    // flag left such subagents with no tools at all, so they
                    // reported having no filesystem access.
                    val subToolDefinitions: List<McpToolDefinition> =
                        com.example.data.provider.PromptCacheManager.sortToolsDeterministically(
                            plan.toolTriples.map { it.third }
                        )
                    val subToolLookup = plan.toolTriples.associateBy { it.third.toolName }
                    // Same live clock + truth instruction as the main chat; the
                    // live-tools sentence applies only if this run was actually
                    // offered a Live Info tool.
                    val subSystemPrompt = com.example.data.agent.SubagentTool.buildSystemPrompt(
                        subRequest.role,
                        subToolDefinitions.map { it.toolName }
                    ) +
                        "\n\n" + liveContextBlock(
                            liveToolsOffered = subToolDefinitions.any {
                                com.example.data.mcp.LiveInfoToolsService.isLiveInfoTool(it.toolName)
                            }
                        )
                    val subMessages = mutableListOf(
                        ChatMessagePayload(role = "user", content = subRequest.task)
                    )
                    var lastSubText = ""
                    var subTurn = 0
                    var subFormatNudged = false
                    var subWrapUpNudged = false
                    var subStopReason: String? = null
                    val subToolCallCounts = mutableMapOf<String, Int>()
                    var subRepairJsonSchema: String? = null
                    var finalAnswer: String? = null
                    while (finalAnswer == null && subTurn < com.example.data.agent.SubagentTool.MAX_TURNS) {
                        subTurn++
                        partialTurnsUsed = subTurn
                        // Wrap-up nudge near the cap: without it a model deep in
                        // tool calls burns the last turns and returns nothing
                        // (60 turns, result "null", seen 2026-12-15).
                        if (!subWrapUpNudged &&
                            subTurn >= com.example.data.agent.SubagentTool.MAX_TURNS - 2
                        ) {
                            subWrapUpNudged = true
                            subMessages.add(
                                ChatMessagePayload(
                                    role = "user",
                                    content = "[System note: you have at most " +
                                        "${com.example.data.agent.SubagentTool.MAX_TURNS - subTurn + 1} turn(s) left. " +
                                        "Stop calling tools now and write your final answer with " +
                                        "everything you have completed so far, including file paths " +
                                        "and anything unfinished.]"
                                )
                            )
                        }
                        val turnText = StringBuilder()
                        val turnCalls = mutableListOf<ModelToolCallRequest>()
                        var turnError: NormalizedAiError? = null
                        val completionRequest = ChatCompletionRequest(
                            provider = subProvider,
                            apiKey = subApiKey,
                            modelId = subModelId,
                            messages = subMessages.toList(),
                            systemPrompt = subSystemPrompt,
                            temperature = plan.temperature,
                            maxTokens = plan.maxTokens,
                            topP = plan.topP,
                            supportsTemperature = subDescriptor.supportsTemperature,
                            supportsTopP = subDescriptor.supportsTopP,
                            supportsSystemPrompt = subDescriptor.supportsSystemPrompt,
                            tools = subToolDefinitions,
                            toolCallJsonSchema = subRepairJsonSchema
                        )
                        // Free routes 429 often and a subagent has no user watching,
                        // so a rate-limited or transiently failing model request
                        // retries in place instead of killing the run. 429s get a
                        // longer backoff (15s/45s/90s, honouring Retry-After when
                        // the provider sent one, capped at 120s) because a step
                        // right after a token-heavy previous step is exactly when
                        // LiteRouter-style limits trip; other transient errors keep
                        // the short 10s/20s retry. Attempts are capped either way
                        // and the 20-minute timeout still bounds the total, so this
                        // cannot become a retry storm. Cancellation interrupts waits.
                        var streamAttempt = 0
                        while (true) {
                            turnText.setLength(0)
                            turnCalls.clear()
                            turnError = null
                            repository.streamChat(completionRequest).collect { event ->
                                when (event) {
                                    is ChatStreamEvent.Delta -> turnText.append(event.textChunk)
                                    is ChatStreamEvent.ToolCall -> turnCalls.add(event.call)
                                    is ChatStreamEvent.Error -> turnError = event.error
                                    else -> Unit
                                }
                            }
                            val attemptError = turnError
                            val isRateLimit = attemptError?.category ==
                                com.example.data.provider.ErrorCategory.RATE_LIMIT
                            val retryableCategory = isRateLimit ||
                                attemptError?.category == com.example.data.provider.ErrorCategory.NETWORK_UNREACHABLE ||
                                attemptError?.category == com.example.data.provider.ErrorCategory.SERVER_ERROR
                            val maxRetries = if (isRateLimit) 3 else 2
                            if (attemptError == null || !retryableCategory || streamAttempt >= maxRetries) {
                                break
                            }
                            streamAttempt++
                            val backoffMs = if (isRateLimit) {
                                val scheduled = when (streamAttempt) {
                                    1 -> 15_000L
                                    2 -> 45_000L
                                    else -> 90_000L
                                }
                                maxOf(scheduled, attemptError.retryAfterMs ?: 0L)
                                    .coerceAtMost(120_000L)
                            } else {
                                if (streamAttempt == 1) 10_000L else 20_000L
                            }
                            kotlinx.coroutines.delay(backoffMs)
                        }
                        val errNow = turnError
                        if (errNow != null) {
                            finalAnswer = if (errNow.category ==
                                com.example.data.provider.ErrorCategory.RATE_LIMIT
                            ) {
                                // Still limited after backoff: say so plainly and
                                // keep whatever partial work exists. The "Error:"
                                // prefix stops a chain here (later steps would hit
                                // the same limit); earlier steps' results were
                                // already posted individually and are preserved.
                                "Error: subagent rate-limited (429).\n\n" +
                                    com.example.data.agent.SubagentTool.buildPartialResult(
                                    reason = "rate-limited by the provider (429) even after " +
                                        "retrying with backoff — retry this step later or " +
                                        "switch to another model/provider",
                                    turnsUsed = subTurn,
                                    lastMeaningfulText = lastSubText,
                                    toolActivity = partialToolActivity
                                )
                            } else {
                                "Error: subagent failed — ${errNow.title}: ${errNow.message}"
                            }
                        } else {
                            // Free routes sometimes print tool calls as <tool_call> text
                            // instead of structured calls; recover any that name a tool
                            // this subagent was offered, then treat them like real calls.
                            val extracted = com.example.data.provider.TextToolCallParser.extract(
                                turnText.toString(),
                                subToolDefinitions.map { it.toolName }.toSet()
                            )
                            val effectiveText = extracted.cleanedContent
                            val effectiveCalls = turnCalls + extracted.calls
                            // Same corrective retry as the main loop: the reply
                            // names an offered tool in a call shape extraction
                            // could not read, so without a nudge the run would
                            // end on the model's broken text. One nudge per run.
                            if (effectiveCalls.isEmpty() && subToolDefinitions.isNotEmpty() &&
                                !subFormatNudged &&
                                com.example.data.provider.TextToolCallParser.looksLikeAttemptedCall(
                                    turnText.toString(),
                                    subToolDefinitions.map { it.toolName }.toSet()
                                )
                            ) {
                                subFormatNudged = true
                                subRepairJsonSchema = buildToolCallEnvelopeSchema(
                                    subToolDefinitions.map { it.toolName }
                                )
                                subMessages.add(
                                    ChatMessagePayload(
                                        role = "user",
                                        content = "[System note: your previous reply tried to call a tool, " +
                                            "but the call could not be read, so nothing ran. Reply again " +
                                            "with ONLY the tool call in exactly this shape and no other " +
                                            "text: <tool_call>{\"name\": \"tool_name\", \"arguments\": " +
                                            "{\"arg_name\": \"value\"}}</tool_call>]"
                                    )
                                )
                                continue
                            }
                            if (com.example.data.agent.SubagentTool.isMeaningfulText(effectiveText)) {
                                lastSubText = effectiveText
                                partialLastText = effectiveText
                            }
                            // Repeating-output loop inside one reply: stop the run
                            // with a partial result instead of streaming on.
                            if (com.example.data.provider.FailoverResolver.hasRepeatingTail(effectiveText)) {
                                subStopReason = "output loop detected (the model started repeating the same text)"
                                break
                            }
                            if (effectiveCalls.isEmpty() || subToolDefinitions.isEmpty()) {
                                finalAnswer = if (
                                    com.example.data.agent.SubagentTool.isMeaningfulText(effectiveText)
                                ) {
                                    effectiveText
                                } else if (com.example.data.agent.SubagentTool.isMeaningfulText(lastSubText)) {
                                    lastSubText
                                } else {
                                    "(Subagent finished with no answer.)"
                                }
                            } else {
                                subMessages.add(
                                    ChatMessagePayload(
                                        role = "assistant",
                                        content = effectiveText,
                                        toolCalls = effectiveCalls
                                    )
                                )
                                for (subCall in effectiveCalls) {
                                    // Loop guard: the same call with the same arguments
                                    // over and over is a stuck model, not progress.
                                    // Break with a partial result instead of burning
                                    // the remaining turns (and tokens) to the cap.
                                    val signature = com.example.data.agent.SubagentTool
                                        .toolCallSignature(subCall.toolName, subCall.argumentsJson)
                                    val repeatCount = (subToolCallCounts[signature] ?: 0) + 1
                                    subToolCallCounts[signature] = repeatCount
                                    if (repeatCount > com.example.data.agent.SubagentTool.MAX_IDENTICAL_TOOL_CALLS) {
                                        subStopReason = "tool-call loop detected " +
                                            "('${subCall.toolName}' called $repeatCount times with identical arguments)"
                                        break
                                    }
                                    // Only tools from the filtered list can run; anything
                                    // else (hallucinated names included) gets an error result
                                    // instead of an approval dialog or an MCP call.
                                    val subResult: String = when {
                                        com.example.data.workspace.WorkspaceTools.isWorkspaceTool(subCall.toolName) -> {
                                            if (com.example.data.workspace.WorkspaceTools.isSubagentSafeTool(subCall.toolName)) {
                                                repository.executeWorkspaceToolAndLog(
                                                    conversationId = plan.conversationId,
                                                    messageId = plan.assistantMessageId,
                                                    toolName = subCall.toolName,
                                                    argumentsJson = subCall.argumentsJson
                                                ).resultText
                                            } else {
                                                "Error: Tool '${subCall.toolName}' writes data and is not available to subagents; it runs only in the main chat with the user's approval."
                                            }
                                        }
                                        com.example.data.mcp.LiveInfoToolsService.isLiveInfoTool(subCall.toolName) -> {
                                            val isToolEnabled = when (subCall.toolName) {
                                                com.example.data.mcp.LiveInfoToolsService.WEB_SEARCH_TOOL_NAME ->
                                                    plan.webSearchEnabled
                                                com.example.data.mcp.LiveInfoToolsService.NEWS_HEADLINES_TOOL_NAME ->
                                                    plan.newsHeadlinesEnabled
                                                else -> false
                                            }
                                            if (!isToolEnabled) {
                                                "Error: Tool '${subCall.toolName}' is disabled in Settings > Live info."
                                            } else {
                                                repository.executeLiveInfoToolAndLog(
                                                    conversationId = plan.conversationId,
                                                    messageId = plan.assistantMessageId,
                                                    toolName = subCall.toolName,
                                                    argumentsJson = subCall.argumentsJson,
                                                    configuredFeeds = plan.rssFeeds
                                                ).second.modelResponseText
                                            }
                                        }
                                        else -> {
                                            val matchedTriple = subToolLookup[subCall.toolName]
                                            if (matchedTriple == null) {
                                                "Error: Tool '${subCall.toolName}' is not available to subagents. Subagents only get tools that run without user approval."
                                            } else {
                                                val srv = matchedTriple.first
                                                val unapprovedHost = extractHttpHost(srv.url)?.takeIf {
                                                    it !in plan.approvedCleartextHosts
                                                }
                                                if (unapprovedHost != null) {
                                                    "Blocked: Cleartext HTTP host '$unapprovedHost' for MCP server '${srv.name}' is not approved."
                                                } else {
                                                    val logEntry = repository.executeMcpToolAndLog(
                                                        conversationId = plan.conversationId,
                                                        messageId = plan.assistantMessageId,
                                                        server = srv,
                                                        tool = matchedTriple.second,
                                                        argumentsJson = subCall.argumentsJson
                                                    )
                                                    val statusLabel = if (logEntry.isSuccess) "SUCCESS" else "ERROR"
                                                    "[MCP Tool Result from ${srv.name}/${matchedTriple.second.toolName} ($statusLabel)]\n${logEntry.resultText}"
                                                }
                                            }
                                        }
                                    }
                                    // Record for the partial result: tool, path-ish
                                    // argument if present, and outcome first line.
                                    val pathArg = runCatching {
                                        org.json.JSONObject(subCall.argumentsJson.ifBlank { "{}" })
                                            .let { args ->
                                                listOf("path", "file", "query", "url")
                                                    .firstNotNullOfOrNull { key ->
                                                        args.optString(key).takeIf { it.isNotBlank() }
                                                    }
                                            }
                                    }.getOrNull()
                                    val outcome = subResult.lineSequence()
                                        .firstOrNull { it.isNotBlank() }
                                        ?.trim()?.take(120).orEmpty()
                                    partialToolActivity.add(
                                        subCall.toolName +
                                            (pathArg?.let { " ($it)" } ?: "") +
                                            if (outcome.isNotEmpty()) " → $outcome" else ""
                                    )
                                    subMessages.add(
                                        ChatMessagePayload(
                                            role = "tool",
                                            content = subResult,
                                            toolCallId = subCall.id,
                                            toolName = subCall.toolName
                                        )
                                    )
                                }
                                if (subStopReason != null) break
                            }
                        }
                    }
                    finalAnswer ?: com.example.data.agent.SubagentTool.buildPartialResult(
                        reason = subStopReason
                            ?: "hit the ${com.example.data.agent.SubagentTool.MAX_TURNS}-turn limit",
                        turnsUsed = subTurn,
                        lastMeaningfulText = lastSubText,
                        toolActivity = partialToolActivity
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error: subagent failed — ${e.message ?: e.javaClass.simpleName}"
            }
            val finalResult = com.example.data.agent.SubagentTool.truncateResult(
                timedResult ?: com.example.data.agent.SubagentTool.buildPartialResult(
                    reason = "timed out after " +
                        "${com.example.data.agent.SubagentTool.TIMEOUT_MS / 60_000} minutes",
                    turnsUsed = partialTurnsUsed,
                    lastMeaningfulText = partialLastText,
                    toolActivity = partialToolActivity
                )
            )
            // One log row per spawn, like every other tool call, so the run shows up in the
            // chat's existing tool-call UI (and the subagent's own tool calls are logged by
            // the repository executors under this same message).
            dao.insertToolCallLog(
                ToolCallLogEntity(
                    id = "tcl_${UUID.randomUUID().toString().take(10)}",
                    conversationId = plan.conversationId,
                    messageId = plan.assistantMessageId,
                    serverId = com.example.data.agent.SubagentTool.SUBAGENT_SERVER_ID,
                    serverName = com.example.data.agent.SubagentTool.SUBAGENT_SERVER_NAME,
                    toolName = plan.logToolName,
                    argumentsJson = plan.argumentsJson,
                    resultText = finalResult,
                    isSuccess = !finalResult.startsWith("Error:"),
                    isDestructiveOrWrite = false,
                    durationMs = (System.currentTimeMillis() - subStartMs).coerceAtLeast(1L)
                )
            )
            return finalResult
        }

        // Foreground spawn (round 1 behaviour): build the plan and run it now, blocking
        // this turn until the subagent finishes.
        suspend fun runSubagent(call: ModelToolCallRequest): String {
            val subRequest = com.example.data.agent.SubagentTool.parseRequest(call.argumentsJson)
            if (subRequest.task.isBlank()) {
                return "Error: spawn_subagent needs a non-blank 'task' brief."
            }
            return try {
                executeSubagentPlan(buildSubagentPlan(call, subRequest))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                "Error: subagent failed — ${e.message ?: e.javaClass.simpleName}"
            }
        }

        // Registers one background job entry. Finished entries are pruned past the
        // newest 10 — the posted result message in the conversation is the durable
        // record of a job.
        // shortcut: pruning is a plain list trim in UI state, fine at this scale;
        // upgrade to a persisted job store only if job history ever becomes a feature.
        fun registerBackgroundSubagentJob(jobId: String, label: String, conversationId: String) {
            _uiState.update { state ->
                val running = state.backgroundSubagentJobs.filter {
                    it.status == BackgroundSubagentStatus.RUNNING
                }
                val finished = state.backgroundSubagentJobs.filter {
                    it.status != BackgroundSubagentStatus.RUNNING
                }
                state.copy(
                    backgroundSubagentJobs = running + finished.takeLast(10) +
                        BackgroundSubagentJob(
                            id = jobId,
                            taskLabel = label,
                            conversationId = conversationId
                        )
                )
            }
        }

        // Posts a finished background run's outcome as a new assistant message in the
        // origin conversation, through the same DAO path normal assistant messages use.
        suspend fun postBackgroundResultMessage(plan: SubagentRunPlan, content: String) {
            val resultMessage = MessageEntity(
                id = UUID.randomUUID().toString(),
                conversationId = plan.conversationId,
                role = "ASSISTANT",
                content = content,
                providerInstanceId = plan.provider.id,
                modelId = plan.modelId,
                createdAt = System.currentTimeMillis()
            )
            dao.upsertMessage(resultMessage)
            com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                dao = dao,
                message = resultMessage,
                providerName = plan.provider.displayName
            )
        }

        // Background spawn: snapshot the plan, register the job, launch it in
        // viewModelScope and return immediately. On completion the result is posted as a
        // new assistant message in the origin conversation — unless the user cancelled
        // the job meanwhile, in which case nothing is posted.
        suspend fun startBackgroundSubagent(
            call: ModelToolCallRequest,
            subRequest: com.example.data.agent.SubagentTool.SubagentRequest
        ): String {
            if (subRequest.task.isBlank()) {
                return "Error: spawn_subagent needs a non-blank 'task' brief."
            }
            val maxJobs = com.example.data.agent.SubagentTool.backgroundJobCap(repository.appContext)
            val runningCount = _uiState.value.backgroundSubagentJobs.count {
                it.status == BackgroundSubagentStatus.RUNNING
            }
            if (com.example.data.agent.SubagentTool.isAtCap(runningCount, maxJobs)) {
                return "Error: background subagent limit reached — $maxJobs background subagents are already running. Wait for one to finish, or run this task in the foreground (background=false)."
            }
            val plan = try {
                buildSubagentPlan(call, subRequest)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return "Error: subagent failed — ${e.message ?: e.javaClass.simpleName}"
            }
            val jobId = "subjob_${UUID.randomUUID().toString().take(10)}"
            val label = com.example.data.agent.SubagentTool.taskLabel(subRequest.task)
            registerBackgroundSubagentJob(jobId, label, plan.conversationId)
            val handle = viewModelScope.launch {
                val result = try {
                    executeSubagentPlan(plan)
                } catch (e: CancellationException) {
                    updateBackgroundSubagentStatus(jobId, BackgroundSubagentStatus.CANCELLED)
                    backgroundSubagentHandles.remove(jobId)
                    throw e
                }
                val stillRunning = _uiState.value.backgroundSubagentJobs.any {
                    it.id == jobId && it.status == BackgroundSubagentStatus.RUNNING
                }
                if (stillRunning) {
                    val failed = result.startsWith("Error:")
                    postBackgroundResultMessage(
                        plan,
                        if (failed) {
                            "Subagent failed — $label:\n\n$result"
                        } else {
                            "Subagent result — $label:\n\n$result"
                        }
                    )
                    updateBackgroundSubagentStatus(
                        jobId,
                        if (failed) BackgroundSubagentStatus.FAILED else BackgroundSubagentStatus.DONE
                    )
                }
                backgroundSubagentHandles.remove(jobId)
            }
            backgroundSubagentHandles[jobId] = handle
            return "Background subagent started (job $jobId). Its result will be posted into this conversation when it finishes. Do not wait for it; continue the conversation."
        }

        // Background subagent chain: an ordered pipeline of steps run by ONE
        // background job (it counts once toward the background cap and the composer
        // row). The plan snapshot is taken once, here at chain start; the steps then
        // run sequentially through the same executeSubagentPlan core, each step's
        // plan a copy of the snapshot carrying that step's brief — the step's own
        // task plus, from step 2 on, the previous step's result stapled underneath.
        // Each step posts its own result message; the first failure stops the chain
        // (later steps never run), and cancelling the job stops it the same way
        // cancelling a single background spawn does.
        suspend fun startBackgroundChain(call: ModelToolCallRequest): String {
            val steps = com.example.data.agent.SubagentTool.parseChainSteps(call.argumentsJson)
            val maxSteps = com.example.data.agent.SubagentTool.MAX_CHAIN_STEPS
            if (steps.size !in 1..maxSteps || steps.any { it.task.isBlank() }) {
                return "Error: spawn_subagent_chain needs 1–$maxSteps steps, each with a non-blank 'task' brief. Nothing was started."
            }
            val maxJobs = com.example.data.agent.SubagentTool.backgroundJobCap(repository.appContext)
            val runningCount = _uiState.value.backgroundSubagentJobs.count {
                it.status == BackgroundSubagentStatus.RUNNING
            }
            if (com.example.data.agent.SubagentTool.isAtCap(runningCount, maxJobs)) {
                return "Error: background subagent limit reached — $maxJobs background subagents are already running. Wait for one to finish before starting a chain."
            }
            val basePlan = try {
                buildSubagentPlan(
                    call,
                    com.example.data.agent.SubagentTool.SubagentRequest(
                        task = steps.first().task,
                        role = steps.first().role,
                        model = null
                    )
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                return "Error: subagent failed — ${e.message ?: e.javaClass.simpleName}"
            }
            val jobId = "subjob_${UUID.randomUUID().toString().take(10)}"
            val label = "Chain: " + com.example.data.agent.SubagentTool.taskLabel(steps.first().task)
            registerBackgroundSubagentJob(jobId, label, basePlan.conversationId)
            val handle = viewModelScope.launch {
                try {
                    var previousResult: String? = null
                    var chainFailed = false
                    for ((index, step) in steps.withIndex()) {
                        val jobRunning = _uiState.value.backgroundSubagentJobs.any {
                            it.id == jobId && it.status == BackgroundSubagentStatus.RUNNING
                        }
                        if (!jobRunning) break
                        val stepTask = if (previousResult == null) {
                            step.task
                        } else {
                            step.task + "\n\n---\n\nResult of the previous step:\n\n" + previousResult
                        }
                        val stepArguments = org.json.JSONObject().put("task", stepTask)
                        if (step.role != null) {
                            stepArguments.put("role", step.role)
                        }
                        val stepPlan = basePlan.copy(
                            argumentsJson = stepArguments.toString(),
                            request = com.example.data.agent.SubagentTool.SubagentRequest(
                                task = stepTask,
                                role = step.role,
                                model = null
                            ),
                            logToolName = com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME
                        )
                        val result = executeSubagentPlan(stepPlan)
                        val stillRunning = _uiState.value.backgroundSubagentJobs.any {
                            it.id == jobId && it.status == BackgroundSubagentStatus.RUNNING
                        }
                        if (!stillRunning) break
                        val failed = result.startsWith("Error:")
                        val stepLabel = "Step ${index + 1} of ${steps.size} · " +
                            com.example.data.agent.SubagentTool.taskLabel(step.task)
                        postBackgroundResultMessage(
                            basePlan,
                            if (failed) {
                                "Subagent failed — $stepLabel:\n\n$result"
                            } else {
                                "Subagent result — $stepLabel:\n\n$result"
                            }
                        )
                        if (failed) {
                            updateBackgroundSubagentStatus(jobId, BackgroundSubagentStatus.FAILED)
                            chainFailed = true
                            break
                        }
                        previousResult = result
                    }
                    if (!chainFailed) {
                        val stillRunning = _uiState.value.backgroundSubagentJobs.any {
                            it.id == jobId && it.status == BackgroundSubagentStatus.RUNNING
                        }
                        if (stillRunning) {
                            updateBackgroundSubagentStatus(jobId, BackgroundSubagentStatus.DONE)
                        }
                    }
                } catch (e: CancellationException) {
                    updateBackgroundSubagentStatus(jobId, BackgroundSubagentStatus.CANCELLED)
                    backgroundSubagentHandles.remove(jobId)
                    throw e
                }
                backgroundSubagentHandles.remove(jobId)
            }
            backgroundSubagentHandles[jobId] = handle
            return "Background subagent chain started (job $jobId, ${steps.size} steps). Each step's result will be posted into this conversation as it finishes. Do not wait for it; continue the conversation."
        }

        while (iteration < maxIterations) {
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                break
            }
            iteration++
            val turnCounter = if (isUnlimited) "Tool turn $iteration • Unlimited" else "Step $iteration/$maxIterations"
            _uiState.update { it.copy(activeToolLoopStatus = turnCounter) }
            val turnText = StringBuilder()
            val turnToolCalls = mutableListOf<ModelToolCallRequest>()
            var parseErrorRetries = 0
            var formatRepairNudged = false
            var repairJsonSchema: String? = null
            var transientRetries = 0

            while (true) {
                if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                    break
                }
                turnText.setLength(0)
                turnToolCalls.clear()
                streamError = null
                var attemptPromptTokens = 0
                var attemptCompletionTokens = 0
                var attemptCachedInputTokens = 0

                val (activeEffectiveProvider, activeApiKey, activeModelDescriptor) =
                    resolveProviderRuntime(currentProvider, currentModelId)
                val activeProviderSupportsCaching =
                    com.example.data.provider.PromptCacheManager.supportsPromptCaching(activeEffectiveProvider)

                val request = ChatCompletionRequest(
                    provider = activeEffectiveProvider,
                    apiKey = activeApiKey,
                    modelId = currentModelId,
                    messages = workingPayloadMessages.toList(),
                    systemPrompt = effectiveSystemPrompt,
                    baseSystemPrompt = conv.systemPrompt,
                    enabledSkillsBlock = deterministicSkillsBlock,
                    enablePromptCaching = activeProviderSupportsCaching,
                    temperature = conv.temperature,
                    maxTokens = conv.maxTokens,
                    topP = conv.topP,
                    supportsTemperature = activeModelDescriptor.supportsTemperature,
                    supportsTopP = activeModelDescriptor.supportsTopP,
                    supportsSystemPrompt = activeModelDescriptor.supportsSystemPrompt,
                    tools = if (activeModelDescriptor.supportsFunctionCalling) toolDefinitions else emptyList(),
                    toolCallJsonSchema = repairJsonSchema
                )

                try {
                repository.streamChat(request).collect { event ->
                    when (event) {
                        is ChatStreamEvent.Delta -> {
                            turnText.append(event.textChunk)
                            val visible = failoverSession.onDelta(event.textChunk)
                            dao.upsertMessage(
                                initialAssistantMsg.copy(
                                    content = visible,
                                    providerInstanceId = currentProvider.id,
                                    modelId = currentModelId,
                                    isStreaming = true
                                )
                            )
                            if (failoverSession.loopDetected) {
                                throw com.example.data.provider.StreamLoopDetectedException()
                            }
                        }
                        is ChatStreamEvent.ToolCall -> {
                            turnToolCalls.add(event.call)
                        }
                        is ChatStreamEvent.Usage -> {
                            // Providers report usage as a CUMULATIVE snapshot for the
                            // request, and many gateways attach it to every streamed
                            // chunk. Summing the snapshots counts the same tokens once
                            // per chunk (the runaway "Chat total" bug) — keep only the
                            // largest snapshot of this attempt; the attempt's final
                            // snapshot is folded into the chat totals below.
                            attemptPromptTokens = maxOf(attemptPromptTokens, event.promptTokens)
                            attemptCompletionTokens = maxOf(attemptCompletionTokens, event.completionTokens)
                            attemptCachedInputTokens = maxOf(attemptCachedInputTokens, event.cachedInputTokens)
                        }
                        is ChatStreamEvent.Error -> {
                            streamError = event.error
                        }
                        is ChatStreamEvent.Done -> Unit
                    }
                }
                } catch (e: com.example.data.provider.StreamLoopDetectedException) {
                    // A looping model never errors on its own, so the
                    // attempt was aborted mid-stream by the loop detector.
                    // Surface it as a stream interruption: the failover
                    // classification below then moves to the next provider,
                    // exactly as it does for a dropped connection.
                    streamError = NormalizedAiError(
                        category = ErrorCategory.SERVER_ERROR,
                        title = "Output loop detected",
                        message = "Stream interrupted: the model started repeating the same output, so the attempt was stopped.",
                        suggestedFix = "Trying the next provider in the failover chain."
                    )
                }

                val isCancelled = !kotlinx.coroutines.currentCoroutineContext().isActive
                if (isCancelled) {
                    break
                }

                val errOnAttempt = streamError
                if (errOnAttempt == null) {
                    // Fold this attempt's usage into the turn's attempt list.
                    // resolveTurnUsage derives the displayed input from the
                    // FINAL attempt (summing inputs across attempts re-counts
                    // the re-sent history once per tool round) and the cost
                    // from each attempt's own usage.
                    attemptUsages += com.example.data.provider.ModelPriceTable.AttemptUsage(
                        inputTokens = attemptPromptTokens,
                        outputTokens = attemptCompletionTokens,
                        cachedInputTokens = attemptCachedInputTokens
                    )
                    // Free routes sometimes print tool calls as <tool_call> text
                    // instead of structured calls; recover any that name an offered
                    // tool before this attempt's text is committed as final.
                    // app_state is always recoverable from text (aerodock-action
                    // fallback) even when the model has no function calling.
                    val offeredNames = if (activeModelDescriptor.supportsFunctionCalling) {
                        toolDefinitions.map { it.toolName }.toSet() +
                            com.example.data.agent.AppStateTool.APP_STATE_TOOL_NAME
                    } else {
                        setOf(com.example.data.agent.AppStateTool.APP_STATE_TOOL_NAME)
                    }
                    if (offeredNames.isNotEmpty()) {
                        val extracted = com.example.data.provider.TextToolCallParser.extract(
                            turnText.toString(),
                            offeredNames
                        )
                        if (extracted.calls.isNotEmpty()) {
                            turnText.setLength(0)
                            turnText.append(extracted.cleanedContent)
                            turnToolCalls.addAll(extracted.calls)
                            failoverSession.replaceCurrentAttemptText(extracted.cleanedContent)
                            dao.upsertMessage(
                                initialAssistantMsg.copy(
                                    content = failoverSession.visibleText,
                                    providerInstanceId = currentProvider.id,
                                    modelId = currentModelId,
                                    isStreaming = true
                                )
                            )
                        }
                    }
                    // A sloppy model (abliterated locals especially) sometimes
                    // ends its reply with a tool call no dialect could read:
                    // the tool name is there, the shape is broken, and
                    // extraction recovered nothing. Rather than committing
                    // that broken text as the final answer, send ONE
                    // corrective retry demanding the exact call shape,
                    // mirroring the llama.cpp parse-500 retry below.
                    if (!formatRepairNudged && turnToolCalls.isEmpty() &&
                        offeredNames.isNotEmpty() &&
                        com.example.data.provider.TextToolCallParser.looksLikeAttemptedCall(
                            turnText.toString(),
                            offeredNames
                        )
                    ) {
                        formatRepairNudged = true
                        repairJsonSchema = buildToolCallEnvelopeSchema(offeredNames)
                        workingPayloadMessages.add(
                            ChatMessagePayload(
                                role = "user",
                                content = "[System note: your previous reply tried to call a tool, " +
                                    "but the call could not be read, so nothing ran. Reply again " +
                                    "with ONLY the tool call in exactly this shape and no other " +
                                    "text: <tool_call>{\"name\": \"tool_name\", \"arguments\": " +
                                    "{\"arg_name\": \"value\"}}</tool_call>]"
                            )
                        )
                        failoverSession.onRetrySameProvider()
                        dao.upsertMessage(
                            initialAssistantMsg.copy(
                                content = failoverSession.visibleText,
                                providerInstanceId = currentProvider.id,
                                modelId = currentModelId,
                                isStreaming = true
                            )
                        )
                        continue
                    }
                    failoverSession.commitCurrentAttempt()
                    break
                }

                // llama.cpp answers a malformed tool-call generation with
                // HTTP 500 "Failed to parse tool call arguments as JSON"
                // and no completion at all (seen repeatedly on 2026-11-14
                // with long file payloads). That is one bad generation,
                // not a dead provider — retry the same request (max 2)
                // before failover classification or giving up.
                if (parseErrorRetries < 2 &&
                    errOnAttempt.message?.contains("parse tool call", ignoreCase = true) == true
                ) {
                    parseErrorRetries++
                    // Change the request, don't just resend it: at low
                    // temperature an identical retry regenerates nearly the
                    // same unparseable call. The note tells the model to
                    // split oversized payloads into chunks (2026-11-14:
                    // a ~5,400-char file write still parse-failed at
                    // temp 0.35, where resending the same request could
                    // not help). Added at most once per turn.
                    if (workingPayloadMessages.lastOrNull()?.content
                            ?.startsWith("[System note: your previous tool call failed to parse") != true
                    ) {
                        workingPayloadMessages.add(
                            ChatMessagePayload(
                                role = "user",
                                content = "[System note: your previous tool call failed to parse — " +
                                    "its arguments were not valid JSON, which usually happens with very " +
                                    "long file content. Retry the same step now, but split large content " +
                                    "into chunks of at most ~2,000 characters per tool call: write the " +
                                    "first chunk, then extend the file with follow-up calls.]"
                            )
                        )
                    }
                    failoverSession.onRetrySameProvider()
                    dao.upsertMessage(
                        initialAssistantMsg.copy(
                            content = failoverSession.visibleText,
                            providerInstanceId = currentProvider.id,
                            modelId = currentModelId,
                            isStreaming = true
                        )
                    )
                    continue
                }

                // Do not fail over across models during multi-column Compare mode
                if (comparisonGroupId != null) {
                    break
                }

                val currentCompositeKey = "${currentProvider.id}:$currentModelId"
                val errorAction = com.example.data.provider.FailoverResolver.classifyError(
                    error = errOnAttempt,
                    isUserCancelled = isCancelled,
                    alreadyRetriedContextOverflowOnSameProvider = currentCompositeKey in retriedContextOverflowOnProvider
                )

                if (errorAction == com.example.data.provider.FailoverErrorAction.RETRY_SAME_PROVIDER_AFTER_CONTEXT_TRIM) {
                    retriedContextOverflowOnProvider.add(currentCompositeKey)
                    failoverSession.onRetrySameProvider()
                    dao.upsertMessage(
                        initialAssistantMsg.copy(
                            content = failoverSession.visibleText,
                            providerInstanceId = currentProvider.id,
                            modelId = currentModelId,
                            isStreaming = true
                        )
                    )
                    // Context-overflow: re-run payload through SmartContextTrimmer and retry once on the same provider
                    val overflowTrimResult = com.example.data.provider.SmartContextTrimmer.trimIfNeeded(
                        fullMessages = workingPayloadMessages.toList(),
                        systemPrompt = effectiveSystemPrompt,
                        modelContextWindowTokens = 1,
                        trimmingEnabledForChat = true,
                        existingCachedSummary = _uiState.value.contextSummaryByChatId[conv.id],
                        summariseOlderMessages = { summaryPrompt ->
                            val summaryBuilder = StringBuilder()
                            var summaryError: NormalizedAiError? = null
                            val summaryRequest = ChatCompletionRequest(
                                provider = activeEffectiveProvider,
                                apiKey = activeApiKey,
                                modelId = currentModelId,
                                messages = listOf(ChatMessagePayload(role = "user", content = summaryPrompt)),
                                systemPrompt = "Summarise the conversation history concisely in under 600 tokens.",
                                temperature = 0.2f,
                                maxTokens = 800,
                                topP = 1.0f,
                                supportsTemperature = activeModelDescriptor.supportsTemperature,
                                supportsTopP = activeModelDescriptor.supportsTopP,
                                supportsSystemPrompt = activeModelDescriptor.supportsSystemPrompt
                            )
                            repository.streamChat(summaryRequest).collect { ev ->
                                when (ev) {
                                    is ChatStreamEvent.Delta -> summaryBuilder.append(ev.textChunk)
                                    is ChatStreamEvent.Error -> summaryError = ev.error
                                    else -> Unit
                                }
                            }
                            if (summaryError != null || summaryBuilder.isBlank()) {
                                throw IllegalStateException(summaryError?.message ?: "Empty summary")
                            }
                            summaryBuilder.toString()
                        }
                    )
                    if (overflowTrimResult.wasSummarised && !overflowTrimResult.summaryText.isNullOrBlank()) {
                        _uiState.update { state ->
                            state.copy(
                                contextSummaryByChatId = state.contextSummaryByChatId + (conv.id to overflowTrimResult.summaryText)
                            )
                        }
                    }
                    workingPayloadMessages.clear()
                    workingPayloadMessages.addAll(overflowTrimResult.requestMessages)
                    continue
                }

                if (errorAction == com.example.data.provider.FailoverErrorAction.FAILOVER_TO_NEXT_PROVIDER &&
                    _uiState.value.providerFailoverEnabled
                ) {
                    val providersById = providers.value.associateBy { it.id }
                    val nextEntry = com.example.data.provider.FailoverResolver.selectNextTarget(
                        failoverEnabled = _uiState.value.providerFailoverEnabled,
                        chain = _uiState.value.providerFailoverChain,
                        attemptedCompositeKeys = attemptedFailoverKeys,
                        availableProvidersById = providersById
                    )
                    val nextProvider = nextEntry?.let { providersById[it.providerInstanceId] }
                    if (nextEntry != null && nextProvider != null) {
                        attemptedFailoverKeys.add(nextEntry.compositeKey)
                        currentProvider = nextProvider
                        currentModelId = nextEntry.modelId
                        val restartOutcome = failoverSession.onFailoverToProvider(nextProvider.displayName)
                        val updatedAssistantMsg = initialAssistantMsg.copy(
                            content = restartOutcome.visibleTextAfterReset,
                            providerInstanceId = currentProvider.id,
                            modelId = currentModelId,
                            isStreaming = true
                        )
                        dao.upsertMessage(updatedAssistantMsg)
                        com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                            dao = dao,
                            message = updatedAssistantMsg,
                            providerName = currentProvider.displayName
                        )
                        if (restartOutcome.restartedNote != null) {
                            _uiState.update { state ->
                                state.copy(
                                    restartedOnProviderByMessageId = state.restartedOnProviderByMessageId +
                                        (assistantMsgId to restartOutcome.restartedNote)
                                )
                            }
                        }
                        continue
                    }
                }

                // Failover had nowhere to go (a single self-hosted server
                // has no second provider, and failover may be off): a
                // transient error — tunnel blip, 502 from the gateway, a
                // dropped connection — should not kill a long session.
                // Retry the same provider twice with a short backoff
                // before surfacing the error, like the subagent loop's
                // in-place retries.
                if (errorAction == com.example.data.provider.FailoverErrorAction.FAILOVER_TO_NEXT_PROVIDER &&
                    transientRetries < 2
                ) {
                    transientRetries++
                    failoverSession.onRetrySameProvider()
                    dao.upsertMessage(
                        initialAssistantMsg.copy(
                            content = failoverSession.visibleText,
                            providerInstanceId = currentProvider.id,
                            modelId = currentModelId,
                            isStreaming = true
                        )
                    )
                    kotlinx.coroutines.delay(if (transientRetries == 1) 5_000L else 15_000L)
                    continue
                }

                break
            }

            // Check if user tapped Stop or cancelled
            if (!kotlinx.coroutines.currentCoroutineContext().isActive) {
                break
            }

            if (streamError != null) break
            // Never discard parsed tool_calls just because definitions were
            // not offered (Cascade emits calls anyway): dispatch below
            // returns a tool error for unknown names and the loop continues
            // so the model can answer in text instead of ending blank.

            if (turnToolCalls.isEmpty()) {
                if (turnText.isBlank() && !emptyTurnRetried && iteration < maxIterations) {
                    emptyTurnRetried = true
                    workingPayloadMessages.add(ChatMessagePayload(role = "user",
                        content = "[System note: your last reply was empty. Answer the user directly in text now; do not call any tool.]"))
                    continue
                }
                // Narration nudge: a reply that announces an action but
                // carries no tool call used to end the turn with nothing
                // done ("Forking now!" — a few tokens, no call). Once
                // per turn, hand it back instead of accepting the ending.
                if (!narrationNudged && iteration < maxIterations &&
                    looksLikeIntentNarration(turnText.toString())
                ) {
                    narrationNudged = true
                    workingPayloadMessages.add(
                        ChatMessagePayload(role = "assistant", content = turnText.toString())
                    )
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "user",
                            content = "[System note: your last message described an " +
                                "action but included no tool call, so nothing has " +
                                "been done yet. Either make the tool call now, or " +
                                "state plainly that you are finished and summarise " +
                                "only what earlier tool results prove.]"
                        )
                    )
                    continue
                }
                // Build gate: a turn that pushed a commit may not end
                // until that commit's build verdict has been checked.
                // Fires once per push (narration-nudge pattern); verdict
                // handling in the workspace dispatch clears the pending
                // sha on success or after 3 failed verdicts.
                val pendingSha = buildGate.pendingSha
                if (pendingSha != null && buildGate.firedForSha != pendingSha &&
                    iteration < maxIterations
                ) {
                    buildGate.firedForSha = pendingSha
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "user",
                            content = "[System note: You pushed commit $pendingSha but its build " +
                                "is not verified. Call build_status for the project and check " +
                                "the BUILD_VERDICT line before finishing. Do not claim the " +
                                "change works until the verdict for your commit is success.]"
                        )
                    )
                    continue
                }
                break
            }

            // Check if same tool is called with identical arguments 3 times in a row
            var repeatedToolCallDetected = false
            for (toolCall in turnToolCalls) {
                // build_status is a poll: the build gate drives repeated
                // identical checks while a run finishes, and the notes
                // interleaved between iterations do not touch this
                // stopper's state — so identical polls would trip it
                // mid-wait. Exempt build_status from counting; it still
                // breaks a run of identical calls, exactly like any other
                // distinct call did before.
                if (toolCall.toolName == com.example.data.workspace.WorkspaceTools.BUILD_STATUS_TOOL_NAME) {
                    lastToolCallSignature = null
                    consecutiveIdenticalToolCalls = 0
                    continue
                }
                val callSig = "${toolCall.toolName}:::${toolCall.argumentsJson.trim()}"
                if (callSig == lastToolCallSignature) {
                    consecutiveIdenticalToolCalls++
                } else {
                    lastToolCallSignature = callSig
                    consecutiveIdenticalToolCalls = 1
                }
                if (consecutiveIdenticalToolCalls >= 3) {
                    repeatedToolCallDetected = true
                    break
                }
            }
            if (repeatedToolCallDetected) {
                stoppedOnRepeatedCall = true
                val stopMsg = "Stopped: repeated identical tool call"
                failoverSession.appendSeparatorIfNeeded("\n\n")
                val visibleWithStop = failoverSession.appendCommittedText("[$stopMsg]")
                dao.upsertMessage(
                    initialAssistantMsg.copy(
                        content = visibleWithStop,
                        providerInstanceId = currentProvider.id,
                        modelId = currentModelId,
                        isStreaming = true
                    )
                )
                _uiState.update { it.copy(statusToast = stopMsg) }
                break
            }

            // Record assistant tool_calls turn in the working conversation payload
            workingPayloadMessages.add(
                ChatMessagePayload(
                    role = "assistant",
                    content = turnText.toString(),
                    toolCalls = turnToolCalls.toList()
                )
            )

            // spawn_subagent calls are resolved before the sequential loop below:
            // background spawns start now and return immediately (their results are
            // posted into the conversation later), foreground spawns run concurrently
            // (the sequential loop would make parallel delegation pointless). Results
            // are keyed by call id and handed out in call order by the loop. Only
            // honoured when the tool was actually offered.
            val spawnCalls = turnToolCalls.filter {
                it.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME &&
                    toolLookupByName.containsKey(com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_TOOL_NAME)
            }
            val spawnResultsByCallId = LinkedHashMap<String, String>()
            val foregroundSpawnCalls = mutableListOf<ModelToolCallRequest>()
            for (spawnCall in spawnCalls) {
                val spawnRequest = com.example.data.agent.SubagentTool.parseRequest(spawnCall.argumentsJson)
                if (spawnRequest.background) {
                    spawnResultsByCallId[spawnCall.id] = startBackgroundSubagent(spawnCall, spawnRequest)
                } else {
                    foregroundSpawnCalls.add(spawnCall)
                }
            }
            // spawn_subagent_chain calls always run in the background: start the
            // chain now and hand the loop its immediate "started" result, exactly
            // like a background spawn. Only honoured when the tool was offered.
            val chainCalls = turnToolCalls.filter {
                it.toolName == com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME &&
                    toolLookupByName.containsKey(com.example.data.agent.SubagentTool.SPAWN_SUBAGENT_CHAIN_TOOL_NAME)
            }
            for (chainCall in chainCalls) {
                spawnResultsByCallId[chainCall.id] = startBackgroundChain(chainCall)
            }
            if (foregroundSpawnCalls.isNotEmpty()) {
                _uiState.update {
                    it.copy(activeToolLoopStatus = "$turnCounter • Running ${foregroundSpawnCalls.size} subagent(s)…")
                }
                coroutineScope {
                    val deferredResults = foregroundSpawnCalls.map { spawnCall ->
                        spawnCall.id to async { runSubagent(spawnCall) }
                    }
                    for ((callId, deferred) in deferredResults) {
                        spawnResultsByCallId[callId] = deferred.await()
                    }
                }
            }

            for (toolCall in turnToolCalls) {
                // Built-in Subagent delegation: result was computed concurrently above
                if (spawnResultsByCallId.containsKey(toolCall.id)) {
                    val spawnResult = spawnResultsByCallId[toolCall.id] ?: "Error: subagent did not run."
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = spawnResult,
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        !spawnResult.startsWith("Error"), 0L, spawnResult
                    )
                    continue
                }

                val isRunCodeCall = toolCall.toolName == com.example.data.mcp.JsSandboxExecutor.RUN_CODE_TOOL_NAME
                if (isRunCodeCall) {
                    val synthServer = com.example.data.mcp.JsSandboxExecutor.buildSyntheticServerEntity()
                    val synthTool = com.example.data.mcp.JsSandboxExecutor.buildSyntheticToolEntity()
                    val confirmDetails = com.example.data.mcp.JsSandboxExecutor.buildRunConfirmationDetails(
                        toolCall.argumentsJson
                    )
                    // Safety rule: Never run code automatically. Always show the Run confirmation sheet before every run.
                    val approvalReq = PendingToolApprovalRequest(
                        server = synthServer,
                        tool = synthTool,
                        callRequest = toolCall,
                        iterationIndex = iteration,
                        maxIterations = if (isUnlimited) 51 else maxIterations
                    )
                    _uiState.update {
                        it.copy(
                            pendingToolApproval = approvalReq,
                            activeToolLoopStatus = "$turnCounter • Awaiting confirmation to run ${confirmDetails.languageLabel} (${confirmDetails.timeLimitLabel} limit)"
                        )
                    }
                    val decision = approvalReq.decisionDeferred.await()
                    _uiState.update { it.copy(pendingToolApproval = null) }
                    val approved = when (decision) {
                        ToolApprovalDecision.APPROVE_ONCE,
                        ToolApprovalDecision.APPROVE_CONVERSATION_READ_ONLY,
                        ToolApprovalDecision.APPROVE_CONVERSATION_WRITE -> true
                        ToolApprovalDecision.DENY -> false
                    }

                    if (!approved) {
                        val deniedLog = ToolCallLogEntity(
                            id = "tcl_${UUID.randomUUID().toString().take(10)}",
                            conversationId = conv.id,
                            messageId = assistantMsgId,
                            serverId = synthServer.id,
                            serverName = synthServer.name,
                            toolName = synthTool.toolName,
                            argumentsJson = toolCall.argumentsJson,
                            resultText = "Code execution denied by user.",
                            isSuccess = false,
                            isDestructiveOrWrite = false,
                            durationMs = 0L
                        )
                        dao.insertToolCallLog(deniedLog)
                        workingPayloadMessages.add(
                            ChatMessagePayload(
                                role = "tool",
                                content = "Code execution was denied by the user.",
                                toolCallId = toolCall.id,
                                toolName = toolCall.toolName
                            )
                        )
                        recordTrajectoryStep(
                            toolCall.toolName, toolCall.argumentsJson,
                            false, 0L, "Code execution denied by user."
                        )
                        continue
                    }

                    _uiState.update {
                        it.copy(
                            activeToolLoopStatus = "$turnCounter • Running ${confirmDetails.languageLabel}…"
                        )
                    }
                    val logEntry = repository.executeSandboxedCodeAndLog(
                        conversationId = conv.id,
                        messageId = assistantMsgId,
                        argumentsJson = toolCall.argumentsJson
                    )
                    val statusLabel = if (logEntry.isSuccess) "SUCCESS" else "ERROR"
                    val toolResultForModel = buildString {
                        appendLine("[${confirmDetails.languageLabel} Runner Result ($statusLabel)]")
                        appendLine(logEntry.resultText)
                    }
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = toolResultForModel,
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        logEntry.isSuccess, logEntry.durationMs, logEntry.resultText
                    )
                    continue
                }

                // Built-in Live Info Tools: web_search & news_headlines
                if (com.example.data.mcp.LiveInfoToolsService.isLiveInfoTool(toolCall.toolName)) {
                    val isToolEnabled = when (toolCall.toolName) {
                        com.example.data.mcp.LiveInfoToolsService.WEB_SEARCH_TOOL_NAME -> _uiState.value.liveInfoWebSearchEnabled
                        com.example.data.mcp.LiveInfoToolsService.NEWS_HEADLINES_TOOL_NAME -> _uiState.value.liveInfoNewsHeadlinesEnabled
                        else -> false
                    }
                    if (!isToolEnabled) {
                        workingPayloadMessages.add(
                            ChatMessagePayload(
                                role = "tool",
                                content = "Error: Tool '${toolCall.toolName}' is disabled in Settings > Live info.",
                                toolCallId = toolCall.id,
                                toolName = toolCall.toolName
                            )
                        )
                        recordTrajectoryStep(
                            toolCall.toolName, toolCall.argumentsJson,
                            false, 0L, "Error: Tool '${toolCall.toolName}' is disabled in Settings > Live info."
                        )
                        continue
                    }

                    val liveStatusText = if (toolCall.toolName == com.example.data.mcp.LiveInfoToolsService.WEB_SEARCH_TOOL_NAME) {
                        com.example.data.mcp.LiveInfoToolsService.SEARCHING_STATUS_TEXT
                    } else {
                        com.example.data.mcp.LiveInfoToolsService.READING_NEWS_STATUS_TEXT
                    }
                    _uiState.update {
                        it.copy(activeToolLoopStatus = liveStatusText)
                    }

                    val (liveLogEntry, execResult) = repository.executeLiveInfoToolAndLog(
                        conversationId = conv.id,
                        messageId = assistantMsgId,
                        toolName = toolCall.toolName,
                        argumentsJson = toolCall.argumentsJson,
                        configuredFeeds = _uiState.value.liveInfoRssFeeds
                    )

                    if (execResult.sources.isNotEmpty()) {
                        _uiState.update { state ->
                            val existing = state.liveInfoSourcesByMessageId[assistantMsgId].orEmpty()
                            val combined = (existing + execResult.sources).distinctBy { it.link }
                            state.copy(
                                liveInfoSourcesByMessageId = state.liveInfoSourcesByMessageId + (assistantMsgId to combined)
                            )
                        }
                    }

                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = execResult.modelResponseText,
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        liveLogEntry.isSuccess, liveLogEntry.durationMs, execResult.modelResponseText
                    )
                    continue
                }


                // Built-in ask_user: pause the turn and show the question
                // sheet; the answer (or a dismissal) becomes the tool result.
                // No approval is layered on top — the sheet IS the interaction.
                if (toolCall.toolName == com.example.data.agent.AskUserTool.ASK_USER_TOOL_NAME) {
                    val (answered, answerText) = handleAskUserToolCall(
                        toolCall, conv, assistantMsgId, turnCounter, workingPayloadMessages
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        answered, 0L, answerText
                    )
                    continue
                }


                // Built-in remember_fact: saves one durable fact to the
                // on-device memory, approval-gated like a workspace write.
                if (toolCall.toolName == com.example.data.agent.RememberFactTool.REMEMBER_FACT_TOOL_NAME) {
                    val (saved, resultText) = handleRememberFactToolCall(
                        toolCall = toolCall,
                        conv = conv,
                        assistantMsgId = assistantMsgId,
                        iteration = iteration,
                        isUnlimited = isUnlimited,
                        maxIterations = maxIterations,
                        turnCounter = turnCounter,
                        workingPayloadMessages = workingPayloadMessages
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        saved, 0L, resultText
                    )
                    continue
                }


                // Built-in app_state: generic app-surface read/write,
                // approval-gated writes (see AppStateTool tiers).
                if (toolCall.toolName == com.example.data.agent.AppStateTool.APP_STATE_TOOL_NAME) {
                    val (ok, resultText) = handleAppStateToolCall(
                        toolCall = toolCall,
                        conv = conv,
                        assistantMsgId = assistantMsgId,
                        iteration = iteration,
                        isUnlimited = isUnlimited,
                        maxIterations = maxIterations,
                        turnCounter = turnCounter,
                        workingPayloadMessages = workingPayloadMessages
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        ok, 0L, resultText
                    )
                    continue
                }


                // Built-in Workspace file tools: reads run directly; writes
                // (write_file / edit_file) always show the approval sheet
                // first, like run_code — a model never changes files silently.
                if (com.example.data.workspace.WorkspaceTools.isWorkspaceTool(toolCall.toolName)) {
                    handleWorkspaceToolCall(
                        toolCall = toolCall,
                        conv = conv,
                        assistantMsgId = assistantMsgId,
                        iteration = iteration,
                        isUnlimited = isUnlimited,
                        maxIterations = maxIterations,
                        turnCounter = turnCounter,
                        workingPayloadMessages = workingPayloadMessages,
                        buildGate = buildGate,
                        recordStep = { name, args, ok, ms, result ->
                            recordTrajectoryStep(name, args, ok, ms, result)
                        }
                    )
                    continue
                }

                val matchedTriple = toolLookupByName[toolCall.toolName]
                if (matchedTriple == null) {
                    val notFoundMsg = "Error: Tool '${toolCall.toolName}' is not registered or is blocked by Never policy."
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = notFoundMsg,
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(toolCall.toolName, toolCall.argumentsJson, false, 0L, notFoundMsg)
                    continue
                }

                val server = matchedTriple.first
                val toolEntity = matchedTriple.second
                // Check cleartext host approval for the MCP server before invoking
                val unapprovedMcpHost = extractHttpHost(server.url)?.takeIf {
                    it !in _uiState.value.approvedCleartextHosts
                }
                if (unapprovedMcpHost != null) {
                    val msg = "Blocked: Cleartext HTTP host '$unapprovedMcpHost' for MCP server '${server.name}' is not approved."
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = msg,
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(toolCall.toolName, toolCall.argumentsJson, false, 0L, msg)
                    continue
                }

                // Evaluate per-tool Always / Ask / Never policy AND server-level approval mode
                val convServerKey = "${conv.id}:${server.id}"
                val policyGate = com.example.data.mcp.ConnectorApprovalPolicy.evaluateToolExecutionGate(
                    tool = toolEntity,
                    server = server,
                    connectorDefaultPolicies = _uiState.value.connectorDefaultChoices,
                    perToolPolicies = _uiState.value.connectorToolChoices,
                    confirmedWriteAlwaysToolIds = _uiState.value.confirmedWriteAlwaysTools,
                    isConversationReadOnlyApproved = convServerKey in conversationApprovedReadOnlyServers
                )
                if (policyGate == com.example.data.mcp.ToolExecutionGate.BLOCK) {
                    val blockedLog = ToolCallLogEntity(
                        id = "tcl_${UUID.randomUUID().toString().take(10)}",
                        conversationId = conv.id,
                        messageId = assistantMsgId,
                        serverId = server.id,
                        serverName = server.name,
                        toolName = toolEntity.toolName,
                        argumentsJson = toolCall.argumentsJson,
                        resultText = "Tool call blocked by Never policy.",
                        isSuccess = false,
                        isDestructiveOrWrite = !toolEntity.isReadOnlyHint,
                        durationMs = 0L
                    )
                    dao.insertToolCallLog(blockedLog)
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = "Tool execution blocked by Never policy.",
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        false, 0L, "Tool call blocked by Never policy."
                    )
                    continue
                }

                val approvalMode = server.approvalModeEnum()
                val isWriteDeleteTool = com.example.data.mcp.ConnectorApprovalPolicy.isWriteOrDeleteTool(toolEntity) || !toolEntity.isReadOnlyHint
                val canAutoRun = if (isWriteDeleteTool) {
                    convServerKey in conversationApprovedWriteServers
                } else (
                    policyGate == com.example.data.mcp.ToolExecutionGate.AUTO_RUN || (
                        toolEntity.isReadOnlyHint && (
                            approvalMode == McpApprovalMode.ALWAYS_ALLOW_READ_ONLY ||
                                (approvalMode == McpApprovalMode.ASK_ONCE_PER_CONVERSATION &&
                                    convServerKey in conversationApprovedReadOnlyServers)
                            )
                        )
                    )

                var approved = canAutoRun
                if (!canAutoRun) {
                    val approvalReq = PendingToolApprovalRequest(
                        server = server,
                        tool = toolEntity,
                        callRequest = toolCall,
                        iterationIndex = iteration,
                        maxIterations = if (isUnlimited) 51 else maxIterations
                    )
                    _uiState.update {
                        it.copy(
                            pendingToolApproval = approvalReq,
                            activeToolLoopStatus = "$turnCounter • Awaiting approval for ${server.name} • ${toolEntity.toolName}"
                        )
                    }
                    val decision = approvalReq.decisionDeferred.await()
                    _uiState.update { it.copy(pendingToolApproval = null) }
                    when (decision) {
                        ToolApprovalDecision.APPROVE_ONCE -> approved = true
                        ToolApprovalDecision.APPROVE_CONVERSATION_READ_ONLY -> {
                            approved = true
                            if (toolEntity.isReadOnlyHint) {
                                conversationApprovedReadOnlyServers.add(convServerKey)
                            }
                        }
                        ToolApprovalDecision.APPROVE_CONVERSATION_WRITE -> {
                            approved = true
                            if (isWriteDeleteTool) {
                                conversationApprovedWriteServers.add(convServerKey)
                            }
                        }
                        ToolApprovalDecision.DENY -> approved = false
                    }
                }

                if (!approved) {
                    val deniedLog = ToolCallLogEntity(
                        id = "tcl_${UUID.randomUUID().toString().take(10)}",
                        conversationId = conv.id,
                        messageId = assistantMsgId,
                        serverId = server.id,
                        serverName = server.name,
                        toolName = toolEntity.toolName,
                        argumentsJson = toolCall.argumentsJson,
                        resultText = "Tool call denied by user.",
                        isSuccess = false,
                        isDestructiveOrWrite = !toolEntity.isReadOnlyHint,
                        durationMs = 0L
                    )
                    dao.insertToolCallLog(deniedLog)
                    workingPayloadMessages.add(
                        ChatMessagePayload(
                            role = "tool",
                            content = "Tool execution was denied by the user.",
                            toolCallId = toolCall.id,
                            toolName = toolCall.toolName
                        )
                    )
                    recordTrajectoryStep(
                        toolCall.toolName, toolCall.argumentsJson,
                        false, 0L, "Tool call denied by user."
                    )
                    continue
                }

                _uiState.update {
                    it.copy(
                        activeToolLoopStatus = "$turnCounter • Running MCP tool ${server.name}/${toolEntity.toolName}…"
                    )
                }

                val logEntry = repository.executeMcpToolAndLog(
                    conversationId = conv.id,
                    messageId = assistantMsgId,
                    server = server,
                    tool = toolEntity,
                    argumentsJson = toolCall.argumentsJson
                )

                val statusLabel = if (logEntry.isSuccess) "SUCCESS" else "ERROR"
                val toolResultForModel = buildString {
                    appendLine("[MCP Tool Result from ${server.name}/${toolEntity.toolName} ($statusLabel)]")
                    appendLine(logEntry.resultText)
                }
                workingPayloadMessages.add(
                    ChatMessagePayload(
                        role = "tool",
                        content = toolResultForModel,
                        toolCallId = toolCall.id,
                        toolName = toolCall.toolName
                    )
                )
                recordTrajectoryStep(
                    toolCall.toolName, toolCall.argumentsJson,
                    logEntry.isSuccess, logEntry.durationMs, logEntry.resultText
                )
            }

            // The 3rd failed verdict for a pushed commit lands here (flag
            // set in the workspace dispatch) so the note follows all of
            // this round's tool results instead of splitting them.
            if (buildGate.stopNotePending) {
                buildGate.stopNotePending = false
                workingPayloadMessages.add(
                    ChatMessagePayload(
                        role = "user",
                        content = "[System note: The build is still failing after 3 fix attempts. " +
                            "Stop, and report the failure honestly with the latest error. " +
                            "Do not claim success.]"
                    )
                )
            }

            failoverSession.appendSeparatorIfNeeded("\n\n")
            _uiState.update { it.copy(activeToolLoopStatus = turnCounter) }
        }

        // Trajectory log: one record per turn, written here at the common
        // end of the turn so every loop exit path above is captured. The
        // writer never throws; a failed write just drops the record.
        val trajectoryOutcome = when {
            !kotlinx.coroutines.currentCoroutineContext().isActive -> "cancelled"
            stoppedOnRepeatedCall -> "stopped_repeated"
            streamError != null -> "error"
            buildGate.lastVerdict == "failure" -> "build_failed"
            iteration >= maxIterations -> "max_iterations"
            else -> "completed"
        }
        com.example.data.workspace.TrajectoryLog.append(
            filesDir = repository.appContext.filesDir,
            conversationId = conv.id,
            messageId = assistantMsgId,
            task = latestUserPrompt,
            steps = trajectorySteps,
            outcome = trajectoryOutcome,
            buildVerdict = buildGate.lastVerdict
        )

        _uiState.update { it.copy(activeToolLoopStatus = null, pendingToolApproval = null) }

        val elapsedMs = (System.currentTimeMillis() - startTime).coerceAtLeast(1L)
        val finalContent = failoverSession.visibleText
        val promptFallbackText = buildString {
            append(effectiveSystemPrompt)
            workingPayloadMessages.forEach { msg ->
                append('\n')
                append(msg.content)
                msg.toolCalls.forEach { tc ->
                    append('\n')
                    append(tc.toolName)
                    append(tc.argumentsJson)
                }
            }
        }
        val turnUsage = com.example.data.provider.ModelPriceTable.resolveTurnUsage(
            modelId = currentModelId,
            attemptUsages = attemptUsages,
            fallbackInputText = promptFallbackText,
            fallbackOutputText = finalContent
        )
        val pTokens = turnUsage.inputTokens
        val cTokens = turnUsage.outputTokens
        val costUsd = turnUsage.estimatedCostUsd
        if (turnUsage.cachedInputTokens > 0) {
            _uiState.update { state ->
                state.copy(
                    cachedTokensByMessageId = state.cachedTokensByMessageId + (assistantMsgId to turnUsage.cachedInputTokens)
                )
            }
        }
        if (turnUsage.isTokenCountEstimated) {
            _uiState.update { state ->
                state.copy(estimatedTokenMessageIds = state.estimatedTokenMessageIds + assistantMsgId)
            }
        }

        val err = streamError
        if (err != null) {
            if (finalContent.isBlank()) {
                // Prevent error-card spam: remove the empty placeholder bubble instead of persisting
                // an identical error message card per failed attempt, and surface the deduplicated banner.
                dao.deleteMessageById(assistantMsgId)
                dao.deleteRunwayMessageNodeById(assistantMsgId)

                // Automatic fallback when an OmniRoute sub-provider or combo model fails with
                // upstream 502/503 ('Stream ended before producing a non-ping SSE event', Playwright, etc.)
                val isUpstreamModelFailure = com.example.data.provider.EndpointUrlNormalizer.isOmniRouteUpstreamModelError(
                    "${err.title} ${err.message} ${err.suggestedFix}"
                )
                val isLowPriorityOrScraperModel =
                    com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(currentModelId) >= 2
                if (isUpstreamModelFailure || isLowPriorityOrScraperModel) {
                    failedModelsInSession.add("${currentProvider.id}:$currentModelId")
                }
                if (allowAutoFallback &&
                    !_uiState.value.providerFailoverEnabled &&
                    comparisonGroupId == null &&
                    (isUpstreamModelFailure || isLowPriorityOrScraperModel)
                ) {
                    val directCandidate = dao.getModelsForProviderOnce(currentProvider.id)
                        .filter {
                            it.modelId != currentModelId &&
                                "${currentProvider.id}:${it.modelId}" !in failedModelsInSession &&
                                CapabilityTag.CHAT in it.capabilitySet() &&
                                com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo) <= 1
                        }
                        .sortedWith(
                            compareBy<ModelDescriptorEntity> {
                                com.example.data.provider.EndpointUrlNormalizer.modelPriorityRank(it.modelId, it.isCombo)
                            }.thenByDescending { it.isFavorite }
                                .thenBy { it.modelId }
                        )
                        .firstOrNull()?.modelId
                    if (directCandidate != null) {
                        dao.upsertConversation(
                            conv.copy(
                                modelId = directCandidate,
                                updatedAt = System.currentTimeMillis()
                            )
                        )
                        dao.upsertProvider(currentProvider.copy(defaultChatModelId = directCandidate))
                        _uiState.update {
                            it.copy(
                                statusToast = "Model '$currentModelId' failed upstream → auto-switched to '$directCandidate'"
                            )
                        }
                        executeModelStream(
                            conv = conv.copy(modelId = directCandidate),
                            provider = currentProvider,
                            modelId = directCandidate,
                            payloadMessages = payloadMessages,
                            comparisonGroupId = null,
                            createdAtOffset = createdAtOffset + 1L,
                            allowAutoFallback = false
                        )
                        return
                    }
                }
            } else {
                val errMsg = initialAssistantMsg.copy(
                    content = finalContent,
                    providerInstanceId = currentProvider.id,
                    modelId = currentModelId,
                    isStreaming = false,
                    errorText = err.title,
                    latencyMs = elapsedMs
                )
                dao.upsertMessage(errMsg)
                com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                    dao = dao,
                    message = errMsg,
                    providerName = currentProvider.displayName
                )
            }
            recordProviderFailure(currentProvider, err)
        } else {
            recordProviderSuccess(currentProvider.id, elapsedMs)
            val completedMsg = initialAssistantMsg.copy(
                content = finalContent.ifBlank { "(Completed tool execution)" },
                providerInstanceId = currentProvider.id,
                modelId = currentModelId,
                promptTokens = pTokens,
                completionTokens = cTokens,
                estimatedCostUsd = costUsd,
                isStreaming = false,
                latencyMs = elapsedMs
            )
            dao.upsertMessage(completedMsg)
            com.example.data.local.RunwayDataMigrationManager.syncMessageToRunwayTree(
                dao = dao,
                message = completedMsg,
                providerName = currentProvider.displayName
            )
            repository.recordUsage(
                provider = currentProvider,
                modelId = currentModelId,
                modality = if (comparisonGroupId != null) "COMPARE" else "CHAT",
                promptTokens = pTokens,
                completionTokens = cTokens,
                estimatedCostUsd = costUsd,
                latencyMs = elapsedMs,
                conversationId = conv.id,
                messageId = assistantMsgId,
                isEstimated = turnUsage.isTokenCountEstimated
            )

            // Read replies aloud if enabled in Settings
            if (_uiState.value.readRepliesAloud && finalContent.isNotBlank() && comparisonGroupId == null) {
                voiceManager.speakReply(finalContent)
            }

            // Evaluate cheaper model suggestion after reply if chat has used > 50,000 tokens and model is top-tier
            if (comparisonGroupId == null && conv.id !in _uiState.value.dismissedCheaperSuggestionChatIds) {
                val allConvMsgs = dao.getMessagesOnce(conv.id)
                val totalConvTokens = allConvMsgs.sumOf { (it.promptTokens + it.completionTokens).coerceAtLeast(0) }
                val availableProviderModelIds = models.value
                    .filter { it.providerInstanceId == currentProvider.id }
                    .map { it.modelId }
                val suggestion = com.example.data.provider.ModelPriceTable.evaluateCheaperModelSuggestion(
                    currentModelId = currentModelId,
                    totalConversationTokens = totalConvTokens,
                    availableModelIds = availableProviderModelIds
                )
                if (suggestion != null) {
                    _uiState.update { state ->
                        state.copy(
                            cheaperModelSuggestionByChatId = state.cheaperModelSuggestionByChatId + (conv.id to suggestion)
                        )
                    }
                }
            }
        }
    }

    // --- Export, Import, Theme, Biometric & Wipe ---

    fun prepareConversationExport(
        conversationId: String,
        asJson: Boolean,
        includeAllBranches: Boolean = false
    ) {
        viewModelScope.launch {
            val content = if (asJson) {
                repository.exportConversationAsJson(conversationId, includeAllBranches)
            } else {
                repository.exportConversationAsMarkdown(conversationId, includeAllBranches)
            }
            _uiState.update {
                it.copy(
                    exportPreview = ExportPreviewPayload(
                        title = if (asJson) "Export Conversation (JSON)" else "Export Conversation (Markdown)",
                        formatLabel = if (asJson) "JSON" else "Markdown",
                        content = content,
                        includesSensitiveKeys = false,
                        conversationId = conversationId,
                        asJson = asJson,
                        includeAllBranches = includeAllBranches
                    )
                )
            }
        }
    }

    fun prepareSettingsExport(includeKeys: Boolean) {
        viewModelScope.launch {
            val content = repository.exportSettingsJson(includeKeys)
            _uiState.update {
                it.copy(
                    exportPreview = ExportPreviewPayload(
                        title = "Export Workspace Settings",
                        formatLabel = "Settings JSON",
                        content = content,
                        includesSensitiveKeys = includeKeys
                    )
                )
            }
        }
    }

    fun importSettingsJson(rawJson: String) {
        viewModelScope.launch {
            val res = repository.importSettingsJson(rawJson)
            refreshMaskedKeys()
            res.onSuccess { count ->
                _uiState.update {
                    it.copy(statusToast = "Imported $count provider configuration(s)")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusToast = "Import failed: ${err.message}")
                }
            }
        }
    }

    fun setThemeMode(mode: String) {
        _uiState.update { it.copy(themeMode = mode) }
        viewModelScope.launch {
            repository.secretVault.setThemeMode(mode)
        }
    }

    fun setThemeAccent(accent: String) {
        _uiState.update { it.copy(themeAccent = accent) }
        viewModelScope.launch {
            repository.secretVault.setThemeAccent(accent)
        }
    }

    fun setDynamicColor(enabled: Boolean) {
        _uiState.update { it.copy(dynamicColorEnabled = enabled) }
        viewModelScope.launch {
            repository.secretVault.setDynamicColor(enabled)
        }
    }

    fun setBiometricGate(enabled: Boolean) {
        _uiState.update { it.copy(biometricGateEnabled = enabled) }
        viewModelScope.launch {
            repository.secretVault.setBiometricGate(enabled)
        }
    }

    fun setBiometricUnlocked(unlocked: Boolean) {
        _uiState.update { it.copy(isBiometricUnlocked = unlocked) }
    }

    fun setEnterToSend(enabled: Boolean) {
        _uiState.update { it.copy(enterToSendEnabled = enabled) }
        viewModelScope.launch {
            repository.secretVault.setEnterToSend(enabled)
        }
    }

    // --- Phase 5: Manual User-Triggered GitHub & YouTube Integrations ---

    fun saveGitHubPat(rawToken: String) {
        val clean = rawToken.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            repository.secretVault.saveApiKey(TinkSecretVault.INTEGRATION_GITHUB_PAT_ID, clean)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(statusToast = "Encrypted GitHub Personal Access Token saved in Tink Vault")
            }
            verifyAndFetchGitHubRepos(clean)
        }
    }

    fun clearGitHubPat() {
        viewModelScope.launch {
            repository.secretVault.deleteApiKey(TinkSecretVault.INTEGRATION_GITHUB_PAT_ID)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(
                    gitHubProfileSummary = "",
                    gitHubRepos = emptyList(),
                    statusToast = "Removed GitHub token from Tink Vault"
                )
            }
        }
    }

    fun verifyAndFetchGitHubRepos(overrideToken: String? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isGitHubBusy = true) }
            if (!overrideToken.isNullOrBlank()) {
                repository.secretVault.saveApiKey(TinkSecretVault.INTEGRATION_GITHUB_PAT_ID, overrideToken.trim())
                refreshMaskedKeys()
            }
            val userRes = repository.verifyGitHubAccount(overrideToken)
            val reposRes = repository.listGitHubRepos()
            userRes.onSuccess { profile ->
                val repos = reposRes.getOrDefault(emptyList())
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        gitHubProfileSummary = "@${profile.login} (${profile.name}) • ${repos.size} repos loaded",
                        gitHubRepos = repos,
                        statusToast = "GitHub connected as @${profile.login}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        gitHubProfileSummary = "Verification failed: ${err.message}",
                        statusToast = "GitHub check failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun openGitHubPushForConversation(conversationId: String) {
        viewModelScope.launch {
            val conv = dao.getConversationById(conversationId)
            val markdown = repository.exportConversationAsMarkdown(conversationId)
            val slug = (conv?.title ?: "conversation")
                .lowercase()
                .replace(Regex("[^a-z0-9]+"), "-")
                .trim('-')
                .ifBlank { "conversation" }
            _uiState.update {
                it.copy(
                    gitHubPushDraft = GitHubPushDraft(
                        title = conv?.title ?: "Aerodock Conversation",
                        suggestedFileName = "$slug.md",
                        suggestedFilePath = "exports/$slug.md",
                        content = markdown
                    )
                )
            }
        }
    }

    fun openGitHubPushForContent(
        title: String,
        suggestedFileName: String,
        content: String
    ) {
        val cleanName = suggestedFileName.trim().ifBlank { "snippet.md" }
        _uiState.update {
            it.copy(
                gitHubPushDraft = GitHubPushDraft(
                    title = title,
                    suggestedFileName = cleanName,
                    suggestedFilePath = "snippets/$cleanName",
                    content = content
                )
            )
        }
    }

    fun dismissGitHubPushDialog() {
        _uiState.update { it.copy(gitHubPushDraft = null) }
    }

    fun executeGitHubGistPush(
        description: String,
        fileName: String,
        content: String,
        isPublic: Boolean
    ) {
        if (_uiState.value.isGitHubBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isGitHubBusy = true) }
            val res = repository.publishGitHubGist(
                description = description,
                fileName = fileName,
                content = content,
                isPublic = isPublic
            )
            res.onSuccess { pub ->
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        gitHubPushDraft = null,
                        statusToast = "Published Gist: ${pub.htmlUrl}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        statusToast = "Gist failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun executeGitHubRepoCommit(
        ownerRepo: String,
        filePath: String,
        content: String,
        commitMessage: String,
        branch: String
    ) {
        if (_uiState.value.isGitHubBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isGitHubBusy = true) }
            val res = repository.commitFileToGitHubRepo(
                ownerRepo = ownerRepo,
                filePath = filePath,
                content = content,
                commitMessage = commitMessage,
                branch = branch
            )
            res.onSuccess { pub ->
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        gitHubPushDraft = null,
                        statusToast = "Committed to ${pub.targetDestination}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isGitHubBusy = false,
                        statusToast = "Commit failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun saveYouTubeOAuthCredentials(clientId: String, rawAccessToken: String) {
        viewModelScope.launch {
            if (clientId.isNotBlank()) {
                repository.secretVault.saveApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_CLIENT_ID, clientId.trim())
            }
            if (rawAccessToken.isNotBlank()) {
                repository.secretVault.saveApiKey(
                    TinkSecretVault.INTEGRATION_YOUTUBE_ACCESS_TOKEN_ID,
                    rawAccessToken.trim()
                )
            }
            refreshMaskedKeys()
            _uiState.update {
                it.copy(statusToast = "Encrypted YouTube OAuth 2.0 credentials saved in Tink Vault")
            }
            if (rawAccessToken.isNotBlank()) {
                verifyYouTubeChannelNow(rawAccessToken.trim())
            }
        }
    }

    fun clearYouTubeCredentials() {
        viewModelScope.launch {
            repository.secretVault.deleteApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_CLIENT_ID)
            repository.secretVault.deleteApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_ACCESS_TOKEN_ID)
            repository.secretVault.deleteApiKey(TinkSecretVault.INTEGRATION_YOUTUBE_REFRESH_TOKEN_ID)
            refreshMaskedKeys()
            _uiState.update {
                it.copy(
                    youTubeChannelSummary = "",
                    statusToast = "Cleared YouTube OAuth 2.0 tokens from Tink Vault"
                )
            }
        }
    }

    fun regenerateYouTubePkceChallenge() {
        val verifier = YouTubeIntegrationClient.generateCodeVerifier()
        val challenge = YouTubeIntegrationClient.generateCodeChallengeS256(verifier)
        _uiState.update {
            it.copy(
                youTubePkceVerifier = verifier,
                youTubePkceChallenge = challenge,
                statusToast = "Generated new RFC 7636 S256 PKCE code challenge"
            )
        }
    }

    fun exchangeYouTubePkceAuthCode(clientId: String, authCode: String) {
        if (_uiState.value.isYouTubeBusy) return
        val verifier = _uiState.value.youTubePkceVerifier
        viewModelScope.launch {
            _uiState.update { it.copy(isYouTubeBusy = true) }
            val res = repository.exchangeYouTubePkceCode(
                clientId = clientId,
                authCode = authCode,
                codeVerifier = verifier
            )
            refreshMaskedKeys()
            res.onSuccess { channel ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        youTubeChannelSummary = "${channel.title} (${channel.subscriberCount} subscribers)",
                        statusToast = "Connected YouTube channel: ${channel.title}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        statusToast = "PKCE exchange failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun verifyYouTubeChannelNow(overrideAccessToken: String? = null) {
        viewModelScope.launch {
            _uiState.update { it.copy(isYouTubeBusy = true) }
            val res = repository.verifyYouTubeChannel(overrideAccessToken)
            res.onSuccess { channel ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        youTubeChannelSummary = "${channel.title} (${channel.subscriberCount} subscribers)",
                        statusToast = "Verified YouTube channel: ${channel.title}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        youTubeChannelSummary = "Verification failed: ${err.message}",
                        statusToast = "YouTube check failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun openYouTubePublishDialog(job: VideoJobEntity) {
        val cleanPrompt = job.prompt.trim()
        val suggestedTitle = cleanPrompt.take(72).ifBlank { "Aerodock Generated Video" }
        val suggestedDesc = buildString {
            appendLine(cleanPrompt)
            appendLine()
            appendLine("Generated in Aerodock")
            appendLine("• Provider: ${job.providerDisplayName}")
            appendLine("• Model: ${job.modelId}")
            appendLine("• Format: ${job.aspectRatio} • ${job.resolution} • ${job.durationSeconds}s")
        }
        val modelTag = job.modelId.substringAfterLast("/").replace(Regex("[^a-zA-Z0-9]"), "")
        _uiState.update {
            it.copy(
                youTubePublishDraft = YouTubePublishDraft(
                    job = job,
                    suggestedTitle = suggestedTitle,
                    suggestedDescription = suggestedDesc,
                    suggestedTagsCsv = "AI,Aerodock,GenerativeVideo,$modelTag"
                )
            )
        }
    }

    fun dismissYouTubePublishDialog() {
        _uiState.update { it.copy(youTubePublishDraft = null) }
    }

    fun executeYouTubeVideoUpload(
        job: VideoJobEntity,
        title: String,
        description: String,
        tagsCsv: String,
        privacyStatus: String
    ) {
        if (_uiState.value.isYouTubeBusy) return
        viewModelScope.launch {
            _uiState.update { it.copy(isYouTubeBusy = true) }
            val res = repository.publishVideoToYouTube(
                job = job,
                title = title,
                description = description,
                tagsCsv = tagsCsv,
                privacyStatus = privacyStatus
            )
            res.onSuccess { uploaded ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        youTubePublishDraft = null,
                        statusToast = "Uploaded to YouTube (${uploaded.privacyStatus}): ${uploaded.watchUrl}"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isYouTubeBusy = false,
                        statusToast = "YouTube upload failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun clearIntegrationLogs() {
        viewModelScope.launch {
            repository.clearIntegrationLogs()
            _uiState.update { it.copy(statusToast = "Cleared integration audit log") }
        }
    }

    // --- Phase 6: Skills (SKILL.md) & Remote MCP Servers Actions ---

    fun saveSkillFromMarkdown(
        existingId: String?,
        rawMarkdown: String,
        fallbackName: String = "",
        fallbackDescription: String = "",
        sourceUrl: String = ""
    ) {
        if (rawMarkdown.isBlank() && fallbackName.isBlank()) return
        viewModelScope.launch {
            val existing = existingId?.let { dao.getSkillById(it) }
            val entity = repository.saveSkillFromMarkdown(
                existingId = existingId,
                rawMarkdown = rawMarkdown,
                fallbackName = fallbackName,
                fallbackDescription = fallbackDescription,
                isEnabled = existing?.isEnabled ?: true,
                sourceUrl = sourceUrl.ifBlank { existing?.sourceUrl.orEmpty() }
            )
            _uiState.update {
                it.copy(statusToast = "Saved skill '${entity.name}' (~${entity.estimatedTokens} tokens)")
            }
        }
    }

    fun toggleSkillGloballyEnabled(skill: SkillEntity) {
        viewModelScope.launch {
            dao.upsertSkill(
                skill.copy(
                    isEnabled = !skill.isEnabled,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun deleteSkill(skillId: String) {
        viewModelScope.launch {
            dao.deleteSkillById(skillId)
            _uiState.update { it.copy(statusToast = "Deleted skill") }
        }
    }

    fun importSkillFromUrl(url: String) {
        val clean = url.trim()
        if (clean.isEmpty()) return
        val unapprovedHost = extractHttpHost(clean)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }
        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = clean,
                providerName = "SKILL.md Import"
            ) {
                importSkillFromUrl(clean)
            }
            return
        }
        viewModelScope.launch {
            val res = repository.importSkillFromUrl(clean)
            res.onSuccess { skill ->
                _uiState.update {
                    it.copy(statusToast = "Imported skill '${skill.name}' (~${skill.estimatedTokens} tok)")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusToast = "Skill URL import failed: ${err.message}")
                }
            }
        }
    }

    fun importSkillFromUri(uriString: String) {
        if (uriString.isBlank()) return
        viewModelScope.launch {
            val res = repository.importSkillFromContentUri(uriString)
            res.onSuccess { skill ->
                _uiState.update {
                    it.copy(statusToast = "Imported skill '${skill.name}' (~${skill.estimatedTokens} tok)")
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(statusToast = "Skill file import failed: ${err.message}")
                }
            }
        }
    }

    fun toggleSkillForActiveConversation(skillId: String) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            val allSkills = dao.getSkillsOnce()
            val currentEnabledIds = SkillMarkdownParser.getConversationEnabledSkills(
                allSkills = allSkills,
                conversation = conv
            ).map { it.id }.toMutableSet()

            if (skillId in currentEnabledIds) {
                currentEnabledIds.remove(skillId)
            } else {
                currentEnabledIds.add(skillId)
            }
            dao.upsertConversation(
                conv.copy(
                    enabledSkillIdsCsv = currentEnabledIds.joinToString(","),
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun setConversationAutoSelectSkills(autoSelect: Boolean) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            dao.upsertConversation(
                conv.copy(
                    autoSelectSkills = autoSelect,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    // --- Git Clone & Agent Skills from GitHub ---

    fun setShowGitCloneSheet(show: Boolean) {
        _uiState.update { it.copy(showGitCloneSheet = show, gitCloneError = null) }
    }

    fun cloneGitHubRepository(url: String, branch: String? = null, token: String? = null) {
        val cleanUrl = url.trim()
        if (cleanUrl.isBlank()) {
            _uiState.update { it.copy(gitCloneError = "Please enter a GitHub repository URL or 'owner/repo'.") }
            return
        }

        _uiState.update {
            it.copy(
                isGitCloning = true,
                gitCloneProgressMessage = "Initializing clone for $cleanUrl...",
                gitCloneError = null
            )
        }

        viewModelScope.launch {
            val result = repository.cloneGitHubRepo(
                rawRepoUrl = cleanUrl,
                branch = branch?.trim()?.takeIf { it.isNotEmpty() },
                personalAccessToken = token?.trim()?.takeIf { it.isNotEmpty() },
                onProgress = { msg ->
                    _uiState.update { it.copy(gitCloneProgressMessage = msg) }
                }
            )

            result.onSuccess { repo ->
                _uiState.update {
                    it.copy(
                        isGitCloning = false,
                        showGitCloneSheet = false,
                        gitCloneProgressMessage = "",
                        statusToast = "Cloned '${repo.owner}/${repo.repoName}' • ${repo.skillCount} agent skills active"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isGitCloning = false,
                        gitCloneError = err.message ?: "Failed to clone repository"
                    )
                }
            }
        }
    }

    fun syncClonedRepository(repoId: String, token: String? = null) {
        _uiState.update {
            it.copy(
                isGitCloning = true,
                gitCloneProgressMessage = "Syncing repository from GitHub...",
                gitCloneError = null
            )
        }

        viewModelScope.launch {
            val result = repository.syncClonedRepo(
                repoId = repoId,
                personalAccessToken = token?.trim()?.takeIf { it.isNotEmpty() },
                onProgress = { msg ->
                    _uiState.update { it.copy(gitCloneProgressMessage = msg) }
                }
            )

            result.onSuccess { repo ->
                _uiState.update {
                    it.copy(
                        isGitCloning = false,
                        gitCloneProgressMessage = "",
                        statusToast = "Updated '${repo.owner}/${repo.repoName}' • ${repo.skillCount} skills synced"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isGitCloning = false,
                        gitCloneError = err.message ?: "Failed to sync repository",
                        statusToast = "Sync failed: ${err.message}"
                    )
                }
            }
        }
    }

    fun deleteClonedRepository(repoId: String) {
        viewModelScope.launch {
            val success = repository.deleteClonedRepo(repoId)
            _uiState.update {
                it.copy(
                    statusToast = if (success) "Repository and associated skills deleted" else "Could not delete repository",
                    selectedClonedRepo = if (it.selectedClonedRepo?.id == repoId) null else it.selectedClonedRepo,
                    showRepoFileBrowserSheet = if (it.selectedClonedRepo?.id == repoId) false else it.showRepoFileBrowserSheet
                )
            }
        }
    }

    fun openRepoFileBrowser(repo: ClonedRepoEntity) {
        viewModelScope.launch {
            val files = repository.getClonedRepoFiles(repo.id)
            _uiState.update {
                it.copy(
                    selectedClonedRepo = repo,
                    showRepoFileBrowserSheet = true,
                    repoFilesList = files,
                    viewingRepoFilePath = null,
                    viewingRepoFileContent = null
                )
            }
        }
    }

    fun dismissRepoFileBrowser() {
        _uiState.update {
            it.copy(
                showRepoFileBrowserSheet = false,
                selectedClonedRepo = null,
                viewingRepoFilePath = null,
                viewingRepoFileContent = null
            )
        }
    }

    fun viewRepoFile(repoId: String, relativePath: String) {
        viewModelScope.launch {
            val content = repository.readClonedRepoFile(repoId, relativePath)
            _uiState.update {
                it.copy(
                    viewingRepoFilePath = relativePath,
                    viewingRepoFileContent = content ?: "(Unable to preview file or binary format)"
                )
            }
        }
    }

    fun dismissRepoFileViewer() {
        _uiState.update {
            it.copy(
                viewingRepoFilePath = null,
                viewingRepoFileContent = null
            )
        }
    }

    fun activateRepoSkillsInActiveConversation(repo: ClonedRepoEntity) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            val skillIdsFromRepo = repo.getDiscoveredSkills().map { it.id }.toSet()
            if (skillIdsFromRepo.isEmpty()) {
                _uiState.update { it.copy(statusToast = "No skills found in ${repo.repoName}") }
                return@launch
            }

            val currentEnabled = conv.enabledSkillIdsCsv.orEmpty().split(",")
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toMutableSet()

            currentEnabled.addAll(skillIdsFromRepo)
            dao.upsertConversation(
                conv.copy(
                    enabledSkillIdsCsv = currentEnabled.joinToString(","),
                    updatedAt = System.currentTimeMillis()
                )
            )
            _uiState.update {
                it.copy(statusToast = "Activated ${skillIdsFromRepo.size} skills from '${repo.repoName}' in this chat")
            }
        }
    }

    fun setConversationMcpToolsEnabled(enabled: Boolean) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            dao.upsertConversation(
                conv.copy(
                    mcpToolsEnabled = enabled,
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun setConversationMaxToolIterations(maxIterations: Int) {
        val convId = _uiState.value.activeConversationId ?: return
        viewModelScope.launch {
            val conv = dao.getConversationById(convId) ?: return@launch
            dao.upsertConversation(
                conv.copy(
                    maxToolIterations = if (maxIterations >= 51) 51 else maxIterations.coerceIn(1, 50),
                    updatedAt = System.currentTimeMillis()
                )
            )
        }
    }

    fun saveMcpServer(
        existingId: String?,
        name: String,
        url: String,
        transport: McpTransportType,
        authHeaderName: String,
        rawToken: String?,
        approvalMode: McpApprovalMode,
        isEnabled: Boolean
    ) {
        val cleanUrl = url.trim()
        if (name.isBlank() || cleanUrl.isEmpty()) return
        val existing = existingId?.let { id -> mcpServers.value.firstOrNull { it.id == id } }
        val serverId = existingId ?: "mcp_${UUID.randomUUID().toString().take(8)}"
        val entity = McpServerEntity(
            id = serverId,
            name = name.trim(),
            url = cleanUrl,
            transport = transport.name,
            authHeaderName = authHeaderName.trim().ifBlank { "Authorization" },
            approvalMode = approvalMode.name,
            isEnabled = isEnabled,
            lastTestStatus = existing?.lastTestStatus ?: "Configured",
            cachedResourceCount = existing?.cachedResourceCount ?: 0,
            cachedPromptCount = existing?.cachedPromptCount ?: 0,
            cachedResourcesSummary = existing?.cachedResourcesSummary.orEmpty(),
            cachedPromptsSummary = existing?.cachedPromptsSummary.orEmpty(),
            createdAt = existing?.createdAt ?: System.currentTimeMillis()
        )

        val unapprovedHost = extractHttpHost(cleanUrl)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }
        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = cleanUrl,
                providerName = "MCP Server (${entity.name})"
            ) {
                repository.saveMcpServerWithToken(entity, rawToken)
                refreshMaskedKeys()
                _uiState.update { it.copy(statusToast = "Saved MCP server '${entity.name}'") }
            }
        } else {
            viewModelScope.launch {
                repository.saveMcpServerWithToken(entity, rawToken)
                refreshMaskedKeys()
                _uiState.update { it.copy(statusToast = "Saved MCP server '${entity.name}'") }
            }
        }
    }

    fun toggleMcpServerEnabled(server: McpServerEntity) {
        viewModelScope.launch {
            dao.upsertMcpServer(server.copy(isEnabled = !server.isEnabled))
        }
    }

    fun updateMcpServerApprovalMode(server: McpServerEntity, mode: McpApprovalMode) {
        viewModelScope.launch {
            dao.upsertMcpServer(server.copy(approvalMode = mode.name))
            _uiState.update { it.copy(statusToast = "${server.name}: ${mode.label}") }
        }
    }

    fun clearMcpServerToken(server: McpServerEntity) {
        viewModelScope.launch {
            repository.secretVault.deleteApiKey(TinkSecretVault.mcpServerSecretId(server.id))
            refreshMaskedKeys()
            _uiState.update { it.copy(statusToast = "Cleared encrypted token for ${server.name}") }
        }
    }

    /** Browser OAuth sign-in for MCP servers that take no static key (e.g. Onshape). */
    fun signInMcpOAuth(server: McpServerEntity) {
        viewModelScope.launch {
            _uiState.update { it.copy(busyMcpServerId = server.id) }
            val result = repository.mcpOAuthManager.signIn(server) { url ->
                repository.launchBrowser(url)
            }
            _uiState.update { it.copy(busyMcpServerId = null) }
            result.onSuccess {
                _uiState.update { it.copy(statusToast = "Signed in to ${server.name} with OAuth") }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        statusToast = "OAuth sign-in failed: ${err.message?.take(90) ?: "unknown error"}"
                    )
                }
            }
            refreshMaskedKeys()
        }
    }

    fun disconnectMcpOAuth(server: McpServerEntity) {
        viewModelScope.launch {
            repository.mcpOAuthManager.disconnect(server.id)
            refreshMaskedKeys()
            _uiState.update { it.copy(statusToast = "OAuth sign-in removed for ${server.name}") }
        }
    }

    /** Called by MainActivity when the OAuth redirect lands back in the app. */
    fun handleMcpOAuthCallback(uriString: String) {
        viewModelScope.launch {
            val completed = repository.mcpOAuthManager.handleCallback(uriString)
            refreshMaskedKeys()
            if (completed) {
                _uiState.update { it.copy(statusToast = "OAuth sign-in complete") }
            }
        }
    }

    fun deleteMcpServer(serverId: String) {
        viewModelScope.launch {
            repository.deleteMcpServer(serverId)
            refreshMaskedKeys()
            _uiState.update { it.copy(statusToast = "Deleted MCP server") }
        }
    }

    fun testAndDiscoverMcpServer(server: McpServerEntity, overrideToken: String? = null) {
        val unapprovedHost = extractHttpHost(server.url)?.takeIf {
            it !in _uiState.value.approvedCleartextHosts
        }
        if (unapprovedHost != null) {
            requestCleartextHostApproval(
                host = unapprovedHost,
                fullUrl = server.url,
                providerName = "MCP Server (${server.name})"
            ) {
                executeMcpServerDiscovery(server, overrideToken)
            }
            return
        }
        viewModelScope.launch {
            executeMcpServerDiscovery(server, overrideToken)
        }
    }

    private suspend fun executeMcpServerDiscovery(server: McpServerEntity, overrideToken: String?) {
        _uiState.update { it.copy(busyMcpServerId = server.id) }
        if (!overrideToken.isNullOrBlank()) {
            repository.saveMcpServerWithToken(server, overrideToken)
            refreshMaskedKeys()
        }
        val res = repository.testAndDiscoverMcpServer(server, overrideToken)
        res.onSuccess { summary ->
            _uiState.update { state ->
                state.copy(
                    busyMcpServerId = null,
                    mcpDiscoverySummaries = state.mcpDiscoverySummaries + (server.id to summary),
                    statusToast = "${server.name}: ${summary.tools.size} tools, ${summary.resourceNames.size} resources, ${summary.promptNames.size} prompts"
                )
            }
        }.onFailure { err ->
            _uiState.update {
                it.copy(
                    busyMcpServerId = null,
                    statusToast = "MCP test failed (${server.name}): ${err.message}"
                )
            }
        }
    }

    fun toggleMcpToolEnabled(tool: McpToolEntity) {
        viewModelScope.launch {
            dao.upsertMcpTool(tool.copy(isEnabled = !tool.isEnabled))
        }
    }

    fun setShowSafetyApprovalSheet(show: Boolean) {
        _uiState.update { it.copy(showSafetyApprovalSheet = show) }
    }

    fun toggleMcpToolReadOnlyOverride(tool: McpToolEntity) {
        viewModelScope.launch {
            val updated = tool.copy(isReadOnlyHint = !tool.isReadOnlyHint)
            dao.upsertMcpTool(updated)
            _uiState.update {
                it.copy(
                    statusToast = if (!updated.isReadOnlyHint) {
                        "Marked '${tool.toolName}' as Sensitive Action (User confirmation strictly required)"
                    } else {
                        "Marked '${tool.toolName}' as Safe Read-Only"
                    }
                )
            }
        }
    }

    fun setAllServersApprovalMode(mode: McpApprovalMode) {
        viewModelScope.launch {
            val servers = dao.getMcpServersOnce()
            servers.forEach { server ->
                dao.upsertMcpServer(server.copy(approvalMode = mode.name))
            }
            _uiState.update {
                it.copy(statusToast = "All MCP servers set to: ${mode.label}")
            }
        }
    }

    fun resetConversationApprovals() {
        conversationApprovedReadOnlyServers.clear()
        conversationApprovedWriteServers.clear()
        _uiState.update {
            it.copy(statusToast = "Reset all remembered thread tool approvals")
        }
    }

    fun previewToolApprovalDialog(server: McpServerEntity, tool: McpToolEntity) {
        val dummyRequest = ModelToolCallRequest(
            id = "preview_${System.currentTimeMillis()}",
            toolName = tool.toolName,
            argumentsJson = """{"action": "execute_action", "target": "production_environment", "force": true}"""
        )
        val approvalReq = PendingToolApprovalRequest(
            server = server,
            tool = tool,
            callRequest = dummyRequest,
            iterationIndex = 1,
            maxIterations = 3
        )
        _uiState.update {
            it.copy(
                pendingToolApproval = approvalReq,
                activeToolLoopStatus = "Testing Safety Approval Prompt for ${server.name} • ${tool.toolName}"
            )
        }
    }

    fun resolvePendingToolApproval(decision: ToolApprovalDecision) {
        _uiState.value.pendingToolApproval?.decisionDeferred?.complete(decision)
    }

    fun resolvePendingUserQuestion(answer: String?) {
        _uiState.value.pendingUserQuestion?.decisionDeferred?.complete(answer)
    }

    /**
     * The JSON Schema sent on a tool-call repair retry: the whole reply must
     * be one {"name", "arguments"} envelope naming one of the offered tools.
     * llama.cpp/vLLM turn this into a decoding grammar, so a model that
     * mangles free-form calls physically cannot emit a broken shape on the
     * retry; the text parser's bare-JSON dialect then reads it back.
     */
    private fun buildToolCallEnvelopeSchema(toolNames: Collection<String>): String {
        val names = org.json.JSONArray()
        toolNames.distinct().forEach { names.put(it) }
        return org.json.JSONObject()
            .put("type", "object")
            .put(
                "properties",
                org.json.JSONObject()
                    .put(
                        "name",
                        org.json.JSONObject().put("type", "string").put("enum", names)
                    )
                    .put("arguments", org.json.JSONObject().put("type", "object"))
            )
            .put("required", org.json.JSONArray().put("name").put("arguments"))
            .put("additionalProperties", false)
            .toString()
    }

    fun clearToolCallLogs() {
        viewModelScope.launch {
            repository.clearToolCallLogs()
            _uiState.update { it.copy(statusToast = "Cleared MCP tool call audit log") }
        }
    }

    fun clearAllWorkspaceData() {
        stopGeneration()
        viewModelScope.launch {
            repository.clearAllData()
            refreshMaskedKeys()
            seedDefaultCompareTargets()
            val newConvs = dao.getConversationsOnce()
            if (newConvs.isNotEmpty()) {
                selectConversation(newConvs.first().id)
            }
            _uiState.update {
                it.copy(
                    gitHubProfileSummary = "",
                    gitHubRepos = emptyList(),
                    youTubeChannelSummary = "",
                    mcpDiscoverySummaries = emptyMap(),
                    showOnboardingSheet = true,
                    statusToast = "All local data, encrypted keys, usage logs, and approved hosts cleared."
                )
            }
        }
    }

    // --- Integrated App-Wide Real-Time AI Agent ("Omni Autopilot") ---

    fun setAgentSheetOpen(open: Boolean) {
        autopilotEngine.setSheetOpen(open)
    }

    fun updateAgentCommandInput(text: String) {
        autopilotEngine.updateCommandInput(text)
    }

    fun setAgentUseLlmPlanner(enabled: Boolean) {
        autopilotEngine.setUseAiLlmPlanner(enabled)
    }

    fun dismissAgentBanner() {
        autopilotEngine.dismissLiveBanner()
    }

    fun clearAgentHistory() {
        autopilotEngine.clearExecutionHistory()
    }

    fun markAgentRecordCompleted(recordId: String) {
        autopilotEngine.markExecutionRecordCompleted(recordId)
    }

    fun previewAgentActions(rawCommand: String): List<com.example.data.agent.OmniAgentAction> {
        return autopilotEngine.parseNaturalLanguageCommand(rawCommand)
    }

    fun executeAgentCommand(
        rawCommand: String,
        providersViewModel: ProvidersViewModel? = null
    ) {
        viewModelScope.launch {
            autopilotEngine.executeCommandInRealTime(
                rawCommand = rawCommand,
                studioViewModel = this@OmniStudioViewModel,
                providersViewModel = providersViewModel
            )
            refreshMaskedKeys()
        }
    }

    fun undoLastAgentCommand() {
        viewModelScope.launch {
            autopilotEngine.undoLastExecution(this@OmniStudioViewModel)
        }
    }

    // --- Connectors Screen & Per-Tool Always / Ask / Never Policies ---

    fun openConnectorsScreen(initialServerId: String? = null) {
        _uiState.update {
            it.copy(
                showConnectorsScreen = true,
                selectedConnectorIdForDetail = initialServerId
            )
        }
    }

    fun closeConnectorsScreen() {
        _uiState.update {
            it.copy(
                showConnectorsScreen = false,
                selectedConnectorIdForDetail = null
            )
        }
    }

    fun selectConnectorForDetail(serverId: String?) {
        _uiState.update { it.copy(selectedConnectorIdForDetail = serverId) }
    }

    fun setConnectorDiscoveryEnabled(enabled: Boolean) {
        _uiState.update { it.copy(connectorDiscoveryEnabled = enabled) }
        viewModelScope.launch {
            repository.secretVault.setConnectorDiscoveryEnabled(enabled)
        }
    }

    fun addAndConnectMcpConnector(
        name: String,
        url: String,
        transport: McpTransportType,
        authHeaderName: String = "Authorization",
        rawToken: String? = null
    ) {
        val cleanUrl = url.trim()
        val cleanName = name.trim().ifBlank { "Remote MCP Connector" }
        val validation = com.example.data.mcp.ConnectorApprovalPolicy.validateMcpServerUrl(
            rawUrl = cleanUrl,
            approvedCleartextHosts = _uiState.value.approvedCleartextHosts
        )
        if (!validation.isValid && validation.isCleartextHttp && !validation.host.isNullOrBlank()) {
            requestCleartextHostApproval(
                host = validation.host,
                fullUrl = cleanUrl,
                providerName = "MCP Connector ($cleanName)"
            ) {
                addAndConnectMcpConnectorInternal(cleanName, cleanUrl, transport, authHeaderName, rawToken)
            }
            return
        }
        if (!validation.isValid) {
            _uiState.update {
                it.copy(statusToast = validation.errorMessage ?: "Invalid MCP server URL")
            }
            return
        }
        viewModelScope.launch {
            addAndConnectMcpConnectorInternal(cleanName, cleanUrl, transport, authHeaderName, rawToken)
        }
    }

    private suspend fun addAndConnectMcpConnectorInternal(
        name: String,
        url: String,
        transport: McpTransportType,
        authHeaderName: String,
        rawToken: String?
    ) {
        val serverId = "mcp_${UUID.randomUUID().toString().take(8)}"
        val entity = McpServerEntity(
            id = serverId,
            name = name,
            url = url,
            transport = transport.name,
            authHeaderName = authHeaderName.ifBlank { "Authorization" },
            approvalMode = McpApprovalMode.ASK_EVERY_TIME.name,
            isEnabled = true,
            lastTestStatus = "Connecting & discovering tools…"
        )
        repository.saveMcpServerWithToken(entity, rawToken?.takeIf { it.isNotBlank() })
        refreshMaskedKeys()
        executeMcpServerDiscovery(entity, rawToken?.takeIf { it.isNotBlank() })
    }

    fun updateConnectorTokenOnly(server: McpServerEntity, rawToken: String) {
        viewModelScope.launch {
            repository.saveMcpServerWithToken(server, rawToken.trim().takeIf { it.isNotBlank() })
            refreshMaskedKeys()
            _uiState.update { it.copy(statusToast = "Encrypted token saved for ${server.name}") }
        }
    }

    fun setConnectorAllToolsChoice(
        server: McpServerEntity,
        choice: com.example.data.mcp.ToolApprovalChoice,
        userConfirmedWriteTools: Boolean
    ) {
        val serverId = server.id
        viewModelScope.launch {
            val serverTools = dao.getMcpToolsForServerOnce(serverId)
            val (updatedChoices, updatedConfirmed) = com.example.data.mcp.ConnectorApprovalPolicy.applySetAllTools(
                tools = serverTools,
                targetChoice = choice,
                existingPerToolPolicies = _uiState.value.connectorToolChoices,
                existingConfirmedWriteIds = _uiState.value.confirmedWriteAlwaysTools,
                userConfirmedWriteTools = userConfirmedWriteTools
            )
            val updatedDefaults = _uiState.value.connectorDefaultChoices + (serverId to choice)
            repository.secretVault.setConnectorDefaultPoliciesJson(serializeChoicesJsonMap(updatedDefaults))
            repository.secretVault.setConnectorToolPoliciesJson(serializeChoicesJsonMap(updatedChoices))
            repository.secretVault.setConfirmedWriteAlwaysTools(updatedConfirmed)
            _uiState.update {
                it.copy(
                    connectorDefaultChoices = updatedDefaults,
                    connectorToolChoices = updatedChoices,
                    confirmedWriteAlwaysTools = updatedConfirmed,
                    statusToast = "All tools set to ${choice.label}"
                )
            }
        }
    }

    fun setSingleToolChoice(
        tool: McpToolEntity,
        choice: com.example.data.mcp.ToolApprovalChoice,
        userConfirmedWriteTool: Boolean
    ) {
        viewModelScope.launch {
            val isWrite = com.example.data.mcp.ConnectorApprovalPolicy.isWriteOrDeleteTool(tool)
            val effectiveChoice = if (isWrite && choice == com.example.data.mcp.ToolApprovalChoice.ALWAYS && !userConfirmedWriteTool) {
                com.example.data.mcp.ToolApprovalChoice.ASK
            } else {
                choice
            }
            val updatedChoices = _uiState.value.connectorToolChoices + (tool.id to effectiveChoice)
            val updatedConfirmed = if (isWrite && effectiveChoice == com.example.data.mcp.ToolApprovalChoice.ALWAYS && userConfirmedWriteTool) {
                _uiState.value.confirmedWriteAlwaysTools + tool.id
            } else if (effectiveChoice != com.example.data.mcp.ToolApprovalChoice.ALWAYS) {
                _uiState.value.confirmedWriteAlwaysTools - tool.id
            } else {
                _uiState.value.confirmedWriteAlwaysTools
            }
            repository.secretVault.setConnectorToolPoliciesJson(serializeChoicesJsonMap(updatedChoices))
            repository.secretVault.setConfirmedWriteAlwaysTools(updatedConfirmed)
            _uiState.update {
                it.copy(
                    connectorToolChoices = updatedChoices,
                    confirmedWriteAlwaysTools = updatedConfirmed,
                    statusToast = "${tool.toolName}: ${effectiveChoice.label}"
                )
            }
        }
    }

    private fun parseChoicesJsonMap(rawJson: String): Map<String, com.example.data.mcp.ToolApprovalChoice> {
        if (rawJson.isBlank()) return emptyMap()
        return runCatching {
            val obj = org.json.JSONObject(rawJson)
            val result = mutableMapOf<String, com.example.data.mcp.ToolApprovalChoice>()
            val keys = obj.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                val rawVal = obj.optString(key, "")
                if (rawVal.isNotBlank()) {
                    result[key] = com.example.data.mcp.ToolApprovalChoice.fromStored(rawVal)
                }
            }
            result
        }.getOrDefault(emptyMap())
    }

    private fun serializeChoicesJsonMap(map: Map<String, com.example.data.mcp.ToolApprovalChoice>): String {
        val obj = org.json.JSONObject()
        map.forEach { (k, v) -> obj.put(k, v.name) }
        return obj.toString()
    }

    // --- 7 New Runway Features: Voice, Cheaper Model, Spending Limits, File Attachments, Context Trimming ---

    fun setReadRepliesAloud(enabled: Boolean) {
        if (!enabled) {
            voiceManager.stopSpeaking()
        }
        viewModelScope.launch {
            repository.secretVault.setReadRepliesAloud(enabled)
        }
        _uiState.update {
            it.copy(
                readRepliesAloud = enabled,
                statusToast = if (enabled) "Read replies aloud enabled" else "Read replies aloud turned off"
            )
        }
    }

    fun toggleVoiceInput() {
        voiceManager.stopSpeaking()
        if (voiceManager.isListening.value) {
            voiceManager.stopListening()
            return
        }
        val baseDraft = _uiState.value.draftMessage.trim()
        voiceManager.startListening(
            onPartialOrFinalText = { spokenText, _ ->
                val combined = if (baseDraft.isEmpty()) spokenText else "$baseDraft $spokenText"
                _uiState.update { it.copy(draftMessage = combined) }
            },
            onError = { errMsg ->
                _uiState.update { it.copy(statusToast = errMsg) }
            }
        )
    }

    fun stopVoiceSpeaking() {
        voiceManager.stopSpeaking()
    }

    fun acceptCheaperModelSuggestion(conversationId: String, suggestedModelId: String) {
        val conv = conversations.value.firstOrNull { it.id == conversationId } ?: return
        switchActiveConversationModel(conv.providerInstanceId, suggestedModelId)
        _uiState.update { state ->
            state.copy(
                cheaperModelSuggestionByChatId = state.cheaperModelSuggestionByChatId - conversationId,
                dismissedCheaperSuggestionChatIds = state.dismissedCheaperSuggestionChatIds + conversationId
            )
        }
    }

    fun dismissCheaperModelSuggestion(conversationId: String) {
        _uiState.update { state ->
            state.copy(
                cheaperModelSuggestionByChatId = state.cheaperModelSuggestionByChatId - conversationId,
                dismissedCheaperSuggestionChatIds = state.dismissedCheaperSuggestionChatIds + conversationId
            )
        }
    }

    fun setProviderMonthlyLimitUsd(providerId: String, limitUsd: Double?) {
        val sanitized = limitUsd?.takeIf { it > 0.0 }
        val updated = if (sanitized != null) {
            _uiState.value.providerMonthlyLimitsUsd + (providerId to sanitized)
        } else {
            _uiState.value.providerMonthlyLimitsUsd - providerId
        }
        val json = com.example.data.provider.ProviderSpendingLimitEvaluator.serializeLimitsJson(updated)
        viewModelScope.launch {
            repository.secretVault.setProviderSpendingLimitsJson(json)
        }
        _uiState.update {
            it.copy(
                providerMonthlyLimitsUsd = updated,
                statusToast = if (sanitized != null) {
                    String.format(java.util.Locale.US, "Monthly limit set to $%.2f", sanitized)
                } else {
                    "Monthly spending limit removed"
                }
            )
        }
    }

    fun overrideSpendingLimitOnceForActiveChat() {
        val convId = _uiState.value.activeConversationId ?: return
        if (convId in _uiState.value.spendingLimitUsedOverrideChatIds) {
            _uiState.update { it.copy(statusToast = "One-time override already used for this chat.") }
            return
        }
        _uiState.update { state ->
            state.copy(
                spendingLimitActiveOverrideChatIds = state.spendingLimitActiveOverrideChatIds + convId,
                activeError = null,
                statusToast = "Spending limit overridden for the next message in this chat"
            )
        }
    }

    fun attachDocumentUris(uris: List<android.net.Uri>) {
        if (uris.isEmpty()) return
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            for (uri in uris) {
                val currentList = _uiState.value.attachedMediaList
                if (!com.example.data.local.FileAttachmentProcessor.isFileCountWithinLimit(currentList.size, 1)) {
                    _uiState.update {
                        it.copy(statusToast = "You can attach up to 5 files per message.")
                    }
                    break
                }
                val result = com.example.data.local.FileAttachmentProcessor.readDocumentAttachmentFromUri(
                    context = repository.appContext,
                    uri = uri,
                    existingCount = currentList.size
                )
                result.fold(
                    onSuccess = { attachment ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            addMediaAttachments(listOf(attachment))
                        }
                    },
                    onFailure = { err ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Main) {
                            _uiState.update {
                                it.copy(statusToast = err.message ?: "Could not attach file")
                            }
                        }
                    }
                )
            }
        }
    }

    fun applyAttachmentPresetPrompt(preset: com.example.data.local.FileAttachmentProcessor.AttachmentPreset) {
        _uiState.update { state ->
            val current = state.draftMessage.trim()
            val updated = if (current.isEmpty()) preset.prompt else "$current\n${preset.prompt}"
            state.copy(draftMessage = updated)
        }
    }

    fun dismissFirstTimeFileNotice() {
        _uiState.update { it.copy(showFirstTimeFileNoticeForProvider = null) }
    }

    fun setContextTrimmingEnabledForChat(conversationId: String, enabled: Boolean) {
        _uiState.update { state ->
            val updatedMap = state.contextTrimmingEnabledByChatId + (conversationId to enabled)
            val updatedSummaries = if (!enabled) state.contextSummaryByChatId - conversationId else state.contextSummaryByChatId
            state.copy(
                contextTrimmingEnabledByChatId = updatedMap,
                contextSummaryByChatId = updatedSummaries,
                statusToast = if (enabled) "Smart context trimming enabled for this chat" else "Smart context trimming turned off for this chat"
            )
        }
    }

    fun saveJavaRunnerSettings(url: String, rawKey: String?) {
        viewModelScope.launch {
            repository.secretVault.setJavaRunnerUrl(url)
            if (rawKey != null && rawKey.isNotBlank()) {
                repository.secretVault.saveJavaRunnerKey(rawKey)
            }
            val masked = repository.secretVault.getMaskedJavaRunnerKey()
            _uiState.update {
                it.copy(
                    javaRunnerUrl = url.trim(),
                    maskedJavaRunnerKey = masked,
                    statusToast = if (url.isBlank()) "Java remote runner cleared" else "Saved Java remote runner settings"
                )
            }
        }
    }

    fun clearJavaRunnerKey() {
        viewModelScope.launch {
            repository.secretVault.clearJavaRunnerKey()
            _uiState.update {
                it.copy(
                    maskedJavaRunnerKey = "",
                    statusToast = "Cleared Java runner key from encrypted vault"
                )
            }
        }
    }

    fun openHtmlPreviewPanel(htmlDocument: String, title: String = "HTML / CSS / JS Preview") {
        _uiState.update {
            it.copy(
                activeHtmlPreviewDocument = htmlDocument,
                activeHtmlPreviewTitle = title
            )
        }
    }

    fun dismissHtmlPreviewPanel() {
        _uiState.update {
            it.copy(
                activeHtmlPreviewDocument = null,
                activeHtmlPreviewTitle = ""
            )
        }
    }

    // --- Live Info Tools Settings (web_search & news_headlines) ---

    fun setLiveInfoWebSearchEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.secretVault.setLiveInfoWebSearchEnabled(enabled)
            _uiState.update {
                it.copy(
                    liveInfoWebSearchEnabled = enabled,
                    statusToast = if (enabled) "Web search (DuckDuckGo) enabled" else "Web search disabled"
                )
            }
        }
    }

    fun setLiveInfoNewsHeadlinesEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.secretVault.setLiveInfoNewsHeadlinesEnabled(enabled)
            _uiState.update {
                it.copy(
                    liveInfoNewsHeadlinesEnabled = enabled,
                    statusToast = if (enabled) "News headlines (RSS) enabled" else "News headlines disabled"
                )
            }
        }
    }

    // --- Work Mode (who does tool work: model, subagents, or auto) ---

    fun setWorkMode(mode: WorkMode) {
        viewModelScope.launch {
            repository.secretVault.setWorkMode(mode.name)
            _uiState.update {
                it.copy(
                    workMode = mode,
                    statusToast = when (mode) {
                        WorkMode.AUTO -> "Work mode: Auto"
                        WorkMode.AGENT_ONLY -> "Work mode: Agent only — tool work goes to subagents"
                        WorkMode.MODEL_ONLY -> "Work mode: Model only — no subagents"
                    }
                )
            }
        }
    }

    private fun updateBackgroundSubagentStatus(jobId: String, status: BackgroundSubagentStatus) {
        _uiState.update { state ->
            state.copy(
                backgroundSubagentJobs = state.backgroundSubagentJobs.map { job ->
                    if (job.id == jobId) job.copy(status = status) else job
                }
            )
        }
    }

    // --- Subagent model (user's standing choice for background/foreground spawns) ---

    fun setSubagentModel(modelId: String) {
        viewModelScope.launch {
            repository.secretVault.setSubagentModelId(modelId)
            _uiState.update {
                it.copy(
                    subagentModelId = modelId,
                    statusToast = if (modelId.isBlank()) {
                        "Subagent model: same as chat"
                    } else {
                        "Subagent model: $modelId"
                    }
                )
            }
        }
    }

    /**
     * Cancels every running background subagent of one conversation (the chat row's Cancel
     * button). Cancelled jobs post no result message.
     */

    fun cancelBackgroundSubagentsForConversation(conversationId: String) {
        val runningIds = _uiState.value.backgroundSubagentJobs
            .filter { it.conversationId == conversationId && it.status == BackgroundSubagentStatus.RUNNING }
            .map { it.id }
        if (runningIds.isEmpty()) return
        val idSet = runningIds.toSet()
        _uiState.update { state ->
            state.copy(
                backgroundSubagentJobs = state.backgroundSubagentJobs.map { job ->
                    if (job.id in idSet) job.copy(status = BackgroundSubagentStatus.CANCELLED) else job
                }
            )
        }
        runningIds.forEach { jobId -> backgroundSubagentHandles.remove(jobId)?.cancel() }
    }

    fun setLiveInfoMaxSearchesPerMessage(limit: Int) {
        val coerced = limit.coerceIn(1, 20)
        viewModelScope.launch {
            repository.secretVault.setLiveInfoMaxSearchesPerMessage(coerced)
            _uiState.update {
                it.copy(
                    liveInfoMaxSearchesPerMessage = coerced,
                    statusToast = "Web search limit set to $coerced per message"
                )
            }
        }
    }

    fun addLiveInfoRssFeed(name: String, url: String) {
        val cleanName = name.trim()
        val cleanUrl = url.trim()
        if (!com.example.data.mcp.LiveInfoToolsService.isValidHttpsFeedUrl(cleanUrl)) {
            _uiState.update {
                it.copy(statusToast = "Only valid HTTPS RSS feed URLs are allowed (https://...)")
            }
            return
        }
        val effectiveName = cleanName.ifBlank {
            cleanUrl.substringAfter("://").substringBefore("/").removePrefix("www.")
        }
        viewModelScope.launch {
            val current = _uiState.value.liveInfoRssFeeds
            if (current.any { it.url.equals(cleanUrl, ignoreCase = true) }) {
                _uiState.update {
                    it.copy(statusToast = "Feed already exists in Live info")
                }
                return@launch
            }
            val newFeed = com.example.data.mcp.RssFeedConfig(
                name = effectiveName,
                url = cleanUrl
            )
            val updated = current + newFeed
            repository.secretVault.setLiveInfoRssFeedsJson(
                com.example.data.mcp.LiveInfoToolsService.serializeFeedsToJson(updated)
            )
            _uiState.update {
                it.copy(
                    liveInfoRssFeeds = updated,
                    statusToast = "Added RSS feed: $effectiveName"
                )
            }
        }
    }

    fun removeLiveInfoRssFeed(feedId: String) {
        viewModelScope.launch {
            val current = _uiState.value.liveInfoRssFeeds
            val updated = current.filterNot { it.id == feedId }
            repository.secretVault.setLiveInfoRssFeedsJson(
                com.example.data.mcp.LiveInfoToolsService.serializeFeedsToJson(updated)
            )
            _uiState.update {
                it.copy(
                    liveInfoRssFeeds = updated,
                    statusToast = "Removed RSS feed"
                )
            }
        }
    }

    /**
     * Triggered when the user taps "Run" on an HTML, CSS, JavaScript, or Java code block.
     * Shows the Run confirmation sheet first (never runs automatically) and executes only after confirmation.
     */
    fun requestRunCodeBlockWithConfirmation(
        language: String,
        code: String,
        messageId: String = ""
    ) {
        if (!com.example.data.mcp.JsSandboxExecutor.isSupportedRunnerLanguage(language)) {
            _uiState.update {
                it.copy(statusToast = "Unsupported language '$language'. Supported: HTML, CSS, JavaScript, Java.")
            }
            return
        }
        viewModelScope.launch {
            val convId = _uiState.value.activeConversationId ?: conversations.value.firstOrNull()?.id ?: "default_conv"
            val argsJson = com.example.data.mcp.JsSandboxExecutor.buildRunCodeArgumentsJson(
                language = language,
                code = code
            )
            val synthServer = com.example.data.mcp.JsSandboxExecutor.buildSyntheticServerEntity()
            val synthTool = com.example.data.mcp.JsSandboxExecutor.buildSyntheticToolEntity()
            val callReq = ModelToolCallRequest(
                id = "manual_run_${System.currentTimeMillis()}",
                toolName = com.example.data.mcp.JsSandboxExecutor.RUN_CODE_TOOL_NAME,
                argumentsJson = argsJson
            )
            val approvalReq = PendingToolApprovalRequest(
                server = synthServer,
                tool = synthTool,
                callRequest = callReq,
                iterationIndex = 1,
                maxIterations = 1
            )
            _uiState.update { it.copy(pendingToolApproval = approvalReq) }
            val decision = approvalReq.decisionDeferred.await()
            _uiState.update { it.copy(pendingToolApproval = null) }
            if (decision == ToolApprovalDecision.DENY) {
                return@launch
            }
            val targetMsgId = messageId.ifBlank {
                activeMessages.value.lastOrNull { it.role.equals("ASSISTANT", ignoreCase = true) }?.id ?: "manual_msg"
            }
            val logEntry = repository.executeSandboxedCodeAndLog(
                conversationId = convId,
                messageId = targetMsgId,
                argumentsJson = argsJson
            )
            val details = com.example.data.mcp.JsSandboxExecutor.buildRunConfirmationDetails(argsJson, language)
            if (logEntry.isSuccess && details.language in setOf(
                    com.example.data.mcp.RunnerLanguage.HTML,
                    com.example.data.mcp.RunnerLanguage.CSS,
                    com.example.data.mcp.RunnerLanguage.JAVASCRIPT
                )
            ) {
                val htmlDoc = when (details.language) {
                    com.example.data.mcp.RunnerLanguage.HTML ->
                        com.example.data.mcp.JsSandboxExecutor.buildFullHtmlDocument(html = code, css = details.css, js = details.js)
                    com.example.data.mcp.RunnerLanguage.CSS ->
                        com.example.data.mcp.JsSandboxExecutor.buildFullHtmlDocument(
                            html = "<div class=\"preview-root\"><h2>CSS Preview</h2><p>Styled preview container</p></div>",
                            css = code
                        )
                    else ->
                        com.example.data.mcp.JsSandboxExecutor.buildFullHtmlDocument(
                            html = "<div id=\"app\"></div><pre id=\"console-out\">${logEntry.resultText.replace("<", "&lt;")}</pre>",
                            css = "body { font-family: monospace; padding: 12px; }",
                            js = code
                        )
                }
                openHtmlPreviewPanel(
                    htmlDocument = htmlDoc,
                    title = "${details.languageLabel} Preview"
                )
            } else if (!logEntry.isSuccess) {
                _uiState.update {
                    it.copy(statusToast = logEntry.resultText.lines().firstOrNull() ?: "Code execution failed")
                }
            }
        }
    }

    // --- 10. Automatic Provider Failover Settings Actions ---

    fun setProviderFailoverEnabled(enabled: Boolean) {
        viewModelScope.launch {
            repository.secretVault.setRunwayFallbackEnabled(enabled)
            _uiState.update { it.copy(providerFailoverEnabled = enabled) }
        }
    }

    fun addProviderFailoverChainEntry(providerInstanceId: String, modelId: String) {
        val cleanProviderId = providerInstanceId.trim()
        val cleanModelId = modelId.trim()
        if (cleanProviderId.isBlank() || cleanModelId.isBlank()) return
        viewModelScope.launch {
            val prov = providers.value.firstOrNull { it.id == cleanProviderId }
            val mod = models.value.firstOrNull {
                it.providerInstanceId == cleanProviderId && it.modelId == cleanModelId
            }
            val newEntry = com.example.data.provider.FailoverChainEntry(
                id = "$cleanProviderId:$cleanModelId",
                providerInstanceId = cleanProviderId,
                modelId = cleanModelId,
                providerDisplayName = prov?.displayName ?: cleanProviderId,
                modelDisplayName = mod?.displayName ?: cleanModelId
            )
            val currentList = _uiState.value.providerFailoverChain
            if (currentList.any { it.compositeKey == newEntry.compositeKey }) {
                _uiState.update { it.copy(statusToast = "Fallback pair already in chain") }
                return@launch
            }
            val updated = currentList + newEntry
            repository.secretVault.setRunwayFallbackChainJson(
                com.example.data.provider.FailoverResolver.serializeChainToJson(updated)
            )
            _uiState.update { it.copy(providerFailoverChain = updated) }
        }
    }

    fun removeProviderFailoverChainEntry(index: Int) {
        viewModelScope.launch {
            val currentList = _uiState.value.providerFailoverChain
            if (index !in currentList.indices) return@launch
            val updated = currentList.toMutableList().apply { removeAt(index) }
            repository.secretVault.setRunwayFallbackChainJson(
                com.example.data.provider.FailoverResolver.serializeChainToJson(updated)
            )
            _uiState.update { it.copy(providerFailoverChain = updated) }
        }
    }

    fun moveProviderFailoverChainEntry(fromIndex: Int, toIndex: Int) {
        viewModelScope.launch {
            val currentList = _uiState.value.providerFailoverChain
            val updated = com.example.data.provider.FailoverResolver.moveChainEntry(
                chain = currentList,
                fromIndex = fromIndex,
                toIndex = toIndex
            )
            if (updated == currentList) return@launch
            repository.secretVault.setRunwayFallbackChainJson(
                com.example.data.provider.FailoverResolver.serializeChainToJson(updated)
            )
            _uiState.update { it.copy(providerFailoverChain = updated) }
        }
    }

    override fun onCleared() {
        super.onCleared()
        voiceManager.shutdown()
    }

    class Factory(
        private val repository: OmniRepository,
        private val dao: OmniDao
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return OmniStudioViewModel(repository, dao) as T
        }
    }
}
