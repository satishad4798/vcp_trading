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
        description = "Start here! Without running Scan first, Plan, Watchlist, and Shadow remain empty. Tap Scan (or Run Scan Now) to fetch today's VCP setups.",
        actionLabel = "Run Scan Now"
    ),
    TourStep(
        targetKey = "gemini_ai",
        title = "2. Gemini AI Shortlist Review",
        description = "Grades today's Actionable Plan setups (A+ to PASS) automatically using your free Gemini API key.",
        actionLabel = "Run Gemini AI"
    ),
    TourStep(
        targetKey = "claude_ai",
        title = "3. Claude AI Prompt (Free)",
        description = "No Gemini key? Tap Claude to copy & share a ready-made VCP prompt to Claude or ChatGPT.",
        actionLabel = "Copy Prompt"
    ),
    TourStep(
        targetKey = "card_ai_report",
        title = "4. Per-Stock AI Report",
        description = "Tap ✨AI Report on any stock card to generate or view deep volume/price, earnings, and failure-risk analysis."
    ),
    TourStep(
        targetKey = "card_chart",
        title = "5. In-App Candlestick Chart",
        description = "Tap 📊Chart to inspect VCP contractions, pivot breakout level, and stop-loss directly inside the app."
    ),
    TourStep(
        targetKey = "card_live_chart",
        title = "6. Live TradingView Chart",
        description = "Tap ↗Live to open the stock's live chart directly on TradingView."
    ),
    TourStep(
        targetKey = "market_badge",
        title = "7. Market Regime & Index",
        description = "Shows NIFTY 500 and Market State (STRONG = full 1.0x sizing, WEAK = 0.5x defensive sizing)."
    ),
    TourStep(
        targetKey = "search",
        title = "8. Instant Stock Search",
        description = "Search any NSE symbol to see immediately if it's in Real Holdings, Actionable Plan, Watchlist, or Shadow Book.",
        actionLabel = "Try Search"
    ),
    TourStep(
        targetKey = "notifications",
        title = "9. Action Alerts & News",
        description = "Read Stop Hits, +10%/+20% targets, Breaking News (with article links), and AI action alerts.",
        actionLabel = "Open Alerts"
    ),
    TourStep(
        targetKey = "settings",
        title = "10. Settings Overview",
        description = "Next, let's look inside Settings to configure alerts, Gemini AI, Google Drive sync, and Zerodha Kite."
    ),
    TourStep(
        targetKey = "settings_alerts",
        title = "11. Notification Noise Controls",
        description = "Choose Intraday Move step (Off / ±1% / ±2% / ±3%), suppress noisy AI HOLD notifications, and toggle Breaking News."
    ),
    TourStep(
        targetKey = "settings_gemini",
        title = "12. Gemini API Key (Optional)",
        description = "Paste a free Google AI Studio key here for 1-tap automated AI reviews (link included right on the card)."
    ),
    TourStep(
        targetKey = "settings_drive",
        title = "13. Google Drive Sync (Optional)",
        description = "Connect your Google Apps Script URL & secret to mirror paper.db 1:1 with your Mac web dashboard."
    ),
    TourStep(
        targetKey = "settings_kite",
        title = "14. Zerodha Kite & TOTP Setup",
        description = "Add Kite API Key, Secret, and optional External TOTP (stored Keystore-encrypted) to sync holdings & GTT stops. Reference links are on the card."
    ),
    TourStep(
        targetKey = "nav_portfolio",
        title = "15. Portfolio & Kite GTT",
        description = "Tap ↻ Sync Kite to import Zerodha holdings, place single-leg Stop-Loss GTTs, and track Real P&L.",
        actionLabel = "Go to Portfolio"
    ),
    TourStep(
        targetKey = "nav_shadow",
        title = "16. Shadow Book",
        description = "Tracks every triggered VCP setup with standardized ₹1,00,000 sizing, R-multiples, and noise-pullback flags.",
        actionLabel = "Go to Shadow"
    ),
    TourStep(
        targetKey = "nav_watch",
        title = "17. Watchlist & Ad-Hoc Check",
        description = "Monitor setups approaching pivot and run on-demand VCP checks on any stock.",
        actionLabel = "Go to Watch"
    ),
    TourStep(
        targetKey = "nav_orders",
        title = "18. Orders & Lifecycle",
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
