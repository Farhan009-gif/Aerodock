package com.example.ui.screens

import androidx.compose.animation.AnimatedVisibility
import com.example.data.local.ClonedRepoEntity
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AttachMoney
import androidx.compose.material.icons.filled.Fingerprint
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.local.CapabilityTag
import com.example.data.local.IntegrationAuditLogEntity
import com.example.data.local.McpApprovalMode
import com.example.data.local.McpServerEntity
import com.example.data.local.McpToolEntity
import com.example.data.local.McpTransportType
import com.example.data.local.ModelDescriptorEntity
import com.example.data.local.ProviderInstanceEntity
import com.example.data.local.ProviderPresetType
import com.example.data.local.SkillEntity
import com.example.data.local.ToolCallLogEntity
import com.example.data.provider.RequestDiagnosticEntry
import com.example.ui.components.BadgePill
import com.example.ui.components.IntegrationsSettingsSection
import com.example.ui.components.LucideIcons
import com.example.ui.components.MinimalButton
import com.example.ui.components.MinimalCard
import com.example.ui.components.MinimalSegmentedControl
import com.example.ui.components.MinimalChip
import com.example.ui.components.MinimalSectionHeader
import com.example.ui.components.MinimalStatusDot
import com.example.ui.components.MinimalToggle
import com.example.ui.components.SkillsAndMcpSection
import com.example.ui.theme.CoralError
import com.example.ui.theme.LocalAerodockExtraColors
import com.example.ui.theme.RunwayAccentPalettes

import com.example.ui.viewmodel.OmniUiState

@Composable
fun SettingsWorkspaceScreen(
    uiState: OmniUiState,
    providers: List<ProviderInstanceEntity>,
    models: List<ModelDescriptorEntity>,
    diagnosticEntries: List<RequestDiagnosticEntry> = emptyList(),
    onClearDiagnostics: () -> Unit = {},
    onRunOmniRouteCleanTerminal: (String?) -> Unit = {},
    onSelectDefaultChatModel: (ProviderInstanceEntity, String) -> Unit = { _, _ -> },
    onSaveProvider: (
        existingId: String?,
        preset: ProviderPresetType,
        displayName: String,
        baseUrl: String,
        rawApiKey: String?,
        capabilities: Set<CapabilityTag>,
        isEnabled: Boolean,
        defaultChatModel: String,
        defaultImageModel: String,
        defaultVideoModel: String
    ) -> Unit,
    onDuplicateProvider: (ProviderInstanceEntity) -> Unit,
    onSaveProviderApiKeyOnly: (ProviderInstanceEntity, String) -> Unit,
    onClearProviderApiKey: (ProviderInstanceEntity) -> Unit,
    onUpdateProviderBaseUrl: (ProviderInstanceEntity, String) -> Unit,
    onToggleProviderEnabled: (ProviderInstanceEntity) -> Unit,
    onUpdateProviderCapabilities: (ProviderInstanceEntity, Set<CapabilityTag>) -> Unit,
    onDeleteProvider: (String) -> Unit,
    onSetDefaultForFeature: (providerId: String, capability: CapabilityTag) -> Unit,
    onTestConnectionOnly: (ProviderInstanceEntity, String?, String?) -> Unit,
    onTestAndFetchModels: (ProviderInstanceEntity, String?, String?) -> Unit,
    onAddManualModel: (providerId: String, modelId: String, isCombo: Boolean) -> Unit,
    onToggleFavoriteModel: (ModelDescriptorEntity) -> Unit,
    onApproveCleartextHostManually: (String) -> Unit,
    onRevokeCleartextHost: (String) -> Unit,
    onSetThemeMode: (String) -> Unit,
    onSetThemeAccent: (String) -> Unit = {},
    onSetDynamicColor: (Boolean) -> Unit,
    onSetBiometricGate: (Boolean) -> Unit,
    onSetEnterToSend: (Boolean) -> Unit,
    onSetReadRepliesAloud: (Boolean) -> Unit = {},
    onSetSpendCurrency: (String) -> Unit = {},
    onOpenOnboardingSheet: () -> Unit,
    onExportSettings: (includeKeys: Boolean) -> Unit,
    onImportSettings: (String) -> Unit,
    onClearAllData: () -> Unit,
    onOpenConnectors: () -> Unit = {},
    onSaveJavaRunnerSettings: (url: String, rawKey: String?) -> Unit = { _, _ -> },
    onClearJavaRunnerKey: () -> Unit = {},
    onSetLiveInfoWebSearchEnabled: (Boolean) -> Unit = {},
    onSetLiveInfoNewsHeadlinesEnabled: (Boolean) -> Unit = {},
    onSetLiveInfoMaxSearchesPerMessage: (Int) -> Unit = {},
    onAddLiveInfoRssFeed: (name: String, url: String) -> Unit = { _, _ -> },
    onRemoveLiveInfoRssFeed: (feedId: String) -> Unit = {}
) {
    MinimalSettingsAndThemeScreen(
        uiState = uiState,
        onSetThemeMode = onSetThemeMode,
        onSetThemeAccent = onSetThemeAccent,
        onSetBiometricGate = onSetBiometricGate,
        onSetEnterToSend = onSetEnterToSend,
        onSetReadRepliesAloud = onSetReadRepliesAloud,
        onSetSpendCurrency = onSetSpendCurrency,
        onOpenOnboardingSheet = onOpenOnboardingSheet,
        onExportSettings = onExportSettings,
        onClearAllData = onClearAllData,
        onOpenConnectors = onOpenConnectors,
        onSaveJavaRunnerSettings = onSaveJavaRunnerSettings,
        onClearJavaRunnerKey = onClearJavaRunnerKey,
        onSetLiveInfoWebSearchEnabled = onSetLiveInfoWebSearchEnabled,
        onSetLiveInfoNewsHeadlinesEnabled = onSetLiveInfoNewsHeadlinesEnabled,
        onSetLiveInfoMaxSearchesPerMessage = onSetLiveInfoMaxSearchesPerMessage,
        onAddLiveInfoRssFeed = onAddLiveInfoRssFeed,
        onRemoveLiveInfoRssFeed = onRemoveLiveInfoRssFeed
    )
}

