package cn.edu.xmu.plus.ui.components

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.location.LocationManager
import android.net.Uri
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Backspace
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ErrorOutline
import androidx.compose.material.icons.rounded.LocationOff
import androidx.compose.material.icons.rounded.MyLocation
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LoadingIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.app.ActivityCompat
import androidx.core.location.LocationManagerCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import cn.edu.xmu.plus.data.ActiveRollcall
import cn.edu.xmu.plus.data.LocationFetchResult
import cn.edu.xmu.plus.data.RadarLocationHelper
import cn.edu.xmu.plus.data.RadarPosition
import cn.edu.xmu.plus.network.CheckInApiResult
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun PasscodeCheckInSheet(
    activeRollcalls: List<ActiveRollcall>,
    initialRollcall: ActiveRollcall?,
    isDemoMode: Boolean,
    onRefreshRollcalls: () -> Unit,
    onSubmitPasscode: suspend (Long, String) -> CheckInApiResult,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val haptic = LocalHapticFeedback.current
    val hapticsEnabled = LocalHapticsEnabled.current
    val scope = rememberCoroutineScope()

    val numberRollcalls = remember(activeRollcalls) {
        activeRollcalls.filter { it.type == "number" || it.isNumber }
    }
    var selectedRollcallId by remember(initialRollcall, numberRollcalls) {
        mutableStateOf(
            initialRollcall?.takeIf { it.type == "number" || it.isNumber }?.id
                ?: numberRollcalls.firstOrNull()?.id,
        )
    }
    val activeTarget = remember(selectedRollcallId, numberRollcalls, initialRollcall) {
        numberRollcalls.find { it.id == selectedRollcallId }
            ?: initialRollcall?.takeIf { it.type == "number" || it.isNumber }
            ?: numberRollcalls.firstOrNull()
    }

    LaunchedEffect(Unit) {
        onRefreshRollcalls()
    }

    var digits by remember { mutableStateOf("") }
    var state by remember { mutableStateOf(CheckInUiState.INPUT) }
    var feedbackMessage by remember { mutableStateOf("输入老师公布的 4 位数字签到码") }
    val shakeOffset = remember { Animatable(0f) }

    fun submitCode(code: String) {
        val targetId = activeTarget?.id
        if (targetId == null && !isDemoMode) {
            state = CheckInUiState.ERROR
            feedbackMessage = "当前暂无进行中的数字点名，请刷新后再试"
            digits = ""
            return
        }
        scope.launch {
            state = CheckInUiState.VERIFYING
            feedbackMessage = "正在校验签到码…"
            when (val res = onSubmitPasscode(targetId ?: 0L, code)) {
                is CheckInApiResult.Success -> {
                    state = CheckInUiState.SUCCESS
                    feedbackMessage = res.message
                    if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }

                is CheckInApiResult.Error -> {
                    state = CheckInUiState.ERROR
                    feedbackMessage = res.message
                    if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    val amplitudes = listOf(-18f, 18f, -14f, 14f, -8f, 8f, 0f)
                    for (target in amplitudes) {
                        shakeOffset.animateTo(target, spring(stiffness = Spring.StiffnessHigh))
                    }
                    delay(450)
                    digits = ""
                    state = CheckInUiState.INPUT
                }
            }
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { SheetGrabber() },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.96f),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "密码签到",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = activeTarget?.let { "《${it.courseName}》 · ${it.startedAt}" }
                            ?: if (isDemoMode) "演示模式 · 输入 0000 可体验错误抖动" else "当前暂无进行中的数字点名（可点击刷新）",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                Row {
                    IconButton(onClick = onRefreshRollcalls) {
                        Icon(Icons.Rounded.Refresh, contentDescription = "刷新点名")
                    }
                    IconButton(onClick = onDismiss) {
                        Icon(Icons.Rounded.Close, contentDescription = "关闭")
                    }
                }
            }

            if (numberRollcalls.size > 1) {
                Spacer(modifier = Modifier.height(10.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    numberRollcalls.take(3).forEach { rc ->
                        FilterChip(
                            selected = rc.id == activeTarget?.id,
                            onClick = { selectedRollcallId = rc.id },
                            label = { Text(rc.courseName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            AnimatedContent(
                targetState = state,
                transitionSpec = {
                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.96f)) togetherWith
                        (fadeOut(tween(110)) + scaleOut(targetScale = 0.97f))
                },
                label = "passcodeState",
            ) { uiState ->
                when (uiState) {
                    CheckInUiState.VERIFYING -> {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 36.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            LoadingIndicator(modifier = Modifier.size(56.dp))
                            Spacer(modifier = Modifier.height(14.dp))
                            Text(
                                text = feedbackMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                            )
                        }
                    }

                    CheckInUiState.SUCCESS -> {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(52.dp),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "签到成功",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = feedbackMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Button(onClick = onDismiss) {
                                    Text("完成")
                                }
                            }
                        }
                    }

                    CheckInUiState.INPUT, CheckInUiState.ERROR -> {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Row(
                                modifier = Modifier
                                    .offset { IntOffset(shakeOffset.value.roundToInt(), 0) },
                                horizontalArrangement = Arrangement.spacedBy(12.dp),
                            ) {
                                repeat(4) { index ->
                                    val ch = digits.getOrNull(index)?.toString() ?: ""
                                    val filled = ch.isNotEmpty()
                                    val isCurrent = digits.length == index
                                    val slotScale by animateFloatAsState(
                                        targetValue = if (filled) 1.03f else 1f,
                                        animationSpec = spring(
                                            dampingRatio = Spring.DampingRatioNoBouncy,
                                            stiffness = 860f,
                                        ),
                                        label = "digitPop",
                                    )
                                    Surface(
                                        modifier = Modifier
                                            .size(width = 62.dp, height = 72.dp)
                                            .graphicsLayer {
                                                scaleX = slotScale
                                                scaleY = slotScale
                                            },
                                        shape = RoundedCornerShape(20.dp),
                                        color = when {
                                            uiState == CheckInUiState.ERROR -> MaterialTheme.colorScheme.errorContainer
                                            filled -> MaterialTheme.colorScheme.primaryContainer
                                            else -> MaterialTheme.colorScheme.surfaceContainerLowest
                                        },
                                        border = if (isCurrent || uiState == CheckInUiState.ERROR) {
                                            BorderStroke(
                                                width = 1.5.dp,
                                                color = if (uiState == CheckInUiState.ERROR) {
                                                    MaterialTheme.colorScheme.error
                                                } else {
                                                    MaterialTheme.colorScheme.primary
                                                },
                                            )
                                        } else {
                                            null
                                        },
                                    ) {
                                        Box(contentAlignment = Alignment.Center) {
                                            Text(
                                                text = ch,
                                                style = MaterialTheme.typography.displaySmall.copy(
                                                    fontFeatureSettings = "tnum",
                                                ),
                                                color = if (uiState == CheckInUiState.ERROR) {
                                                    MaterialTheme.colorScheme.onErrorContainer
                                                } else {
                                                    MaterialTheme.colorScheme.onPrimaryContainer
                                                },
                                            )
                                        }
                                    }
                                }
                            }

                            Spacer(modifier = Modifier.height(10.dp))
                            Text(
                                text = feedbackMessage,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (uiState == CheckInUiState.ERROR) {
                                    MaterialTheme.colorScheme.error
                                } else {
                                    MaterialTheme.colorScheme.onSurfaceVariant
                                },
                            )
                            Spacer(modifier = Modifier.height(18.dp))

                            val rows = listOf(
                                listOf("1", "2", "3"),
                                listOf("4", "5", "6"),
                                listOf("7", "8", "9"),
                                listOf("C", "0", "DEL"),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                rows.forEach { row ->
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                                    ) {
                                        row.forEach { key ->
                                            KeypadButton(
                                                key = key,
                                                modifier = Modifier.weight(1f),
                                                onClick = {
                                                    when (key) {
                                                        "C" -> {
                                                            digits = ""
                                                            feedbackMessage = "输入老师公布的 4 位数字签到码"
                                                        }

                                                        "DEL" -> {
                                                            if (digits.isNotEmpty()) {
                                                                digits = digits.dropLast(1)
                                                            }
                                                        }

                                                        else -> {
                                                            if (digits.length < 4) {
                                                                val next = digits + key
                                                                digits = next
                                                                if (next.length == 4) {
                                                                    submitCode(next)
                                                                }
                                                            }
                                                        }
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class CheckInUiState {
    INPUT, VERIFYING, SUCCESS, ERROR
}

@Composable
private fun KeypadButton(
    key: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val isAction = key == "C" || key == "DEL"
    Surface(
        modifier = modifier
            .height(56.dp)
            .bounceClickable(pressedScale = 0.94f, onClick = onClick),
        shape = RoundedCornerShape(18.dp),
        color = if (isAction) {
            MaterialTheme.colorScheme.surfaceContainerHigh
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest
        },
    ) {
        Box(contentAlignment = Alignment.Center) {
            if (key == "DEL") {
                Icon(
                    imageVector = Icons.AutoMirrored.Rounded.Backspace,
                    contentDescription = "删除",
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(20.dp),
                )
            } else {
                Text(
                    text = key,
                    style = MaterialTheme.typography.titleLarge.copy(
                        fontWeight = if (isAction) FontWeight.Medium else FontWeight.SemiBold,
                        fontFeatureSettings = "tnum",
                    ),
                    color = if (isAction) {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    } else {
                        MaterialTheme.colorScheme.onSurface
                    },
                )
            }
        }
    }
}

private enum class RadarCheckInPhase {
    PERMISSION_REQUIRED,
    LOCATION_DISABLED,
    LOCATING,
    SUBMITTING,
    SUCCESS,
    ERROR,
}

private tailrec fun Context.findActivity(): Activity? = when (this) {
    is Activity -> this
    is ContextWrapper -> baseContext.findActivity()
    else -> null
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun RadarCheckInSheet(
    rollcall: ActiveRollcall,
    isDemoMode: Boolean,
    onSubmitRadarCheckIn: suspend (Long, RadarPosition) -> CheckInApiResult,
    onDismiss: () -> Unit,
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val haptic = LocalHapticFeedback.current
    val hapticsEnabled = LocalHapticsEnabled.current
    val scope = rememberCoroutineScope()

    var phase by remember(rollcall.id) { mutableStateOf(RadarCheckInPhase.LOCATING) }
    var statusMessage by remember(rollcall.id) { mutableStateOf("正在准备定位…") }
    var permanentlyDenied by remember(rollcall.id) { mutableStateOf(false) }
    var activeJob by remember(rollcall.id) { mutableStateOf<Job?>(null) }

    fun startRadarCheckIn() {
        activeJob?.cancel()
        activeJob = scope.launch {
            if (!RadarLocationHelper.hasLocationPermission(context)) {
                phase = RadarCheckInPhase.PERMISSION_REQUIRED
                statusMessage = "雷达签到需要获取您的位置信息"
                return@launch
            }

            val positionResult: LocationFetchResult = if (isDemoMode) {
                phase = RadarCheckInPhase.LOCATING
                statusMessage = "正在获取精准位置…"
                delay(450L)
                LocationFetchResult.Success(
                    RadarPosition(
                        latitude = 24.4331,
                        longitude = 118.1004,
                        accuracy = 8.0,
                        provider = "demo",
                    ),
                )
            } else {
                phase = RadarCheckInPhase.LOCATING
                statusMessage = "正在获取当前精准位置…"
                RadarLocationHelper.fetchCurrentPosition(context)
            }

            when (positionResult) {
                is LocationFetchResult.PermissionDenied -> {
                    phase = RadarCheckInPhase.PERMISSION_REQUIRED
                    statusMessage = "雷达签到需要获取您的位置信息"
                }

                is LocationFetchResult.LocationDisabled -> {
                    phase = RadarCheckInPhase.LOCATION_DISABLED
                    statusMessage = "系统定位服务未开启，请开启手机 GPS / 位置信息后重试"
                }

                is LocationFetchResult.Error -> {
                    phase = RadarCheckInPhase.ERROR
                    statusMessage = positionResult.message
                    if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                }

                is LocationFetchResult.Success -> {
                    val pos = positionResult.position
                    val accText = pos.accuracy?.let { "精度 ±${it.roundToInt()}m" } ?: "已定位"
                    phase = RadarCheckInPhase.SUBMITTING
                    statusMessage = "已获取位置（$accText），正在提交签到…"
                    when (val res = onSubmitRadarCheckIn(rollcall.id, pos)) {
                        is CheckInApiResult.Success -> {
                            phase = RadarCheckInPhase.SUCCESS
                            statusMessage = res.message
                            if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }

                        is CheckInApiResult.Error -> {
                            phase = RadarCheckInPhase.ERROR
                            statusMessage = res.message
                            if (hapticsEnabled) haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    }
                }
            }
        }
    }

    val locationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestMultiplePermissions(),
    ) { grants ->
        val granted = grants[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
            grants[Manifest.permission.ACCESS_COARSE_LOCATION] == true ||
            RadarLocationHelper.hasLocationPermission(context)
        if (granted) {
            permanentlyDenied = false
            startRadarCheckIn()
        } else {
            val activity = context.findActivity()
            val canAskAgain = activity != null && (
                ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_FINE_LOCATION) ||
                    ActivityCompat.shouldShowRequestPermissionRationale(activity, Manifest.permission.ACCESS_COARSE_LOCATION)
                )
            permanentlyDenied = !canAskAgain
            phase = RadarCheckInPhase.PERMISSION_REQUIRED
            statusMessage = if (permanentlyDenied) {
                "位置权限已被拒绝且不再提示，请前往系统设置开启位置权限"
            } else {
                "未授予位置权限，无法进行雷达定位签到"
            }
        }
    }

    LaunchedEffect(rollcall.id) {
        if (RadarLocationHelper.hasLocationPermission(context)) {
            startRadarCheckIn()
        } else {
            phase = RadarCheckInPhase.PERMISSION_REQUIRED
            statusMessage = "雷达签到需要获取您的位置信息，请先授权"
            locationPermissionLauncher.launch(
                arrayOf(
                    Manifest.permission.ACCESS_FINE_LOCATION,
                    Manifest.permission.ACCESS_COARSE_LOCATION,
                ),
            )
        }
    }

    DisposableEffect(lifecycleOwner, phase) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                if (phase == RadarCheckInPhase.PERMISSION_REQUIRED &&
                    RadarLocationHelper.hasLocationPermission(context)
                ) {
                    permanentlyDenied = false
                    startRadarCheckIn()
                } else if (phase == RadarCheckInPhase.LOCATION_DISABLED) {
                    val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                    if (lm != null && LocationManagerCompat.isLocationEnabled(lm)) {
                        startRadarCheckIn()
                    }
                }
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        dragHandle = { SheetGrabber() },
        containerColor = MaterialTheme.colorScheme.surfaceContainerLow.copy(alpha = 0.96f),
        shape = RoundedCornerShape(topStart = 28.dp, topEnd = 28.dp),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .navigationBarsPadding()
                .padding(horizontal = 24.dp)
                .padding(bottom = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "雷达签到",
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface,
                    )
                    Text(
                        text = "《${rollcall.courseName}》 · ${rollcall.startedAt}",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                IconButton(onClick = onDismiss) {
                    Icon(Icons.Rounded.Close, contentDescription = "关闭")
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            AnimatedContent(
                targetState = phase,
                transitionSpec = {
                    (fadeIn(tween(150)) + scaleIn(initialScale = 0.96f)) togetherWith
                        (fadeOut(tween(110)) + scaleOut(targetScale = 0.97f))
                },
                label = "radarPhase",
            ) { uiPhase ->
                when (uiPhase) {
                    RadarCheckInPhase.LOCATING, RadarCheckInPhase.SUBMITTING -> {
                        val pulseTransition = rememberInfiniteTransition(label = "radarWave")
                        val waveScale by pulseTransition.animateFloat(
                            initialValue = 0.85f,
                            targetValue = 1.35f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(1100),
                                repeatMode = RepeatMode.Restart,
                            ),
                            label = "waveScale",
                        )
                        val waveAlpha by pulseTransition.animateFloat(
                            initialValue = 0.45f,
                            targetValue = 0f,
                            animationSpec = infiniteRepeatable(
                                animation = tween(1100),
                                repeatMode = RepeatMode.Restart,
                            ),
                            label = "waveAlpha",
                        )
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 24.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier.size(92.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Box(
                                    modifier = Modifier
                                        .size(72.dp)
                                        .graphicsLayer {
                                            scaleX = waveScale
                                            scaleY = waveScale
                                            alpha = waveAlpha
                                        }
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.35f)),
                                )
                                Box(
                                    modifier = Modifier
                                        .size(58.dp)
                                        .clip(CircleShape)
                                        .background(MaterialTheme.colorScheme.primaryContainer),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.MyLocation,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.primary,
                                        modifier = Modifier.size(28.dp),
                                    )
                                }
                            }
                            Spacer(modifier = Modifier.height(14.dp))
                            LoadingIndicator(modifier = Modifier.size(34.dp))
                            Spacer(modifier = Modifier.height(12.dp))
                            Text(
                                text = statusMessage,
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                textAlign = TextAlign.Center,
                            )
                        }
                    }

                    RadarCheckInPhase.PERMISSION_REQUIRED -> {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.MyLocation,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(44.dp),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "需要位置权限",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedButton(onClick = onDismiss) {
                                        Text("取消")
                                    }
                                    Button(
                                        onClick = {
                                            if (permanentlyDenied) {
                                                val intent = Intent(
                                                    Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                                    Uri.fromParts("package", context.packageName, null),
                                                )
                                                runCatching { context.startActivity(intent) }
                                            } else {
                                                locationPermissionLauncher.launch(
                                                    arrayOf(
                                                        Manifest.permission.ACCESS_FINE_LOCATION,
                                                        Manifest.permission.ACCESS_COARSE_LOCATION,
                                                    ),
                                                )
                                            }
                                        },
                                    ) {
                                        Text(if (permanentlyDenied) "前往系统设置" else "授予位置权限")
                                    }
                                }
                            }
                        }
                    }

                    RadarCheckInPhase.LOCATION_DISABLED -> {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.surfaceContainerLowest,
                            border = BorderStroke(0.6.dp, MaterialTheme.colorScheme.outlineVariant),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.LocationOff,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(44.dp),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "系统定位未开启",
                                    style = MaterialTheme.typography.titleMedium,
                                    color = MaterialTheme.colorScheme.onSurface,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    FilledTonalButton(onClick = { startRadarCheckIn() }) {
                                        Text("已开启，重试")
                                    }
                                    Button(
                                        onClick = {
                                            runCatching {
                                                context.startActivity(Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS))
                                            }
                                        },
                                    ) {
                                        Text("开启定位服务")
                                    }
                                }
                            }
                        }
                    }

                    RadarCheckInPhase.SUCCESS -> {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.primaryContainer,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(24.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.CheckCircle,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.primary,
                                    modifier = Modifier.size(52.dp),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "雷达签到成功",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer,
                                )
                                Spacer(modifier = Modifier.height(4.dp))
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.85f),
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(modifier = Modifier.height(16.dp))
                                Button(onClick = onDismiss) {
                                    Text("完成")
                                }
                            }
                        }
                    }

                    RadarCheckInPhase.ERROR -> {
                        Surface(
                            shape = RoundedCornerShape(24.dp),
                            color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.85f),
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(
                                modifier = Modifier.padding(22.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                Icon(
                                    imageVector = Icons.Rounded.ErrorOutline,
                                    contentDescription = null,
                                    tint = MaterialTheme.colorScheme.onErrorContainer,
                                    modifier = Modifier.size(46.dp),
                                )
                                Spacer(modifier = Modifier.height(12.dp))
                                Text(
                                    text = "雷达签到未通过",
                                    style = MaterialTheme.typography.titleLarge,
                                    color = MaterialTheme.colorScheme.onErrorContainer,
                                )
                                Spacer(modifier = Modifier.height(6.dp))
                                Text(
                                    text = statusMessage,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onErrorContainer.copy(alpha = 0.9f),
                                    textAlign = TextAlign.Center,
                                )
                                Spacer(modifier = Modifier.height(18.dp))
                                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                    OutlinedButton(onClick = onDismiss) {
                                        Text("关闭")
                                    }
                                    Button(onClick = { startRadarCheckIn() }) {
                                        Text("重新定位并签到")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}
