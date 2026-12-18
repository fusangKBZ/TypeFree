package com.typefree.ime.ui.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.typefree.ime.TypeFreeApp
import com.typefree.ime.i18n.tr
import com.typefree.ime.ime.engine.Flypy14Timing
import com.typefree.rime.NeuralRerankerBridge

@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun Flypy14TimingPanel(
    refreshTick: Int = 0,
    modifier: Modifier = Modifier
) {
    val lifecycleOwner = LocalLifecycleOwner.current
    val app = LocalContext.current.applicationContext as? TypeFreeApp
    var expanded by rememberSaveable { mutableStateOf(false) }
    var timingEnabled by remember { mutableStateOf(Flypy14Timing.enabled) }
    var summaryText by remember { mutableStateOf(Flypy14Timing.summary()) }
    var instantEnabled by remember {
        mutableStateOf(app?.rimeInputEngine?.flypy14InstantEnabled ?: true)
    }
    var prefixReuseEnabled by remember {
        mutableStateOf(NeuralRerankerBridge.flypy14PrefixReuseEnabled)
    }

    fun refreshSnapshot() {
        timingEnabled = Flypy14Timing.enabled
        summaryText = Flypy14Timing.summary()
        instantEnabled = app?.rimeInputEngine?.flypy14InstantEnabled ?: true
        prefixReuseEnabled = NeuralRerankerBridge.flypy14PrefixReuseEnabled
    }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshSnapshot()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(refreshTick, expanded) {
        refreshSnapshot()
    }

    Column(
        modifier = modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(10.dp))
                .clickable { expanded = !expanded }
                .padding(vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(
                modifier = Modifier
                    .weight(1f)
                    .padding(end = 10.dp),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Text(
                    text = tr("输入时序诊断", "Input Timing Diagnostics", "輸入時序診斷"),
                    style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = if (timingEnabled) {
                        tr(
                            "已开启 · 仅本次进程汇总次数与耗时",
                            "Enabled · Counts & timings for this process",
                            "已開啟 · 僅本次行程彙總次數與耗時"
                        )
                    } else {
                        tr(
                            "默认关闭 · 仅本次进程，不采集输入内容",
                            "Off by default · Process-only, no text recorded",
                            "預設關閉 · 僅本次行程，不採集輸入內容"
                        )
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = if (expanded) {
                    tr("收起 ▲", "Hide ▲", "收起 ▲")
                } else {
                    tr("展开 ▼", "Show ▼", "展開 ▼")
                },
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        AnimatedVisibility(visible = expanded) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                TimingToggleRow(
                    title = tr("开启本次进程采集", "Enable for this process", "開啟本次行程採集"),
                    subtitle = tr(
                        "仅本次进程生效，只汇总次数和耗时；不含输入内容，无痕和密码框不采集，关闭即清空。",
                        "In-memory for this process only. Aggregates counts and timings only; no input text, incognito, or password fields are recorded. Turning off clears data.",
                        "僅本次行程生效，只彙總次數和耗時；不含輸入內容，無痕和密碼框不採集，關閉即清空。"
                    ),
                    checked = timingEnabled,
                    onCheckedChange = { checked ->
                        Flypy14Timing.setEnabled(checked)
                        if (!checked) {
                            Flypy14Timing.reset()
                        }
                        refreshSnapshot()
                    }
                )

                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.45f),
                    border = BorderStroke(
                        width = 1.dp,
                        color = MaterialTheme.colorScheme.outline.copy(alpha = 0.25f)
                    )
                ) {
                    Text(
                        text = summaryText.ifBlank {
                            tr("暂无当前统计", "No current stats", "暫無目前統計")
                        },
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                        lineHeight = 18.sp,
                        color = if (summaryText.isNotBlank()) {
                            MaterialTheme.colorScheme.onSurface
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        },
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp)
                    )
                }

                FlowRow(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    OutlinedButton(
                        onClick = { refreshSnapshot() },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = tr("刷新", "Refresh", "重新整理"),
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            Flypy14Timing.reset()
                            refreshSnapshot()
                        },
                        contentPadding = PaddingValues(horizontal = 12.dp, vertical = 4.dp)
                    ) {
                        Text(
                            text = tr("清空", "Clear", "清空"),
                            fontSize = 12.sp,
                            maxLines = 1
                        )
                    }
                }

                Text(
                    text = tr(
                        "提示：统计仅反映真实时序与提交计数；首选提交不等于正确率，不估算或虚构准确率。",
                        "Note: Stats reflect actual timing and commit counts only. First-candidate commits do not equal accuracy; no accuracy is estimated.",
                        "提示：統計僅反映真實時序與提交計數；首選提交不等於正確率，不估算或虛構正確率。"
                    ),
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    lineHeight = 16.sp
                )

                HorizontalDivider(
                    color = MaterialTheme.colorScheme.outline.copy(alpha = 0.2f)
                )

                Text(
                    text = tr(
                        "A/B 回滚开关（仅本进程，默认开启，重启恢复）",
                        "A/B Rollback Switches (Process-only, on by default, resets on restart)",
                        "A/B 回滾開關（僅本行程，預設開啟，重啟恢復）"
                    ),
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )

                TimingToggleRow(
                    title = tr("即时单字排序", "Instant Single-Char Ranking", "即時單字排序"),
                    subtitle = tr(
                        "仅本次进程生效，默认开启，重启后恢复；可独立于诊断开关直接切换。",
                        "Process-only, on by default, resets on restart. Works independently of diagnostics.",
                        "僅本次行程生效，預設開啟，重啟後恢復；可獨立於診斷開關直接切換。"
                    ),
                    checked = instantEnabled,
                    onCheckedChange = { checked ->
                        app?.rimeInputEngine?.flypy14InstantEnabled = checked
                        refreshSnapshot()
                    }
                )

                TimingToggleRow(
                    title = tr("前文增量复用", "Incremental Prefix Reuse", "前文增量復用"),
                    subtitle = tr(
                        "仅本次进程生效，默认开启，重启后恢复；可独立于诊断开关直接切换。",
                        "Process-only, on by default, resets on restart. Works independently of diagnostics.",
                        "僅本次行程生效，預設開啟，重啟後恢復；可獨立於診斷開關直接切換。"
                    ),
                    checked = prefixReuseEnabled,
                    onCheckedChange = { checked ->
                        NeuralRerankerBridge.setFlypy14PrefixReuse(checked)
                        refreshSnapshot()
                    }
                )
            }
        }
    }
}

@Composable
private fun TimingToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Column(
            modifier = Modifier
                .weight(1f)
                .padding(end = 12.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyMedium,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                lineHeight = 17.sp
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange
        )
    }
}
