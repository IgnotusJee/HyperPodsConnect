# OPPO device-capture fixtures

Accepted captures live under [`testdata/fixtures/oppo/device-capture/`](../../../../../testdata/fixtures/oppo/device-capture/)
for JVM regression tests. This directory holds the conventions and metadata template.

This directory is reserved for sanitized, real-device captures. Do not copy raw
HCI snoops, real Bluetooth addresses, account data, tokens, or firmware binaries
into the repository.

Each accepted fixture should use a pair of files:

- `<model>-<firmware>-<scenario>.hex`: ordered TX/RX frames with addresses and
  unrelated traffic removed;
- `<model>-<firmware>-<scenario>.metadata.md`: model, firmware, transport,
  actual service UUID, phone model, Android/HyperOS version, capture time,
  scenario, expected decoded result, and sanitization notes.

The [archived Phase 0 baseline](../../../../archive/PHASE0_OPPO_BASELINE.md) lists the original
capture scenarios. Keep static vectors under [`official-source/`](../../../../../testdata/fixtures/oppo/official-source/)
with their source label. Reserve `device-capture` for observed frames.

