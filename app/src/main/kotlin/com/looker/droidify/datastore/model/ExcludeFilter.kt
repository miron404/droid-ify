package com.looker.droidify.datastore.model

/**
 * Exclusion keywords are matched case insensitively, so they are kept trimmed and lowercase.
 * Blank keywords would match everything, hence they are never stored.
 */
fun String.asExcludeKeyword(): String? = trim().lowercase().takeIf { it.isNotEmpty() }

/**
 * `true` when [text] contains any of the keywords. Used for the parts of the app that filter
 * in memory, the app list itself is filtered by the database query.
 */
fun Iterable<String>.excludes(text: String?): Boolean {
    if (text.isNullOrEmpty()) return false
    val lowered = text.lowercase()
    return any { it.isNotEmpty() && lowered.contains(it) }
}
