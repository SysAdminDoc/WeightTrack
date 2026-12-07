package com.weighttrack.data.prefs

import com.google.common.truth.Truth.assertThat
import com.weighttrack.data.testSettingsRepository
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Test

/**
 * Whether the weigh-in screen prints what the scale measured.
 *
 * Somebody who follows the trend and would rather not see a single morning can cover the scale's
 * display, or buy a scale that hides it. Neither helps if the phone that reads the scale then
 * shows the weight in the largest type it has. The switch has to stick, because the moment it
 * matters is the one where the person is already standing on the scale.
 */
class HideWeighInNumberTest {

    @Test
    fun `the number is printed until somebody says otherwise`() = runTest {
        val settings = testSettingsRepository()

        assertThat(settings.settings.first().hideWeighInNumber).isFalse()
    }

    @Test
    fun `hiding it is remembered`() = runTest {
        val settings = testSettingsRepository()

        settings.setHideWeighInNumber(true)

        assertThat(settings.settings.first().hideWeighInNumber).isTrue()
    }

    @Test
    fun `showing it again is remembered too`() = runTest {
        // The positive control. Without it the test above would pass against a setting that
        // could only ever go one way.
        val settings = testSettingsRepository()

        settings.setHideWeighInNumber(true)
        settings.setHideWeighInNumber(false)

        assertThat(settings.settings.first().hideWeighInNumber).isFalse()
    }

    /**
     * It is about what one phone prints, so it must not travel.
     *
     * The stamped writes are the ones sync compares and copies between devices. A tablet on the
     * kitchen wall and the phone somebody weighs in with are allowed to disagree about this.
     */
    @Test
    fun `it is not stamped, so it does not sync`() = runTest {
        val settings = testSettingsRepository()
        val before = settings.settings.first().updatedAtUtcMillis

        settings.setHideWeighInNumber(true)

        assertThat(settings.settings.first().updatedAtUtcMillis).isEqualTo(before)
    }

    @Test
    fun `a stamped setting still stamps`() = runTest {
        // The control for the test above: proves updatedAtUtcMillis moves at all.
        val settings = testSettingsRepository()
        val before = settings.settings.first().updatedAtUtcMillis

        settings.setTrendWindowDays(21)

        assertThat(settings.settings.first().updatedAtUtcMillis).isGreaterThan(before)
    }
}
