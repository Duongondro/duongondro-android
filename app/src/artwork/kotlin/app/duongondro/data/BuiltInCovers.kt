package app.duongondro.data

import androidx.annotation.DrawableRes
import app.duongondro.R

internal object BuiltInCovers {
    @DrawableRes
    fun drawable(practiceId: String): Int? = when (practiceId) {
        "refuge" -> R.drawable.cover_refuge
        "dorje-sempa" -> R.drawable.cover_dorje_sempa
        "mandala" -> R.drawable.cover_mandala
        "guru-yoga" -> R.drawable.cover_guru_yoga
        "8th-karmapa" -> R.drawable.cover_8th_karmapa
        else -> null
    }
}
