package com.qtide.desktop

import com.qtide.desktop.data.AppLog
import com.qtide.desktop.python.PythonRuntime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Checks that the Python bridge bundle (desktop/src/main/python + stdio bridge) is packed and unpacked. */
class PythonRuntimeTest {
    @get:Rule
    val tmp = TemporaryFolder()

    @Test
    fun bridgeBundleIsUnpackedWithAllModules() {
        val paths = DesktopPaths(File(tmp.root, "data"), File(tmp.root, "cache"))
        val runtime = PythonRuntime(paths, AppLog())
        val dir = runtime.materializeBridge()
        assertTrue(File(dir, "qtide_desktop_bridge.py").isFile)
        assertTrue(File(dir, "qtide_apple.py").isFile)
        assertTrue(File(dir, "qtide_amazon.py").isFile)
        assertTrue(File(dir, "qtide_amazon_api.py").isFile)
        assertTrue(File(dir, "qtide_amazon_wv.py").isFile)
        assertTrue(File(dir, "hiro/__init__.py").isFile)
        assertTrue(File(dir, "hiro/net.py").isFile)
        assertTrue(File(dir, "kotone/__init__.py").isFile)
        assertTrue(File(dir, ".stamp").isFile)
        // Second call reuses the extracted bundle instead of unpacking again.
        File(dir, "qtide_apple.py").writeText("# marker")
        assertEquals(dir, runtime.materializeBridge())
        assertEquals("# marker", File(dir, "qtide_apple.py").readText())
        // A missing file invalidates the bundle even though the stamp still matches: the next
        // call unpacks everything again, restoring the deleted file and replacing the marker.
        val bridge = File(dir, "qtide_desktop_bridge.py")
        assertTrue(bridge.delete())
        assertEquals(dir, runtime.materializeBridge())
        assertTrue(bridge.isFile)
        assertTrue(bridge.readText().contains("qtide_apple"))
        assertTrue(File(dir, "qtide_apple.py").readText().contains("Qtide Apple Music bridge"))
    }

    @Test
    fun missingPythonIsReportedCleanlyWithoutStartingAnything() {
        val paths = DesktopPaths(File(tmp.root, "data"), File(tmp.root, "cache"))
        // Empty environment and a non-Windows OS name: no PATH entries and no Windows folders to scan.
        val runtime = PythonRuntime(paths, AppLog(), env = emptyMap(), osName = "Linux")
        val status = runtime.probe()
        assertTrue(!status.ready)
        assertTrue(status.interpreter == null)
        assertTrue(status.detail.contains("not found"))
        val messages = ArrayList<String>()
        assertTrue(!runtime.createVenv { messages += it })
        assertTrue(messages.any { it.contains("No Python 3 interpreter") })
    }

    @Test
    fun probeReportsInterpreterOrExplainsWhatIsMissing() {
        val paths = DesktopPaths(File(tmp.root, "data"), File(tmp.root, "cache"))
        val runtime = PythonRuntime(paths, AppLog())
        val status = runtime.probe()
        assertTrue(status.ready || status.detail.isNotBlank())
        // WindowsApps app-execution aliases return false for File.isFile() yet execute normally.
        status.interpreter?.let {
            assertTrue(
                "Expected executable interpreter at ${it.path}",
                it.isFile || !status.version.isNullOrBlank(),
            )
        }
    }
}