/**
 * Clean, minimal Settings & Theme panel used inside the More tab.
 */
/**
 * The Settings preview accent colours (Step 5): the six picker dots, the
 * summary dot and the preview bubble use these; the theme palettes in
 * Color.kt keep their own values and behaviour.
 */
private fun settingsAccentPreviewColor(paletteId: String): androidx.compose.ui.graphics.Color =
    when (paletteId.uppercase()) {
        "OCEAN" -> androidx.compose.ui.graphics.Color(0xFF8FBFE8)
        "INDIGO" -> androidx.compose.ui.graphics.Color(0xFFA8B0F0)
        "VIOLET" -> androidx.compose.ui.graphics.Color(0xFFC8B4F5)
        "AMBER" -> androidx.compose.ui.graphics.Color(0xFFE8B04A)
        "ROSE" -> androidx.compose.ui.graphics.Color(0xFFF0A0BD)
        else -> androidx.compose.ui.graphics.Color(0xFF8FB08A) // SAGE
    }

@Composable
private fun SettingsToggleRow(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    title: String,
    description: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            modifier = Modifier.weight(1f)
        ) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = MaterialTheme.colorScheme.surfaceVariant,
                modifier = Modifier.size(32.dp)
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        imageVector = icon,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }
            Column {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = description,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        MinimalToggle(
            checked = checked,
            onCheckedChange = onCheckedChange,
            testTag = testTag
        )
    }
}

