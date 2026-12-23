package app.ghostly.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.VertexMode
import androidx.compose.ui.graphics.Vertices
import app.ghostly.ui.components.AuroraColumns
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AuroraColumnsTest {
    private data class Strip(val x: Float, val y: Float, val height: Float, val alpha: Float)
    private fun reference(strips: List<Strip>): Vertices {
        val points = mutableListOf<Offset>()
        val uv = mutableListOf<Offset>()
        val colors = mutableListOf<Color>()
        val indices = mutableListOf<Int>()
        strips.forEach { (x, y, h, a) ->
            val i = points.size
            points += listOf(Offset(x,y), Offset(x + 1f,y), Offset(x + 1f,y + h), Offset(x,y + h))
            uv += listOf(Offset.Zero, Offset(1f,0f), Offset(1f,1f), Offset(0f,1f))
            repeat(4) { colors += Color.White.copy(alpha = a) }
            indices += listOf(i, i + 1, i + 2, i, i + 2, i + 3)
        }
        return Vertices(VertexMode.Triangles, points, uv, colors, indices)
    }

    private fun matches(expected: Vertices, actual: Vertices) {
        assertEquals(expected.vertexMode, actual.vertexMode)
        assertContentEquals(expected.positions, actual.positions)
        assertContentEquals(expected.textureCoordinates, actual.textureCoordinates)
        assertContentEquals(expected.colors, actual.colors)
        assertContentEquals(expected.indices, actual.indices)
    }

    @Test
    fun exactOriginalBuffersAcrossAllAlphaBinsAndGrowth() {
        val strips = List(1025) { i -> Strip(i * 0.75f - 18f, 27.1f - i / 13f, i / 7f, i / 1024f) }
        val builder = AuroraColumns()
        strips.forEach { builder.column(it.x, it.y, it.height, it.alpha) }
        matches(reference(strips), builder.snapshot())
    }

    @Test
    fun recordedFramesStayIndependentAcrossClearAndReuse() {
        val builder = AuroraColumns()
        val a = Strip(-0.0f, -39.25f, 51.5f, 0.50001f)
        val b = Strip(93f, 14f, 0f, 1f)
        builder.column(a.x, a.y, a.height, a.alpha)
        val first = builder.snapshot()
        builder.clear()
        assertTrue(builder.empty)
        repeat(70) { builder.column(b.x, b.y, b.height, b.alpha) }
        matches(reference(List(70) { b }), builder.snapshot())
        matches(reference(listOf(a)), first)
        builder.clear()
        builder.column(a.x, a.y, a.height, a.alpha)
        matches(reference(listOf(a)), builder.snapshot())
    }
}
