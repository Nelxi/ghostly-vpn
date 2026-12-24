package app.ghostly.ui

import app.ghostly.ui.components.GlassSampler
import java.io.File
import java.util.jar.JarFile
import kotlin.test.*

/** Enforce the native-crash fix on compiled application code, including coroutine bodies. */
class GlassReadbackSafetyTest {
    @Test fun liveGlassNeverReadsGraphicsLayersBackToBitmaps() {
        val location = File(GlassSampler::class.java.protectionDomain.codeSource.location.toURI())
        val prefix = "app/ghostly/ui/components/"
        fun glassClass(name: String) = name.startsWith(prefix) && name.endsWith(".class") &&
            name.substringAfterLast('/').let { it.startsWith("LakeGlass") || it.startsWith("GlassKt") || it.startsWith("GlassShader") }
        val classes = if (location.isDirectory) {
            location.walkTopDown().filter { it.isFile && glassClass(it.relativeTo(location).invariantSeparatorsPath) }
                .map { it.name to it.readBytes() }.toList()
        } else JarFile(location).use { jar ->
            jar.entries().asSequence().filter { glassClass(it.name) }
                .map { it.name to jar.getInputStream(it).use { stream -> stream.readBytes() } }.toList()
        }
        assertTrue(classes.isNotEmpty(), "Must inspect actual compiled glass classes")
        for ((name, bytes) in classes) for (forbidden in listOf("toImageBitmap", "readPixels", "createScreenCapture")) {
            assertFalse(bytes.toString(Charsets.ISO_8859_1).contains(forbidden), "$name reintroduced $forbidden into live glass")
        }
    }
}
