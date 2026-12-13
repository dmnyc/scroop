package com.scroop.app.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Fill
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.translate
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random

/** Official Scruple brand colors derived from https://scruple.money/favicon.svg. */
val ScrupleGreen = Color(0xFF78A47B)
val ScrupleGreenBright = Color(0xFF9CD4A0)
val ScrupleGreenLight = Color(0xFFC8F0CB)
val ScrupleGreenDark = Color(0xFF4B754E)

/** High-contrast Scruple accent tuned for the current light or dark theme surface. */
@Composable
fun scrupleAccentColor(): Color =
    if (MaterialTheme.colorScheme.surface.luminance() < 0.5f) ScrupleGreenBright else ScrupleGreenDark

/**
 * In-flight glow pulse for the `℈` Scruple symbol while a tip is being locked and published.
 * Mirrors [LightningAnimation] (0.9s sinusoidal white-core glow with three breathing halos)
 * so tipping feels native alongside Lightning zaps.
 */
@Composable
internal fun ScruplePulseAnimation(modifier: Modifier = Modifier) {
    val glowColor = ScrupleGreenBright
    val coreGlowColor = ScrupleGreen
    val density = LocalDensity.current
    val transition = rememberInfiniteTransition(label = "scruple-pulse")

    val sineAngle by transition.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * Math.PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 900, easing = LinearEasing)
        ),
        label = "scruple-sine"
    )

    val s = sin(sineAngle.toDouble()).toFloat()
    val phase = (s + 1f) / 2f
    val iconScale = 1.0f + 0.10f * s

    val verticalOffsetPx = with(density) { (-0.5f * s).dp.toPx() }
    val innerStrokePx = with(density) { 1.5.dp.toPx() }
    val medStrokePx = with(density) { (4f + 3f * phase).dp.toPx() }
    val outerStrokePx = with(density) { (8f + 6f * phase).dp.toPx() }

    Canvas(modifier = modifier) {
        translate(top = verticalOffsetPx) {
            val path = icScruplePath(size.width, size.height, iconScale)

            // Outer breathing halo
            drawPath(
                path = path,
                color = glowColor.copy(alpha = 0.30f + 0.50f * phase),
                style = Stroke(width = outerStrokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // Medium breathing glow
            drawPath(
                path = path,
                color = glowColor.copy(alpha = 0.55f + 0.45f * phase),
                style = Stroke(width = medStrokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // Inner tight halo
            drawPath(
                path = path,
                color = coreGlowColor.copy(alpha = 0.95f),
                style = Stroke(width = innerStrokePx, cap = StrokeCap.Round, join = StrokeJoin.Round)
            )
            // Luminous white core
            drawPath(path = path, color = Color.White)
        }
    }
}

/**
 * Punchy radial burst anchored right over the `℈` button when a Scruple tip succeeds.
 * Matches [ZapBurstEffect]'s 1100ms FastOutSlowIn choreography: bright center radial flash,
 * crisp expanding shockwave ring, miniature `℈` symbols bursting outward, and fast sparks.
 */
@Composable
fun ScrupleBurstEffect(
    isActive: Boolean,
    modifier: Modifier = Modifier,
    soundEnabled: Boolean = true
) {
    val context = LocalContext.current
    val chimeSound = remember { NotifBlipSound(context) }

    DisposableEffect(Unit) {
        onDispose { chimeSound.release() }
    }

    var symbols by remember { mutableStateOf<List<ScrupleParticle>>(emptyList()) }
    var sparks by remember { mutableStateOf<List<ScrupleSpark>>(emptyList()) }
    val progress = remember { Animatable(0f) }

    if (!isActive && progress.value <= 0f) return

    LaunchedEffect(isActive) {
        if (!isActive) return@LaunchedEffect

        val rng = Random(System.nanoTime())
        symbols = generateScrupleParticles(rng)
        sparks = generateScrupleSparks(rng)
        if (soundEnabled) chimeSound.play()

        progress.snapTo(0f)
        progress.animateTo(1f, animationSpec = tween(1100, easing = FastOutSlowInEasing))
        progress.snapTo(0f)
    }

    Canvas(modifier = modifier.fillMaxSize()) {
        val p = progress.value
        if (p <= 0f) return@Canvas

        val cx = size.width / 2f
        val cy = size.height / 2f

        // 1. Bright center flash (0..25%)
        if (p < 0.25f) {
            val flashP = p / 0.25f
            val flashAlpha = (1f - flashP) * 0.72f
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.White.copy(alpha = flashAlpha),
                        ScrupleGreenLight.copy(alpha = flashAlpha * 0.7f),
                        ScrupleGreen.copy(alpha = flashAlpha * 0.45f),
                        Color.Transparent
                    ),
                    center = Offset(cx, cy),
                    radius = size.minDimension * 0.42f * (0.5f + flashP * 0.5f)
                ),
                radius = size.minDimension * 0.42f
            )
        }

        // 2. Expanding shockwave ring (0..50%)
        if (p < 0.5f) {
            val ringP = p / 0.5f
            val ringRadius = 10f * density + size.minDimension * 0.45f * ringP
            val ringAlpha = (1f - ringP) * 0.55f
            drawCircle(
                color = ScrupleGreenBright.copy(alpha = ringAlpha),
                radius = ringRadius,
                center = Offset(cx, cy),
                style = Stroke(width = (4f - 3f * ringP) * density)
            )
        }

        // Subtle secondary inner echo ring (0.06..0.46)
        if (p in 0.06f..0.46f) {
            val echoP = (p - 0.06f) / 0.40f
            val echoRadius = 6f * density + size.minDimension * 0.30f * echoP
            val echoAlpha = (1f - echoP) * 0.35f
            drawCircle(
                color = ScrupleGreenLight.copy(alpha = echoAlpha),
                radius = echoRadius,
                center = Offset(cx, cy),
                style = Stroke(width = (2.2f - 1.5f * echoP) * density)
            )
        }

        // 3. Bursting `℈` symbol particles
        for (sym in symbols) {
            drawScrupleParticle(sym, cx, cy, p)
        }

        // 4. Fast glowing spark dots
        for (spark in sparks) {
            drawScrupleSpark(spark, cx, cy, p)
        }
    }
}

