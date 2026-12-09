package com.vcp.trading.ui.components

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import kotlin.math.roundToInt

fun shouldShowOnboarding(initialized: Boolean, dismissed: Boolean): Boolean =
    !initialized && !dismissed

fun shouldAutoRunFirstScan(initialized: Boolean, autoScanDone: Boolean): Boolean =
    !initialized && !autoScanDone

data class TourStep(
    val targetKey: String,
    val title: String,
    val description: String,
    val actionLabel: String? = null
)

val TOUR_STEPS = listOf(
    TourStep(
        targetKey = "scan",
        title = "1. Run Your First Scan",
        description = "Start here! Without running Scan first, Plan, Watchlist, and Shadow remain empty. Tap Scan (or Run Scan Now below) to fetch today's VCP setups.",
        actionLabel = "Run Scan Now"
    ),
    TourStep(
        targetKey = "market_badge",
        title = "2. Market Regime & Index",
        description = "Shows NIFTY 500 and Market State (STRONG = full 1.0x sizing, WEAK = 0.5x defensive sizing)."
    ),
    TourStep(
        targetKey = "search",
        title = "3. Instant Stock Search",
        description = "Search any NSE symbol to see immediately if it's in Real Holdings, Actionable Plan, Watchlist, or Shadow Book.",
        actionLabel = "Try Search"
    ),
    TourStep(
        targetKey = "notifications",
        title = "4. Action Alerts & News",
        description = "Read Stop Hits, +10%/+20% targets, Breaking News (with article links), and AI action alerts.",
        actionLabel = "Open Alerts"
    ),
    TourStep(
        targetKey = "settings",
        title = "5. Setup Keys & Preferences",
        description = "Add your Gemini API Key, Zerodha Kite credentials/TOTP (Keystore-encrypted), Google Drive sync, and notification preferences.",
        actionLabel = "Open Settings"
    ),
    TourStep(
        targetKey = "nav_portfolio",
        title = "6. Portfolio & Kite GTT",
        description = "Tap ↻ Sync Kite to import Zerodha holdings, place single-leg Stop-Loss GTTs, and track Real P&L.",
        actionLabel = "Go to Portfolio"
    ),
    TourStep(
        targetKey = "nav_shadow",
        title = "7. Shadow Book",
        description = "Tracks every triggered VCP setup with standardized ₹1,00,000 sizing, R-multiples, and noise-pullback flags.",
        actionLabel = "Go to Shadow"
    ),
    TourStep(
        targetKey = "nav_watch",
        title = "8. Watchlist & Ad-Hoc Check",
        description = "Monitor setups approaching pivot and run on-demand VCP checks on any stock.",
        actionLabel = "Go to Watch"
    ),
    TourStep(
        targetKey = "nav_orders",
        title = "9. Orders & Lifecycle",
        description = "View open buy-stops and full chronological trade/strategy history.",
        actionLabel = "Go to Orders"
    )
)

