package me.rerere.ui.components

import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonColors
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified

/**
 * 紧凑型图标操作按钮：用于表格栏、代码块头、卡片角等工具栏区域。
 * 视觉上采用 MD3 Expressive extra-small 容器（32dp）与紧凑图标（默认 16dp）及按压形变，
 * 同时默认保留 [LocalMinimumInteractiveComponentSize]（48dp）最小触控热区与 [IconButton] 无障碍按钮语义；
 * 如确需在极窄密集行中收紧相邻按钮间距，可通过 [minimumTouchTargetSize] 显式指定下限（不小于视觉容器尺寸）。
 */
@Composable
fun CompactIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerSize: DpSize = IconButtonDefaults.extraSmallContainerSize(),
    minimumTouchTargetSize: Dp = Dp.Unspecified,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ),
    content: @Composable () -> Unit,
) {
    val resolvedMinTouch = if (minimumTouchTargetSize.isSpecified) {
        maxOf(minimumTouchTargetSize, containerSize.width, containerSize.height)
    } else {
        LocalMinimumInteractiveComponentSize.current
    }
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides resolvedMinTouch) {
        IconButton(
            onClick = onClick,
            modifier = modifier.size(containerSize),
            enabled = enabled,
            shapes = IconButtonDefaults.shapes(),
            colors = colors,
            content = content,
        )
    }
}

@Composable
fun CompactIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    iconSize: Dp = 16.dp,
    containerSize: DpSize = IconButtonDefaults.extraSmallContainerSize(),
    minimumTouchTargetSize: Dp = Dp.Unspecified,
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ),
) {
    CompactIconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        containerSize = containerSize,
        minimumTouchTargetSize = minimumTouchTargetSize,
        colors = colors,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}
