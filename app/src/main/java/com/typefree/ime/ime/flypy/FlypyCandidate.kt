package com.typefree.ime.ime.flypy

data class FlypyCandidate(
    val text: String,
    val codeHint: String = "",
    val displayText: String = text
)
