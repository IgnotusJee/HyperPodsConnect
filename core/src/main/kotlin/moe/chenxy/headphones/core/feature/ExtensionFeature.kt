package moe.chenxy.headphones.core.feature

@JvmInline
value class ExtensionFeatureId(val value: String) {
    init {
        require(value.length in 1..64 && PATTERN.matches(value)) { "Invalid extension feature ID" }
    }

    val namespace: String get() = value.substringBefore(':')

    companion object {
        private val PATTERN = Regex("[a-z0-9._-]+:[a-z0-9._-]+")
    }
}

data class ExtensionFeatureCapability(
    val id: ExtensionFeatureId,
    val version: Int,
    val canRead: Boolean,
    val canWrite: Boolean,
    val evidence: EvidenceLevel,
    val allowedValues: Set<String> = emptySet(),
) {
    init {
        require(version > 0) { "Extension version must be positive" }
        validateAllowedValues()
    }

    val isWritable: Boolean get() = canWrite && evidence == EvidenceLevel.VERIFIED

    internal fun validateAllowedValues() {
        require(allowedValues.size <= 32) { "Too many extension allowed values" }
        allowedValues.forEach(ExtensionPayloadLimits::valueBytes)
    }
}

object ExtensionPayloadLimits {
    const val MAX_ENTRIES = 32
    const val MAX_VALUE_BYTES = 256
    const val MAX_PAYLOAD_BYTES = 16_384

    fun valueBytes(value: String): Int {
        require(value.length <= MAX_VALUE_BYTES) { "Extension value is too large" }
        return value.encodeToByteArray(throwOnInvalidSequence = true).size.also {
            require(it <= MAX_VALUE_BYTES) { "Extension value is too large" }
        }
    }

    /** The 16 KiB budget counts logical UTF-8 IDs and scalar values, excluding JSON escaping and envelope overhead. */
    fun validate(
        capabilities: Map<ExtensionFeatureId, ExtensionFeatureCapability> = emptyMap(),
        values: Map<ExtensionFeatureId, FeatureValue<String>> = emptyMap(),
    ) {
        require(capabilities.size <= MAX_ENTRIES && values.size <= MAX_ENTRIES) { "Too many extension features" }
        require(distinctEntries(capabilities, values) <= MAX_ENTRIES) { "Too many extension features" }
        for ((id, capability) in capabilities) {
            require(id == capability.id) { "Extension capability does not match its key" }
            capability.validateAllowedValues()
        }
        require(capabilityBytes(capabilities) + values.entries.sumOf(::stateEntryBytes) <= MAX_PAYLOAD_BYTES) {
            "Extension payload is too large"
        }
    }

    /** Fits independently validated state values into a snapshot while preserving the profile. */
    internal fun fitSnapshotValues(
        capabilities: Map<ExtensionFeatureId, ExtensionFeatureCapability>,
        values: Map<ExtensionFeatureId, FeatureValue<String>>,
    ): Map<ExtensionFeatureId, FeatureValue<String>> {
        var remainingBytes = MAX_PAYLOAD_BYTES - capabilityBytes(capabilities)
        if (distinctEntries(capabilities, values) <= MAX_ENTRIES &&
            values.entries.sumOf(::stateEntryBytes) <= remainingBytes
        ) return values

        // On overflow, keep only values declared in the current profile that fit.
        return buildMap {
            for (entry in values.entries) {
                if (entry.key !in capabilities) continue
                val bytes = stateEntryBytes(entry)
                if (bytes <= remainingBytes) {
                    put(entry.key, entry.value)
                    remainingBytes -= bytes
                }
            }
        }
    }

    private fun distinctEntries(
        capabilities: Map<ExtensionFeatureId, ExtensionFeatureCapability>,
        values: Map<ExtensionFeatureId, FeatureValue<String>>,
    ): Int = capabilities.size + values.keys.count { it !in capabilities }

    private fun capabilityBytes(capabilities: Map<ExtensionFeatureId, ExtensionFeatureCapability>): Int =
        capabilities.entries.sumOf { (id, capability) -> id.value.length + capability.allowedValues.sumOf(::valueBytes) }

    private fun stateEntryBytes(entry: Map.Entry<ExtensionFeatureId, FeatureValue<String>>): Int =
        entry.key.value.length +
            (entry.value.confirmed?.let(::valueBytes) ?: 0) +
            (entry.value.pending?.let(::valueBytes) ?: 0)
}
