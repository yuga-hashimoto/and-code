package com.yugahashimoto.andcode.feature.chat

import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.style.BaselineShift
import androidx.compose.ui.unit.em

private val symbols =
    mapOf(
        "alpha" to "α",
        "beta" to "β",
        "gamma" to "γ",
        "delta" to "δ",
        "epsilon" to "ϵ",
        "theta" to "θ",
        "lambda" to "λ",
        "mu" to "μ",
        "pi" to "π",
        "rho" to "ρ",
        "sigma" to "σ",
        "tau" to "τ",
        "phi" to "ϕ",
        "omega" to "ω",
        "Delta" to "Δ",
        "Sigma" to "Σ",
        "cdots" to "⋯",
        "ldots" to "…",
        "cdot" to "·",
        "times" to "×",
        "infty" to "∞",
        "leq" to "≤",
        "geq" to "≥",
        "neq" to "≠",
        "approx" to "≈",
        "to" to "→",
        "pm" to "±",
    )

// A single matcher walks the input. Braced scripts allow flat expressions only.
private val mathToken =
    Regex("""([_^])(?:\{([a-zA-Z0-9+()=.,-]+)\}|([a-zA-Z0-9]))|\\([a-zA-Z]+)|[a-zA-Z0-9+()=.,<> /-]+""").toPattern()

private val subscript = SpanStyle(baselineShift = BaselineShift.Subscript, fontSize = 0.75.em)
private val superscript = SpanStyle(baselineShift = BaselineShift.Superscript, fontSize = 0.75.em)

// Oversized input stays on the regular bounded paragraph path, including its
// shortened notice. Check before building any spans. No token expands the input.
internal fun renderDisplayMath(source: String): AnnotatedString? =
    if (source.length > MAX_CHAT_DISPLAY_CHARS) null else parseDisplayMath(source)

private fun parseDisplayMath(source: String): AnnotatedString? {
    val matcher = mathToken.matcher(source)
    val result = AnnotatedString.Builder()
    var hasMath = false
    var canAttach = false
    var offset = 0
    while (matcher.find()) {
        if (matcher.start() != offset) return null
        offset = matcher.end()
        val script = matcher.group(1)
        val command = matcher.group(4)
        when {
            script != null -> {
                // Adjacent scripts on the same base require two-dimensional layout.
                if (!canAttach) return null
                result.pushStyle(if (script == "_") subscript else superscript)
                result.append((matcher.group(2) ?: matcher.group(3)).replace('-', '−'))
                result.pop()
                hasMath = true
                canAttach = false
            }
            command != null -> {
                result.append(symbols[command] ?: return null)
                hasMath = true
                canAttach = true
            }
            else -> {
                val text = matcher.group()
                result.append(text.replace('-', '−'))
                canAttach = text.last().isLetterOrDigit() || text.last() == ')'
            }
        }
    }
    // Never partially render unsupported TeX or reinterpret ordinary prose.
    return if (hasMath && offset == source.length) result.toAnnotatedString() else null
}
