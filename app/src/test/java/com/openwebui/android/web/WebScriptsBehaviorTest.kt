package com.openwebui.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Executes generated JavaScript (document-start hooks and Ask composer prefill) in Node
 * against small DOM fixtures. Skips when Node.js is not available on the test machine.
 */
class WebScriptsBehaviorTest {
    @Test
    fun appSettingsMenuHookInjectsAboveSettingsClicksThroughAndRespectsBasePath() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-web-scripts").toFile()
        try {
            val hookRoot = File(dir, "hook-root.js").apply {
                writeText(WebScripts.appSettingsMenuHook("/"))
            }
            val hookSubpath = File(dir, "hook-subpath.js").apply {
                writeText(WebScripts.appSettingsMenuHook("/other/"))
            }
            val webOnly = File(dir, "web-only-doc-start.js").apply {
                writeText(WebScripts.documentStartScript("/", includeNativeBridgeScripts = false))
            }
            val harness = File(dir, "harness.mjs").apply {
                val input = harnessStream() ?: error("Missing web-scripts-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                hookRoot.absolutePath,
                hookSubpath.absolutePath,
                webOnly.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node behavior test timed out:\n$output", finished)
            assertEquals("Node behavior test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun prefillScriptWaitsForAsyncTextFocusesEndAndAnnouncesMarker() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-prefill-script").toFile()
        try {
            val prefill = File(dir, "prefill.js").apply {
                writeText(WebScripts.prefillComposerScript("> hello\n\n"))
            }
            val harness = File(dir, "prefill-harness.mjs").apply {
                val input = harnessStream("prefill-harness.mjs")
                    ?: error("Missing prefill-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                prefill.absolutePath,
                WebScripts.PREFILL_FOCUSED_MARKER,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node prefill behavior test timed out:\n$output", finished)
            assertEquals("Node prefill behavior test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun dismissNotificationToastsScriptClosesExistingAndDelayedWebToasts() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-dismiss-toasts").toFile()
        try {
            val script = File(dir, "dismiss-toasts.js").apply {
                writeText(WebScripts.dismissNotificationToastsScript())
            }
            val harness = File(dir, "dismiss-toasts-harness.mjs").apply {
                val input = harnessStream("dismiss-toasts-harness.mjs")
                    ?: error("Missing dismiss-toasts-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                script.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node dismiss-toasts behavior test timed out:\n$output", finished)
            assertEquals("Node dismiss-toasts behavior test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun notificationToastSuppressionHookDismissesInjectedToastsWithoutExpiring() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-suppress-toasts").toFile()
        try {
            val script = File(dir, "suppress-toasts.js").apply {
                writeText(WebScripts.notificationToastSuppressionHook())
            }
            val harness = File(dir, "suppress-toasts-harness.mjs").apply {
                val input = harnessStream("suppress-toasts-harness.mjs")
                    ?: error("Missing suppress-toasts-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                script.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node suppress-toasts behavior test timed out:\n$output", finished)
            assertEquals("Node suppress-toasts behavior test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun renderPerformanceStyleInjectsScopedStylesWithoutObservers() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-render-performance").toFile()
        try {
            val root = File(dir, "root.js").apply {
                writeText(WebScripts.renderPerformanceStyleHook("/"))
            }
            val subpath = File(dir, "subpath.js").apply {
                writeText(WebScripts.renderPerformanceStyleHook("/owui/"))
            }
            val harness = File(dir, "render-performance-harness.mjs").apply {
                val input = harnessStream("render-performance-harness.mjs")
                    ?: error("Missing render-performance-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                root.absolutePath,
                subpath.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node render-performance test timed out:\n$output", finished)
            assertEquals("Node render-performance test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun boldTextStyleScriptAppliesScopesAndRemovesStyle() {
        assumeTrue("Node.js is not available; skipping JS behavior test", isNodeAvailable())

        val dir = Files.createTempDirectory("owui-bold-text").toFile()
        try {
            val enableRoot = File(dir, "enable-root.js").apply {
                writeText(WebScripts.boldTextStyleScript("/", enabled = true))
            }
            val enableSubpath = File(dir, "enable-subpath.js").apply {
                writeText(WebScripts.boldTextStyleScript("/owui/", enabled = true))
            }
            val disable = File(dir, "disable.js").apply {
                writeText(WebScripts.boldTextStyleScript("/", enabled = false))
            }
            val harness = File(dir, "bold-text-harness.mjs").apply {
                val input = harnessStream("bold-text-harness.mjs")
                    ?: error("Missing bold-text-harness.mjs test resource")
                input.use { source -> outputStream().use { source.copyTo(it) } }
            }

            val process = ProcessBuilder(
                "node",
                harness.absolutePath,
                enableRoot.absolutePath,
                enableSubpath.absolutePath,
                disable.absolutePath,
            ).redirectErrorStream(true).start()
            val output = process.inputStream.bufferedReader().use { it.readText() }
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) process.destroyForcibly()
            assertTrue("Node bold-text behavior test timed out:\n$output", finished)
            assertEquals("Node bold-text behavior test failed:\n$output", 0, process.exitValue())
            assertTrue(output.contains("ALL OK"))
        } finally {
            dir.deleteRecursively()
        }
    }

    private fun harnessStream(name: String = "web-scripts-harness.mjs"): java.io.InputStream? =
        sequenceOf(
            javaClass.classLoader?.getResourceAsStream(name),
            Thread.currentThread().contextClassLoader?.getResourceAsStream(name),
            ClassLoader.getSystemClassLoader().getResourceAsStream(name),
        ).firstOrNull { it != null }
            ?: sequenceOf(
                File("src/test/resources/$name"),
                File("app/src/test/resources/$name"),
            ).firstOrNull { it.isFile }?.inputStream()

    private fun isNodeAvailable(): Boolean = try {
        val process = ProcessBuilder("node", "--version")
            .redirectErrorStream(true)
            .start()
        val finished = process.waitFor(5, TimeUnit.SECONDS)
        if (!finished) process.destroyForcibly()
        finished && process.exitValue() == 0
    } catch (_: Throwable) {
        false
    }
}
