package com.example.batteryprobe.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsBottomHeight
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.BarChart
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Shield
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.batteryprobe.MainViewModel
import com.example.batteryprobe.model.BatterySnapshot
import com.example.batteryprobe.model.UnlockOutcome
import com.example.batteryprobe.model.UnlockState
import com.example.batteryprobe.ui.theme.AppColor

private val CardShape = RoundedCornerShape(24.dp)
private val InnerShape = RoundedCornerShape(14.dp)
private val PillShape = RoundedCornerShape(50)

@Composable
fun AppScreen(vm: MainViewModel) {
    val rootReady by vm.rootReady.collectAsState()
    val snapshot by vm.snapshot.collectAsState()
    val unlock by vm.unlock.collectAsState()
    val busy by vm.busy.collectAsState()
    val outcome by vm.lastOutcome.collectAsState()
    val log by vm.log.collectAsState()

    Box(Modifier.fillMaxSize().background(AppColor.BgDeep)) {
        Atmosphere()

        Column(
            modifier = Modifier
                .fillMaxSize()
                .windowInsetsPadding(
                    WindowInsets.systemBars.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal)
                )
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 22.dp),
        ) {
            Spacer(Modifier.height(6.dp))
            Header(busy = busy, onRefresh = { vm.refreshAll() })

            Spacer(Modifier.height(6.dp))
            BatteryRing(percent = snapshot.capacityPct)

            Spacer(Modifier.height(12.dp))
            RootPill(rootReady = rootReady, busy = busy, onRequest = { vm.requestRoot() })

            Spacer(Modifier.height(18.dp))
            BatteryCard(snapshot = snapshot)

            Spacer(Modifier.height(12.dp))
            UnlockCard(
                unlock = unlock,
                rootReady = rootReady,
                busy = busy,
                outcome = outcome,
                log = log,
                vm = vm,
            )

            Spacer(Modifier.height(14.dp))
            Footnote()

            Spacer(Modifier.height(20.dp))
            Spacer(Modifier.windowInsetsBottomHeight(WindowInsets.navigationBars))
        }
    }
}

/* ------------------------------------------------------------------ 背景 */

/** 深空底 + 三处柔光，模拟渲染图里的蓝紫氛围 */
@Composable
private fun Atmosphere() {
    Canvas(Modifier.fillMaxSize()) {
        drawRect(
            Brush.verticalGradient(
                0f to AppColor.BgTop,
                0.35f to Color(0xFF0A0D18),
                1f to AppColor.BgDeep,
            )
        )
        // 顶部中央的蓝光
        drawRect(
            Brush.radialGradient(
                colors = listOf(AppColor.GlowBlue.copy(alpha = 0.42f), Color.Transparent),
                center = Offset(size.width * 0.5f, size.height * 0.02f),
                radius = size.width * 0.95f,
            )
        )
        // 右中偏下的紫光
        drawRect(
            Brush.radialGradient(
                colors = listOf(AppColor.GlowViolet.copy(alpha = 0.28f), Color.Transparent),
                center = Offset(size.width * 1.02f, size.height * 0.30f),
                radius = size.width * 0.78f,
            )
        )
        // 左下的一点蓝光
        drawRect(
            Brush.radialGradient(
                colors = listOf(Color(0xFF1D4ED8).copy(alpha = 0.20f), Color.Transparent),
                center = Offset(size.width * 0.02f, size.height * 0.94f),
                radius = size.width * 0.85f,
            )
        )
    }
}

/* ------------------------------------------------------------------ 顶栏 */

@Composable
private fun Header(busy: Boolean, onRefresh: () -> Unit) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(
            imageVector = Icons.Filled.Bolt,
            contentDescription = null,
            tint = AppColor.Cyan,
            modifier = Modifier.size(24.dp),
        )
        Spacer(Modifier.width(8.dp))
        Text(
            text = "电池容量解锁",
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold,
            color = AppColor.TextPrimary,
            letterSpacing = 0.2.sp,
        )

        Spacer(Modifier.weight(1f))

        Row(
            modifier = Modifier
                .clip(PillShape)
                .background(AppColor.PillBg)
                .border(1.dp, AppColor.PillBorder, PillShape)
                .clickable(enabled = !busy, onClick = onRefresh)
                .padding(horizontal = 14.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(14.dp),
                    strokeWidth = 1.6.dp,
                    color = AppColor.TextBody,
                )
            } else {
                Icon(
                    imageVector = Icons.Filled.Refresh,
                    contentDescription = null,
                    tint = AppColor.TextBody,
                    modifier = Modifier.size(15.dp),
                )
            }
            Spacer(Modifier.width(6.dp))
            Text("刷新", fontSize = 13.sp, color = AppColor.TextBody, fontWeight = FontWeight.Medium)
        }
    }
}

