package com.weighttrack.ui.scale

import android.content.Context
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.weighttrack.R
import com.weighttrack.ble.ScaleDevice
import com.weighttrack.ble.ScaleKind
import com.weighttrack.ble.ScaleMatch
import com.weighttrack.core.scale.ScaleReading
import com.weighttrack.ui.theme.WeightTrackTheme
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/**
 * What the weigh-in screen says, for the states the first run against a real radio got wrong.
 *
 * A tall window, so the list composes every card and "is not on screen" means it was left out
 * and not that it was below the fold.
 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(qualifiers = "w411dp-h1600dp")
class ScaleScreenTest {

    @get:Rule
    val compose = createComposeRule()

    private val context: Context = ApplicationProvider.getApplicationContext()
    private val scale = ScaleDevice("11:22:33:44:55:66", "Weigh", ScaleKind.STANDARD_SERVICE)

    /** 81.5 kg and 22.5% body fat, neither of which appears in any wording on the screen. */
    private val reading = ScaleReading(grams = 81_500, bodyFatPercent = 22.5)

    private fun show(state: ScaleUiState) {
        compose.setContent {
            WeightTrackTheme {
                ScaleScreen(
                    state = state,
                    permissions = emptyList(),
                    onRetry = {},
                    onConnect = {},
                    onSave = {},
                    onSaveToSuggested = {},
                    onSaveTo = {},
                    onDiscard = {},
                    onForgetScale = {},
                    onBack = {},
                )
            }
        }
        compose.waitForIdle()
    }

    /** Whatever the case: a section heading is drawn in capitals. */
    private fun says(resource: Int): Boolean =
        compose.onAllNodes(
            hasText(context.getString(resource), ignoreCase = true),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a reading that needs a yes asks for one`() {
        // The control for the test below.
        show(
            ScaleUiState(
                stage = ScaleStage.MEASURED,
                reading = reading,
                match = ScaleMatch.OUT_OF_RANGE,
                connectedTo = scale,
            ),
        )

        assertThat(says(R.string.scale_that_is_a_long_way_from)).isTrue()
        assertThat(says(R.string.scale_not_me)).isTrue()
    }

    @Test
    fun `a reading that has been saved is not asked about again`() {
        // "Not me" under "Saved" threw nothing away: the weight was already in the log.
        show(
            ScaleUiState(
                stage = ScaleStage.SAVED,
                reading = reading,
                savedGrams = reading.grams,
                match = ScaleMatch.OUT_OF_RANGE,
                connectedTo = scale,
            ),
        )

        assertThat(says(R.string.scale_saved)).isTrue()
        assertThat(says(R.string.scale_that_is_a_long_way_from)).isFalse()
        assertThat(says(R.string.scale_not_me)).isFalse()
    }
}
