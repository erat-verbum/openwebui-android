package com.openwebui.android.web

import android.webkit.MimeTypeMap
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = android.app.Application::class)
class FileChooserMimesTest {
    @Before
    fun setUp() {
        // Robolectric's MimeTypeMap has no built-in mappings; populate the Android defaults used.
        val shadow = Shadows.shadowOf(MimeTypeMap.getSingleton())
        shadow.clearMappings()
        shadow.addExtensionMimeTypeMapping("json", "application/json")
        shadow.addExtensionMimeTypeMapping("md", "text/markdown")
        shadow.addExtensionMimeTypeMapping("zip", "application/zip")
        shadow.addExtensionMimeTypeMapping("png", "image/png")
        shadow.addExtensionMimeTypeMapping("txt", "text/plain")
    }

    @Test
    fun resolvesExtensionOnlyJsonAccept() {
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf(".json")),
        )
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf(".JSON")),
        )
    }

    @Test
    fun combinesMimeAndExtensionAndDeduplicates() {
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf("application/json", ".json")),
        )
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf(".json", "application/json", "APPLICATION/JSON")),
        )
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf("application/json, .json")),
        )
    }

    @Test
    fun resolvesMultipleMimeTypesWithWildcardPicker() {
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf(".json")),
        )
        assertEquals(
            ChooserMimeTypes("application/json", emptyList()),
            resolveChooserMimeTypes(listOf("application/json,.json,application/json")),
        )
        val mixed = resolveChooserMimeTypes(listOf("image/png", ".json"))
        assertEquals("*/*", mixed.type)
        assertEquals(listOf("image/png", "application/json"), mixed.extras)

        val split = resolveChooserMimeTypes(listOf("image/*, text/plain", "image/*"))
        assertEquals("*/*", split.type)
        assertEquals(listOf("image/*", "text/plain"), split.extras)
    }

    @Test
    fun resolvesMultipleExtensionsToExtraMimeTypes() {
        val resolved = resolveChooserMimeTypes(listOf(".json,.md,.zip"))
        assertEquals("*/*", resolved.type)
        assertTrue(resolved.extras.contains("application/json"))
        assertTrue(resolved.extras.size >= 2)
    }

    @Test
    fun unknownOrEmptyAcceptFallsBackToAnyType() {
        assertEquals(ChooserMimeTypes("*/*", emptyList()), resolveChooserMimeTypes(emptyList()))
        assertEquals(
            ChooserMimeTypes("*/*", emptyList()),
            resolveChooserMimeTypes(listOf("", "  ", "...")),
        )
        assertEquals(
            ChooserMimeTypes("*/*", emptyList()),
            resolveChooserMimeTypes(listOf(".notarealextensionxyz")),
        )
        assertEquals(
            ChooserMimeTypes("*/*", emptyList()),
            resolveChooserMimeTypes(listOf("*/*", "application/json", ".json")),
        )
        assertEquals(
            ChooserMimeTypes("*/*", emptyList()),
            resolveChooserMimeTypes(listOf("not a mime", "application/")),
        )
    }
}
