package com.scroop.app.ui.component

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.pow
import kotlin.random.Random

private val StemGreen = Color(0xFF6B8E3A)
private val StemGreenLight = Color(0xFF8FB255)
private val WheatGold = Color(0xFFD9A521)
private val WheatGoldLight = Color(0xFFF2C94C)
private val WheatAmber = Color(0xFFB97F16)
private val SeedGold = Color(0xFFE8B93E)

/**
 * The Scruple Tip celebration: a single grain of wheat grows up from the bottom of the
 * screen, its golden head fills grain by grain, the head pops in a burst of light, and
 * the seeds scatter and fall. Pure Canvas, no assets — plays once over [TOTAL_MS] and
 * invokes [onFinished].
 *
 * Render it as a full-screen overlay (e.g. in a Box above the app content).
 */
@Composable
fun WheatTipAnimation(
    amountLabel: String? = null,
    onFinished: () -> Unit,
    modifier: Modifier = Modifier
) {
    val progress = remember { Animatable(0f) }
    // Deterministic particle layout so the animation looks identical every send.
    val seeds = remember { seededSeeds() }

    LaunchedEffect(Unit) {
        progress.snapTo(0f)
        progress.animateTo(1f, tween(TOTAL_MS, easing = LinearEasing))
        onFinished()
    }

    val t = progress.value

    Box(modifier = modifier.fillMaxSize(), contentAlignment = Alignment.BottomCenter) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            val cx = w / 2f
            val baseY = h * 0.88f
            val headBaseY = h * 0.30f
            val stemLen = baseY - headBaseY

            // Warm ambient glow behind the scene, strongest around the pop.
            val glow = when {
                t < GROW_END -> 0.10f * (t / GROW_END.toFloat())
                t < POP_END -> 0.10f + 0.22f * ((t - GROW_END) / (POP_END - GROW_END))
                else -> 0.32f * (1f - ((t - POP_END) / (1f - POP_END)).coerceIn(0f, 1f))
            }
            if (glow > 0.001f) {
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(WheatGoldLight.copy(alpha = glow), Color.Transparent),
                        center = Offset(cx, headBaseY + stemLen * 0.06f),
                        radius = w * 0.55f
                    ),
                    center = Offset(cx, headBaseY + stemLen * 0.06f),
                    radius = w * 0.55f
                )
            }

            // --- Phase 1: growth ---
            val g = easeOutCubic((t / GROW_END).coerceIn(0f, 1f))
            if (g > 0.001f) {
                drawStem(cx, baseY, stemLen, g)
                // Head emerges over the last 30% of the growth phase.
                val headT = ((g - 0.70f) / 0.30f).coerceIn(0f, 1f)
                if (headT > 0f) {
                    val tip = stemPoint(cx, baseY, stemLen, g)
                    drawWheatHead(tip, headT, scale = 1f, alpha = 1f)
                }
            }

            // --- Phase 2: pop ---
            if (t >= GROW_END && t < POP_END) {
                val p = ((t - GROW_END) / (POP_END - GROW_END)).coerceIn(0f, 1f)
                val tip = stemPoint(cx, baseY, stemLen, 1f)
                // Head swells, then vanishes into the burst.
                val headScale = 1f + 0.22f * sin(p * PI.toFloat())
                val headAlpha = if (p < 0.62f) 1f else 1f - (p - 0.62f) / 0.38f
                drawWheatHead(tip, 1f, scale = headScale, alpha = headAlpha)
                // Expanding light ring + flash.
                val ringR = (0.06f + 0.42f * easeOutQuad(p)) * w * 0.35f
                drawCircle(
                    color = WheatGoldLight.copy(alpha = 0.85f * (1f - p)),
                    radius = ringR,
                    center = tip.copy(y = tip.y - stemLen * 0.10f),
                    style = Stroke(width = (3.5f * (1f - p) + 0.5f))
                )
                if (p < 0.35f) {
                    drawCircle(
                        color = Color.White.copy(alpha = 0.55f * (1f - p / 0.35f)),
                        radius = w * 0.06f,
                        center = tip.copy(y = tip.y - stemLen * 0.10f)
                    )
                }
            }

            // --- Phase 3: seeds scatter and fall ---
            if (t >= SEEDS_START) {
                val tip = stemPoint(cx, baseY, stemLen, 1f).copy(y = headBaseY + stemLen * 0.06f)
                val tau = ((t - SEEDS_START) / (1f - SEEDS_START)).coerceIn(0f, 1f)
                drawSeeds(seeds, tip, tau, w, h)
            }
        }

        // Floating amount label, rising after the pop.
        if (!amountLabel.isNullOrBlank() && t > POP_START_LABEL) {
            val lp = ((t - POP_START_LABEL) / (1f - POP_START_LABEL)).coerceIn(0f, 1f)
            Text(
                text = amountLabel,
                color = WheatGold,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier
                    .align(Alignment.Center)
                    .graphicsLayer {
                        alpha = if (lp < 0.15f) lp / 0.15f else 1f - ((lp - 0.55f) / 0.45f).coerceIn(0f, 1f)
                        translationY = -size.height * 1.2f * easeOutQuad(lp)
                        scaleX = 1f + 0.15f * sin(lp * PI.toFloat())
                        scaleY = scaleX
                    }
            )
        }
    }
}

