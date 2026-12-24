package com.roundmap.link175.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.unit.dp

/**
 * Interactive 1.75" circular AMOLED theme preview cards (Classic vs LiveMap),
 * modeled directly on the reference app's dual visual preview picker.
 */
@Composable
fun RoundClassicPreviewCard(
    selected: Boolean,
    previewDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoundPalette.current
    val borderColor = if (selected) palette.primary else palette.cardBorder
    val borderWidth = if (selected) 2.5.dp else 1.dp

    Box(
        modifier = modifier
            .aspectRatio(1.05f)
            .clip(RoundedCornerShape(14.dp))
            .background(if (previewDark) Color(0xFF0A0F14) else Color(0xFFE6EEF3))
            .border(borderWidth, borderColor, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = size.minDimension * 0.46f
            val cx = size.width / 2f
            val cy = size.height / 2f
            val dialBg = if (previewDark) Color(0xFF000000) else Color(0xFFF6F9FC)
            val dialRim = if (previewDark) Color(0xFF2B3B4B) else Color(0xFFB5C7D6)
            val textBright = if (previewDark) Color(0xFFFFFFFF) else Color(0xFF14222E)
            val mutedBar = if (previewDark) Color(0xFF8CA0B4) else Color(0xFF64748B)
            val amber = Color(0xFFFFC857)
            val green = Color(0xFF2EDB7A)
            val red = Color(0xFFFF2E2E)

            drawCircle(color = dialBg, radius = r, center = Offset(cx, cy))
            drawCircle(color = dialRim, radius = r, center = Offset(cx, cy), style = Stroke(width = 3f))

            // 1) Top 1/4-circle progress arc (-135°..-45°) + glowing orb
            val arcR = r * 0.89f
            val arcRect = Size(arcR * 2f, arcR * 2f)
            val arcTopLeft = Offset(cx - arcR, cy - arcR)
            drawArc(
                color = if (previewDark) Color(0xFF1E334D) else Color(0xFFC6D2DF),
                startAngle = -135f,
                sweepAngle = 90f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcRect,
                style = Stroke(width = 4.5f, cap = StrokeCap.Round)
            )
            drawArc(
                color = green,
                startAngle = -90f,
                sweepAngle = 45f,
                useCenter = false,
                topLeft = arcTopLeft,
                size = arcRect,
                style = Stroke(width = 4.5f, cap = StrokeCap.Round)
            )
            drawCircle(color = Color.White, radius = 3.5f, center = Offset(cx, cy - arcR))

            // 2) Current road bar
            drawRoundRect(
                color = textBright.copy(alpha = 0.92f),
                topLeft = Offset(cx - r * 0.28f, cy - r * 0.72f),
                size = Size(r * 0.56f, r * 0.09f),
                cornerRadius = CornerRadius(4f, 4f)
            )

            // 3) Large amber left-turn arrow
            val turnPath = Path().apply {
                moveTo(cx + r * 0.08f, cy - r * 0.24f)
                lineTo(cx + r * 0.08f, cy - r * 0.44f)
                lineTo(cx - r * 0.14f, cy - r * 0.44f)
            }
            drawPath(turnPath, color = amber, style = Stroke(width = 6f, cap = StrokeCap.Round))
            val head = Path().apply {
                moveTo(cx - r * 0.22f, cy - r * 0.44f)
                lineTo(cx - r * 0.08f, cy - r * 0.54f)
                lineTo(cx - r * 0.08f, cy - r * 0.34f)
                close()
            }
            drawPath(head, color = amber)

            // 4) Middle row: Left remain/ETA bars | Center huge amber distance | Right classic white/red speed limit
            drawRoundRect(
                color = mutedBar.copy(alpha = 0.7f),
                topLeft = Offset(cx - r * 0.80f, cy - r * 0.08f),
                size = Size(r * 0.34f, r * 0.07f),
                cornerRadius = CornerRadius(3f, 3f)
            )
            drawRoundRect(
                color = mutedBar.copy(alpha = 0.6f),
                topLeft = Offset(cx - r * 0.80f, cy + r * 0.04f),
                size = Size(r * 0.30f, r * 0.07f),
                cornerRadius = CornerRadius(3f, 3f)
            )
            drawRoundRect(
                color = amber,
                topLeft = Offset(cx - r * 0.32f, cy - r * 0.12f),
                size = Size(r * 0.60f, r * 0.24f),
                cornerRadius = CornerRadius(7f, 7f)
            )
            val limCx = cx + r * 0.62f
            drawCircle(color = red, radius = r * 0.17f, center = Offset(limCx, cy))
            drawCircle(color = Color.White, radius = r * 0.135f, center = Offset(limCx, cy))
            drawRoundRect(
                color = Color(0xFF0B0F16),
                topLeft = Offset(limCx - r * 0.07f, cy - r * 0.045f),
                size = Size(r * 0.14f, r * 0.09f),
                cornerRadius = CornerRadius(3f, 3f)
            )

            // 5) Next road bar
            drawRoundRect(
                color = textBright.copy(alpha = 0.90f),
                topLeft = Offset(cx - r * 0.32f, cy + r * 0.19f),
                size = Size(r * 0.64f, r * 0.095f),
                cornerRadius = CornerRadius(4f, 4f)
            )

            // 6) Traffic light 3-lens capsule + green countdown
            val capW = r * 0.62f
            val capH = r * 0.20f
            val capX = cx - r * 0.44f
            val capY = cy + r * 0.35f
            drawRoundRect(
                color = if (previewDark) Color(0xFF182230) else Color(0xFFDCE6EE),
                topLeft = Offset(capX, capY),
                size = Size(capW, capH),
                cornerRadius = CornerRadius(capH / 2f, capH / 2f)
            )
            val dotR = capH * 0.29f
            val dotY = capY + capH / 2f
            drawCircle(Color(0xFF5A1616), radius = dotR, center = Offset(capX + capW * 0.22f, dotY))
            drawCircle(Color(0xFF52380E), radius = dotR, center = Offset(capX + capW * 0.50f, dotY))
            drawCircle(green, radius = dotR, center = Offset(capX + capW * 0.78f, dotY))
            drawRoundRect(
                color = green,
                topLeft = Offset(capX + capW + r * 0.08f, capY + r * 0.01f),
                size = Size(r * 0.24f, capH * 0.90f),
                cornerRadius = CornerRadius(5f, 5f)
            )

            // 7) Bottom white speed readout
            drawRoundRect(
                color = textBright.copy(alpha = 0.92f),
                topLeft = Offset(cx - r * 0.20f, cy + r * 0.64f),
                size = Size(r * 0.40f, r * 0.13f),
                cornerRadius = CornerRadius(5f, 5f)
            )
        }
    }
}

