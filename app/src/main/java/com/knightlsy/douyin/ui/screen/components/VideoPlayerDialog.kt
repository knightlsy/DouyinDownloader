package com.knightlsy.douyin.ui.screen.components

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.compose.material3.Player
import androidx.media3.ui.compose.material3.PlayerDefaults
import androidx.media3.ui.compose.material3.buttons.PlayPauseButton
import androidx.media3.ui.compose.material3.indicator.PositionText
import androidx.media3.ui.compose.material3.indicator.ProgressSlider
import androidx.media3.ui.compose.material3.indicator.RemainingDurationText
import com.knightlsy.douyin.ui.theme.BgMotion
import com.knightlsy.douyin.ui.theme.BgRadius
import com.knightlsy.douyin.ui.theme.REDUCED_MOTION_MS
import com.knightlsy.douyin.ui.theme.rememberReducedMotion
import com.knightlsy.douyin.ui.components.pressable
import com.knightlsy.douyin.ui.theme.LocalBgColors
import kotlinx.coroutines.delay

/** 与 VideoRepository.baseHeaders 的 UA 保持一致，避免播放/下载两个链路口径不一。 */
private const val PLAYER_UA =
    "Mozilla/5.0 (Linux; Android 14; Xiaomi 14 Pro) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"

/**
 * §12 materialize 的缩放起点：0.96 → 1.0 的极小形变，让浮层读作「一层材质到达」
 * 而不是一次透明度变化。区间收在 0.94〜1.0 内，再小就是浮夸。
 */
private const val MaterializeScaleFrom = 0.96f

/**
 * 全屏播放器。
 *
 * 两个关键修正：
 *
 * 1. **控制层常驻**。
 *    media3 的 `Player` 把控制层显隐交给内部状态，通过 `centerControls` /
 *    `bottomControls` 的第二个参数 `visible` 传下来。默认状态是「隐」——
 *    要点击画面才出现。用户第一次打开只看到一块画面，什么按钮都没有，
 *    会以为播放器坏了。
 *
 *    这里不再透传 `visible`，直接写死 true：控制层常驻。
 *    代价是画面被按钮挡一点点，但「看得见怎么操作」远比「纯净画面」重要。
 *
 *    顺带说明：网上流传的「设 showControls = true」在这个版本里没有这个参数，
 *    真正的开关就是这两个 lambda 的第二参数。
 *
 * 2. **release 只调一次**。
 *    旧版在 `onDispose` 和关闭按钮里各调了一次 `player.release()`。
 *    ExoPlayer 的 release 是幂等的不会崩，但这种「两处都管生命周期」的写法
 *    一旦将来有人加了暂停恢复逻辑就会踩空。现在统一交给 DisposableEffect。
 *
 * 3. **加了「下载此视频」**。
 *    旧版只能看不能下，想下载得关掉回首页再点一次。这里直接用当前播放地址建任务。
 */
