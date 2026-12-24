package app.opensky.android.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * Apple Liquid Glass luminous ambient backdrop with soft radial aurora orbs.
 */
@Composable
fun LiquidGlassBackdrop(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalSoraPalette.current
    val bgBrush = remember(palette.bgGradient) { Brush.verticalGradient(palette.bgGradient) }
    Box(
        modifier = modifier
            .fillMaxSize()
            .background(bgBrush)
            .drawWithCache {
                val w = size.width
                val h = size.height
                val c1 = Offset(w * 0.16f, h * 0.10f)
                val r1 = (w * 0.78f).coerceAtLeast(1f)
                val b1 = Brush.radialGradient(listOf(palette.orbPrimary, Color.Transparent), center = c1, radius = r1)

                val c2 = Offset(w * 0.88f, h * 0.28f)
                val r2 = (w * 0.72f).coerceAtLeast(1f)
                val b2 = Brush.radialGradient(listOf(palette.orbSecondary, Color.Transparent), center = c2, radius = r2)

                val c3 = Offset(w * 0.24f, h * 0.82f)
                val r3 = (w * 0.66f).coerceAtLeast(1f)
                val b3 = Brush.radialGradient(listOf(palette.orbTertiary, Color.Transparent), center = c3, radius = r3)

                onDrawBehind {
                    drawCircle(brush = b1, radius = r1, center = c1)
                    drawCircle(brush = b2, radius = r2, center = c2)
                    drawCircle(brush = b3, radius = r3, center = c3)
                }
            }
    ) {
        content()
    }
}

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    accentBorder: Color? = null,
    cornerRadius: Dp = 20.dp,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = LocalSoraPalette.current
    val shape = remember(cornerRadius) { RoundedCornerShape(cornerRadius) }
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (onClick != null && pressed) 0.985f else 1f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMedium),
        label = "glassCardScale"
    )
    val surfaceBrush = remember(palette.surfaceTop, palette.surfaceBottom) {
        Brush.verticalGradient(listOf(palette.surfaceTop, palette.surfaceBottom))
    }
    val borderBrush = remember(accentBorder, palette.specularTop, palette.line, palette.specularBottom) {
        if (accentBorder != null) {
            Brush.verticalGradient(listOf(accentBorder, accentBorder.copy(alpha = accentBorder.alpha * 0.55f)))
        } else {
            Brush.verticalGradient(listOf(palette.specularTop, palette.line, palette.specularBottom))
        }
    }
    val baseMod = modifier
        .fillMaxWidth()
        .scale(scale)
        .clip(shape)
        .background(surfaceBrush)
        .border(BorderStroke(0.75.dp, borderBrush), shape)
    val clickableMod = if (onClick != null) {
        baseMod.clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
    } else {
        baseMod
    }
    Column(
        modifier = clickableMod.padding(contentPadding),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        content = content
    )
}

