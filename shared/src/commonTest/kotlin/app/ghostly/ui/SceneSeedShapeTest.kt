package app.ghostly.ui

import app.ghostly.ui.components.SceneSeedShape
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.tan
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals

class SceneSeedShapeTest {
    private fun same(expected: Float, actual: Float) = assertEquals(expected.toRawBits(), actual.toRawBits())

    @Test
    fun waterAndMoonTermsMatchOriginalDrawMathBitForBit() {
        val random = Random(501)
        val depths = listOf(0f, 0.00001f, 0.5f, 0.99999f, 1f) + List(64) { random.nextFloat() }
        val glitter = depths.map { floatArrayOf(it, random.nextFloat() * 2f - 1f) }
        // Reverse the order to catch accidentally indexing another effect's seed table.
        val wavelets = depths.reversed().map { floatArrayOf(it) }
        val rays = depths.take(12).map { floatArrayOf(random.nextFloat(), random.nextFloat(), it) }
        val shape = SceneSeedShape(glitter, wavelets, rays)

        for ((i, row) in glitter.withIndex()) {
            val t = row[0]
            same(t.pow(1.7f), shape.glitterDepth(i))
            same((1f - t).pow(1.2f), shape.glitterFade(i))
            for (depthH in listOf(1f, 185.75f, 623.125f)) {
                val top = 84.375f
                same(top + t.pow(1.7f) * depthH, top + shape.glitterDepth(i) * depthH)
            }
            for (tw in listOf(0f, 0.25f, 0.95f, 1f)) {
                val shimmer = 0.12f + 0.88f * tw
                val side = 1f - 0.55f * abs(row[1])
                same(0.75f * (1f - t).pow(1.2f) * shimmer * side, 0.75f * shape.glitterFade(i) * shimmer * side)
            }
        }
        for ((i, row) in wavelets.withIndex()) {
            same(row[0].pow(1.9f), shape.waveletDepth(i))
            for (h in listOf(120f, 621.625f, 1093.375f)) {
                val hz = 88.75f
                same(hz + 3f + row[0].pow(1.9f) * (h - hz) * 0.95f, hz + 3f + shape.waveletDepth(i) * (h - hz) * 0.95f)
            }
        }
        for ((i, ray) in rays.withIndex()) {
            val half = tan((0.55f + 0.7f * ray[2]) * PI.toFloat() / 180f)
            same(half, shape.moonRayHalfWidth(i))
            for (len in listOf(0.5f, 47.8125f, 247.125f)) same(len * half, len * shape.moonRayHalfWidth(i))
        }
    }
}
