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

/**
 * 紧凑型图标操作按钮：用于表格栏、代码块头、卡片角等密集工具栏区域。
 * 基于 MD3 Expressive [IconButton]，统一规整点击水波纹、按压形变、无障碍按钮角色与 32dp 级紧凑触控热区，
 * 避免裸写 `Icon + Modifier.onClick + size(16.dp)`。
 */
@Composable
fun CompactIconButton(
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    containerSize: DpSize = IconButtonDefaults.extraSmallContainerSize(),
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ),
    content: @Composable () -> Unit,
) {
    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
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
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    iconSize: Dp = 16.dp,
    containerSize: DpSize = IconButtonDefaults.extraSmallContainerSize(),
    colors: IconButtonColors = IconButtonDefaults.iconButtonColors(
        contentColor = MaterialTheme.colorScheme.onSurfaceVariant,
    ),
) {
    CompactIconButton(
        onClick = onClick,
        modifier = modifier,
        enabled = enabled,
        containerSize = containerSize,
        colors = colors,
    ) {
        Icon(
            imageVector = icon,
            contentDescription = contentDescription,
            modifier = Modifier.size(iconSize),
        )
    }
}