/** A small static wheat head for buttons, rows and the tip dialog. */
@Composable
fun WheatGlyph(
    modifier: Modifier = Modifier,
    tint: Color = WheatGold
) {
    Canvas(modifier = modifier) {
        val w = size.width
        val h = size.height
        val cx = w / 2f
        // Compact stem
        drawLine(
            color = StemGreen,
            start = Offset(cx, h * 0.98f),
            end = Offset(cx, h * 0.42f),
            strokeWidth = w * 0.07f,
            cap = androidx.compose.ui.graphics.StrokeCap.Round
        )
        drawHead(cx, h * 0.44f, h * 0.40f, 1f, 1f, tint)
    }
}

// ---------------------------------------------------------------------------
// Timeline (fractions of the total animation)
// ---------------------------------------------------------------------------
private const val TOTAL_MS = 2600
private const val GROW_END = 0.42f      // stem + head fully grown
private const val POP_START_LABEL = 0.46f
private const val POP_END = 0.52f       // head burst completes
private const val SEEDS_START = 0.50f   // seeds released just before the flash clears

private fun easeOutCubic(x: Float) = 1f - (1f - x).pow(3)
private fun easeOutQuad(x: Float) = 1f - x * x

// ---------------------------------------------------------------------------
// Drawing
// ---------------------------------------------------------------------------

/** Point on the stem's gentle S-curve at fraction [f] (0 = base, 1 = head base). */
private fun stemPoint(cx: Float, baseY: Float, stemLen: Float, f: Float): Offset {
    val sway = stemLen * 0.045f
    // Quadratic bezier: P0 base, P1 offset control, P2 head base.
    val p0 = Offset(cx, baseY)
    val p1 = Offset(cx - sway, baseY - stemLen * 0.5f)
    val p2 = Offset(cx + sway * 0.4f, baseY - stemLen)
    val inv = 1f - f
    return Offset(
        inv * inv * p0.x + 2f * inv * f * p1.x + f * f * p2.x,
        inv * inv * p0.y + 2f * inv * f * p1.y + f * f * p2.y
    )
}

private fun DrawScope.drawStem(cx: Float, baseY: Float, stemLen: Float, g: Float) {
    val strokeW = size.width * 0.011f + 3f
    val path = Path()
    val steps = 28
    for (i in 0..steps) {
        val f = g * i / steps
        val pt = stemPoint(cx, baseY, stemLen, f)
        if (i == 0) path.moveTo(pt.x, pt.y) else path.lineTo(pt.x, pt.y)
    }
    drawPath(
        path = path,
        brush = Brush.linearGradient(
            colors = listOf(StemGreen, StemGreenLight),
            start = Offset(cx, baseY),
            end = Offset(cx, baseY - stemLen * g)
        ),
        style = Stroke(width = strokeW, cap = androidx.compose.ui.graphics.StrokeCap.Round)
    )
    // Two small leaves unfurl once the stem is past halfway.
    if (g > 0.45f) {
        val leafT = ((g - 0.45f) / 0.35f).coerceIn(0f, 1f)
        val mid = stemPoint(cx, baseY, stemLen, 0.42f)
        drawLeaf(mid, angle = -55f, length = stemLen * 0.13f * easeOutCubic(leafT), green = true)
    }
    if (g > 0.60f) {
        val leafT = ((g - 0.60f) / 0.35f).coerceIn(0f, 1f)
        val mid = stemPoint(cx, baseY, stemLen, 0.58f)
        drawLeaf(mid, angle = 55f, length = stemLen * 0.11f * easeOutCubic(leafT), green = true)
    }
}

private fun DrawScope.drawLeaf(at: Offset, angle: Float, length: Float, green: Boolean) {
    if (length <= 1f) return
    rotate(angle, at) {
        val path = Path().apply {
            moveTo(at.x, at.y)
            quadraticTo(at.x + length * 0.5f, at.y - length * 0.32f, at.x + length, at.y)
            quadraticTo(at.x + length * 0.5f, at.y + length * 0.18f, at.x, at.y)
        }
        drawPath(path, if (green) StemGreen.copy(alpha = 0.9f) else WheatAmber)
    }
}

/**
 * The wheat head: two staggered columns of golden grains zigzagging up a short axis,
 * each with a thin awn. [headT] fills grains bottom-to-top; [scale]/[alpha] drive the pop.
 */
