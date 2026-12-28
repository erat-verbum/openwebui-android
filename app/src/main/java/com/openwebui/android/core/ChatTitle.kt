package com.openwebui.android.core

private val BRAND_SUFFIX_REGEX =
    Regex("""\s*(?:/|\||-|–|—)\s*Open\s*WebUI\s*$""", RegexOption.IGNORE_CASE)
private val BRAND_ONLY_REGEX =
    Regex("""^Open\s*WebUI$""", RegexOption.IGNORE_CASE)

/** Removes the trailing Open WebUI site-name suffix from a document/page/chat title. */
fun cleanChatTitle(rawTitle: String?): String {
    val trimmed = rawTitle?.trim().orEmpty()
    if (trimmed.isEmpty()) return ""
    val stripped = trimmed.replace(BRAND_SUFFIX_REGEX, "").trim()
    if (BRAND_ONLY_REGEX.matches(stripped)) return ""
    return stripped
}
