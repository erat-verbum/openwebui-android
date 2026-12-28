package com.openwebui.android.share

import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ResolveInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ShareTargetsManifestTest {
    private val app = RuntimeEnvironment.getApplication()

    private fun sendTargets(mimeType: String): List<ResolveInfo> {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = mimeType
            putExtra(Intent.EXTRA_TEXT, "hello")
        }
        return app.packageManager.queryIntentActivities(
            intent,
            PackageManager.MATCH_DEFAULT_ONLY,
        ).filter { it.activityInfo.packageName == app.packageName }
    }

    private fun labels(targets: List<ResolveInfo>): List<String> =
        targets.map { it.loadLabel(app.packageManager).toString() }

    @Test
    fun `share sheet exposes Explain Summarize Translate and Ask as separate targets`() {
        val targets = sendTargets("text/plain")
        assertEquals(
            setOf("Explain", "Summarize", "Translate", "Ask"),
            labels(targets).toSet(),
        )
        assertEquals(4, targets.size)
        val classes = targets.map { it.activityInfo.name }.toSet()
        assertEquals(
            setOf(
                ExplainShareActivity::class.java.name,
                SummarizeShareActivity::class.java.name,
                TranslateShareActivity::class.java.name,
                AskShareActivity::class.java.name,
            ),
            classes,
        )
    }

    @Test
    fun `every supported share mime type resolves to all four targets`() {
        val mimeTypes = listOf(
            "text/plain",
            "image/png",
            "application/pdf",
            "application/msword",
            "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "application/vnd.ms-excel",
            "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "application/vnd.ms-powerpoint",
            "application/vnd.openxmlformats-officedocument.presentationml.presentation",
            "text/csv",
            "text/markdown",
            "text/x-markdown",
            "application/rtf",
            "text/rtf",
        )
        for (mimeType in mimeTypes) {
            assertEquals(mimeType, setOf("Explain", "Summarize", "Translate", "Ask"), labels(sendTargets(mimeType)).toSet())
        }
    }

    @Test
    fun `process text menu exposes all four actions`() {
        val intent = Intent(Intent.ACTION_PROCESS_TEXT).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_PROCESS_TEXT, "selected words")
        }
        val targets = app.packageManager.queryIntentActivities(
            intent,
            PackageManager.MATCH_DEFAULT_ONLY,
        ).filter { it.activityInfo.packageName == app.packageName }
        assertEquals(setOf("Explain", "Summarize", "Translate", "Ask"), labels(targets).toSet())
        assertEquals(4, targets.size)
    }

    @Test
    fun `each activity maps to its share target`() {
        assertTrue(ExplainShareActivity().shareTarget == ShareTarget.Explain)
        assertTrue(SummarizeShareActivity().shareTarget == ShareTarget.Summarize)
        assertTrue(TranslateShareActivity().shareTarget == ShareTarget.Translate)
        assertTrue(AskShareActivity().shareTarget == ShareTarget.Ask)
    }
}
