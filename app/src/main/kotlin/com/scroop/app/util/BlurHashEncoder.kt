package com.scroop.app.util

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sign
import kotlin.math.sqrt

/** Encodes pixels as a BlurHash (https://blurha.sh), the placeholder most Nostr clients read. */
object BlurHashEncoder {
    private const val DIGITS =
        "0123456789ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz#$%*+,-.:;=?@[]^_{|}~"

    /**
     * [pixels] are ARGB, row by row. Pass a small image: cost grows with the pixel count and a
     * blur gains nothing from more. The longer side gets four components and the shorter three.
     */
    fun encode(pixels: IntArray, width: Int, height: Int): String {
        require(width > 0 && height > 0 && pixels.size.toLong() == width.toLong() * height) { "Pixels don't match the size" }
        val nx = if (width >= height) 4 else 3
        val ny = if (height > width) 4 else 3
        val factors = Array(nx * ny) { component(pixels, width, height, it % nx, it / nx) }

        val maxAc = factors.drop(1).maxOf { f -> f.maxOf { abs(it) } }
        val quantizedMaxAc = (maxAc * 166 - 0.5).toInt().coerceIn(0, 82)
        val acScale = (quantizedMaxAc + 1) / 166.0

        return buildString {
            append83((nx - 1) + (ny - 1) * 9, 1)
            append83(quantizedMaxAc, 1)
            val (r, g, b) = factors[0].map(::toSrgb)
            append83((r shl 16) + (g shl 8) + b, 4)
            for (f in factors.drop(1)) {
                val (qr, qg, qb) = f.map { v ->
                    (sign(v) * sqrt(abs(v / acScale)) * 9 + 9.5).toInt().coerceIn(0, 18)
                }
                append83(qr * 19 * 19 + qg * 19 + qb, 2)
            }
        }
    }

    private fun component(pixels: IntArray, width: Int, height: Int, i: Int, j: Int): DoubleArray {
        val sum = DoubleArray(3)
        for (y in 0 until height) {
            val basisY = cos(PI * j * y / height)
            for (x in 0 until width) {
                val basis = cos(PI * i * x / width) * basisY
                val pixel = pixels[y * width + x]
                sum[0] += basis * LINEAR[(pixel shr 16) and 0xFF]
                sum[1] += basis * LINEAR[(pixel shr 8) and 0xFF]
                sum[2] += basis * LINEAR[pixel and 0xFF]
            }
        }
        val scale = (if (i == 0 && j == 0) 1.0 else 2.0) / (width * height)
        return DoubleArray(3) { sum[it] * scale }
    }

    private val LINEAR = DoubleArray(256) {
        val v = it / 255.0
        if (v <= 0.04045) v / 12.92 else ((v + 0.055) / 1.055).pow(2.4)
    }

    private fun toSrgb(linear: Double): Int {
        val v = linear.coerceIn(0.0, 1.0)
        val srgb = if (v <= 0.0031308) v * 12.92 else 1.055 * v.pow(1 / 2.4) - 0.055
        return (srgb * 255 + 0.5).toInt()
    }

    private fun StringBuilder.append83(value: Int, length: Int) {
        var divisor = 1
        repeat(length - 1) { divisor *= 83 }
        repeat(length) {
            append(DIGITS[(value / divisor) % 83])
            divisor /= 83
        }
    }
}