@Composable
fun VideoPlayerDialog(
    videoUrl: String,
    onDownload: (String) -> Unit,
    onDismiss: () -> Unit,
    /**
     * 右上下载键文案。主页是直接建任务（「下载此视频」）；
     * 历史页是跳回主页重新解析，调用方传「重新解析下载」，同名不同义要分开。
     */
    downloadLabel: String = "下载此视频",
) {
    val c = LocalBgColors.current
    val context = LocalContext.current
    // §14 reduced-motion：系统「移除动画」开启时，缩放/位移全部去掉，只留 ≤80ms 透明度
    val reducedMotion = rememberReducedMotion()

    val exoPlayer = remember(videoUrl) {
        // ── 起播优化 ──
        // DefaultLoadControl 默认要缓冲 2500ms 才开播、卡顿后要 5000ms 才恢复。
        // 对抖音这种 15~60 秒的短视频太保守：网络起来的那半秒其实已经够播了。
        // 这里把起播门槛压到 500ms、卡顿恢复压到 1000ms。
        // 权衡：极弱网下可能刚播就转一下圈，但 1 秒就能恢复，比空屏等 2.5 秒好。
        val loadControl = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                2_000,   // minBufferMs
                15_000,  // maxBufferMs
                500,     // bufferForPlaybackMs —— 起播门槛（默认 2500）
                1_000,   // bufferForPlaybackAfterRebufferMs —— 卡顿恢复（默认 5000）
            )
            .build()

        // ── 取流优化 ──
        // 抖音 CDN 按 Referer 判断来源，不带时偶发限速。下载链路早就补了这个头，
        // 播放链路一直漏着 —— 这正是「同一个视频下载很快、预览却慢」的直接原因。
        val httpFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(PLAYER_UA)
            .setDefaultRequestProperties(mapOf("Referer" to "https://www.douyin.com/"))
            .setConnectTimeoutMs(15_000)
            .setReadTimeoutMs(30_000)
            .setAllowCrossProtocolRedirects(true)

        ExoPlayer.Builder(context)
            .setMediaSourceFactory(DefaultMediaSourceFactory(httpFactory))
            .setLoadControl(loadControl)
            .build()
            .apply {
                // 音频焦点（条目 45）：来电/其它 App 播放时自动暂停或压低，
                // 不再和别的声音叠在一起。handleAudioFocus=true 交给 ExoPlayer 管。
                setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(C.USAGE_MEDIA)
                        .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
                        .build(),
                    true,
                )
                setMediaItem(MediaItem.fromUri(videoUrl))
                prepare()
                playWhenReady = true
            }
    }

    // 唯一的释放点
    DisposableEffect(exoPlayer) {
        onDispose { exoPlayer.release() }
    }

    // ── 控制层显隐（必须自己管）──
    // media3 的 Player 只是个布局容器：showControls 默认 false，且它自己不维护状态，
    // 只把值透传给 top/center/bottom 三个 slot（见 1.11.1 源码 PlayerImpl）。
    // 于是只有两种坏结果：
    //   · 写死 true（旧版）→ 三颗按钮永远压在画面正中，全程挡内容
    //   · 直接透传 false   → 永远看不见按钮，用户以为播放器坏了
    // 正确做法是调用方维护「播放中 3 秒自动隐藏 / 暂停立即显示 / 点画面唤出」。
    var isPlaying by remember { mutableStateOf(false) }
    var controlsVisible by remember { mutableStateOf(true) }
    // 播放错误态：本地文件被删/损坏、直链失效时原来只有黑屏无解释
    var playerError by remember(videoUrl) { mutableStateOf<String?>(null) }
    // 倍速（条目 45）：点按循环 1x → 1.25x → 1.5x → 2x → 0.5x
    var playbackSpeed by remember(videoUrl) { mutableStateOf(1f) }

    DisposableEffect(exoPlayer) {
        val listener = object : androidx.media3.common.Player.Listener {
            override fun onIsPlayingChanged(playing: Boolean) { isPlaying = playing }
            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                playerError = "播放失败，文件可能已不存在或已损坏，也可能是播放地址已失效"
            }
        }
        exoPlayer.addListener(listener)
        onDispose { exoPlayer.removeListener(listener) }
    }

    // ── 自动隐藏计时 ──
    // 原来 keyed 在 isPlaying 上：点画面唤出只改 controlsVisible，isPlaying 没变，
    // 这个协程早已结束，计时不会重启 —— 控制层从此常驻不再自动隐藏。
    // 现在 keyed 在 (controlsVisible, isPlaying) 上：任何一次唤出都会重新计时。
    LaunchedEffect(controlsVisible, isPlaying) {
        if (controlsVisible && isPlaying) {
            delay(3_000)
            controlsVisible = false
        }
    }
    // 暂停 / 缓冲 / 播完时立即唤出 —— 这几个时刻用户往往正要操作
    LaunchedEffect(isPlaying) {
        if (!isPlaying) controlsVisible = true
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(
            usePlatformDefaultWidth = false,
            // 全屏到边，内部 safeDrawingPadding 自行避开状态栏/挖孔/导航栏
            decorFitsSystemWindows = false,
        ),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black)
                // safeDrawing 含挖孔（布局审查 L11）：横屏关闭/下载键不进刘海区；
                // 媒体全屏不限宽 640，视频本就该全宽
                .safeDrawingPadding()
                .pointerInput(Unit) {
                    // 点画面切换控制层显隐。
                    // 用 pointerInput 而不是铺一层 clickable：按钮自己会消费点击事件，
                    // Compose 不会再把事件冒泡到父级，所以点播放键不会顺带把控制层收起；
                    // 点空白处才落到这里触发 toggle。
                    detectTapGestures { controlsVisible = !controlsVisible }
                }
        ) {
            Player(
                player = exoPlayer,
                // 错误态隐藏中央/底部控制层（布局审查 L10）：播放键不再从错误
                // 文案背后透出、进度条不与错误块重叠
                showControls = controlsVisible && playerError == null,
                modifier = Modifier.fillMaxSize(),
                centerControls = { p, show ->
                    // 只留播放/暂停。
                    // CenterControls 的五个 slot 全都带默认按钮
                    // （PreviousButton / SeekBackButton / PlayPauseButton / SeekForwardButton / NextButton），
                    // 不传就会把默认按钮画出来，所以其余四个必须显式给空 lambda。
                    // 它内部已有 AnimatedVisibility，这里不用再包动画。
                    PlayerDefaults.CenterControls(
                        player = p,
                        visible = show,
                        modifier = Modifier.fillMaxWidth(),
                        backSecondary = {},
                        back = {},
                        central = { pp -> PlayPauseButton(pp, Modifier.size(64.dp), tint = Color.White) },
                        forward = {},
                        forwardSecondary = {},
                    )
                },
                bottomControls = { p, show ->
                    // ── 底部进度条显隐（§3 可打断 + §12 materialize + §7 空间一致性）──
                    // 显隐由用户点击画面 / 3 秒自动隐藏驱动（§3：用户随时可再点反向打断），
                    // 所以缩放走 spring（animateTo 从当前值续跑，中途反向不跳变）；
                    // 纯透明度保留 tween，但时长取 BgMotion 全局档（进 300 / 出 165）。
                    // §12：materialize, don't just fade —— 只 fade 读不出「一层材质到位」，
                    // 补 0.96→1.0 的极小 scale 一起动；transformOrigin 锚在底边
                    // （§7：控制层贴着屏幕底部出现，就从底边长出来、往底边缩回去）。
                    // §14 reduced-motion：去掉 scale，只留 ≤80ms 的透明度。
                    AnimatedVisibility(
                        visible = show,
                        enter = if (reducedMotion) {
                            fadeIn(tween(REDUCED_MOTION_MS))
                        } else {
                            fadeIn(tween(BgMotion.ENTER_MS)) + scaleIn(
                                initialScale = MaterializeScaleFrom,
                                animationSpec = BgMotion.liquidSpring(),
                                transformOrigin = TransformOrigin(0.5f, 1f),
                            )
                        },
                        exit = if (reducedMotion) {
                            fadeOut(tween(REDUCED_MOTION_MS))
                        } else {
                            // 退出比进入快：stiffness 抬一档（§3：退出快，别拖泥带水）
                            fadeOut(tween(BgMotion.EXIT_MS)) + scaleOut(
                                targetScale = MaterializeScaleFrom,
                                animationSpec = BgMotion.liquidSpring(stiffness = Spring.StiffnessMedium),
                                transformOrigin = TransformOrigin(0.5f, 1f),
                            )
                        },
                    ) {
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            ProgressSlider(
                                player = p,
                                modifier = Modifier.fillMaxWidth(),
                                colors = SliderDefaults.colors(
                                    thumbColor = Color.White,
                                    activeTrackColor = Color.White,
                                    inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                                ),
                            )
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                PositionText(p, Modifier, color = Color.White.copy(alpha = 0.8f))
                                RemainingDurationText(p, Modifier, color = Color.White.copy(alpha = 0.8f))
                            }
                        }
                    }
                },
            )

            // 左上：关闭（始终显示 —— 它是唯一退出路径，
            // 且不挡画面正中，所以不跟控制层一起淡出）
            Box(
                Modifier
                    .align(Alignment.TopStart)
                    .padding(12.dp)
                    // 44dp：和看图器关闭钮保持一致，40 单手点会偏
                    .size(44.dp)
                    // 黑 45% 圆底：白图标压亮画面时不消失（同看图器）
                    .clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.45f))
                    .pressable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    imageVector = Icons.Filled.Close,
                    contentDescription = "关闭",
                    tint = Color.White,
                    modifier = Modifier.size(22.dp),
                )
            }

            // 播放错误覆盖层：说明 + 重试/关闭，不留黑屏猜
            playerError?.let { message ->
                Column(
                    Modifier
                        .align(Alignment.Center)
                        .padding(horizontal = 32.dp)
                        // 半透明底 + 吞点击（布局审查 L10）：错误块区域点按不穿透
                        // 去切换控制层显隐；重试/关闭是子节点，仍可点
                        .clip(RoundedCornerShape(BgRadius.r2))
                        .background(Color.Black.copy(alpha = 0.55f))
                        .pressable(onClick = {}, pressedScale = 1f)
                        .padding(horizontal = 20.dp, vertical = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    Text(
                        text = message,
                        fontSize = 13.sp,
                        color = Color.White.copy(alpha = 0.9f),
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .pressable(onClick = {
                                    playerError = null
                                    exoPlayer.prepare()
                                    exoPlayer.playWhenReady = true
                                })
                                .clip(RoundedCornerShape(50))
                                .background(Color.White)
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("重试", fontSize = 13.sp, fontWeight = FontWeight.Bold, color = Color.Black)
                        }
                        Box(
                            Modifier
                                .heightIn(min = 44.dp)
                                .pressable(onClick = onDismiss)
                                .clip(RoundedCornerShape(50))
                                .background(Color.White.copy(alpha = 0.16f))
                                .padding(horizontal = 16.dp, vertical = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("关闭", fontSize = 13.sp, color = Color.White)
                        }
                    }
                }
            }

            // 左下：倍速。控制层隐藏时不显示，避免常驻挡画面
            if (controlsVisible) {
                Box(
                    Modifier
                        .align(Alignment.BottomStart)
                        .padding(start = 12.dp, bottom = 64.dp)
                        .heightIn(min = 44.dp)
                        .pressable(onClick = {
                            val speeds = listOf(1f, 1.25f, 1.5f, 2f, 0.5f)
                            val next = speeds[(speeds.indexOf(playbackSpeed) + 1) % speeds.size]
                            playbackSpeed = next
                            exoPlayer.setPlaybackSpeed(next)
                        })
                        .clip(RoundedCornerShape(50))
                        .background(Color.White.copy(alpha = 0.16f))
                        .padding(horizontal = 13.dp, vertical = 9.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = if (playbackSpeed == 1f) "倍速 1x"
                        else "倍速 ${playbackSpeed}x",
                        fontFamily = FontFamily.Monospace,
                        fontSize = 10.5.sp,
                        letterSpacing = 1.0.sp,
                        color = Color.White,
                    )
                }
            }

            // 右上：下载当前视频（热区补到 44dp，原来约 30dp 高）
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(12.dp)
                    .heightIn(min = 44.dp)
                    .pressable(onClick = { onDownload(videoUrl) })
                    .clip(RoundedCornerShape(50))
                    .background(Color.White)
                    .padding(horizontal = 13.dp, vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "↓ $downloadLabel",
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.Black,
                )
            }
        }
    }
}