@Composable
fun AuroraPrimaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    danger: Boolean = false
) {
    val palette = LocalSoraPalette.current
    val shape = RoundedCornerShape(14.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (enabled && pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.6f, stiffness = 520f),
        label = "primaryBtnScale"
    )
    val topColor by animateColorAsState(
        targetValue = when {
            !enabled -> palette.disabledBg
            danger -> Color(0xFFD70015)
            else -> palette.ctaTop
        },
        animationSpec = tween(180),
        label = "primaryBtnTop"
    )
    val bottomColor by animateColorAsState(
        targetValue = when {
            !enabled -> palette.disabledBg
            danger -> Color(0xFFB80012)
            else -> palette.ctaBottom
        },
        animationSpec = tween(180),
        label = "primaryBtnBottom"
    )
    val txtColor by animateColorAsState(
        targetValue = when {
            !enabled -> palette.textSecondary.copy(alpha = 0.78f)
            danger -> Color.White
            else -> palette.ctaInk
        },
        animationSpec = tween(180),
        label = "primaryBtnTxt"
    )
    Box(
        modifier = modifier
            .height(48.dp)
            .scale(scale)
            .clip(shape)
            .background(Brush.verticalGradient(listOf(topColor, bottomColor)))
            .border(
                BorderStroke(
                    0.75.dp,
                    Brush.verticalGradient(
                        listOf(
                            if (enabled) palette.specularTop else palette.line,
                            Color.Transparent
                        )
                    )
                ),
                shape
            )
            .clickable(
                enabled = enabled,
                interactionSource = interactionSource,
                indication = null,
                onClick = onClick
            )
            .padding(horizontal = 18.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = txtColor,
            fontSize = 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun GlassPillChip(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    accentColor: Color = LocalSoraPalette.current.ctaBg
) {
    val palette = LocalSoraPalette.current
    val shape = RoundedCornerShape(999.dp)
    val interactionSource = remember { MutableInteractionSource() }
    val pressed by interactionSource.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.94f else 1f,
        animationSpec = spring(dampingRatio = 0.62f, stiffness = 540f),
        label = "chipScale"
    )
    val bg by animateColorAsState(
        targetValue = if (selected) accentColor else palette.surfaceSolid,
        animationSpec = tween(180),
        label = "chipBg"
    )
    val txtColor by animateColorAsState(
        targetValue = when {
            !selected -> palette.textSecondary
            accentColor == palette.ctaBg -> palette.ctaInk
            accentColor == palette.warn -> Color(0xFF10131A)
            else -> Color.White
        },
        animationSpec = tween(180),
        label = "chipTxt"
    )
    val borderBrush = if (selected) {
        Brush.verticalGradient(listOf(palette.specularTop, Color.Transparent))
    } else {
        Brush.verticalGradient(listOf(palette.specularTop.copy(alpha = 0.6f), palette.line))
    }
    Box(
        modifier = modifier
            .defaultMinSize(minWidth = 48.dp, minHeight = 48.dp)
            .scale(scale)
            .clip(shape)
            .background(bg)
            .border(BorderStroke(0.75.dp, borderBrush), shape)
            .clickable(interactionSource = interactionSource, indication = null, onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center
    ) {
        Text(
            text = text,
            color = txtColor,
            fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
fun StatusPillBadge(
    text: String,
    color: Color
) {
    val palette = LocalSoraPalette.current
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Box(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(color)
                .padding(3.5.dp)
        )
        Text(
            text = text,
            color = palette.textSecondary,
            fontSize = 12.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1
        )
    }
}

@Composable
fun GlassToggleRow(
    title: String,
    subtitle: String? = null,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    val palette = LocalSoraPalette.current
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clickable { onCheckedChange(!checked) }
            .padding(vertical = 2.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
            Text(
                text = title,
                color = palette.textPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium
            )
            if (!subtitle.isNullOrBlank()) {
                Text(
                    text = subtitle,
                    color = palette.textHint,
                    fontSize = 12.sp,
                    lineHeight = 16.sp
                )
            }
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = Color.White,
                checkedTrackColor = palette.accent,
                uncheckedThumbColor = palette.switchUncheckedThumb,
                uncheckedTrackColor = palette.switchUncheckedTrack,
                uncheckedBorderColor = Color.Transparent
            )
        )
    }
}

@Composable
fun glassTextFieldColors(): TextFieldColors {
    val palette = LocalSoraPalette.current
    return OutlinedTextFieldDefaults.colors(
        focusedTextColor = palette.textPrimary,
        unfocusedTextColor = palette.textPrimary,
        focusedBorderColor = palette.focusedBorder,
        unfocusedBorderColor = palette.line,
        focusedLabelColor = palette.textSecondary,
        unfocusedLabelColor = palette.textHint,
        focusedContainerColor = palette.well,
        unfocusedContainerColor = palette.well,
        cursorColor = palette.accent
    )
}