@Composable
fun MinimalSettingsAndThemeScreen(
    uiState: OmniUiState,
    onSetThemeMode: (String) -> Unit,
    onSetThemeAccent: (String) -> Unit = {},
    onSetBiometricGate: (Boolean) -> Unit,
    onSetEnterToSend: (Boolean) -> Unit,
    onSetReadRepliesAloud: (Boolean) -> Unit = {},
    onSetSpendCurrency: (String) -> Unit,
    onOpenOnboardingSheet: () -> Unit,
    onExportSettings: (includeKeys: Boolean) -> Unit,
    onClearAllData: () -> Unit,
    onOpenConnectors: () -> Unit = {},
    onSaveJavaRunnerSettings: (url: String, rawKey: String?) -> Unit = { _, _ -> },
    onClearJavaRunnerKey: () -> Unit = {},
    onSetLiveInfoWebSearchEnabled: (Boolean) -> Unit = {},
    onSetLiveInfoNewsHeadlinesEnabled: (Boolean) -> Unit = {},
    onSetLiveInfoMaxSearchesPerMessage: (Int) -> Unit = {},
    onAddLiveInfoRssFeed: (name: String, url: String) -> Unit = { _, _ -> },
    onRemoveLiveInfoRssFeed: (feedId: String) -> Unit = {},
    modifier: Modifier = Modifier
) {
    val isLightMode = uiState.themeMode.equals("LIGHT", ignoreCase = true)
    var javaRunnerUrlDraft by rememberSaveable(uiState.javaRunnerUrl) { mutableStateOf(uiState.javaRunnerUrl) }
    var javaRunnerKeyDraft by rememberSaveable { mutableStateOf("") }
    var newFeedNameDraft by rememberSaveable { mutableStateOf("") }
    var newFeedUrlDraft by rememberSaveable { mutableStateOf("") }
    var feedUrlValidationError by rememberSaveable { mutableStateOf<String?>(null) }

    val settingsFocusManager = androidx.compose.ui.platform.LocalFocusManager.current
    val settingsKeyboard = androidx.compose.ui.platform.LocalSoftwareKeyboardController.current

    LazyColumn(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .testTag("minimal_settings_screen"),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Summary card: app name, mode · accent · currency, current accent dot
        item {
            val summaryPalette = RunwayAccentPalettes.firstOrNull {
                it.id.equals(uiState.themeAccent, ignoreCase = true)
            } ?: RunwayAccentPalettes.first()
            val modeLabel = when {
                uiState.themeMode.equals("LIGHT", ignoreCase = true) -> "Light"
                uiState.themeMode.equals("SYSTEM", ignoreCase = true) -> "System"
                else -> "Dark"
            }
            MinimalCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_summary_card")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = "Aerodock",
                            style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "$modeLabel · ${summaryPalette.displayName} · ${uiState.spendCurrency}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = settingsAccentPreviewColor(summaryPalette.id),
                        modifier = Modifier.size(14.dp)
                    ) {}
                }
            }
        }

        // Appearance Card: icon tile header, Mode segmented control, accent picker
        item {
            MinimalCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = if (isLightMode) LucideIcons.Sun else LucideIcons.Moon,
                                    contentDescription = "Appearance",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Text(
                            text = "Appearance",
                            style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }

                    // Mode: Dark / Light / System (the old Light-theme switch is
                    // gone; this segmented control is the one mode control)
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        Text(
                            text = "Mode",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        MinimalSegmentedControl(
                            options = listOf("Dark", "Light", "System"),
                            selectedIndex = when {
                                uiState.themeMode.equals("LIGHT", ignoreCase = true) -> 1
                                uiState.themeMode.equals("SYSTEM", ignoreCase = true) -> 2
                                else -> 0
                            },
                            onSelect = { idx ->
                                onSetThemeMode(listOf("DARK", "LIGHT", "SYSTEM")[idx])
                            },
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("theme_mode_segmented_control")
                        )
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    // Accent picker: six preview-colour dots, the selected one
                    // ringed; the preview bubble names the selection. Selection
                    // still goes through onSetThemeAccent (Light scheme only;
                    // Dark stays the fixed Soft Dark orange scheme).
                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(
                            text = "Accent",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = "Buttons, selections and your chat bubbles follow the accent colour.",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween
                        ) {
                            RunwayAccentPalettes.forEach { palette ->
                                val isSelected = uiState.themeAccent.equals(palette.id, ignoreCase = true)
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp)
                                ) {
                                    Surface(
                                        onClick = { onSetThemeAccent(palette.id) },
                                        shape = CircleShape,
                                        color = settingsAccentPreviewColor(palette.id),
                                        border = if (isSelected) {
                                            BorderStroke(2.dp, MaterialTheme.colorScheme.onSurface)
                                        } else {
                                            BorderStroke(1.dp, MaterialTheme.colorScheme.outline)
                                        },
                                        modifier = Modifier
                                            .size(38.dp)
                                            .testTag("theme_accent_swatch_${palette.id.lowercase()}")
                                    ) {
                                        Box(
                                            contentAlignment = Alignment.Center,
                                            modifier = Modifier.fillMaxSize()
                                        ) {
                                            if (isSelected) {
                                                Icon(
                                                    imageVector = LucideIcons.Check,
                                                    contentDescription = palette.displayName,
                                                    tint = androidx.compose.ui.graphics.Color(0xFF1A1A1A),
                                                    modifier = Modifier.size(16.dp)
                                                )
                                            }
                                        }
                                    }
                                    Text(
                                        text = palette.displayName,
                                        style = MaterialTheme.typography.labelMedium,
                                        fontWeight = if (isSelected) FontWeight.Bold else FontWeight.Normal,
                                        color = if (isSelected) {
                                            MaterialTheme.colorScheme.onSurface
                                        } else {
                                            MaterialTheme.colorScheme.onSurfaceVariant
                                        }
                                    )
                                }
                            }
                        }

                        val selectedPalette = RunwayAccentPalettes.firstOrNull {
                            it.id.equals(uiState.themeAccent, ignoreCase = true)
                        } ?: RunwayAccentPalettes.first()
                        Surface(
                            shape = RoundedCornerShape(22.dp),
                            color = settingsAccentPreviewColor(selectedPalette.id),
                            modifier = Modifier.testTag("theme_accent_preview_bubble")
                        ) {
                            Text(
                                text = "Preview with ${selectedPalette.displayName}",
                                style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                                color = androidx.compose.ui.graphics.Color(0xFF1A1A1A),
                                modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp)
                            )
                        }
                    }
                }
            }
        }

        // Preferences Card: icon tile + bold title + muted description + switch
        item {
            MinimalSectionHeader(title = "Preferences")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    SettingsToggleRow(
                        icon = Icons.Default.Send,
                        title = "Enter to send",
                        description = "Send chat messages with keyboard return key",
                        checked = uiState.enterToSendEnabled,
                        onCheckedChange = onSetEnterToSend,
                        testTag = "enter_to_send_toggle"
                    )

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    SettingsToggleRow(
                        icon = Icons.Default.VolumeUp,
                        title = "Read replies aloud",
                        description = "Speak assistant responses aloud using TextToSpeech",
                        checked = uiState.readRepliesAloud,
                        onCheckedChange = onSetReadRepliesAloud,
                        testTag = "read_replies_aloud_toggle"
                    )

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    SettingsToggleRow(
                        icon = Icons.Default.Fingerprint,
                        title = "Biometric vault lock",
                        description = "Require authentication on launch",
                        checked = uiState.biometricGateEnabled,
                        onCheckedChange = onSetBiometricGate,
                        testTag = "biometric_gate_toggle"
                    )
                }
            }
        }

        // Currency Card: icon tile + USD / INR segmented control
        item {
            MinimalSectionHeader(title = "Currency")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            modifier = Modifier.size(32.dp)
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(
                                    imageVector = Icons.Default.AttachMoney,
                                    contentDescription = "Currency",
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                    modifier = Modifier.size(16.dp)
                                )
                            }
                        }
                        Column {
                            Text(
                                text = "Currency",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Bold),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Display usage cost in USD or INR",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    MinimalSegmentedControl(
                        options = listOf("USD", "INR"),
                        selectedIndex = if (uiState.spendCurrency == "INR") 1 else 0,
                        onSelect = { idx -> onSetSpendCurrency(listOf("USD", "INR")[idx]) },
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("spend_currency_segmented_control")
                    )
                }
            }
        }

        // Connectors Section Card (Reachable from Settings)
        item {
            MinimalSectionHeader(title = "Connectors")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(
                onClick = onOpenConnectors,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_open_connectors_card")
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        modifier = Modifier.weight(1f)
                    ) {
                        Icon(
                            imageVector = LucideIcons.Plug,
                            contentDescription = "Connectors",
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Column {
                            Text(
                                text = "Connectors",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Manage MCP connectors, GitHub preset, and Always / Ask / Never tool rules",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                    Icon(
                        imageVector = LucideIcons.ChevronRight,
                        contentDescription = "Open Connectors",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(18.dp)
                    )
                }
            }
        }

        // Live info Section Card (Settings > Live info: web_search & news_headlines)
        item {
            MinimalSectionHeader(title = "Live info")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_live_info_card")
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    // 1. web_search toggle (off by default)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Web search (web_search)",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "DuckDuckGo search (no key, HTTPS only, 10m cache, 2 KB cap)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        MinimalToggle(
                            checked = uiState.liveInfoWebSearchEnabled,
                            onCheckedChange = onSetLiveInfoWebSearchEnabled,
                            testTag = "live_info_web_search_toggle"
                        )
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    // 2. news_headlines toggle (off by default)
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "News headlines (news_headlines)",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal),
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "Saved HTTPS RSS feeds only (no key, 15m cache, 2 KB cap)",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        MinimalToggle(
                            checked = uiState.liveInfoNewsHeadlinesEnabled,
                            onCheckedChange = onSetLiveInfoNewsHeadlinesEnabled,
                            testTag = "live_info_news_headlines_toggle"
                        )
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    // 4. Saved HTTPS RSS News Feeds list with Add and Remove buttons
                    Text(
                        text = "News RSS feeds (${uiState.liveInfoRssFeeds.size} HTTPS feeds)",
                        style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal),
                        color = MaterialTheme.colorScheme.onSurface
                    )

                    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        uiState.liveInfoRssFeeds.forEach { feed ->
                            Surface(
                                shape = RoundedCornerShape(16.dp),
                                color = MaterialTheme.colorScheme.surfaceVariant,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("live_info_feed_item_${feed.id}")
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(horizontal = 12.dp, vertical = 8.dp),
                                    horizontalArrangement = Arrangement.SpaceBetween,
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Column(modifier = Modifier.weight(1f)) {
                                        Text(
                                            text = feed.name,
                                            style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Bold),
                                            color = MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                        Text(
                                            text = feed.url,
                                            style = MaterialTheme.typography.labelMedium,
                                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    }
                                    Spacer(modifier = Modifier.width(8.dp))
                                    MinimalButton(
                                        text = "Remove",
                                        onClick = { onRemoveLiveInfoRssFeed(feed.id) },
                                        filled = false,
                                        modifier = Modifier.testTag("live_info_remove_feed_${feed.id}")
                                    )
                                }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = newFeedNameDraft,
                        onValueChange = { newFeedNameDraft = it },
                        label = { Text("Feed name") },
                        placeholder = { Text("e.g., Ars Technica") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_info_new_feed_name_input")
                    )

                    OutlinedTextField(
                        value = newFeedUrlDraft,
                        onValueChange = {
                            newFeedUrlDraft = it
                            feedUrlValidationError = null
                        },
                        label = { Text("HTTPS RSS feed URL") },
                        placeholder = { Text("https://example.com/rss.xml") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_info_new_feed_url_input")
                    )

                    if (feedUrlValidationError != null) {
                        Text(
                            text = feedUrlValidationError.orEmpty(),
                            style = MaterialTheme.typography.labelMedium,
                            color = CoralError,
                            modifier = Modifier.testTag("live_info_feed_url_error")
                        )
                    }

                    MinimalButton(
                        text = "Add HTTPS Feed",
                        icon = LucideIcons.Plus,
                        onClick = {
                            settingsFocusManager.clearFocus(force = true)
                            settingsKeyboard?.hide()
                            val trimmedUrl = newFeedUrlDraft.trim()
                            if (!com.example.data.mcp.LiveInfoToolsService.isValidHttpsFeedUrl(trimmedUrl)) {
                                feedUrlValidationError = "Only valid public HTTPS feed URLs (https://...) are allowed."
                            } else {
                                feedUrlValidationError = null
                                onAddLiveInfoRssFeed(newFeedNameDraft.trim(), trimmedUrl)
                                newFeedNameDraft = ""
                                newFeedUrlDraft = ""
                            }
                        },
                        filled = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("live_info_add_feed_button")
                    )
                }
            }
        }

        // Code Runner (Java Remote Runner) Card
        item {
            MinimalSectionHeader(title = "Code Runner (Java Remote Runner)")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("settings_java_runner_card")
            ) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            modifier = Modifier.weight(1f)
                        ) {
                            Icon(
                                imageVector = LucideIcons.Code,
                                contentDescription = "Java Remote Runner",
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(18.dp)
                            )
                            Column {
                                Text(
                                    text = "Remote Java Runner",
                                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Normal),
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = "Java runs on a remote server (5s timeout, 10 KB output cap). HTML, CSS, and JS run locally in a locked-down WebView.",
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        MinimalStatusDot(isConnected = uiState.javaRunnerUrl.isNotBlank())
                    }

                    OutlinedTextField(
                        value = javaRunnerUrlDraft,
                        onValueChange = { javaRunnerUrlDraft = it },
                        label = { Text("Runner URL (https://...)") },
                        placeholder = { Text("https://runner.example.com/execute") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("java_runner_url_input")
                    )

                    OutlinedTextField(
                        value = javaRunnerKeyDraft,
                        onValueChange = { javaRunnerKeyDraft = it },
                        label = {
                            Text(
                                if (uiState.maskedJavaRunnerKey != null) {
                                    "Optional Runner Key (Stored: ${uiState.maskedJavaRunnerKey})"
                                } else {
                                    "Optional Runner Key (Stored in encrypted vault)"
                                }
                            )
                        },
                        placeholder = { Text("Leave blank to keep existing key") },
                        visualTransformation = PasswordVisualTransformation(),
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("java_runner_key_input")
                    )

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MinimalButton(
                            text = "Save Runner",
                            onClick = {
                                settingsFocusManager.clearFocus(force = true)
                                settingsKeyboard?.hide()
                                onSaveJavaRunnerSettings(
                                    javaRunnerUrlDraft,
                                    javaRunnerKeyDraft.takeIf { it.isNotBlank() }
                                )
                                javaRunnerKeyDraft = ""
                            },
                            filled = true,
                            modifier = Modifier
                                .weight(1f)
                                .testTag("save_java_runner_settings_button")
                        )
                        if (uiState.maskedJavaRunnerKey != null) {
                            MinimalButton(
                                text = "Clear Key",
                                onClick = {
                                    settingsFocusManager.clearFocus(force = true)
                                    settingsKeyboard?.hide()
                                    javaRunnerKeyDraft = ""
                                    onClearJavaRunnerKey()
                                },
                                filled = false,
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("clear_java_runner_key_button")
                            )
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    var showSettingsHtmlCodeInputSheet by rememberSaveable { mutableStateOf(false) }
                    if (showSettingsHtmlCodeInputSheet) {
                        com.example.ui.components.HtmlCssJsCodeInputBottomSheet(
                            onDismiss = { showSettingsHtmlCodeInputSheet = false }
                        )
                    }

                    MinimalButton(
                        text = "Open HTML/CSS/JS Code Input & Templates",
                        icon = LucideIcons.Code,
                        onClick = {
                            settingsFocusManager.clearFocus(force = true)
                            settingsKeyboard?.hide()
                            showSettingsHtmlCodeInputSheet = true
                        },
                        filled = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("open_settings_html_code_input_button")
                    )
                }
            }
        }

        // Workspace Actions Card
        item {
            MinimalSectionHeader(title = "Workspace")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val mig = uiState.runwayMigrationStatus
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("runway_migration_status_row"),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Aerodock local storage (v${mig.schemaVersion})",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = "${mig.migratedConversationsCount} chats · ${mig.migratedMessageNodesCount} tree nodes · ${mig.seededPromptsCount} prompts · ${mig.seededPresetsCount} presets",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            MinimalStatusDot(isConnected = mig.isVerified)
                            Text(
                                text = if (mig.isVerified) "Verified" else "Migrating",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }

                    HorizontalDivider(thickness = 1.dp, color = MaterialTheme.colorScheme.outline)

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        MinimalButton(
                            text = "OmniRoute setup",
                            onClick = onOpenOnboardingSheet,
                            filled = false,
                            modifier = Modifier.weight(1f)
                        )
                        MinimalButton(
                            text = "Export config",
                            onClick = { onExportSettings(false) },
                            filled = false,
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }
        }

        // Support Card (round 19): report a bug by email with diagnostics prefilled.
        item {
            MinimalSectionHeader(title = "Support")
            Spacer(modifier = Modifier.height(8.dp))
            MinimalCard(modifier = Modifier.fillMaxWidth()) {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Text(
                        text = "Found something broken? Send a bug report — your app version and device details are filled in for you.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    val context = androidx.compose.ui.platform.LocalContext.current
                    MinimalButton(
                        text = "Report a bug",
                        icon = LucideIcons.MessageSquare,
                        onClick = {
                            val body = buildString {
                                append("What went wrong?\n\n\n")
                                append("What did you expect to happen?\n\n\n")
                                append("Steps to reproduce:\n1. \n2. \n3. \n\n")
                                append("---\n")
                                append("App: Aerodock ${com.example.BuildConfig.VERSION_NAME} (${com.example.BuildConfig.VERSION_CODE})\n")
                                append("Device: ${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL}\n")
                                append("Android: ${android.os.Build.VERSION.RELEASE} (SDK ${android.os.Build.VERSION.SDK_INT})\n")
                            }
                            val intent = android.content.Intent(android.content.Intent.ACTION_SENDTO).apply {
                                data = android.net.Uri.parse("mailto:musarratquadri@gmail.com")
                                putExtra(android.content.Intent.EXTRA_SUBJECT, "Aerodock bug report")
                                putExtra(android.content.Intent.EXTRA_TEXT, body)
                            }
                            runCatching {
                                context.startActivity(
                                    android.content.Intent.createChooser(intent, "Report a bug")
                                )
                            }
                        },
                        filled = false,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("report_bug_button")
                    )
                }
            }
        }

        // Memory: self-contained card for the on-device fact store
        // (list, add, delete, clear) — see MemoryCard.kt and
        // data/memory/AerodockMemory.kt.
        item {
            MemoryCard()
        }

        // Knowledge (local RAG): self-contained card next to Memory —
        // import/pause/inspect/search on-device documents. See
        // KnowledgeCard.kt and data/knowledge/.
        item {
            KnowledgeCard()
        }

        // Kairo access: self-contained card (toggle, relay URL, pairing
        // token) — see KairoAccessCard.kt and data/kairo/.
        item {
            KairoAccessCard()
        }

        // Danger zone: clear-data action at the very bottom, existing
        // confirmation flow unchanged (onClearAllData)
        item {
            Surface(
                onClick = onClearAllData,
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.error),
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = LucideIcons.Trash,
                        contentDescription = null,
                        tint = MaterialTheme.colorScheme.error,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(
                        text = "Clear all data",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                }
            }
        }

    }
}

