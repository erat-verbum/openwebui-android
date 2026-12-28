package com.openwebui.android.web

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import java.util.concurrent.TimeUnit

/**
 * Executes the generated document-start JavaScript in Node against a small DOM fixture.
 * Skips when Node.js is not available on the test machine.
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

    private fun harnessStream(): java.io.InputStream? =
        sequenceOf(
            javaClass.classLoader?.getResourceAsStream("web-scripts-harness.mjs"),
            Thread.currentThread().contextClassLoader?.getResourceAsStream("web-scripts-harness.mjs"),
            ClassLoader.getSystemClassLoader().getResourceAsStream("web-scripts-harness.mjs"),
        ).firstOrNull { it != null }
            ?: sequenceOf(
                File("src/test/resources/web-scripts-harness.mjs"),
                File("app/src/test/resources/web-scripts-harness.mjs"),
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