/* ------------------------------------------------------------------ 电量环 */

@Composable
private fun BatteryRing(percent: Int?) {
    val target = (percent ?: 0).coerceIn(0, 100) / 100f
    val animated by animateFloatAsState(
        targetValue = target,
        animationSpec = tween(durationMillis = 900, easing = FastOutSlowInEasing),
        label = "batteryPercent",
    )
    val strokeWidth = 14.dp

    Box(
        modifier = Modifier.fillMaxWidth().height(214.dp),
        contentAlignment = Alignment.Center,
    ) {
        // 环背后的柔光
        Box(
            Modifier
                .size(228.dp)
                .background(
                    Brush.radialGradient(
                        listOf(
                            Color(0xFF4C6BFF).copy(alpha = 0.16f),
                            AppColor.Violet.copy(alpha = 0.10f),
                            Color.Transparent,
                        )
                    ),
                    CircleShape,
                )
        )

        Canvas(Modifier.size(204.dp)) {
            val s = strokeWidth.toPx()
            val topLeft = Offset(s / 2f, s / 2f)
            val arcSize = Size(size.width - s, size.height - s)

            // 轨道
            drawArc(
                color = Color(0x12FFFFFF),
                startAngle = 0f,
                sweepAngle = 360f,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = s, cap = StrokeCap.Round),
            )

            // 进度：从 6 点钟方向顺时针（0° = 3 点 → 0.25 = 6 点）
            drawArc(
                brush = Brush.sweepGradient(
                    0.00f to AppColor.Magenta,
                    0.24f to AppColor.Blue,
                    0.50f to Color(0xFF4FC3F7),
                    0.74f to AppColor.Violet,
                    1.00f to AppColor.Magenta,
                ),
                startAngle = 90f,
                sweepAngle = 360f * animated,
                useCenter = false,
                topLeft = topLeft,
                size = arcSize,
                style = Stroke(width = s, cap = StrokeCap.Round),
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Row(verticalAlignment = Alignment.Bottom) {
                Text(
                    text = percent?.toString() ?: "—",
                    fontSize = if (percent != null) 60.sp else 44.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White,
                    letterSpacing = (-2).sp,
                )
                Text(
                    text = "%",
                    fontSize = 26.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = Color.White,
                    letterSpacing = (-1).sp,
                    modifier = Modifier.padding(bottom = 10.dp, start = 1.dp),
                )
            }
            Spacer(Modifier.height(2.dp))
            Text(
                text = "电量",
                fontSize = 13.sp,
                color = Color(0xFF9AA4B8),
                letterSpacing = 3.sp,
            )
        }
    }
}

/* ------------------------------------------------------------------ Root 药丸 */

@Composable
private fun RootPill(rootReady: Boolean, busy: Boolean, onRequest: () -> Unit) {
    val bg = if (rootReady) AppColor.GreenCard else AppColor.AmberCard
    val border = if (rootReady) AppColor.Green.copy(alpha = 0.18f) else AppColor.Amber.copy(alpha = 0.22f)
    val accent = if (rootReady) AppColor.Green else AppColor.Amber

    Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) {
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(20.dp))
                .background(bg)
                .border(1.dp, border, RoundedCornerShape(20.dp))
                .clickable(enabled = !rootReady && !busy, onClick = onRequest)
                .padding(horizontal = 18.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy && !rootReady) {
                CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp, color = accent)
            } else {
                Icon(
                    imageVector = if (rootReady) Icons.Filled.CheckCircle else Icons.Filled.Cancel,
                    contentDescription = null,
                    tint = accent,
                    modifier = Modifier.size(16.dp),
                )
            }
            Spacer(Modifier.width(7.dp))
            Text(
                text = if (rootReady) "Root 已解锁" else "需要 Root 权限",
                fontSize = 14.sp,
                fontWeight = FontWeight.Bold,
                color = accent,
            )
        }
    }
}

/* ------------------------------------------------------------------ 电池状态 */