@Composable
fun SpotlightTourOverlay(
    targets: Map<String, Rect>,
    stepIndex: Int,
    onStepChange: (Int) -> Unit,
    onTriggerAction: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var containerSize by remember { mutableStateOf(IntSize.Zero) }
    var cardSize by remember { mutableStateOf(IntSize.Zero) }
    var overlayRootOffset by remember { mutableStateOf(Offset.Zero) }
    val density = LocalDensity.current
    val safeStep = stepIndex.coerceIn(0, TOUR_STEPS.lastIndex)
    val step = TOUR_STEPS[safeStep]
    val rawRect = targets[step.targetKey]?.translate(-overlayRootOffset.x, -overlayRootOffset.y)
    val padPx = with(density) { 6.dp.toPx() }
    val spotlightRect = rawRect?.let {
        Rect(
            left = (it.left - padPx).coerceAtLeast(0f),
            top = (it.top - padPx).coerceAtLeast(0f),
            right = (it.right + padPx).coerceAtMost(containerSize.width.toFloat().coerceAtLeast(it.right + padPx)),
            bottom = (it.bottom + padPx).coerceAtMost(containerSize.height.toFloat().coerceAtLeast(it.bottom + padPx))
        )
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .zIndex(100f)
            .onGloballyPositioned { overlayRootOffset = it.positionInRoot() }
            .onSizeChanged { containerSize = it }
            .pointerInput(safeStep, spotlightRect) {
                detectTapGestures { offset ->
                    if (spotlightRect != null && spotlightRect.contains(offset)) {
                        onTriggerAction(step.targetKey)
                        if (safeStep < TOUR_STEPS.lastIndex) onStepChange(safeStep + 1) else onDismiss()
                    }
                }
            }
    ) {
        Canvas(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
        ) {
            drawRect(Color.Black.copy(alpha = 0.74f))
            if (spotlightRect != null) {
                val radius = CornerRadius(24f, 24f)
                drawRoundRect(
                    color = Color.Transparent,
                    topLeft = Offset(spotlightRect.left, spotlightRect.top),
                    size = Size(spotlightRect.width, spotlightRect.height),
                    cornerRadius = radius,
                    blendMode = BlendMode.Clear
                )
                drawRoundRect(
                    color = Color(0xFF38BDF8),
                    topLeft = Offset(spotlightRect.left, spotlightRect.top),
                    size = Size(spotlightRect.width, spotlightRect.height),
                    cornerRadius = radius,
                    style = Stroke(width = 5f)
                )
            }
        }

        val showBelow = spotlightRect == null || spotlightRect.center.y < (containerSize.height * 0.55f)
        val marginPx = with(density) { 14.dp.toPx() }
        val cardH = if (cardSize.height > 0) cardSize.height else with(density) { 215.dp.toPx() }.roundToInt()
        val maxY = (containerSize.height - cardH - with(density) { 24.dp.toPx() }.roundToInt()).coerceAtLeast(40)
        val cardOffsetY = if (spotlightRect == null || containerSize.height == 0) {
            (containerSize.height * 0.25f).roundToInt()
        } else if (showBelow) {
            (spotlightRect.bottom + marginPx).roundToInt().coerceIn(40, maxY)
        } else {
            (spotlightRect.top - marginPx - cardH).roundToInt().coerceIn(40, maxY)
        }

        Card(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp)
                .onSizeChanged { cardSize = it }
                .offset { IntOffset(0, cardOffsetY) },
            shape = RoundedCornerShape(16.dp),
            colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surface),
            elevation = CardDefaults.cardElevation(defaultElevation = 10.dp)
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "${safeStep + 1} / ${TOUR_STEPS.size} • ${step.title}",
                        fontWeight = FontWeight.Bold,
                        fontSize = 15.sp,
                        color = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.weight(1f)
                    )
                    IconButton(onClick = onDismiss, modifier = Modifier.size(28.dp)) {
                        Icon(Icons.Filled.Close, contentDescription = "Close Tour")
                    }
                }

                Spacer(modifier = Modifier.height(6.dp))
                Text(
                    text = step.description,
                    style = MaterialTheme.typography.bodySmall,
                    lineHeight = 18.sp,
                    color = MaterialTheme.colorScheme.onSurface
                )

                Spacer(modifier = Modifier.height(12.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                        TextButton(onClick = onDismiss) {
                            Text("Skip", fontSize = 12.sp)
                        }
                        if (safeStep > 0) {
                            TextButton(onClick = { onStepChange(safeStep - 1) }) {
                                Text("Back", fontSize = 12.sp)
                            }
                        }
                    }

                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        if (step.actionLabel != null) {
                            OutlinedButton(
                                onClick = {
                                    onTriggerAction(step.targetKey)
                                    if (safeStep < TOUR_STEPS.lastIndex) onStepChange(safeStep + 1) else onDismiss()
                                }
                            ) {
                                Text(step.actionLabel, fontSize = 12.sp)
                            }
                        }
                        Button(
                            onClick = {
                                if (safeStep < TOUR_STEPS.lastIndex) onStepChange(safeStep + 1) else onDismiss()
                            }
                        ) {
                            Text(if (safeStep == TOUR_STEPS.lastIndex) "Done" else "Next", fontSize = 12.sp)
                        }
                    }
                }
            }
        }
    }
}
