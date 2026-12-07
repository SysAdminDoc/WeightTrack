package com.weighttrack.ui.scale

import android.content.Context
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.google.common.truth.Truth.assertThat
import com.weighttrack.R
import com.weighttrack.ble.ScaleDevice
import com.weighttrack.ble.ScaleKind
import com.weighttrack.ble.ScaleMatch
import com.weighttrack.ble.ScaleProblem
import com.weighttrack.core.format.WeightFormatter
import com.weighttrack.core.model.WeightUnit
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

    private fun show(state: ScaleUiState, onRetry: () -> Unit = {}) {
        compose.setContent {
            WeightTrackTheme {
                ScaleScreen(
                    state = state,
                    permissions = emptyList(),
                    onRetry = onRetry,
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

    /** Whether the fragment is anywhere a person or a screen reader would meet it. */
    private fun mentions(fragment: String): Boolean =
        compose.onAllNodes(
            hasText(fragment, substring = true) or hasContentDescription(fragment, substring = true),
            useUnmergedTree = true,
        ).fetchSemanticsNodes().isNotEmpty()

    @Test
    fun `a scale that was found and then dropped is not blamed on Bluetooth`() {
        show(ScaleUiState(stage = ScaleStage.BLOCKED, problem = ScaleProblem.CONNECTION_LOST))

        // "Nothing to listen with" sent somebody to a Bluetooth switch that was already on.
        assertThat(says(R.string.scale_connection_lost_headline)).isTrue()
        assertThat(says(R.string.scale_nothing_to_listen_with)).isFalse()
        assertThat(says(R.string.scale_the_scale_stopped_talking_before_it)).isTrue()
    }

    @Test
    fun `a phone with Bluetooth off is still told there is nothing to listen with`() {
        // The control: the old headline is right for the problems it was written for.
        show(ScaleUiState(stage = ScaleStage.BLOCKED, problem = ScaleProblem.BLUETOOTH_OFF))

        assertThat(says(R.string.scale_nothing_to_listen_with)).isTrue()
        assertThat(says(R.string.scale_connection_lost_headline)).isFalse()
    }

    @Test
    fun `a scale that forgot its pairing can be searched for again without leaving`() {
        var retries = 0
        show(
            ScaleUiState(stage = ScaleStage.BLOCKED, problem = ScaleProblem.BOND_LOST),
            onRetry = { retries++ },
        )

        // The way to remove the pairing stays, and coming back from it has somewhere to go.
        assertThat(says(R.string.scale_open_bluetooth_settings)).isTrue()
        compose.onNodeWithText(context.getString(R.string.scalescreen_try_again)).performClick()
        assertThat(retries).isEqualTo(1)
    }

    @Test
    fun `a phone with Bluetooth off has one way on`() {
        // The control: every other problem already ends in a single "Try again".
        show(ScaleUiState(stage = ScaleStage.BLOCKED, problem = ScaleProblem.BLUETOOTH_OFF))

        assertThat(
            compose.onAllNodes(hasText(context.getString(R.string.scalescreen_try_again)))
                .fetchSemanticsNodes(),
        ).hasSize(1)
    }

    @Test
    fun `each way of being stuck has its own headline`() {
        fun blocked(problem: ScaleProblem) =
            headlineRes(ScaleUiState(stage = ScaleStage.BLOCKED, problem = problem))

        assertThat(blocked(ScaleProblem.CONNECTION_LOST))
            .isEqualTo(R.string.scale_connection_lost_headline)
        assertThat(blocked(ScaleProblem.BOND_LOST)).isEqualTo(R.string.scale_pairing_lost_headline)
        listOf(
            ScaleProblem.NO_BLUETOOTH_HARDWARE,
            ScaleProblem.BLUETOOTH_OFF,
            ScaleProblem.PERMISSION_MISSING,
            ScaleProblem.SCAN_FAILED,
        ).forEach { problem ->
            assertThat(blocked(problem)).isEqualTo(R.string.scale_nothing_to_listen_with)
        }
    }

    @Test
    fun `a saved weigh-in prints what the scale measured`() {
        // The control for the hidden case below: these are the things that go missing.
        show(
            ScaleUiState(
                stage = ScaleStage.SAVED,
                reading = reading,
                savedGrams = reading.grams,
                match = ScaleMatch.MATCHES,
                connectedTo = scale,
            ),
        )

        assertThat(mentions(WeightFormatter.full(reading.grams, WeightUnit.KG))).isTrue()
        assertThat(mentions("22.5")).isTrue()
        assertThat(says(R.string.scale_what_the_scale_measured)).isTrue()
        assertThat(says(R.string.scale_number_hidden)).isFalse()
    }

    @Test
    fun `a hidden weigh-in says it is saved and prints no number`() {
        show(
            ScaleUiState(
                stage = ScaleStage.SAVED,
                reading = reading,
                savedGrams = reading.grams,
                match = ScaleMatch.MATCHES,
                connectedTo = scale,
                hideNumber = true,
            ),
        )

        assertThat(says(R.string.scale_saved)).isTrue()
        assertThat(says(R.string.scale_number_hidden)).isTrue()
        assertThat(mentions("81")).isFalse()
        assertThat(mentions("22.5")).isFalse()
        assertThat(says(R.string.scale_what_the_scale_measured)).isFalse()
    }

    @Test
    fun `a hidden weigh-in does not print the number while it is still moving`() {
        show(
            ScaleUiState(
                stage = ScaleStage.WAITING_FOR_WEIGHT,
                liveGrams = 81_300,
                connectedTo = scale,
                hideNumber = true,
            ),
        )

        assertThat(says(R.string.scale_step_on_the_scale)).isTrue()
        assertThat(mentions("81")).isFalse()
    }

    @Test
    fun `a search nothing has answered says what to check`() {
        show(ScaleUiState(stage = ScaleStage.SEARCHING, searchedAWhile = true))

        assertThat(says(R.string.scale_nothing_answered_heading)).isTrue()
        assertThat(says(R.string.scale_nothing_answered_wake)).isTrue()
        assertThat(says(R.string.scale_nothing_answered_other_app)).isTrue()
        assertThat(says(R.string.scale_nothing_answered_kinds)).isTrue()
    }

    @Test
    fun `a search that has only just started says nothing of the sort`() {
        show(ScaleUiState(stage = ScaleStage.SEARCHING))

        assertThat(says(R.string.scale_looking_for_your_scale)).isTrue()
        assertThat(says(R.string.scale_nothing_answered_heading)).isFalse()
    }

    @Test
    fun `a search with a scale to pick offers the scale and not the hint`() {
        show(
            ScaleUiState(
                stage = ScaleStage.SEARCHING,
                searchedAWhile = true,
                devices = listOf(scale),
            ),
        )

        assertThat(says(R.string.scale_use_this_one)).isTrue()
        assertThat(says(R.string.scale_nothing_answered_heading)).isFalse()
    }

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
