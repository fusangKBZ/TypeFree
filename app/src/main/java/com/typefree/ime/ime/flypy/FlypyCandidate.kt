package com.typefree.ime.ime.flypy

import androidx.compose.runtime.Immutable

@Immutable
data class FlypyCandidate(
    val text: String,
    val codeHint: String = "",
    val displayText: String = text
)
