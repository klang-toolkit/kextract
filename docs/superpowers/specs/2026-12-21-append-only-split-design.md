# Append-only JVM split design

**Date:** 2026-12-21
**Base:** `e1d922eefb6b65887c6cc4bd98370ad2d7ba8b45`
**Branch:** `feat/append-only-split`
**Revision:** 3 — independent mutation domains and exact verification contracts

## Problem

`KotlinToplevelBuilder` assigns top-level functions and variables to JVM source files positionally, in batches of 300. Inserting one declaration changes later batch boundaries. In kffi, adding `TransformProcessType` moved five existing public properties to different JVM facade classes, so previously compiled consumers can fail with `NoSuchMethodError` or `NoSuchFieldError`.

Structs, unions, enums, typedefs, constants, Objective-C classes, protocols, and categories already use name-keyed slots. Only functions and variables need an append-only route.

## Approved approach

Add repeatable `--append-function NAME` and `--append-var NAME`, orthogonal to `--include-function` and `--include-var`:

- Include options select which declarations are emitted.
- Append options route selected, emitted top-level functions or variables to a dedicated append pool instead of the positional main pool.
- Main emission order and counters are unchanged. Append-pool members retain relative order and use independent batches of 300.
- Append files are `<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_1.kt`, `<Header>FunctionsAppend_2.kt`, and so on.
- Crossing a 300 boundary inside the append pool can move later append-pool members between append files; the main pool is unaffected.

Name-hash batching is rejected because it would reassign existing facades once and could exceed the batch limit. An explicit name-to-batch map remains a separate possible future feature for SDK reorder drift.

## Strict stability contract

When either append set is non-empty, generation performs two JVM passes:

1. **Reference pass:** build a root containing the same declarations except the append-listed top-level functions/variables, with empty append sets.
2. **Actual pass:** build the original root with append deferral enabled.

### Independent mutation domains

A builder audit found exactly two mutation sites in `KotlinToplevelBuilder`, both `Skip.with` calls on constants: top-level external constants and constants inside top-level named enums. Before each pass, create independent copies of:

- the TOPLEVEL root and its attributes;
- every top-level constant, copying its attributes;
- every top-level named enum scope and its attributes, with independent copies of its constant members.

Reference and actual passes therefore never share a constant node that the builder can mutate. Other declaration nodes remain shared only after re-auditing that pass for mutations; any newly discovered mutation blocks this approach until its nodes are also isolated. Tests reuse the same parsed AST across repeated passes and include named enums plus external constants, rather than reparsing fresh headers.

### Exact file comparison

Compare final `KotlinSourceFile` objects after availability opt-in processing. Index by `getPath().toString()` only after rejecting duplicate paths in either output; retain the file objects, not just path/content pairs.

Compute `headerClassName = sanitizeClassName(headerName)` and `headerBaseName = headerClassName.removeSuffix("_h")` once and use those values for every predicate.

- Every reference full path must exist in actual output.
- The reference root file (`packageName == targetPackage`, empty `sourceRoot` and `subDirectory`, `className == headerClassName`) and every reference positional function file (`subDirectory == "functions"`, class name `<Header>Functions` or `<Header>Functions_[1-9][0-9]*`) must have identical file objects and contents in actual output.
- Other reference files, including name-keyed files, must remain present but their contents are not byte-pinned. Append-related type-surface analysis may change them; their owners remain name-keyed.
- An actual-only file is allowed only when its package is `targetPackage`, `sourceRoot` is empty, `subDirectory == "functions"`, its full path equals the path computed from those fields, and its class name is exactly `<Header>FunctionsAppend` or matches `<Header>FunctionsAppend_[1-9][0-9]*`.
- Any duplicate path, missing reference file, changed root/positional file, malformed append name, wrong full path, or additional non-append file is a generation error identifying the full path.

This rejects global side effects instead of enumerating them. A first `@PlatformAvailability` introduces a non-append file and changes root/positional opt-in prefixes, so it is rejected. Existing equivalent opt-in is present in both passes and is accepted. Generated-adapter naming or type-surface changes that alter root/positional files are also rejected.

`--use-init-method` is rejected with append options because deferred visitors would write private append handles into the shared main `initSlot`.

The cost is one extra generation only when append options are used. Real kffi acceptance remains unverified until the separately authorized kffi follow-up; synthetic package-path tests are not evidence of real-kffi acceptance.

## Emission architecture

Deferral happens only in `KotlinToplevelBuilder.visitScoped` while emitting TOPLEVEL members:

1. Run existing TOPLEVEL pre-scans.
2. Emit non-append members through the existing main-pool path.
3. Perform existing NSObject synthesis.
4. Re-visit append-listed functions and variables in original relative order with an append-mode flag and independent append-pool counters.

Do not reorder the shared declaration tree before `NameMangler` or KMP builders. `visitFunction` and `visitVariable` share slot-selection and counter-advance helpers. Append mode selects `functionsAppend` / `functionsAppend_N`; existing main keys remain `functions` / `functionsN`. `slotToFile` maps append keys explicitly before the generic `functions` branch.