@Composable
private fun BatteryCard(snapshot: BatterySnapshot) {

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(CardShape)
            .background(AppColor.Card)
            .border(1.dp, AppColor.CardBorder, CardShape)
            .padding(start = 18.dp, end = 18.dp, top = 18.dp, bottom = 18.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                imageVector = Icons.Filled.BarChart,
                contentDescription = null,
                tint = Color(0xFF6E8BE8),
                modifier = Modifier.size(17.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = "电池状态",
                fontSize = 15.sp,
                fontWeight = FontWeight.Bold,
                color = AppColor.TextPrimary,
                letterSpacing = 0.2.sp,
            )
        }

        Spacer(Modifier.height(18.dp))

        Row(Modifier.fillMaxWidth()) {
            MetricCell(
                label = "电压",
                value = snapshot.voltageMv?.let { "$it mV" } ?: "—",
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "循环",
                value = snapshot.cycleCount?.toString() ?: "—",
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "设计容量",
                value = snapshot.designMah?.let { "$it mAh" } ?: "—",
                modifier = Modifier.weight(1f),
            )
        }

        Spacer(Modifier.height(20.dp))

        Row(Modifier.fillMaxWidth()) {
            MetricCell(
                label = "满充容量",
                value = snapshot.fullMah?.let { "$it mAh" } ?: "—",
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "健康度",
                value = snapshot.healthPct?.let { "%.1f%%".format(it) } ?: "—",
                modifier = Modifier.weight(1f),
            )
            MetricCell(
                label = "温度",
                value = snapshot.temperatureC?.let { "$it °C" } ?: "—",
                modifier = Modifier.weight(1f),
            )
        }
    }
}

@Composable
private fun MetricCell(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text(
            text = label,
            fontSize = 12.sp,
            color = AppColor.TextSecondary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(7.dp))
        Text(
            text = value,
            fontSize = 16.sp,
            fontWeight = FontWeight.Bold,
            color = AppColor.TextPrimary,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            letterSpacing = (-0.2).sp,
        )
    }
}

/* ------------------------------------------------------------------ 解锁开关 */

