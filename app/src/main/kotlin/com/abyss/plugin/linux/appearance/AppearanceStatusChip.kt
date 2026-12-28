package com.abyss.plugin.linux.appearance

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

/**
 * N-APR-001 · 外观同步状态条（诚实边界，D-6）。
 *
 * 三态齐备、零冒称：
 *  - Data →「主壳外观已同步」（宿主身份徽章同名展示）；
 *  - Loading →「外观同步中」（不显示假数据）；
 *  - Error →「未跟随主壳外观（原始主题）」+ 人话错误码（E_APPEARANCE_*）。
 */
@Composable
fun AppearanceStatusChip(client: AppearanceClient, modifier: Modifier = Modifier) {
    val state = client.state
    val (label, container, content) = when (state) {
        is AppearanceUiState.Data -> Triple(
            "主壳外观已同步 · ${state.snapshot.identity.hostLabel}",
            MaterialTheme.colorScheme.primaryContainer,
            MaterialTheme.colorScheme.onPrimaryContainer,
        )
        is AppearanceUiState.Loading -> Triple(
            "外观同步中",
            MaterialTheme.colorScheme.surfaceContainerHigh,
            MaterialTheme.colorScheme.onSurfaceVariant,
        )
        is AppearanceUiState.Error -> Triple(
            "未跟随主壳外观（原始主题）· ${state.code}",
            MaterialTheme.colorScheme.errorContainer,
            MaterialTheme.colorScheme.onErrorContainer,
        )
    }
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(10.dp),
        color = container,
        contentColor = content,
    ) {
        Row(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.size(6.dp))
            Text(
                text = label,
                style = MaterialTheme.typography.labelMedium,
                color = content,
            )
        }
    }
}
