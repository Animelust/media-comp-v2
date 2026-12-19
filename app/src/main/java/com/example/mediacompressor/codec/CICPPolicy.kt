package com.example.mediacompressor.codec

/** Pure validation rules for CICP tags attached to decoded RGB samples. */
internal object CICPPolicy {
    fun isSupported(primaries: Int, transfer: Int): Boolean =
        (primaries == 1 || primaries == 9 || primaries == 12) &&
            (transfer == 1 || transfer == 8 || transfer == 13 ||
                transfer == 16 || transfer == 17 || transfer == 18)

    /**
     * If a container provides any CICP information, require a complete supported pair and
     * require every known decoded-space component to agree with it. Missing container CICP
     * may be inferred from a named Android colour space by the caller.
     */
    fun isCompatible(
        declaredPrimaries: Int?,
        declaredTransfer: Int?,
        decodedPrimaries: Int?,
        decodedTransfer: Int?,
    ): Boolean {
        if (declaredPrimaries == null && declaredTransfer == null) return true
        if (declaredPrimaries == null || declaredTransfer == null) return false
        if (!isSupported(declaredPrimaries, declaredTransfer)) return false
        if (decodedPrimaries != null && decodedPrimaries != declaredPrimaries) return false
        if (decodedTransfer != null && decodedTransfer != declaredTransfer) return false
        return true
    }
}