@Composable
private fun UnlockCard(
    unlock: UnlockState,
    rootReady: Boolean,
    busy: Boolean,
    outcome: UnlockOutcome?,
    log: String,
    vm: MainViewModel,
) {
    var showConfirm by remember { mutableStateOf(false) }
    var expanded by remember { mutableStateOf(false) }

    // 循环计数被改小 = 已开启。重启后若电量计把计数写回真实值，开关会自动回到关闭。
    val enabled = unlock.cyclePatched
    val shape = RoundedCornerShape(20.dp)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(shape)
            .background(AppColor.Card)
            .border(1.dp, AppColor.CardBorder, shape)
            .clickable { expanded = !expanded }
            .padding(horizontal = 14.dp, vertical = 14.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            // 左侧渐变徽标
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(InnerShape)
                    .background(
                        Brush.linearGradient(
                            listOf(Color(0xFF8B5CF6), Color(0xFF4C7CF7)),
                        )
                    ),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Shield,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
                Icon(
                    imageVector = Icons.Filled.Bolt,
                    contentDescription = null,
                    tint = Color(0xFF6D4BF0),
                    modifier = Modifier.size(10.dp),
                )
            }

            Spacer(Modifier.width(12.dp))

            Column(Modifier.weight(1f)) {
                Text(
                    text = "解除电池锁容",
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.Bold,
                    color = AppColor.TextPrimary,
                    letterSpacing = 0.2.sp,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = buildAnnotatedString {
                        withStyle(
                            SpanStyle(
                                color = if (enabled) AppColor.VioletSoft else AppColor.TextSecondary,
                                fontWeight = FontWeight.Medium,
                            )
                        ) {
                            append(if (enabled) "已开启" else "已关闭")
                        }
                        append(
                            if (enabled) " · 循环 ${unlock.cycleTarget} 次 · 按第 1 档充电"
                            else " · 按原厂循环档位降压"
                        )
                    },
                    fontSize = 11.5.sp,
                    color = AppColor.TextSecondary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.width(10.dp))

            if (busy) {
                CircularProgressIndicator(
                    modifier = Modifier.size(26.dp).padding(end = 4.dp),
                    strokeWidth = 2.5.dp,
                    color = AppColor.Violet,
                )
            } else {
                Switch(
                    checked = enabled,
                    onCheckedChange = { on ->
                        if (on) showConfirm = true else vm.setUnlock(false)
                    },
                    enabled = rootReady && unlock.supported,
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.White,
                        checkedTrackColor = Color(0xFF7C5CFA),
                        checkedBorderColor = Color.Transparent,
                        uncheckedThumbColor = Color(0xFF97A1B6),
                        uncheckedTrackColor = Color(0xFF262E42),
                        uncheckedBorderColor = Color.Transparent,
                        disabledCheckedTrackColor = Color(0xFF7C5CFA).copy(alpha = 0.4f),
                        disabledUncheckedTrackColor = Color(0xFF262E42).copy(alpha = 0.5f),
                    ),
                )
            }
        }

        // 点卡片任意处展开：档位、截止电压、备份、运行日志
        Column(Modifier.animateContentSize()) {
            if (expanded) {
                Spacer(Modifier.height(12.dp))
                HorizontalDivider(color = Color(0x0FFFFFFF))
                Spacer(Modifier.height(10.dp))

                if (!unlock.supported) {
                    Text(
                        text = unlock.note.ifBlank { "未检测到本机型的电池策略配置" },
                        fontSize = 11.5.sp,
                        color = AppColor.Red,
                    )
                } else {
                    DetailRow("循环档位", "第 ${unlock.slotIndex} / ${unlock.slots} 档（${unlock.slotRange} 次）")
                    DetailRow(
                        label = "循环次数",
                        value = buildString {
                            append(unlock.cycleCount?.toString() ?: "—")
                            val orig = unlock.cycleOriginal
                            if (orig != null && unlock.cycleCount != null && orig != unlock.cycleCount) {
                                append("（原 $orig）")
                            }
                        },
                        valueColor = if (unlock.cyclePatched) AppColor.VioletSoft else Color.Unspecified,
                    )
                    DetailRow(
                        label = "满充截止",
                        value = buildString {
                            append(unlock.factoryVterm?.let { "$it mV" } ?: "—")
                            val gain = unlock.gainMv
                            if (gain != null && gain > 0) append("  →  ${unlock.unlockedVterm} mV  (+$gain)")
                        },
                    )
                    DetailRow("温度窗口", unlock.tempRange.ifBlank { "—" })
                    DetailRow("配置路径", unlock.targetPath.ifBlank { "—" }, mono = true)
                    DetailRow(
                        label = "循环原值",
                        value = if (unlock.cycleBackupReady) "已备份（关闭开关即写回）" else "尚未备份（开启时自动生成）",
                        valueColor = if (unlock.cycleBackupReady) AppColor.Green else AppColor.TextSecondary,
                    )
                    if (unlock.staleMount) {
                        DetailRow(
                            label = "旧版挂载",
                            value = "检测到 v1.0.0 的载荷挂载，开启/关闭时会自动清除",
                            valueColor = AppColor.Amber,
                        )
                    }
                }

                if (outcome != null) {
                    Spacer(Modifier.height(6.dp))
                    Text(
                        text = (if (outcome.ok) "✓ " else "✗ ") + outcome.title,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = if (outcome.ok) AppColor.Green else AppColor.Red,
                    )
                }

                Spacer(Modifier.height(12.dp))
                LogBlock(log, busy, vm)
            }
        }
    }

    if (showConfirm) {
        AlertDialog(
            onDismissRequest = { showConfirm = false },
            containerColor = Color(0xFF161C2B),
            titleContentColor = AppColor.TextPrimary,
            textContentColor = AppColor.TextSecondary,
            title = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        imageVector = Icons.Filled.Warning,
                        contentDescription = null,
                        tint = AppColor.Amber,
                        modifier = Modifier.size(18.dp),
                    )
                    Spacer(Modifier.width(8.dp))
                    Text("免责声明", fontWeight = FontWeight.Bold, fontSize = 17.sp)
                }
            },
            text = {
                Column {
                    // 免责声明
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color(0x24FF5A5A))
                            .border(1.dp, Color(0x3DFF7A7A), RoundedCornerShape(12.dp))
                            .padding(horizontal = 12.dp, vertical = 11.dp),
                    ) {
                        Text(
                            text = "开启解锁电池锁容会改写电量计的循环次数记录，可能带来未知风险，本软件不承担任何责任。",
                            fontSize = 12.5.sp,
                            lineHeight = 19.sp,
                            color = Color(0xFFFFB3B3),
                        )
                    }

                    Spacer(Modifier.height(14.dp))
                    Text(
                        text = "将执行的操作",
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        color = AppColor.TextSecondary,
                    )
                    Spacer(Modifier.height(6.dp))
                    Text(
                        "· 把电量计里的循环次数写成 ${unlock.cycleTarget} 次（当前 ${unlock.cycleCount ?: "—"} 次），" +
                            "系统显示与充电策略一起回到新电池第 1 档\n" +
                            "· 满充截止电压随之抬到第 1 档水平" +
                            (unlock.gainMv?.let { "（当前 +$it mV）" } ?: "") + "\n" +
                            "· 配置文件（/odm）一个字都不改，只写电量计；原值自动备份，关闭开关即写回\n" +
                            "· 充得更满会让电芯老化略快，这是化学层面无法避免的代价",
                        fontSize = 12.5.sp,
                        lineHeight = 19.5.sp,
                        color = AppColor.TextBody,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = { showConfirm = false; vm.setUnlock(true) }) {
                    Text("我已知晓并开启", color = AppColor.Red, fontWeight = FontWeight.Bold)
                }
            },
            dismissButton = {
                TextButton(onClick = { showConfirm = false }) {
                    Text("取消", color = AppColor.TextSecondary)
                }
            },
        )
    }
}

