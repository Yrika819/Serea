# Serea's narrow serde_json patch

## Provenance

This directory retains the published `serde_json` **1.0.157** crate from
crates.io, downloaded from the crates.io download endpoint and checked against
the registry checksum. It is licensed under MIT OR Apache-2.0; both original
license files are retained.

- Published archive SHA-256:
  `debc07d7854b58dfc9e9b75c1ed833dbc8fa7e5a1458fc0c7e33d217567eb9cc`.
- Upstream Git revision recorded in the original `.cargo_vcs_info.json`:
  `fb0e0849a5f39efdf2847519d762fd130ec9f290`.
- The normalized `Cargo.toml`, `Cargo.toml.orig`, build
  script, original README, licenses, and every published test/fixture are
  retained unchanged. Cargo's local `.cargo-ok` extraction marker is omitted;
  it is not part of the published crate.
- Only `src/value/de.rs`, `src/number.rs`, `src/raw.rs`, `src/de.rs`,
  `src/read.rs`, and `src/error.rs` differ from published upstream source. This
  note is the only additional file.
- The upstream `Cargo.lock` has one change: its development-only dependency on
  the registry `serde_json` moved from 1.0.154 to 1.0.157, so that no lockfile
  names an affected version.
- 1.0.157 replaced 1.0.151 for RUSTSEC-2026-0649, RUSTSEC-2026-0650, and
  RUSTSEC-2026-0659. Regression coverage for all three lives in
  `crates/serea-protocol/tests/json_advisory_regressions.rs`.

## Reason and exact changes

Frozen P2A N3 (Major, review `47586732`, closure §4.6) concerns ordinary JSON
objects whose first key is `$serde_json::private::Number` or
`$serde_json::private::RawValue`. With `arbitrary_precision`/`raw_value` enabled,
upstream's `Value` visitor interprets those literal keys as synthetic Serde
transport, replacing the object or rejecting otherwise valid JSON. This
violates opaque payload/extension retention.

The patch preserves both required features and public `Value`/`Map` APIs:

1. `value/de.rs`: the key classifier requests `deserialize_any`; ordinary
   string keys always stay literal. Only a newtype-wrapped marker key selects
   internal Number/RawValue transport.
2. `number.rs` and `raw.rs`: the internal synthetic-key deserializers emit a
   newtype-wrapped marker for `deserialize_any`, while retaining explicit
   string/identifier decoding. Marker-key consumers also accept the newtype
   after buffering. Serde derive's `ContentVisitor` retains it as
   `Content::Newtype`, and `ContentDeserializer` replays it, so flattened
   extension fields do not erase the distinction.
3. `number.rs`: arbitrary-precision `Number::deserialize_any` replays native
   i64/u64 values directly and every other number through its exact synthetic
   map. Eager u128/i128 events are unsupported by Serde's flatten buffer, and
   an f64 fallback can respell a precise number. Explicit typed numeric
   deserialization methods are unchanged.

Literal JSON and explicit `Value::Object` keys cannot manufacture that Serde
newtype signal. No keys are reserved or banned, and no numeric precision
feature is disabled. This is a transport discriminator, not an authorization
mechanism for arbitrary custom deserializers.

## Differences added with 1.0.157

4. `de.rs`, `read.rs`, `error.rs`: upstream 1.0.157 rejects a `RawValue` whose
   text holds an object with the RawValue token as its first key
   (`unsupported nesting of RawValue`). That is upstream's defence against
   RUSTSEC-2026-0650, where a literal key restarted the parser with a fresh
   recursion budget. Changes 1 and 2 already keep every literal key literal, so
   that restart cannot happen here, and the rejection would refuse valid opaque
   JSON. The check, its helper `starts_with_ascii_token`, and the
   `NestedRawValue` error code are removed. The RawValue validation that fixes
   RUSTSEC-2026-0649 is kept. **Do not remove changes 1 or 2 while this removal
   is in place:** the two together are what closes RUSTSEC-2026-0650.
5. `number.rs`: the hidden, non-public `Number::from_string_unchecked` inherent
   method is restored as in 1.0.151. `jsonschema` 0.58.3 calls it, and 1.0.157
   moved it to a test-only trait.

## Upstream tests that fail by design

The published tests are retained unchanged. With `arbitrary_precision` and
`raw_value` enabled, two fail against this patch:

- `test_nested_fake_raw_value` expects the rejection removed by change 4. Here
  the input parses as one literal object.
- `regression::issue520` also fails with the earlier 1.0.151 patch; it depends
  on the replay events changed by change 3.

## Scope and compatibility limits

This is not a general Serde compatibility, numeric arithmetic, schema, or
resource-budget rewrite. The raw numeric parser, serializer, recursion limits,
and protocol types/canonicalization are unchanged. Serea's separate
`jsonschema-value` patch and exact generation decoder remain required.

The patch deliberately changes the private synthetic-key representation and
`Number::deserialize_any` replay events. Third-party deserializers/visitors
that depend on upstream's old private marker maps or eager u128/i128/f64
`deserialize_any` events may need adaptation; no compatibility guarantee for
such consumers or other serialization formats is made. Typed u128/i128/f64
requests retain their original decoding paths.

Regression coverage lives in
`crates/serea-protocol/tests/json_value_preservation.rs`: literal marker maps,
escaped keys, invalid marker values, nesting, raw string/slice/reader inputs,
owned/borrowed Value replay, actual action arguments and Trace extensions,
two derive-flatten layers, genuine precise numbers/RawValue transport,
explicit numeric targets, and exact schema classification. Original upstream
tests remain intact; retaining them is not a claim they have all been run.

The workspace pins `serde_json = "=1.0.157"` and patches crates.io to this
path. `jsonschema` 0.58.3 builds only with this patch in place (change 5), so a
build outside the workspace must repeat it, as
`tools/check_core_api_boundary.py` does. The standalone jsonschema-value regression workspace has its own path
patch because it does not inherit the root workspace's patches.

## Upgrade and removal

Do not remove this patch merely because a dependency version changes or an
unrelated test suite passes. First verify that an upstream release preserves
literal marker objects on raw and owned/borrowed Value paths, retains the
synthetic discriminator through derive flatten, and preserves exact numeric
replay, generation/schema parity, and canonical/error tests on stable and the
workspace MSRV.

Once an upstream release provides those guarantees, update the exact pin,
remove the root and standalone-harness serde_json path patches and the vendor
workspace exclusion, update their lockfiles offline where possible, then
remove this directory. Retain the protocol regression tests. If upgrading
before an upstream fix, rebase only these source changes against the
published crate, preserve its manifest/licenses/tests, and refresh provenance
and this note.