@Composable
fun RoundLiveMapPreviewCard(
    selected: Boolean,
    previewDark: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val palette = LocalRoundPalette.current
    val borderColor = if (selected) palette.primary else palette.cardBorder
    val borderWidth = if (selected) 2.5.dp else 1.dp

    Box(
        modifier = modifier
            .aspectRatio(1.05f)
            .clip(RoundedCornerShape(14.dp))
            .background(if (previewDark) Color(0xFF0A0F14) else Color(0xFFE6EEF3))
            .border(borderWidth, borderColor, RoundedCornerShape(14.dp))
            .clickable(onClick = onClick)
            .padding(8.dp),
        contentAlignment = Alignment.Center
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val r = size.minDimension * 0.46f
            val cx = size.width / 2f
            val cy = size.height / 2f

            val mapBg = if (previewDark) Color(0xFF000000) else Color(0xFFECFAFE)
            val roadMajor = if (previewDark) Color(0xFF8896A8) else Color(0xFF090B0A)
            val roadSec = if (previewDark) Color(0xFF626F80) else Color(0xFF363B38)
            val roadMinor = if (previewDark) Color(0xFF2D343E) else Color(0xFF97A19A)
            val routeOrange = if (previewDark) Color(0xFFFF8414) else Color(0xFFFF7200)
            val pillBg = if (previewDark) Color(0xFF142434) else Color(0xFFFFFFFF)

            val circlePath = Path().apply {
                addOval(androidx.compose.ui.geometry.Rect(cx - r, cy - r, cx + r, cy + r))
            }
            clipPath(circlePath) {
                drawCircle(color = mapBg, radius = r, center = Offset(cx, cy))

                // Minor roads
                drawLine(roadMinor, Offset(cx - r * 0.85f, cy - r * 0.1f), Offset(cx + r * 0.85f, cy + r * 0.25f), strokeWidth = 4f, cap = StrokeCap.Round)
                drawLine(roadMinor, Offset(cx - r * 0.65f, cy + r * 0.55f), Offset(cx + r * 0.35f, cy - r * 0.72f), strokeWidth = 4f, cap = StrokeCap.Round)

                // Secondary diagonal road
                drawLine(roadSec, Offset(cx - r * 0.75f, cy + r * 0.75f), Offset(cx + r * 0.42f, cy - r * 0.80f), strokeWidth = 7f, cap = StrokeCap.Round)

                // Major arterial highway + orange forward route ribbon
                drawLine(roadMajor, Offset(cx - r * 0.05f, cy - r * 0.95f), Offset(cx + r * 0.95f, cy + r * 0.15f), strokeWidth = 9f, cap = StrokeCap.Round)
                drawLine(routeOrange, Offset(cx, cy), Offset(cx, cy - r * 0.82f), strokeWidth = 9f, cap = StrokeCap.Round)

                // Top HUD pill (speed + clock) & tiny compass
                drawRoundRect(
                    color = pillBg.copy(alpha = 0.92f),
                    topLeft = Offset(cx - r * 0.38f, cy - r * 0.78f),
                    size = Size(r * 0.76f, r * 0.22f),
                    cornerRadius = CornerRadius(10f, 10f)
                )
                drawCircle(color = pillBg, radius = r * 0.12f, center = Offset(cx + r * 0.54f, cy - r * 0.52f))
                drawCircle(color = Color(0xFFEF4444), radius = r * 0.05f, center = Offset(cx + r * 0.54f, cy - r * 0.57f))

                // Center circular vehicle beacon (white ring + blue navigation arrow)
                drawCircle(color = Color(0xFF3B82F6).copy(alpha = 0.24f), radius = r * 0.18f, center = Offset(cx, cy))
                drawCircle(color = Color.White, radius = r * 0.13f, center = Offset(cx, cy))
                val arrow = Path().apply {
                    moveTo(cx, cy - r * 0.085f)
                    lineTo(cx + r * 0.068f, cy + r * 0.065f)
                    lineTo(cx, cy + r * 0.032f)
                    lineTo(cx - r * 0.068f, cy + r * 0.065f)
                    close()
                }
                drawPath(arrow, color = Color(0xFF1D74F5))

                // Road name pill right under beacon
                drawRoundRect(
                    color = pillBg.copy(alpha = 0.92f),
                    topLeft = Offset(cx - r * 0.36f, cy + r * 0.24f),
                    size = Size(r * 0.72f, r * 0.18f),
                    cornerRadius = CornerRadius(8f, 8f)
                )
                // Bottom status capsule
                drawRoundRect(
                    color = Color(0xFF22C55E).copy(alpha = 0.85f),
                    topLeft = Offset(cx - r * 0.24f, cy + r * 0.62f),
                    size = Size(r * 0.48f, r * 0.12f),
                    cornerRadius = CornerRadius(6f, 6f)
                )
            }
            drawCircle(
                color = if (previewDark) Color(0xFF2D4356) else Color(0xFF8AA8BA),
                radius = r,
                center = Offset(cx, cy),
                style = Stroke(width = 3f)
            )
        }
    }
}
