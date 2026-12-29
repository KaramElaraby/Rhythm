/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.shared.presentation.navigation

import chromahub.rhythm.app.shared.presentation.components.icons.RhythmIcons
import chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon
import chromahub.rhythm.app.shared.presentation.components.icons.Icon

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import androidx.compose.animation.AnimatedContent
import chromahub.rhythm.app.features.streaming.presentation.viewmodel.StreamingMusicViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.rememberMusicViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.rememberStreamingMusicViewModel
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.EaseInOutQuart
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDp
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.core.updateTransition
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TimePicker
import androidx.compose.material3.rememberTimePickerState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import androidx.lifecycle.viewmodel.compose.viewModel
import chromahub.rhythm.app.activities.MainActivity
import chromahub.rhythm.app.R
import chromahub.rhythm.app.core.domain.model.AppMode
import chromahub.rhythm.app.features.local.presentation.navigation.LocalNavigation
import chromahub.rhythm.app.shared.data.repository.UserPreferencesRepository
import chromahub.rhythm.app.shared.data.repository.PlaybackStatsRepository
import chromahub.rhythm.app.shared.data.repository.StatsTimeRange
import chromahub.rhythm.app.shared.presentation.components.common.RhythmWavyProgressLoader
import chromahub.rhythm.app.shared.presentation.viewmodel.AppModeViewModel
import chromahub.rhythm.app.features.local.presentation.viewmodel.MusicViewModel
import chromahub.rhythm.app.shared.presentation.viewmodel.ThemeViewModel
import chromahub.rhythm.app.shared.data.model.AppSettings
import chromahub.rhythm.app.util.AudioDeviceManager
import androidx.core.app.NotificationCompat
import androidx.compose.ui.platform.LocalContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import androidx.compose.ui.res.stringResource
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.WindowInsetsSides
import chromahub.rhythm.app.ui.LocalMiniPlayerPadding
import java.util.Locale



/**
 * Main navigation composable that handles switching between Local and Streaming modes.
 * Acts as the root navigation for the entire app.
 */
