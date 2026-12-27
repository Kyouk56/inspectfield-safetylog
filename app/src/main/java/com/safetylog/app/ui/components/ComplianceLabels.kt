package com.safetylog.app.ui.components

/**
 * Pure label logic for compliance summaries so the empty-vault case never renders as
 * a 100% green score. Kept free of Compose/Android dependencies for unit tests.
 */
object ComplianceLabels {

    enum class Tone { PASSED, DEFICIENT, NEUTRAL }

    data class Summary(
        val rateText: String,
        val label: String,
        val tone: Tone,
        val progress: Float
    )

    fun hero(total: Int, passed: Int): Summary {
        if (total <= 0) {
            return Summary(rateText = "—", label = "NO AUDITS", tone = Tone.NEUTRAL, progress = 0f)
        }
        val safePassed = passed.coerceIn(0, total)
        val rate = (safePassed.toFloat() / total.toFloat()) * 100f
        return Summary(
            rateText = "${rate.toInt()}%",
            label = if (rate >= 90f) "AUDIT READY" else "DEFICIENT",
            tone = if (rate >= 90f) Tone.PASSED else Tone.DEFICIENT,
            progress = safePassed.toFloat() / total.toFloat()
        )
    }

    fun periodBadge(total: Int, passed: Int): Summary {
        if (total <= 0) {
            return Summary(rateText = "NO RECORDS", label = "NO RECORDS", tone = Tone.NEUTRAL, progress = 0f)
        }
        val safePassed = passed.coerceIn(0, total)
        val rate = ((safePassed.toFloat() / total.toFloat()) * 100f).toInt()
        return Summary(
            rateText = "$rate% COMPLIANT",
            label = "$rate% COMPLIANT",
            tone = if (rate >= 90) Tone.PASSED else Tone.DEFICIENT,
            progress = safePassed.toFloat() / total.toFloat()
        )
    }
}
