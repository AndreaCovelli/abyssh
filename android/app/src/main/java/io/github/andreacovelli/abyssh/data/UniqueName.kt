package io.github.andreacovelli.abyssh.data

/** [baseName], with a number added if needed to keep it out of [usedNames], which it joins. */
internal fun uniqueName(
    baseName: String,
    usedNames: MutableSet<String>,
    fallback: String = "imported",
): String {
    val trimmed = baseName.trim().ifBlank { fallback }
    if (usedNames.add(trimmed)) return trimmed
    var index = 2
    while (true) {
        val candidate = "$trimmed-$index"
        if (usedNames.add(candidate)) return candidate
        index += 1
    }
}
