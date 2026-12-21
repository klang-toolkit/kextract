# Append-only JVM split design

**Date:** 2026-12-21
**Base:** `e1d922eefb6b65887c6cc4bd98370ad2d7ba8b45`
**Branch:** `feat/append-only-split`
**Revision:** 2 — strict guards and clarified stability contract

## Problem

`KotlinToplevelBuilder` assigns top-level functions and variables to JVM source files positionally, in batches of 300. Inserting one declaration changes later batch boundaries. In kffi, adding `TransformProcessType` moved five existing public properties to different JVM facade classes, so previously compiled consumers can fail with `NoSuchMethodError` or `NoSuchFieldError`.

Structs, unions, enums, typedefs, constants, Objective-C classes, protocols, and categories already use name-keyed slots. Only functions and variables need an append-only route.

## Approved approach

Add repeatable `--append-function NAME` and `--append-var NAME`, orthogonal to `--include-function` and `--include-var`:

- Include options select which declarations are emitted.
- Append options route selected, emitted top-level functions or variables to a dedicated append pool instead of the positional main pool.
- The main emission order and counters are unchanged. Append-pool members retain their relative order and use independent batches of 300.
- Append files are `<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_1.kt`, `<Header>FunctionsAppend_2.kt`, and so on.
- Crossing a 300 boundary inside the append pool can move later append-pool members between append files; the main pool is unaffected.

Name-hash batching is rejected because it would reassign existing facades once and could exceed the batch limit. An explicit name-to-batch map remains a separate possible future feature for SDK reorder drift.

## Strict stability contract

When either append set is non-empty, generation performs two JVM passes:

1. **Reference pass:** build a root containing the same declarations except the append-listed top-level functions/variables, with empty append sets.
2. **Actual pass:** build the original root with append deferral enabled.

Compare the final `KotlinSourceFile` paths and contents, after availability opt-in processing:

- Every reference file must exist at the same path in the actual output.
- The reference root header file and every reference file in the positional `functions` pool must be byte-identical in the actual output.
- The only additional actual files allowed are `<Header>FunctionsAppend*.kt` files in `functions`.
- Any missing reference file, changed root/positional file, or additional non-append file is a generation error.

Existing name-keyed files (`types`, `enums`, `options`, `classes`, `protocols`) must remain present, but their contents are not byte-pinned: append-related type-surface analysis may change them. Their owners remain name-keyed. This limitation is explicit rather than claiming that every byte of every file is stable.

This differential check rejects global side effects instead of enumerating them. In particular, a first `@PlatformAvailability` introduces a non-append `PlatformAvailability.kt` and changes root/positional opt-in prefixes, so it is rejected. If the reference already has availability opt-in, that opt-in is already present in both passes. Generated-adapter naming or type-surface changes that alter root/positional files are also rejected.

The reference and actual passes share declaration nodes. Existing builder `Skip` mutations must be idempotent for this approach to be valid; tests must run the reference path repeatedly and the full suite to detect shared-state contamination. Any contamination blocks this approach rather than being ignored. The cost is one extra generation only when append options are used.

`--use-init-method` is rejected with append options because deferred visitors would write private append handles into the shared main `initSlot`.

## Emission architecture

Deferral happens only in `KotlinToplevelBuilder.visitScoped` while emitting TOPLEVEL members:

1. Run the existing TOPLEVEL pre-scans.
2. Emit non-append members through the existing main-pool path.
3. Perform the existing NSObject synthesis.
4. Re-visit append-listed functions and variables in original relative order with an append-mode flag and independent append-pool counters.

Do not reorder the shared declaration tree before `NameMangler` or KMP builders. `visitFunction` and `visitVariable` share slot-selection and counter-advance helpers. Append mode selects `functionsAppend` / `functionsAppend_N`; existing main keys remain `functions` / `functionsN`. `slotToFile` maps append keys explicitly before the generic `functions` branch.

## Option and pipeline validation

- Append options require `--split-output` and are rejected for `--multiplatform` and `--use-init-method`.
- Every `--append-function` name must identify an emitted top-level `Declaration.Function`; every `--append-var` name must identify an emitted top-level `Declaration.Variable`.
- Unknown names, wrong declaration kinds, and names removed by filters are generation errors, not silent no-ops.
- New `Options`, `KotlinGenerator`, and `KotlinToplevelBuilder` parameters are appended with empty-set defaults so existing source callers keep their behavior. Both positional delegations in `KotlinGenerator` and `KextractTool` must forward the sets explicitly.
- `KextractTool.runGeneration` returns `FAILURE` when generation produced no files and `logger.hasErrors()` is true, instead of the current erroneous `SUCCESS`.

## kffi follow-up — separate authorization and plan

Kffi adoption is intentionally outside this kextract implementation plan. After separate authorization, `scripts/gen-kffi-objc.sh` will keep `--include-function TransformProcessType` and `--include-struct ProcessSerialNumber`, keep HIServices, and add `--append-function TransformProcessType`.

Expected kffi result against base `4639b4a`:

- Every pre-existing `ObjCSubsetFunctions*.kt` file is byte-identical.
- `TransformProcessType` is emitted in new `functions/ObjCSubsetFunctionsAppend.kt`.
- `ProcessSerialNumber` is additive in `types/ObjCSubsetTypes.kt`.
- `ObjCSubset_h.kt` differs only by the additive HIServices lookup line.
- `javap` confirms the five moved properties are back on `ObjCSubsetFunctions_12Kt` through `ObjCSubsetFunctions_16Kt`, and `TransformProcessType` is on `ObjCSubsetFunctionsAppendKt`.
- Generator `--check`, fresh JVM tests, and the disposable native activation probe pass.

## Verification

Use TDD and subagent reviews. Tests cover:

1. Golden files generated by the unmodified base revision, compared by full `KotlinSourceFile.getPath()` and contents, so the tests are not only self-referential.
2. A 301-declaration characterization of the current 300 boundary and the owner move caused by mid-sequence insertion.
3. Append stability for functions and variables, reordering, relative order, and append-pool overflow at 301 appended declarations.
4. Unknown names and wrong kinds for both options, filtered declarations, non-split use, multiplatform rejection, and `useInitMethod` rejection.
5. Differential rejection when an append declaration introduces availability or changes root/positional output; acceptance when the reference already has equivalent availability opt-in.
6. Repeated reference generation to detect shared-state contamination.
7. The `runGeneration` false-`SUCCESS` regression with a preceding `MissingDepChecker` error.
8. CLI repeatability, active include filters, and the package-qualified path `org/graphiks/kffi/objc/functions/...`.
9. Focused tests plus the full suite. Durable baseline XML is preserved at `/tmp/kadre-activation-probe/kextract-baseline-xml` with SHA-256 manifests. Baseline: 568 tests, 9 pre-existing `_xlocale has no Clang size` failures in `ObjCGeneratorTest`, 4 skipped. Compare testcase identities and failure messages, not only totals; every new test must be proven discovered and executed.

RED evidence is staged: characterization tests run before new APIs exist; append tests first fail compilation, then fail behaviorally after signatures/forwarding are added but before emission is implemented; validation and CLI tests each have their own RED run.

## Scope and publication

Implementation occurs only in `/Users/chaos/workspace/kadre-dig/worktrees/kextract-append-only`. Local Conventional Commits are allowed after green tests and review. No push, upstream PR, kffi submodule pin update, kffi regeneration, or kffi PR is performed without separate user authorization. Never add `Generated by` or `Co-Authored-By` trailers.
