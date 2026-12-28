package com.openwebui.android.share

import android.content.Intent
import android.net.Uri

/**
 * Adapter from Android share intents to the pure [SharePayloadParser] (D5).
 * Stream URI scheme validation happens in [SharePayloadParser.parseAttachment].
 */
object ShareIntentParser {
    fun parse(intent: Intent?): ShareParseResult {
        if (intent == null) return ShareParseResult.Invalid(SharePayloadParser.NOTHING_TO_SHARE)
        return try {
            when (intent.action) {
                Intent.ACTION_SEND -> {
                    val stream = intent.extras?.get(Intent.EXTRA_STREAM) as? Uri
                    SharePayloadParser.parse(
                        action = SharePayloadParser.ACTION_SEND,
                        mimeType = intent.type,
                        text = intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString(),
                        streamUri = stream?.toString(),
                        subject = intent.getStringExtra(Intent.EXTRA_SUBJECT),
                    )
                }
                Intent.ACTION_PROCESS_TEXT -> SharePayloadParser.parse(
                    action = SharePayloadParser.ACTION_PROCESS_TEXT,
                    mimeType = intent.type,
                    processText = intent.getCharSequenceExtra(Intent.EXTRA_PROCESS_TEXT)?.toString(),
                )
                else -> ShareParseResult.Invalid(SharePayloadParser.NOTHING_TO_SHARE)
            }
        } catch (_: Throwable) {
            ShareParseResult.Invalid(SharePayloadParser.NOTHING_TO_SHARE)
        }
    }
}
