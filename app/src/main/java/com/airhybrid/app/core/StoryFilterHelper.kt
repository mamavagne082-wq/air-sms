package com.airhybrid.app.core

import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter

/**
 * Instagram-style live ColorMatrix photo filters for StoryComposerActivity & StoryViewerActivity.
 */
object StoryFilterHelper {

    data class StoryFilter(val id: String, val label: String)

    val FILTERS = listOf(
        StoryFilter("normal", "Normal"),
        StoryFilter("warm", "Warm"),
        StoryFilter("cool", "Cool"),
        StoryFilter("bw", "B&W"),
        StoryFilter("vintage", "Vintage"),
        StoryFilter("vivid", "Vivid"),
        StoryFilter("moody", "Moody Dark")
    )

    fun colorFilterFor(filterId: String?): ColorMatrixColorFilter? {
        return when (filterId?.lowercase()) {
            "warm" -> ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        1.15f, 0f, 0f, 0f, 12f,
                        0f, 1.05f, 0f, 0f, 4f,
                        0f, 0f, 0.85f, 0f, -8f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
            "cool" -> ColorMatrixColorFilter(
                ColorMatrix(
                    floatArrayOf(
                        0.88f, 0f, 0f, 0f, -6f,
                        0f, 1.02f, 0f, 0f, 4f,
                        0f, 0f, 1.18f, 0f, 14f,
                        0f, 0f, 0f, 1f, 0f
                    )
                )
            )
            "bw" -> ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(0f) })
            "vintage" -> ColorMatrixColorFilter(
                ColorMatrix().apply {
                    setSaturation(0.55f)
                    postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                1.1f, 0.1f, 0f, 0f, 10f,
                                0f, 1.0f, 0.05f, 0f, 6f,
                                0f, 0f, 0.78f, 0f, 0f,
                                0f, 0f, 0f, 1f, 0f
                            )
                        )
                    )
                }
            )
            "vivid" -> ColorMatrixColorFilter(ColorMatrix().apply { setSaturation(1.45f) })
            "moody" -> ColorMatrixColorFilter(
                ColorMatrix().apply {
                    setSaturation(0.75f)
                    postConcat(
                        ColorMatrix(
                            floatArrayOf(
                                0.78f, 0f, 0f, 0f, -14f,
                                0f, 0.82f, 0f, 0f, -12f,
                                0f, 0f, 0.92f, 0f, -4f,
                                0f, 0f, 0f, 1f, 0f
                            )
                        )
                    )
                }
            )
            else -> null
        }
    }
}
