/*
 * SPDX-FileCopyrightText: 2024-2026 Anjishnu Nandi <https://github.com/cromaguy>
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package chromahub.rhythm.app.core.domain.playback

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class StartupAutoPlayPolicyTest {

    @Test
    fun shouldAutoPlayOnLaunch_onlyPermitsFirstReadyPlaybackWhenSafeAndEnabled() {
        assertTrue(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = false,
                hasControllerItems = true,
            )
        )

        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = false,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = false,
                hasControllerItems = true,
            )
        )
        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = true,
                isAlreadyPlaying = false,
                hasControllerItems = true,
            )
        )
        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = true,
                hasControllerItems = true,
            )
        )
        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = false,
                hasControllerItems = false,
            )
        )
    }

    @Test
    fun `returns false when startup auto-play is suppressed`() {
        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = false,
                hasControllerItems = true,
                isStartupAutoPlaySuppressed = true
            )
        )
    }

    @Test
    fun `returns false when queue restoration is still in flight`() {
        assertFalse(
            StartupAutoPlayPolicy.shouldAutoPlayOnLaunch(
                autoPlayEnabled = true,
                hasHandledStartupAutoPlay = false,
                isAlreadyPlaying = false,
                hasControllerItems = true,
                isRestoringQueue = true
            )
        )
    }
}