## Option and pipeline validation

- Append options require `--split-output` and are rejected for `--multiplatform` and `--use-init-method`.
- Every `--append-function` name must identify an emitted top-level `Declaration.Function`; every `--append-var` name must identify an emitted top-level `Declaration.Variable`.
- Unknown names, wrong declaration kinds, and names removed by filters are generation errors, not silent no-ops. Function and variable filtering are tested independently with message assertions.
- New `Options`, `KotlinGenerator`, and `KotlinToplevelBuilder` parameters are appended with empty-set defaults so existing source callers keep their behavior. All three forwarding legs are explicit: public `generate` → `generateWithJvmNativeBundle`, generator → builder, and `KextractTool` → generator.
- `KextractTool.runGeneration` returns `FAILURE` when generation produced no files and `logger.hasErrors()` is true, instead of the current erroneous `SUCCESS`.
- The regression fixture uses a complete `typedef struct Hidden { int value; } Hidden;` and a by-value `void visible(Hidden value);` parameter. This reaches `MissingDepChecker` through a declared/typedef type; a pointer parameter does not prove this branch. The test also asserts the captured logger names `Hidden`, so append validation cannot mask the intended path.

## kffi follow-up — separate authorization and plan

Kffi adoption is intentionally outside this kextract implementation plan. After separate authorization, `scripts/gen-kffi-objc.sh` will keep `--include-function TransformProcessType` and `--include-struct ProcessSerialNumber`, keep HIServices, and add `--append-function TransformProcessType`.

Expected kffi result against base `4639b4a`:

- Every pre-existing `ObjCSubsetFunctions*.kt` file is byte-identical.
- `TransformProcessType` is emitted in new `functions/ObjCSubsetFunctionsAppend.kt`.
- `ProcessSerialNumber` is additive in `types/ObjCSubsetTypes.kt`.
- `ObjCSubset_h.kt` differs only by the additive HIServices lookup line.
- `javap` confirms the five moved properties are back on `ObjCSubsetFunctions_12Kt` through `ObjCSubsetFunctions_16Kt`, and `TransformProcessType` is on `ObjCSubsetFunctionsAppendKt`.
- Generator `--check`, fresh JVM tests, and a newly regenerated disposable native activation probe pass. Older `/tmp` probe evidence was cleared by a runtime restart and is not claimed as current evidence.

## Verification

Use TDD and subagent reviews. Tests cover:

1. Golden files generated by the unmodified base revision, compared by full `KotlinSourceFile.getPath()` and documented LF whitespace-normalized contents. The test name says `normalized bytes`, not raw bytes.
2. A 301-declaration characterization of the current 300 boundary and the owner move caused by mid-sequence insertion.
3. Append stability for functions and variables, reordering, complete append relative order/membership, and append-pool overflow at 301 appended declarations. Overflow assertions compare the complete emitted name sequences, not only endpoints.
4. Unknown names and wrong kinds for both options, independent filtered function/variable cases with message assertions, non-split use, multiplatform rejection, and `useInitMethod` rejection.
5. Differential rejection when an append declaration introduces availability or changes root/positional output; acceptance when the reference already has equivalent availability opt-in.
6. Same-AST repeated passes with named enums and external constants to prove independent mutation domains; any contamination blocks the approach.
7. The `runGeneration` false-`SUCCESS` regression with the complete-struct/by-value fixture and captured logger evidence.
8. CLI repeatability, active include filters, and the package-qualified path `org/graphiks/kffi/objc/functions/...`.
9. Focused tests plus the full suite. Authoritative baseline XML and SHA-256 manifest live in git-ignored `build/append-split-baseline-xml` and `build/append-split-baseline-xml-sha256.txt`, which survived the runtime restart; `/tmp` copies are convenience only. Baseline: 568 tests, 9 pre-existing `_xlocale has no Clang size` failures in `ObjCGeneratorTest`, 4 skipped.
10. XML comparison verifies the baseline manifest, normalizes JUnit trailing `()`, preserves duplicate testcase identities as multisets, checks expected classes for new tests, rejects unexpected final-only identities, and compares every baseline outcome/message. Initially 17 new tests are planned, for 585 total; any fix-wave test requires updating the expected set/total before running the comparison.

RED evidence is staged: characterization tests run before new APIs exist; append tests first fail compilation, then fail behaviorally after signatures/forwarding are added but before emission is implemented; validation and CLI tests each have their own RED run.

## Scope and publication

Implementation occurs only in `/Users/chaos/workspace/kadre-dig/worktrees/kextract-append-only`. Local Conventional Commits are allowed after green tests and review. No push, upstream PR, kffi submodule pin update, kffi regeneration, or kffi PR is performed without separate user authorization. Never add `Generated by` or `Co-Authored-By` trailers.