@Composable
fun RhythmNavigation(
    modifier: Modifier = Modifier,
    musicViewModel: MusicViewModel = rememberMusicViewModel(),
    themeViewModel: ThemeViewModel = viewModel(),
    streamingMusicViewModel: StreamingMusicViewModel = rememberStreamingMusicViewModel(),
    navigateToSettingsTrigger: Boolean = false,
    onSettingsNavigationComplete: (() -> Unit)? = null
) {
    val context = LocalContext.current
    val appSettings = remember { AppSettings.getInstance(context) }
    val appMode by appSettings.appMode.collectAsState()
    
    // Create a NavHostController that can be passed to both local and streaming navigation
    val rootNavController = rememberNavController()
    
    // Navigate to settings when triggered
    LaunchedEffect(navigateToSettingsTrigger) {
        if (navigateToSettingsTrigger) {
            rootNavController.navigate("settings") {
                launchSingleTop = true
            }
            onSettingsNavigationComplete?.invoke()
        }
    }
    
    // Settings navigation callback that works for both modes
    val navigateToSettings: () -> Unit = {
        rootNavController.navigate("settings") {
            launchSingleTop = true
        }
    }
    
    val defaultMiniPlayerPadding = WindowInsets.navigationBars
        .only(WindowInsetsSides.Bottom)
        .asPaddingValues()

    // Switch between Local and Streaming navigation based on app mode with animated transitions.
    CompositionLocalProvider(LocalMiniPlayerPadding provides defaultMiniPlayerPadding) {
        Box(modifier = modifier.fillMaxSize()) {
        NavHost(
            navController = rootNavController,
            startDestination = "main",
            modifier = Modifier.fillMaxSize(),
            predictivePopEnterTransition = {
                fadeIn(animationSpec = tween(300))
            },
            predictivePopExitTransition = {
                fadeOut(animationSpec = tween(300)) +
                    slideOutVertically(
                        targetOffsetY = { it / 4 },
                        animationSpec = tween(350, easing = EaseInOutQuart)
                    )
            }
        ) {
            composable("main") {
                AnimatedContent(
                    targetState = appMode,
                    modifier = Modifier.fillMaxSize(),
                    transitionSpec = {
                        fadeIn(
                            animationSpec = tween(400)
                        ) + slideInHorizontally(
                            initialOffsetX = { if (targetState == "STREAMING") it else -it },
                            animationSpec = tween(500, easing = EaseInOutQuart)
                        ) togetherWith fadeOut(
                            animationSpec = tween(400)
                        ) + slideOutHorizontally(
                            targetOffsetX = { if (targetState == "STREAMING") -it else it },
                            animationSpec = tween(500, easing = EaseInOutQuart)
                        )
                    },
                    label = "appModeTransition"
                ) { mode ->
                    when (mode) {
                        "STREAMING" -> {
                            // Streaming (Go) content is hosted on the shared Home/Library screens
                            LocalNavigation(
                                viewModel = musicViewModel,
                                themeViewModel = themeViewModel,
                                appSettings = appSettings,
                                streamingMusicViewModel = streamingMusicViewModel
                            )
                        }

                        else -> {
                            // Use LocalNavigation for local mode (default)
                            LocalNavigation(
                                viewModel = musicViewModel,
                                themeViewModel = themeViewModel,
                                appSettings = appSettings,
                                streamingMusicViewModel = streamingMusicViewModel
                            )
                        }
                    }
                }
            }

            // Settings screen (shared between both modes)
            composable(
                route = "settings",
                enterTransition = {
                    fadeIn(animationSpec = tween(300)) +
                        slideInVertically(
                            initialOffsetY = { it / 4 },
                            animationSpec = tween(350, easing = EaseInOutQuart)
                        )
                },
                exitTransition = {
                    fadeOut(animationSpec = tween(300))
                },
                popExitTransition = {
                    fadeOut(animationSpec = tween(300)) +
                        slideOutVertically(
                            targetOffsetY = { it / 4 },
                            animationSpec = tween(350, easing = EaseInOutQuart)
                        )
                }
            ) {
                chromahub.rhythm.app.shared.presentation.screens.settings.SettingsScreenWrapper(
                    onBack = {
                        val popped = rootNavController.popBackStack()
                        if (!popped) {
                            rootNavController.navigate("main") {
                                launchSingleTop = true
                            }
                        }
                    },
                    appSettings = appSettings,
                    navController = rootNavController,
                    musicViewModel = musicViewModel
                )
            }
        }
        }
    }
}

/**
 * Mode selector screen that allows users to switch between Local and Streaming modes.
 * Can be shown as a full screen or as a bottom sheet.
 */