private fun DrawScope.drawWheatHead(tip: Offset, headT: Float, scale: Float, alpha: Float) {
    drawHead(tip.x, tip.y, size.height * 0.16f * scale, headT, alpha, WheatGold)
}

private fun DrawScope.drawHead(
    cx: Float,
    baseY: Float,
    headLen: Float,
    headT: Float,
    alpha: Float,
    grainColor: Color
) {
    val grainCount = 12
    val grainW = headLen * 0.30f
    val grainH = headLen * 0.42f
    for (i in 0 until grainCount) {
        // Each grain emerges in sequence from bottom to top.
        val emerge = ((headT * grainCount - i) / 2f).coerceIn(0f, 1f)
        if (emerge <= 0f) continue
        val row = i / 2
        val side = if (i % 2 == 0) -1f else 1f
        val rowFrac = row.toFloat() / (grainCount / 2 - 1).coerceAtLeast(1)
        val gy = baseY - rowFrac * headLen * 0.92f
        val lean = 18f * rowFrac // grains lean inward toward the tip
        val gx = cx + side * headLen * 0.16f * (1f - rowFrac * 0.55f)
        val overshoot = 1f + 0.25f * sin(emerge * PI.toFloat())
        val gw = grainW * emerge * overshoot
        val gh = grainH * emerge * overshoot
        rotate(side * (32f - lean), Offset(gx, gy)) {
            drawOval(
                brush = Brush.linearGradient(
                    colors = listOf(WheatGoldLight.copy(alpha = alpha), grainColor.copy(alpha = alpha)),
                    start = Offset(gx - gw, gy - gh),
                    end = Offset(gx + gw, gy + gh)
                ),
                topLeft = Offset(gx - gw / 2f, gy - gh / 2f),
                size = androidx.compose.ui.geometry.Size(gw, gh)
            )
        }
        // Awn (bristle) from each grain toward the tip.
        if (emerge > 0.6f) {
            val awnAlpha = alpha * ((emerge - 0.6f) / 0.4f)
            drawLine(
                color = WheatGoldLight.copy(alpha = awnAlpha * 0.8f),
                start = Offset(gx, gy - gh * 0.4f),
                end = Offset(cx + side * headLen * 0.05f, gy - gh - headLen * 0.28f),
                strokeWidth = size.width * 0.0035f + 1f
            )
        }
    }
}

// ---------------------------------------------------------------------------
// Seeds
// ---------------------------------------------------------------------------

private class Seed(
    val angle: Float,      // launch direction, radians (up = -PI/2)
    val speed: Float,      // fraction of min(w,h) per normalized second
    val sizeFrac: Float,
    val spin: Float,
    val delay: Float,      // 0..0.18 of the seed phase
    val wobble: Float
)

private fun seededSeeds(): List<Seed> {
    val rnd = Random(1793)
    return (0 until 16).map {
        Seed(
            angle = (-PI.toFloat() / 2f) + (rnd.nextFloat() - 0.5f) * 2.4f,
            speed = 0.35f + rnd.nextFloat() * 0.55f,
            sizeFrac = 0.010f + rnd.nextFloat() * 0.012f,
            spin = (rnd.nextFloat() - 0.5f) * 720f,
            delay = rnd.nextFloat() * 0.18f,
            wobble = rnd.nextFloat() * 2f * PI.toFloat()
        )
    }
}

private fun DrawScope.drawSeeds(seeds: List<Seed>, origin: Offset, tau: Float, w: Float, h: Float) {
    val g = 1.9f // gravity, in normalized units per normalized-second squared
    for (s in seeds) {
        val st = tau - s.delay
        if (st <= 0f) continue
        val fade = (1f - ((st - 0.55f) / 0.45f)).coerceIn(0f, 1f)
        if (fade <= 0f) continue
        val vx = cos(s.angle) * s.speed
        val vy = sin(s.angle) * s.speed
        val x = origin.x + (vx * st + 0.06f * sin(s.wobble + st * 6f) * st) * w
        val y = origin.y + (vy * st + 0.5f * g * st * st) * h
        if (y > h + 40f) continue
        val r = s.sizeFrac * w
        rotate(s.spin * st, Offset(x, y)) {
            drawOval(
                color = SeedGold.copy(alpha = fade),
                topLeft = Offset(x - r * 0.55f, y - r),
                size = androidx.compose.ui.geometry.Size(r * 1.1f, r * 2f)
            )
            // Tiny highlight so seeds read as grain, not dots.
            drawOval(
                color = WheatGoldLight.copy(alpha = fade * 0.9f),
                topLeft = Offset(x - r * 0.22f, y - r * 0.7f),
                size = androidx.compose.ui.geometry.Size(r * 0.4f, r * 0.9f)
            )
        }
    }
}
