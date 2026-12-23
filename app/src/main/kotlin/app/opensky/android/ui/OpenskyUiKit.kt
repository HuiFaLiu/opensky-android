package app.opensky.android.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextFieldColors
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    accentBorder: Color = LocalSoraPalette.current.line,
    cornerRadius: Dp = 16.dp,
    contentPadding: PaddingValues = PaddingValues(16.dp),
    onClick: (() -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit
) {
    val palette = LocalSoraPalette.current
    val shape = RoundedCornerShape(cornerRadius)
    val baseMod = modifier
        .fillMaxWidth()
        .clip(shape)
        .background(palette.surface)
        .border(BorderStroke(0.5.dp, accentBorder), shape)
    val clickableMod = if (onClick != null) baseMod.clickable(onClick = onClick) else baseMod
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
    val shape = RoundedCornerShape(12.dp)
    val bgColor = when {
        !enabled -> palette.disabledBg
        danger -> palette.stop
        else -> palette.ctaBg
    }
    val txtColor = when {
        !enabled -> palette.textHint
        danger -> Color.White
        else -> palette.ctaInk
    }
    Box(
        modifier = modifier
            .height(48.dp)
            .clip(shape)
            .background(bgColor)
            .clickable(enabled = enabled, onClick = onClick)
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
    val bg = if (selected) accentColor else palette.surfaceSolid
    val borderColor = if (selected) Color.Transparent else palette.line
    val txtColor = when {
        !selected -> palette.textSecondary
        accentColor == palette.ctaBg -> palette.ctaInk
        accentColor == palette.warn -> Color(0xFF111114)
        else -> Color.White
    }
    Box(
        modifier = modifier
            .clip(shape)
            .background(bg)
            .border(0.5.dp, borderColor, shape)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 8.dp),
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
                .padding(3.dp)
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
        cursorColor = palette.textPrimary
    )
}