/**
 * Minimal Connect screen: a clean list of services with a status dot (green or gray)
 * and a Connect or Disconnect button.
 */
@Composable
fun IntegrationsWorkspaceScreen(
    uiState: OmniUiState,
    skills: List<SkillEntity>,
    mcpServers: List<McpServerEntity>,
    mcpTools: List<McpToolEntity>,
    toolCallLogs: List<ToolCallLogEntity>,
    integrationLogs: List<IntegrationAuditLogEntity>,
    onSaveSkillMarkdown: (existingId: String?, rawMarkdown: String, fallbackName: String, fallbackDesc: String, sourceUrl: String) -> Unit,
    onToggleSkillEnabled: (SkillEntity) -> Unit,
    onDeleteSkill: (String) -> Unit,
    onImportSkillFromUrl: (String) -> Unit,
    onImportSkillFromUri: (String) -> Unit,
    onSaveMcpServer: (
        existingId: String?,
        name: String,
        url: String,
        transport: McpTransportType,
        authHeaderName: String,
        rawToken: String?,
        approvalMode: McpApprovalMode,
        isEnabled: Boolean
    ) -> Unit,
    onToggleMcpServerEnabled: (McpServerEntity) -> Unit,
    onUpdateMcpServerApprovalMode: (McpServerEntity, McpApprovalMode) -> Unit,
    onClearMcpServerToken: (McpServerEntity) -> Unit,
    onDeleteMcpServer: (String) -> Unit,
    onTestAndDiscoverMcpServer: (McpServerEntity, String?) -> Unit,
    onToggleMcpToolEnabled: (McpToolEntity) -> Unit,
    onClearToolCallLogs: () -> Unit,
    onSaveGitHubPat: (String) -> Unit,
    onClearGitHubPat: () -> Unit,
    onVerifyGitHub: (String?) -> Unit,
    onOpenQuickGitHubGist: () -> Unit,
    onSaveYouTubeCredentials: (clientId: String, accessToken: String) -> Unit,
    onClearYouTubeCredentials: () -> Unit,
    onRegeneratePkce: () -> Unit,
    onExchangePkceCode: (clientId: String, authCode: String) -> Unit,
    onVerifyYouTubeChannel: (String?) -> Unit,
    onClearIntegrationLogs: () -> Unit,
    onOpenSafetyApprovalSheet: () -> Unit = {},
    onOpenConnectors: () -> Unit = {},
    clonedRepos: List<ClonedRepoEntity> = emptyList(),
    onOpenGitClone: () -> Unit = {},
    onSyncClonedRepo: (String) -> Unit = {},
    onDeleteClonedRepo: (String) -> Unit = {},
    onExploreRepoFiles: (ClonedRepoEntity) -> Unit = {},
    onActivateRepoSkillsInChat: (ClonedRepoEntity) -> Unit = {}
) {
    var showGitHubDialog by rememberSaveable { mutableStateOf(false) }
    var showYouTubeDialog by rememberSaveable { mutableStateOf(false) }
    var showAddMcpDialog by rememberSaveable { mutableStateOf(false) }
    var showMcpStudioSheet by rememberSaveable { mutableStateOf(false) }
    var showAdvancedHub by rememberSaveable { mutableStateOf(false) }

    val isGitHubConnected = !uiState.maskedGitHubPat.isNullOrBlank()
    val isYouTubeConnected = !uiState.maskedYouTubeAccessToken.isNullOrBlank()

    if (showMcpStudioSheet) {
        com.example.ui.components.McpSystemStudioSheet(
            onDismiss = { showMcpStudioSheet = false },
            onPersistServerToWorkspace = { name, url, transport, authHeaderName, rawToken, approvalMode ->
                onSaveMcpServer(
                    null,
                    name,
                    url,
                    transport,
                    authHeaderName,
                    rawToken,
                    approvalMode,
                    true
                )
            }
        )
    }

    if (showGitHubDialog) {
        var patInput by rememberSaveable { mutableStateOf("") }
        var clearDialogIme by remember { mutableStateOf<(() -> Unit)?>(null) }
        AlertDialog(
            onDismissRequest = {
                clearDialogIme?.invoke()
                showGitHubDialog = false
            },
            title = { Text("Connect GitHub", style = MaterialTheme.typography.titleLarge) },
            text = {
                com.example.ui.components.DialogWindowFocusGuard(onRegisterCleaner = { clearDialogIme = it })
                OutlinedTextField(
                    value = patInput,
                    onValueChange = { patInput = it },
                    placeholder = { Text("ghp_...") },
                    singleLine = true,
                    visualTransformation = PasswordVisualTransformation(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = MaterialTheme.colorScheme.primary,
                        unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                        focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                        unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                    ),
                    shape = RoundedCornerShape(16.dp),
                    modifier = Modifier.fillMaxWidth()
                )
            },
            confirmButton = {
                MinimalButton(
                    text = "Connect",
                    onClick = {
                        clearDialogIme?.invoke()
                        onSaveGitHubPat(patInput)
                        onVerifyGitHub(patInput)
                        showGitHubDialog = false
                    },
                    enabled = patInput.isNotBlank(),
                    filled = true
                )
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        clearDialogIme?.invoke()
                        showGitHubDialog = false
                    }
                ) { Text("Cancel") }
            }
        )
    }

    if (showYouTubeDialog) {
        var clientIdInput by rememberSaveable { mutableStateOf(uiState.youTubeClientId) }
        var tokenInput by rememberSaveable { mutableStateOf("") }
        var clearDialogIme by remember { mutableStateOf<(() -> Unit)?>(null) }
        AlertDialog(
            onDismissRequest = {
                clearDialogIme?.invoke()
                showYouTubeDialog = false
            },
            title = { Text("Connect YouTube", style = MaterialTheme.typography.titleLarge) },
            text = {
                com.example.ui.components.DialogWindowFocusGuard(onRegisterCleaner = { clearDialogIme = it })
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = clientIdInput,
                        onValueChange = { clientIdInput = it },
                        placeholder = { Text("OAuth Client ID") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = tokenInput,
                        onValueChange = { tokenInput = it },
                        placeholder = { Text("OAuth Access Token (ya29...)") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                MinimalButton(
                    text = "Connect",
                    onClick = {
                        clearDialogIme?.invoke()
                        onSaveYouTubeCredentials(clientIdInput, tokenInput)
                        onVerifyYouTubeChannel(tokenInput)
                        showYouTubeDialog = false
                    },
                    enabled = tokenInput.isNotBlank(),
                    filled = true
                )
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        clearDialogIme?.invoke()
                        showYouTubeDialog = false
                    }
                ) { Text("Cancel") }
            }
        )
    }

    if (showAddMcpDialog) {
        var mcpName by rememberSaveable { mutableStateOf("") }
        var mcpUrl by rememberSaveable { mutableStateOf("") }
        var clearDialogIme by remember { mutableStateOf<(() -> Unit)?>(null) }
        AlertDialog(
            onDismissRequest = {
                clearDialogIme?.invoke()
                showAddMcpDialog = false
            },
            title = { Text("Add MCP Server", style = MaterialTheme.typography.titleLarge) },
            text = {
                com.example.ui.components.DialogWindowFocusGuard(onRegisterCleaner = { clearDialogIme = it })
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = mcpName,
                        onValueChange = { mcpName = it },
                        placeholder = { Text("Server name") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                    OutlinedTextField(
                        value = mcpUrl,
                        onValueChange = { mcpUrl = it },
                        placeholder = { Text("https://example.com/mcp") },
                        singleLine = true,
                        colors = OutlinedTextFieldDefaults.colors(
                            focusedBorderColor = MaterialTheme.colorScheme.primary,
                            unfocusedBorderColor = MaterialTheme.colorScheme.surfaceVariant,
                            focusedContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                            unfocusedContainerColor = MaterialTheme.colorScheme.surfaceVariant
                        ),
                        shape = RoundedCornerShape(16.dp),
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            },
            confirmButton = {
                MinimalButton(
                    text = "Connect",
                    onClick = {
                        clearDialogIme?.invoke()
                        onSaveMcpServer(
                            null,
                            mcpName.trim(),
                            mcpUrl.trim(),
                            McpTransportType.STREAMABLE_HTTP,
                            "Authorization",
                            null,
                            McpApprovalMode.ASK_EVERY_TIME,
                            true
                        )
                        showAddMcpDialog = false
                    },
                    enabled = mcpName.isNotBlank() && mcpUrl.isNotBlank(),
                    filled = true
                )
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        clearDialogIme?.invoke()
                        showAddMcpDialog = false
                    }
                ) { Text("Cancel") }
            }
        )
    }

    LazyColumn(
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .statusBarsPadding()
            .testTag("integrations_workspace_screen")
    ) {
        item {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.padding(end = 8.dp)) {
                    Text(
                        text = "Connect",
                        style = MaterialTheme.typography.titleLarge.copy(fontWeight = FontWeight.Bold),
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = "Tools your models can use",
                        fontSize = 13.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    MinimalChip(
                        label = "Connectors",
                        selected = true,
                        onClick = onOpenConnectors,
                        testTag = "connect_tab_open_connectors_chip"
                    )
                    MinimalChip(
                        label = ".mcp Studio",
                        selected = showMcpStudioSheet,
                        onClick = { showMcpStudioSheet = true },
                        testTag = "connect_tab_open_mcp_studio_chip"
                    )
                    MinimalChip(
                        label = "+ Clone Repo",
                        selected = false,
                        onClick = onOpenGitClone,
                        testTag = "connect_tab_clone_repo_chip"
                    )
                    MinimalChip(
                        label = "+ MCP",
                        selected = false,
                        onClick = { showAddMcpDialog = true }
                    )
                    MinimalChip(
                        label = if (showAdvancedHub) "Simple view" else "Manage skills",
                        selected = showAdvancedHub,
                        onClick = { showAdvancedHub = !showAdvancedHub }
                    )
                }
            }
        }

        // 1. GitHub Service Row
        item {
            ConnectServiceRow(
                name = "GitHub",
                subtitle = if (isGitHubConnected) {
                    uiState.gitHubProfileSummary
                        .replace(" (null)", "")
                        .replace("(null)", "")
                        .replace(" null", "")
                        .ifBlank { "Connected (${uiState.gitHubRepos.size} repos)" }
                } else {
                    "Gists & repository commits"
                },
                isConnected = isGitHubConnected,
                onAction = {
                    if (isGitHubConnected) {
                        onClearGitHubPat()
                    } else {
                        showGitHubDialog = true
                    }
                },
                testTag = "connect_service_github"
            )
        }

        // 2. Cloned Git Repositories & Extracted Agent Skills
        item {
            com.example.ui.components.ClonedReposSection(
                clonedRepos = clonedRepos,
                allSkills = skills,
                onCloneNewRepo = onOpenGitClone,
                onSyncRepo = onSyncClonedRepo,
                onDeleteRepo = onDeleteClonedRepo,
                onExploreFiles = onExploreRepoFiles,
                onActivateSkillsInChat = onActivateRepoSkillsInChat,
                onToggleSkillEnabled = onToggleSkillEnabled
            )
        }

        // 3. YouTube Studio Service Row
        item {
            ConnectServiceRow(
                name = "YouTube",
                subtitle = if (isYouTubeConnected) {
                    uiState.youTubeChannelSummary.ifBlank { "Connected" }
                } else {
                    "Direct video publishing via OAuth 2.0"
                },
                isConnected = isYouTubeConnected,
                onAction = {
                    if (isYouTubeConnected) {
                        onClearYouTubeCredentials()
                    } else {
                        showYouTubeDialog = true
                    }
                },
                testTag = "connect_service_youtube"
            )
        }

        // 3. MCP Servers List
        mcpServers.forEach { server ->
            item(key = "mcp_${server.id}") {
                val toolCount = mcpTools.count { it.serverId == server.id }
                ConnectServiceRow(
                    name = server.name,
                    subtitle = "$toolCount ${if (toolCount == 1) "tool" else "tools"} · ${server.transportEnum().label}",
                    isConnected = server.isEnabled,
                    onAction = { onToggleMcpServerEnabled(server) },
                    testTag = "connect_service_mcp_${server.id}"
                )
            }
        }

        // 4. Skills List
        skills.forEach { skill ->
            item(key = "skill_${skill.id}") {
                ConnectServiceRow(
                    name = skill.name,
                    subtitle = skill.description.ifBlank { "SKILL.md instruction pack" },
                    isConnected = skill.isEnabled,
                    onAction = { onToggleSkillEnabled(skill) },
                    testTag = "connect_service_skill_${skill.id}"
                )
            }
        }

        // Bottom "+ Add connector" outline pill: opens the connector directory
        item {
            MinimalButton(
                text = "Add connector",
                icon = LucideIcons.Plus,
                onClick = onOpenConnectors,
                filled = false,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("connect_tab_add_connector_pill")
            )
        }

        // Expandable full Skills & MCP / Integrations manager if user taps "Manage skills"
        if (showAdvancedHub) {
            item {
                Spacer(modifier = Modifier.height(8.dp))
                SkillsAndMcpSection(
                    uiState = uiState,
                    skills = skills,
                    mcpServers = mcpServers,
                    mcpTools = mcpTools,
                    toolCallLogs = toolCallLogs,
                    onSaveSkillMarkdown = onSaveSkillMarkdown,
                    onToggleSkillEnabled = onToggleSkillEnabled,
                    onDeleteSkill = onDeleteSkill,
                    onImportSkillFromUrl = onImportSkillFromUrl,
                    onImportSkillFromUri = onImportSkillFromUri,
                    onSaveMcpServer = onSaveMcpServer,
                    onToggleMcpServerEnabled = onToggleMcpServerEnabled,
                    onUpdateMcpServerApprovalMode = onUpdateMcpServerApprovalMode,
                    onClearMcpServerToken = onClearMcpServerToken,
                    onDeleteMcpServer = onDeleteMcpServer,
                    onTestAndDiscoverMcpServer = onTestAndDiscoverMcpServer,
                    onToggleMcpToolEnabled = onToggleMcpToolEnabled,
                    onClearToolCallLogs = onClearToolCallLogs,
                    onOpenSafetyApprovalSheet = onOpenSafetyApprovalSheet
                )
            }

            item {
                IntegrationsSettingsSection(
                    uiState = uiState,
                    integrationLogs = integrationLogs,
                    onSaveGitHubPat = onSaveGitHubPat,
                    onClearGitHubPat = onClearGitHubPat,
                    onVerifyGitHub = onVerifyGitHub,
                    onOpenQuickGitHubGist = onOpenQuickGitHubGist,
                    onSaveYouTubeCredentials = onSaveYouTubeCredentials,
                    onClearYouTubeCredentials = onClearYouTubeCredentials,
                    onRegeneratePkce = onRegeneratePkce,
                    onExchangePkceCode = onExchangePkceCode,
                    onVerifyYouTubeChannel = onVerifyYouTubeChannel,
                    onClearIntegrationLogs = onClearIntegrationLogs
                )
            }
        }
    }
}