private data class ScrupleParticle(
    val angle: Float,
    val distance: Float,
    val symbolSize: Float,
    val delay: Float
)

private data class ScrupleSpark(
    val angle: Float,
    val distance: Float,
    val sparkSize: Float,
    val delay: Float
)

private fun generateScrupleParticles(rng: Random): List<ScrupleParticle> {
    val count = rng.nextInt(5, 8)
    val baseStep = (2f * Math.PI / count).toFloat()

    return (0 until count).map { i ->
        ScrupleParticle(
            angle = baseStep * i + (rng.nextFloat() - 0.5f) * baseStep * 0.5f,
            distance = 30f + rng.nextFloat() * 26f,
            symbolSize = 7.5f + rng.nextFloat() * 5.0f,
            delay = rng.nextFloat() * 0.14f
        )
    }
}

private fun generateScrupleSparks(rng: Random): List<ScrupleSpark> {
    val count = rng.nextInt(14, 22)
    return (0 until count).map {
        ScrupleSpark(
            angle = rng.nextFloat() * 2f * Math.PI.toFloat(),
            distance = 40f + rng.nextFloat() * 36f,
            sparkSize = 1.5f + rng.nextFloat() * 2.5f,
            delay = rng.nextFloat() * 0.15f
        )
    }
}

private fun DrawScope.drawScrupleParticle(
    particle: ScrupleParticle,
    cx: Float,
    cy: Float,
    progress: Float
) {
    val localP = ((progress - particle.delay) / (1f - particle.delay)).coerceIn(0f, 1f)
    if (localP <= 0f) return

    val eased = 1f - (1f - localP) * (1f - localP)
    val dist = particle.distance * density * eased
    val px = cx + cos(particle.angle) * dist
    val py = cy + sin(particle.angle) * dist
    val scale = if (localP < 0.28f) localP / 0.28f else 1f - (localP - 0.28f) / 0.72f * 0.55f
    val alpha = if (localP > 0.58f) 1f - (localP - 0.58f) / 0.42f else 1f

    if (alpha <= 0f || scale <= 0f) return

    val symW = particle.symbolSize * density * scale
    val symH = symW * (144.0f / 115.74f)
    val path = icScruplePath(symW, symH)

    translate(left = px - symW / 2f, top = py - symH / 2f) {
        drawPath(
            path = path,
            color = ScrupleGreenBright.copy(alpha = alpha * 0.55f),
            style = Stroke(
                width = 2.2f * density * scale,
                cap = StrokeCap.Round,
                join = StrokeJoin.Round
            )
        )
        drawPath(path = path, color = ScrupleGreen.copy(alpha = alpha * 0.92f), style = Fill)
        drawPath(path = path, color = Color.White.copy(alpha = alpha * 0.35f), style = Fill)
    }
}

