package com.weighttrack.ui.settings

import androidx.compose.material3.MaterialTheme
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import com.google.common.truth.Truth.assertThat
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

/**
 * A settings switch row is one control: the words toggle it as well as the switch, and a screen
 * reader hears one switch with its label rather than a line of text followed by a nameless one.
 */
@RunWith(RobolectricTestRunner::class)
class ToggleRowTest {

    @get:Rule
    val compose = createComposeRule()

    private val label = "Hide the number while weighing in"

    private fun row(checked: Boolean, onChange: (Boolean) -> Unit) {
        compose.setContent {
            MaterialTheme {
                ToggleRow(label = label, checked = checked, onCheckedChange = onChange)
            }
        }
    }

    @Test
    fun `tapping the words toggles the row`() {
        val changes = mutableListOf<Boolean>()
        row(checked = false) { changes += it }

        compose.onNodeWithText(label).performClick()

        assertThat(changes).containsExactly(true)
    }

    @Test
    fun `tapping the words of a row that is on turns it off`() {
        val changes = mutableListOf<Boolean>()
        row(checked = true) { changes += it }

        compose.onNodeWithText(label).performClick()

        assertThat(changes).containsExactly(false)
    }

    @Test
    fun `a screen reader hears one switch named by its label`() {
        row(checked = true) {}

        val toggles = compose.onAllNodes(isToggleable()).fetchSemanticsNodes()
        assertThat(toggles).hasSize(1)
        val node = compose.onNode(isToggleable() and SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.Switch))
            .fetchSemanticsNode()
        val config = node.config
        assertThat(config.getOrNull(SemanticsProperties.Text)?.map { it.text }.orEmpty())
            .containsExactly(label)
        assertThat(config.getOrNull(SemanticsProperties.ToggleableState)).isEqualTo(ToggleableState.On)
        // Named once. A description on top of the text has TalkBack read the label twice.
        assertThat(config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()).isEmpty()
    }

    @Test
    fun `the row is a full size touch target`() {
        row(checked = false) {}

        // Touch bounds, as the accessibility gate reads them: a switch draws 32dp tall and is
        // given the rest of its 48dp as touch area.
        val node = compose.onNode(isToggleable()).fetchSemanticsNode()
        val heightDp = with(compose.density) { node.touchBoundsInRoot.height.toDp() }
        assertThat(heightDp.value).isAtLeast(48.dp.value)
    }
}