@Composable
private fun ConnectServiceRow(
    name: String,
    subtitle: String,
    isConnected: Boolean,
    onAction: () -> Unit,
    testTag: String
) {
    val extraColors = LocalAerodockExtraColors.current
    MinimalCard(
        modifier = Modifier
            .fillMaxWidth()
            .testTag(testTag)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = name,
                    style = MaterialTheme.typography.bodyLarge.copy(fontWeight = FontWeight.Bold),
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = subtitle.replace(" (null)", "").replace("(null)", "").replace(" null", ""),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.width(12.dp))

            Surface(
                shape = CircleShape,
                color = if (isConnected) extraColors.toolTint else MaterialTheme.colorScheme.surfaceVariant
            ) {
                Text(
                    text = if (isConnected) "On" else "Off",
                    style = MaterialTheme.typography.labelMedium,
                    color = if (isConnected) extraColors.statusOnText else MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp)
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            Surface(
                onClick = onAction,
                shape = CircleShape,
                color = if (isConnected) MaterialTheme.colorScheme.background else MaterialTheme.colorScheme.primary,
                border = if (isConnected) BorderStroke(1.dp, MaterialTheme.colorScheme.outline) else null,
                modifier = Modifier.height(36.dp)
            ) {
                Box(
                    modifier = Modifier.padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center
                ) {
                    Text(
                        text = if (isConnected) "Disconnect" else "Connect",
                        style = MaterialTheme.typography.labelMedium,
                        color = if (isConnected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onPrimary
                    )
                }
            }
        }
    }
}

@Composable
fun PhasePreviewScreen(
    modalityTitle: String,
    phaseLabel: String,
    description: String,
    configuredProviders: List<ProviderInstanceEntity>,
    onGoToSettings: () -> Unit,
    onGoToChat: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        MinimalCard(modifier = Modifier.widthIn(max = 520.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                BadgePill(text = phaseLabel, color = MaterialTheme.colorScheme.primary)
                Text(text = modalityTitle, style = MaterialTheme.typography.titleLarge)
                Text(
                    text = description,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    MinimalButton(
                        text = "Configure",
                        onClick = onGoToSettings,
                        filled = false,
                        modifier = Modifier.weight(1f)
                    )
                    MinimalButton(
                        text = "Back to Chat",
                        onClick = onGoToChat,
                        filled = true,
                        modifier = Modifier.weight(1f)
                    )
                }
            }
        }
    }
}
