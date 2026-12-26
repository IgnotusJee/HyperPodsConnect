package org.hyperpods.connect.integration

import moe.chenxy.headphones.core.feature.NoiseControlMode
import moe.chenxy.headphones.core.feature.SpatialAudioMode
import org.junit.Assert.assertEquals
import org.junit.Test

class HyperOsValueMappingTest {
    @Test
    fun `HyperOS ANC and spatial values map to vendor neutral modes`() {
        assertEquals(NoiseControlMode.NOISE_CANCELLATION, HyperOsHeadphoneAdapter.noiseControlFromPlatform(2))
        assertEquals(NoiseControlMode.TRANSPARENCY, HyperOsHeadphoneAdapter.noiseControlFromPlatform(3))
        assertEquals(SpatialAudioMode.HEAD_TRACKING, HyperOsHeadphoneAdapter.spatialAudioFromPlatform(11))
    }
}
