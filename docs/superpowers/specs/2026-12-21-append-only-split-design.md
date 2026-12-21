# Append-only JVM split design

**Date:** 2026-12-21
**Base:** `e1d922eefb6b65887c6cc4bd98370ad2d7ba8b45`
**Branch:** `feat/append-only-split`

## Problem

`KotlinToplevelBuilder` assigns top-level functions and variables to JVM source files positionally, in batches of 300. Inserting one declaration changes every later batch boundary. In kffi, adding `TransformProcessType` moved five existing public properties to different JVM facade classes, so previously compiled consumers can fail with `NoSuchMethodError` or `NoSuchFieldError`.

Structs, unions, enums, typedefs, constants, Objective-C classes, protocols, and categories already use name-keyed slots. Only functions and variables need an append-only route.

## Approved approach

Add repeatable `--append-function NAME` and `--append-var NAME` options, orthogonal to `--include-function` and `--include-var`:

- Include options select which declarations are emitted.
- Append options route selected, emitted top-level functions or variables to a dedicated append pool instead of the positional main pool.
- The main pool keeps its existing visitation order and batch counters. Every pre-existing main-pool file therefore remains byte-identical when a new append-listed declaration is inserted or an existing declaration is reordered.
- The append pool has independent batches of 300. Its files are named `<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_1.kt`, `<Header>FunctionsAppend_2.kt`, and so on.
- Append-pool members retain their relative visitation order. Adding enough append-pool members to cross a 300 boundary can move later append-pool members between append files; the main pool is unaffected.

This does not pin owners against arbitrary SDK visitation-order changes for declarations that are not append-listed. An explicit name-to-batch map remains a separate possible future feature. Name-hash batching is rejected because it would reassign existing facades once and could exceed the 300-declaration batch limit.

## Emission architecture

Deferral happens only in `KotlinToplevelBuilder.visitScoped` while emitting TOPLEVEL members:

1. Run all existing TOPLEVEL pre-scans against the original member order.
2. Emit non-append members through the existing main-pool path.
3. Perform the existing NSObject synthesis.
4. Re-visit append-listed functions and variables in their original relative order with an append-mode flag and independent append-pool counters.

Do not reorder the shared declaration tree before `NameMangler` or the KMP builders. Nested class naming is order-dependent, and KMP generation does not use these JVM batches.

`visitFunction` and `visitVariable` share slot-selection and counter-advance helpers. In append mode they select `functionsAppend` / `functionsAppend_N`; otherwise their existing `functions` / `functionsN` keys and behavior remain unchanged. `slotToFile` maps append keys explicitly before the existing generic `functions` branch.

## Option validation

- Append options require `--split-output`.
- Append options are rejected for `--multiplatform` generation.
- Every `--append-function` name must identify an emitted top-level `Declaration.Function`; every `--append-var` name must identify an emitted top-level `Declaration.Variable`.
- Unknown names, wrong declaration kinds, and names removed by filters are generation errors, not silent no-ops.
- New `Options`, `KotlinGenerator`, and `KotlinToplevelBuilder` parameters are appended with empty-set defaults so existing source callers keep their behavior.

## kffi adoption

`scripts/gen-kffi-objc.sh` keeps `--include-function TransformProcessType` and `--include-struct ProcessSerialNumber`, keeps the HIServices library lookup, and adds `--append-function TransformProcessType`.

Expected regenerated result against kffi base `4639b4a`:

- Every pre-existing `ObjCSubsetFunctions*.kt` file is byte-identical.
- `TransformProcessType` is emitted in new `functions/ObjCSubsetFunctionsAppend.kt`.
- `ProcessSerialNumber` is additive in `types/ObjCSubsetTypes.kt`.
- `ObjCSubset_h.kt` differs only by the additive HIServices lookup line.
- `javap` confirms the five previously moved properties are back on `ObjCSubsetFunctions_12Kt` through `ObjCSubsetFunctions_16Kt`, and `TransformProcessType` is on `ObjCSubsetFunctionsAppendKt`.

## Verification

Use TDD and subagent reviews. Tests cover:

1. A 301-declaration characterization test showing the current 300 boundary and the owner move caused by a mid-sequence insertion.
2. Append stability: with the inserted function append-listed, every baseline main-pool file is byte-identical and only the append file is added.
3. Variable symmetry through the shared function/variable counter.
4. Append-pool overflow at 301 appended declarations.
5. Unknown names, wrong kinds, filtered declarations, non-split use, and multiplatform rejection.
6. CLI wiring for both new options and empty defaults in `Options`.
7. Focused tests plus the full kextract suite, comparing against the recorded baseline: 568 tests, 9 pre-existing `_xlocale has no Clang size` failures in `ObjCGeneratorTest`, 4 skipped. No new failure is acceptable.
8. kffi generator `--check`, fresh JVM tests, native activation probe, and the `javap` facade-owner check above.

## Scope and publication

Implementation occurs only in `/Users/chaos/workspace/kadre-dig/worktrees/kextract-append-only`. Local Conventional Commits are allowed after green tests and review. No push, upstream PR, kffi submodule pin update, or kffi PR is performed without the corresponding user authorization. Never add `Generated by` or `Co-Authored-By` trailers.