/* ------------------------------------------------------------------ 通用小组件 */

@Composable
private fun DetailRow(
    label: String,
    value: String,
    mono: Boolean = false,
    valueColor: Color = Color.Unspecified,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(vertical = 3.5.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Text(
            text = label,
            fontSize = 11.5.sp,
            color = AppColor.TextSecondary,
            modifier = Modifier.width(74.dp),
        )
        Text(
            text = value,
            fontSize = 11.5.sp,
            fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default,
            color = if (valueColor == Color.Unspecified) AppColor.TextBody else valueColor,
            modifier = Modifier.weight(1f),
            textAlign = TextAlign.End,
        )
    }
}

@Composable
private fun LogBlock(log: String, busy: Boolean, vm: MainViewModel) {
    val context = LocalContext.current
    var copied by remember { mutableStateOf(false) }
    LaunchedEffect(copied) {
        if (copied) {
            kotlinx.coroutines.delay(1500)
            copied = false
        }
    }
    val scroll = rememberScrollState()
    LaunchedEffect(log) { scroll.animateScrollTo(scroll.maxValue) }

    Column {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text("运行日志", fontSize = 11.5.sp, fontWeight = FontWeight.Bold, color = AppColor.TextSecondary)
            Spacer(Modifier.weight(1f))
            MiniTextButton(if (copied) "已复制" else "复制", enabled = log.isNotBlank()) {
                val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
                cm?.setPrimaryClip(ClipData.newPlainText("电池解锁日志", log))
                copied = true
            }
            Spacer(Modifier.width(6.dp))
            MiniTextButton("清空", enabled = log.isNotBlank() && !busy) { vm.clearLog() }
        }
        Spacer(Modifier.height(7.dp))
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(150.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(AppColor.CardInner)
                .border(1.dp, Color(0x0AFFFFFF), RoundedCornerShape(12.dp))
                .padding(10.dp),
        ) {
            Text(
                text = log.ifBlank { "暂无日志" },
                fontSize = 10.5.sp,
                lineHeight = 15.sp,
                fontFamily = FontFamily.Monospace,
                color = Color(0xFF7E8CA3),
                modifier = Modifier.verticalScroll(scroll),
            )
        }
    }
}

@Composable
private fun MiniTextButton(text: String, enabled: Boolean, onClick: () -> Unit) {
    Box(
        modifier = Modifier
            .clip(RoundedCornerShape(50))
            .background(Color(0x0FFFFFFF))
            .clickable(enabled = enabled, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
    ) {
        Text(
            text = text,
            fontSize = 11.sp,
            color = if (enabled) AppColor.TextBody else AppColor.TextTertiary,
        )
    }
}

@Composable
private fun Footnote() {
    Text(
        text = "免责声明：开启解锁电池锁容会改写电量计的循环次数记录，可能带来未知风险，本软件不承担任何责任。",
        fontSize = 11.sp,
        lineHeight = 16.sp,
        color = Color(0xFFBFC5D1),
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
    )
}
