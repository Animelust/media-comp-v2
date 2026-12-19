package com.example.mediacompressor.codec

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class CICPPolicyTest {
    @Test
    fun acceptsSupportedPrimariesAndTransferPairs() {
        assertTrue(CICPPolicy.isSupported(1, 13)) // sRGB
        assertTrue(CICPPolicy.isSupported(9, 16)) // BT.2020 PQ
        assertTrue(CICPPolicy.isSupported(9, 18)) // BT.2020 HLG
        assertTrue(CICPPolicy.isSupported(12, 13)) // Display P3
        assertTrue(CICPPolicy.isSupported(1, 8)) // Linear sRGB primaries
    }

    @Test
    fun rejectsUnsupportedPrimariesOrTransferValues() {
        assertFalse(CICPPolicy.isSupported(0, 13))
        assertFalse(CICPPolicy.isSupported(12, 2))
        assertFalse(CICPPolicy.isSupported(11, 18))
    }

    @Test
    fun allowsAbsentContainerCicpToBeInferredFromNamedDecoderSpace() {
        assertTrue(CICPPolicy.isCompatible(null, null, 1, 13))
        assertTrue(CICPPolicy.isCompatible(null, null, 12, 13))
    }

    @Test
    fun rejectsPartialOrUnsupportedContainerCicp() {
        assertFalse(CICPPolicy.isCompatible(9, null, 9, 16))
        assertFalse(CICPPolicy.isCompatible(null, 16, 9, 16))
        assertFalse(CICPPolicy.isCompatible(9, 2, null, null))
    }

    @Test
    fun rejectsContainerCicpThatConflictsWithDecodedColourSpace() {
        assertFalse(CICPPolicy.isCompatible(1, 13, 12, 13))
        assertFalse(CICPPolicy.isCompatible(9, 16, 9, 18))
        assertTrue(CICPPolicy.isCompatible(12, 13, 12, 13))
    }

    @Test
    fun acceptsSupportedContainerCicpWhenDecoderSpaceIsUnknown() {
        assertTrue(CICPPolicy.isCompatible(9, 16, null, null))
        assertTrue(CICPPolicy.isCompatible(12, 13, null, null))
    }
}