@Composable
fun ModeSelectorScreen(
    currentMode: AppMode,
    onModeSelected: (AppMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Column(
        modifier = modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background)
            .padding(24.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text(
            text = stringResource(R.string.rhythmnavigation_choose_your_experience),
            style = MaterialTheme.typography.headlineMedium,
            fontWeight = FontWeight.Bold,
            color = MaterialTheme.colorScheme.onBackground
        )
        
        Spacer(modifier = Modifier.height(8.dp))
        
        Text(
            text = stringResource(R.string.rhythmnavigation_switch_between_local_music),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        
        Spacer(modifier = Modifier.height(48.dp))
        
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // Local Mode Card
            ModeCard(
                title = stringResource(R.string.rhythmnavigation_local),
                description = stringResource(R.string.rhythmnavigation_local_desc),
                icon = if (currentMode == AppMode.LOCAL) RhythmIcons.MusicNote else RhythmIcons.MusicNote,
                isSelected = currentMode == AppMode.LOCAL,
                onClick = { onModeSelected(AppMode.LOCAL) },
                modifier = Modifier.weight(1f)
            )
            
            // Streaming Mode Card
            ModeCard(
                title = stringResource(R.string.rhythmnavigation_streaming),
                description = stringResource(R.string.rhythmnavigation_streaming_desc),
                icon = if (currentMode == AppMode.STREAMING) MaterialSymbolIcon("cloud_queue", filled = true) else MaterialSymbolIcon("cloud_queue"),
                isSelected = currentMode == AppMode.STREAMING,
                onClick = { onModeSelected(AppMode.STREAMING) },
                modifier = Modifier.weight(1f)
            )
        }
    }
}

/**
 * Card component for displaying a mode option in the mode selector.
 */
@Composable
private fun ModeCard(
    title: String,
    description: String,
    icon: chromahub.rhythm.app.shared.presentation.components.icons.MaterialSymbolIcon,
    isSelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Card(
        modifier = modifier
            .clip(RoundedCornerShape(20.dp))
            .clickable(onClick = onClick),
        colors = CardDefaults.cardColors(
            containerColor = if (isSelected) {
                MaterialTheme.colorScheme.primaryContainer
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            }
        ),
        elevation = CardDefaults.cardElevation(
            defaultElevation = if (isSelected) 8.dp else 2.dp
        )
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(20.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Surface(
                shape = RoundedCornerShape(16.dp),
                color = if (isSelected) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surface
                },
                modifier = Modifier.size(64.dp)
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = icon,
                        contentDescription = title,
                        modifier = Modifier.size(32.dp),
                        tint = if (isSelected) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
            }
            
            Spacer(modifier = Modifier.height(16.dp))
            
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.onPrimaryContainer
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant
                }
            )
            
            Spacer(modifier = Modifier.height(4.dp))
            
            Text(
                text = description,
                style = MaterialTheme.typography.bodySmall,
                color = if (isSelected) {
                    MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.7f)
                } else {
                    MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f)
                }
            )
            
            Spacer(modifier = Modifier.height(12.dp))
            
            // Selection indicator
            AnimatedVisibility(
                visible = isSelected,
                enter = scaleIn(animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy)) + fadeIn(),
                exit = scaleOut() + fadeOut()
            ) {
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = MaterialTheme.colorScheme.primary
                ) {
                    Text(
                        text = stringResource(R.string.bottomsheet_active_device),
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onPrimary,
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp)
                    )
                }
            }
        }
    }
}

/**
 * Compact mode switcher that can be placed in a navigation bar or header.
 */
@Composable
fun CompactModeSwitcher(
    currentMode: AppMode,
    onModeToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onModeToggle),
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(16.dp)
    ) {
        Row(
            modifier = Modifier.padding(4.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            // Local indicator
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (currentMode == AppMode.LOCAL) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.padding(2.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = RhythmIcons.MusicNote,
                        contentDescription = stringResource(R.string.rhythmnavigation_local),
                        modifier = Modifier.size(16.dp),
                        tint = if (currentMode == AppMode.LOCAL) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    if (currentMode == AppMode.LOCAL) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.rhythmnavigation_local),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
            
            // Streaming indicator
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (currentMode == AppMode.STREAMING) {
                    MaterialTheme.colorScheme.primary
                } else {
                    MaterialTheme.colorScheme.surfaceVariant
                },
                modifier = Modifier.padding(2.dp)
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        imageVector = MaterialSymbolIcon("cloud_queue"),
                        contentDescription = stringResource(R.string.rhythmnavigation_streaming),
                        modifier = Modifier.size(16.dp),
                        tint = if (currentMode == AppMode.STREAMING) {
                            MaterialTheme.colorScheme.onPrimary
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                    if (currentMode == AppMode.STREAMING) {
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(
                            text = stringResource(R.string.rhythmnavigation_stream),
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onPrimary
                        )
                    }
                }
            }
        }
    }
}