private fun DrawScope.drawScrupleSpark(
    spark: ScrupleSpark,
    cx: Float,
    cy: Float,
    progress: Float
) {
    val localP = ((progress - spark.delay) / (1f - spark.delay)).coerceIn(0f, 1f)
    if (localP <= 0f) return

    val eased = 1f - (1f - localP) * (1f - localP) * (1f - localP)
    val dist = spark.distance * density * eased
    val px = cx + cos(spark.angle) * dist
    val py = cy + sin(spark.angle) * dist
    val alpha = if (localP > 0.5f) 1f - (localP - 0.5f) / 0.5f else 1f
    val r = spark.sparkSize * density * (1f - localP * 0.5f)

    if (alpha <= 0f) return

    drawCircle(
        color = Color.White.copy(alpha = alpha * 0.92f),
        radius = r,
        center = Offset(px, py)
    )
    drawCircle(
        color = ScrupleGreenBright.copy(alpha = alpha * 0.45f),
        radius = r * 2.1f,
        center = Offset(px, py)
    )
}

/**
 * Builds the official Scruple (`℈`) silhouette path from https://scruple.money/favicon.svg,
 * normalized to fit inside [w] x [h] with optional centered [scale].
 */
internal fun icScruplePath(w: Float, h: Float, scale: Float = 1f): Path {
    // Original glyph bounds in favicon.svg (256x256):
    //   x ∈ [65.63, 181.37]  (width = 115.74)
    //   y ∈ [56.00, 200.00]  (height = 144.00)
    val minX = 65.63f
    val minY = 56.00f
    val spanX = 115.74f
    val spanY = 144.00f
    val sx = w / spanX * scale
    val sy = h / spanY * scale
    val ox = w * (1f - scale) / 2f
    val oy = h * (1f - scale) / 2f

    fun tx(x: Float) = ox + (x - minX) * sx
    fun ty(y: Float) = oy + (y - minY) * sy

    return Path().apply {
        moveTo(tx(114.28f), ty(200.00f))
        quadraticTo(tx(96.23f), ty(200.00f), tx(85.64f), ty(195.88f))
        quadraticTo(tx(75.04f), ty(191.76f), tx(70.33f), ty(185.29f))
        quadraticTo(tx(65.63f), ty(178.81f), tx(65.63f), ty(171.36f))
        quadraticTo(tx(65.63f), ty(162.92f), tx(71.02f), ty(158.11f))
        quadraticTo(tx(76.42f), ty(153.31f), tx(85.64f), ty(153.31f))
        quadraticTo(tx(86.81f), ty(168.02f), tx(93.78f), ty(177.73f))
        quadraticTo(tx(100.74f), ty(187.44f), tx(114.87f), ty(187.44f))
        quadraticTo(tx(126.05f), ty(187.44f), tx(133.31f), ty(180.48f))
        quadraticTo(tx(140.57f), ty(173.51f), tx(144.30f), ty(161.45f))
        quadraticTo(tx(148.02f), ty(149.38f), tx(148.42f), ty(133.69f))
        lineTo(tx(102.31f), ty(133.69f))
        lineTo(tx(102.31f), ty(121.92f))
        lineTo(tx(148.42f), ty(121.92f))
        quadraticTo(tx(147.83f), ty(96.22f), tx(141.35f), ty(82.39f))
        quadraticTo(tx(134.88f), ty(68.56f), tx(118.99f), ty(68.56f))
        quadraticTo(tx(109.57f), ty(68.56f), tx(104.08f), ty(72.97f))
        quadraticTo(tx(98.58f), ty(77.38f), tx(96.23f), ty(83.96f))
        quadraticTo(tx(93.88f), ty(90.53f), tx(93.88f), ty(97.20f))
        quadraticTo(tx(82.69f), ty(97.20f), tx(75.83f), ty(93.57f))
        quadraticTo(tx(68.96f), ty(89.94f), tx(68.96f), ty(81.31f))
        quadraticTo(tx(68.96f), ty(75.03f), tx(73.77f), ty(69.24f))
        quadraticTo(tx(78.57f), ty(63.46f), tx(89.17f), ty(59.73f))
        quadraticTo(tx(99.76f), ty(56.00f), tx(117.22f), ty(56.00f))
        quadraticTo(tx(139.19f), ty(56.00f), tx(153.42f), ty(64.53f))
        quadraticTo(tx(167.64f), ty(73.07f), tx(174.51f), ty(88.37f))
        quadraticTo(tx(181.37f), ty(103.67f), tx(181.37f), ty(124.27f))
        quadraticTo(tx(181.37f), ty(147.81f), tx(173.43f), ty(164.78f))
        quadraticTo(tx(165.48f), ty(181.75f), tx(150.48f), ty(190.88f))
        quadraticTo(tx(135.47f), ty(200.00f), tx(114.28f), ty(200.00f))
        close()
    }
}
