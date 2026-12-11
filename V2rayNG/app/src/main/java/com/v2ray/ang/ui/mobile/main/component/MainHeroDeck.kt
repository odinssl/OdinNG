package com.v2ray.ang.ui.mobile.main.component

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.v2ray.ang.R
import com.v2ray.ang.ui.mobile.compose.colorFabActive
import com.v2ray.ang.ui.mobile.compose.colorOdinBlue
import com.v2ray.ang.ui.mobile.compose.colorOdinCyan
import com.v2ray.ang.ui.mobile.main.MainAction

/**
 * Streisand-inspired ODINSSL hero connection deck:
 * - Monospace connection timer
 * - Luminous squircle dock & circular power button with ambient Nordic cyan/emerald aura
 * - Interactive status capsule (tapping tests current server delay)
 * - Active server subtitle ("Connected to <config>")
 * - Prominent "Tap to Update Subscription" action button
 */
@Composable
fun OdinHomeHeroDeck(
    connectionDurationText: String,
    statusDisplayText: String,
    selectedServerRemarks: String?,
    isRunning: Boolean,
    onAction: (MainAction) -> Unit,
    onUpdateSubscriptionClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val colors = MaterialTheme.colorScheme
    val interactionSource = remember { MutableInteractionSource() }
    val isPressed by interactionSource.collectIsPressedAsState()
    val pressScale by animateFloatAsState(
        targetValue = if (isPressed) 0.93f else 1f,
        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
        label = "powerButtonScale"
    )

    val infiniteTransition = rememberInfiniteTransition(label = "powerGlow")
    val pulseAlpha by infiniteTransition.animateFloat(
        initialValue = if (isRunning) 0.24f else 0.12f,
        targetValue = if (isRunning) 0.44f else 0.22f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 1900, easing = FastOutSlowInEasing),
            repeatMode = RepeatMode.Reverse
        ),
        label = "powerGlowAlpha"
    )

    val primaryPowerColor by animateColorAsState(
        targetValue = if (isRunning) colorFabActive else colorOdinBlue,
        animationSpec = tween(durationMillis = 280),
        label = "powerColor"
    )
    val glowAccentColor by animateColorAsState(
        targetValue = if (isRunning) colorFabActive else colorOdinCyan,
        animationSpec = tween(durationMillis = 280),
        label = "glowColor"
    )

    Column(
        modifier = modifier
            .fillMaxWidth()
            .widthIn(max = 560.dp)
            .padding(horizontal = 16.dp),
        horizontalAlignment = Alignment.CenterHorizontally
    ) {
        Spacer(modifier = Modifier.height(6.dp))

        // Connection Timer Header
        Text(
            text = stringResource(R.string.home_connection_time),
            style = MaterialTheme.typography.labelMedium,
            color = colors.onSurfaceVariant,
            letterSpacing = 0.4.sp
        )
        Spacer(modifier = Modifier.height(2.dp))
        Text(
            text = connectionDurationText,
            style = MaterialTheme.typography.headlineSmall.copy(
                fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.SemiBold,
                letterSpacing = 1.5.sp
            ),
            color = if (isRunning) colors.onSurface else colors.onSurface.copy(alpha = 0.85f),
            modifier = Modifier.testTag("connection_timer_text")
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Iconic Squircle Dock + Luminous Circular Power Core
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier
                .size(124.dp)
                .drawBehind {
                    drawCircle(
                        brush = Brush.radialGradient(
                            colors = listOf(
                                glowAccentColor.copy(alpha = pulseAlpha),
                                glowAccentColor.copy(alpha = pulseAlpha * 0.35f),
                                Color.Transparent
                            ),
                            radius = size.minDimension * 0.56f
                        )
                    )
                }
        ) {
            Surface(
                modifier = Modifier
                    .size(92.dp)
                    .scale(pressScale)
                    .testTag("hero_power_button"),
                shape = RoundedCornerShape(26.dp),
                color = colors.surfaceContainerHigh,
                border = BorderStroke(
                    width = 1.dp,
                    brush = Brush.linearGradient(
                        colors = listOf(
                            glowAccentColor.copy(alpha = if (isRunning) 0.65f else 0.35f),
                            colors.outlineVariant.copy(alpha = 0.4f)
                        )
                    )
                ),
                shadowElevation = 6.dp
            ) {
                Box(
                    modifier = Modifier
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            onClick = { onAction(MainAction.ToggleService) }
                        ),
                    contentAlignment = Alignment.Center
                ) {
                    Box(
                        modifier = Modifier
                            .size(66.dp)
                            .clip(CircleShape)
                            .background(
                                brush = Brush.linearGradient(
                                    colors = if (isRunning) {
                                        listOf(colorFabActive, colorOdinCyan)
                                    } else {
                                        listOf(primaryPowerColor, Color(0xFF00A8FF))
                                    }
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            painter = painterResource(R.drawable.ic_power_24dp),
                            contentDescription = stringResource(
                                if (isRunning) R.string.acc_stop else R.string.acc_start
                            ),
                            tint = Color(0xFF050A14),
                            modifier = Modifier.size(34.dp)
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Interactive Status Pill (tap to test connection latency)
        Surface(
            onClick = { onAction(MainAction.TestCurrentServer) },
            shape = CircleShape,
            color = colors.surfaceContainer,
            border = BorderStroke(
                width = 1.dp,
                color = if (isRunning) {
                    colorFabActive.copy(alpha = 0.4f)
                } else {
                    colors.outlineVariant.copy(alpha = 0.7f)
                }
            ),
            modifier = Modifier
                .defaultMinSize(minHeight = 40.dp)
                .testTag("hero_status_pill")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Box(
                    modifier = Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(
                            if (isRunning) colorFabActive else colors.onSurfaceVariant.copy(alpha = 0.55f)
                        )
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = statusDisplayText,
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontFamily = FontFamily.Monospace,
                        fontWeight = FontWeight.Medium
                    ),
                    color = colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.width(4.dp))
                Icon(
                    painter = painterResource(R.drawable.ic_chevron_right_24dp),
                    contentDescription = null,
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(8.dp))

        val serverSubtitle = when {
            selectedServerRemarks.isNullOrBlank() -> stringResource(R.string.home_no_server_selected)
            isRunning -> stringResource(R.string.home_connected_to, selectedServerRemarks)
            else -> selectedServerRemarks
        }
        Text(
            text = serverSubtitle,
            style = MaterialTheme.typography.bodyMedium.copy(
                fontWeight = if (isRunning) FontWeight.Medium else FontWeight.Normal
            ),
            color = if (isRunning) colors.onSurface else colors.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            textAlign = TextAlign.Center,
            modifier = Modifier
                .padding(horizontal = 12.dp)
                .testTag("hero_server_subtitle")
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Direct "Tap to Update Subscription" Action Button
        Surface(
            onClick = onUpdateSubscriptionClick,
            shape = RoundedCornerShape(14.dp),
            color = colors.surfaceContainer,
            border = BorderStroke(
                width = 1.dp,
                color = colors.primary.copy(alpha = 0.4f)
            ),
            modifier = Modifier
                .fillMaxWidth()
                .defaultMinSize(minHeight = 48.dp)
                .testTag("hero_update_subscription_button")
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.Center
            ) {
                Icon(
                    painter = painterResource(R.drawable.ic_refresh_24dp),
                    contentDescription = null,
                    tint = colors.primary,
                    modifier = Modifier.size(18.dp)
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = stringResource(R.string.home_tap_to_update_subscription),
                    style = MaterialTheme.typography.labelLarge.copy(
                        fontWeight = FontWeight.SemiBold
                    ),
                    color = colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))
    }
}
