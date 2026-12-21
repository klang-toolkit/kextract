# Append-only JVM split design

**Date:** 2026-12-21
**Base:** `e1d922eefb6b65887c6cc4bd98370ad2d7ba8b45`
**Branch:** `feat/append-only-split`
**Revision:** 4 — independent parsed ASTs and isolated diagnostics

## Problem

`KotlinToplevelBuilder` assigns top-level functions and variables to JVM source files positionally, in batches of 300. Inserting one declaration changes later batch boundaries. In kffi, adding `TransformProcessType` moved five existing public properties to different JVM facade classes, so previously compiled consumers can fail with `NoSuchMethodError` or `NoSuchFieldError`.

Structs, unions, enums, typedefs, constants, Objective-C classes, protocols, and categories already use name-keyed slots. Only functions and variables need an append-only route.

## Approved approach

Add repeatable `--append-function NAME` and `--append-var NAME`, orthogonal to `--include-function` and `--include-var`:

- Include options select which declarations are emitted.
- Append options route selected, emitted top-level functions or variables to a dedicated append pool instead of the positional main pool.
- Main emission order and counters are unchanged. Append-pool members retain relative AST order and use independent batches of 300; set iteration order never determines emission order.
- Append files are `<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_1.kt`, `<Header>FunctionsAppend_2.kt`, and so on.
- Crossing a 300 boundary inside the append pool can move later append-pool members between append files; the main pool is unaffected.

Name-hash batching is rejected because it would reassign existing facades once and could exceed the batch limit. An explicit name-to-batch map remains a separate possible future feature for SDK reorder drift.

## Strict stability contract

When either append set is non-empty, `KextractTool` performs two independent parses and generation passes:

1. **Reference pass:** parse the same headers with a fresh `Parser` and a buffered independent logger, remove append-listed top-level functions/variables immediately after parsing, then filter/mangle/generate that root with empty append sets. Reference errors fail before actual parsing begins.
2. **Actual pass:** only after reference success, parse the original headers with the user logger and generate the original root with append deferral.

Reference append removal happens before `IncludeFilter`, `DuplicateFilter`, `UnsupportedFilter`, `MissingDepChecker`, and `NameMangler`, so the reference is a true no-append baseline rather than only a `generateJvm` variant. Root attributes are preserved when rebuilding the reference TOPLEVEL root; declaration and type nodes are not copied or remapped.

Every pass uses a fresh `IncludeFilter`, `DuplicateFilter`, `UnsupportedFilter`, `MissingDepChecker`, `NameMangler`, and JVM builder. `IncludeHelper.copy()` duplicates include names and framework paths but not `usedDeclarations`; the reference copy has `dumpIncludesFile = null`, so only the actual helper collects dump state.

The user logger is used only for actual parsing/filtering/generation, which starts only after reference success. The reference logger is buffered and checked independently: reference errors fail with an `append reference` diagnostic before actual parsing, without entering the actual logger's `hasErrors()` gate, and diagnostics are not duplicated. Actual-only include dumping and false-`SUCCESS` behavior are tested with captured loggers.

### Public generator contract and compatibility

`KotlinGenerator.generate` and `generateWithJvmNativeBundle` gain a final optional `referenceScoped: Declaration.Scoped? = null`. Non-empty append sets require a non-null, distinct, independently preprocessed reference root with append members already removed. Direct callers are responsible for equivalent preprocessing and deep graph independence; tests verify representative identities rather than claiming that a root-identity check proves deep non-sharing. `KextractTool` guarantees independence by fresh parsing.

No declaration nodes are copied between passes, so `Type.Declared` and identity-keyed builder state remain valid within each graph. Appended default parameters preserve existing Kotlin no-append source calls, but JVM descriptors change: no Java source or binary compatibility is promised. Kffi consumes the CLI in a subprocess and is unaffected by that API caveat.

The cost is one extra parse plus one extra generation, with two AST graphs and both output sets retained for comparison. Real kffi acceptance, time, and memory remain unverified until the separately authorized follow-up.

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

## Emission architecture

Deferral happens only in `KotlinToplevelBuilder.visitScoped` while emitting TOPLEVEL members:

1. Run existing TOPLEVEL pre-scans.
2. Emit non-append members through the existing main-pool path.
3. Perform existing NSObject synthesis.
4. Re-visit append-listed functions and variables in original relative AST order with an append-mode flag and independent append-pool counters.

Do not reorder either declaration tree before `NameMangler` or KMP builders. `visitFunction` and `visitVariable` share slot-selection and counter-advance helpers. Append mode selects `functionsAppend` / `functionsAppend_N`; existing main keys remain `functions` / `functionsN`. `slotToFile` maps append keys explicitly before the generic `functions` branch.

## Option and pipeline validation

- Append options require `--split-output` and are rejected for `--multiplatform` and `--use-init-method`.
- Every `--append-function` name must identify an emitted top-level `Declaration.Function`; every `--append-var` name must identify an emitted top-level `Declaration.Variable`.
- Unknown names, wrong declaration kinds, and names removed by filters are generation errors, not silent no-ops. Function and variable filtering are tested independently with message assertions.
- Missing, identical-root, or known-shared reference graphs are rejected. New `Options`, generator, and builder parameters are appended with empty/null defaults; all forwarding legs are explicit.
- `KextractTool.runGeneration` returns `FAILURE` when generation produced no files and `logger.hasErrors()` is true, instead of the current erroneous `SUCCESS`.
- The regression fixture uses a complete `typedef struct Hidden { int value; } Hidden;` and a by-value `void visible(Hidden value);` parameter. This reaches `MissingDepChecker` through a declared/typedef type; a pointer parameter does not prove this branch. Captured logger output must name `Hidden`, so append validation cannot mask the intended path.

## kffi follow-up — separate authorization and plan

Kffi adoption is intentionally outside this kextract implementation plan. After separate authorization, `scripts/gen-kffi-objc.sh` will keep `--include-function TransformProcessType` and `--include-struct ProcessSerialNumber`, keep HIServices, and add `--append-function TransformProcessType`.

Expected kffi result against base `4639b4a`:

- Every pre-existing `ObjCSubsetFunctions*.kt` file is byte-identical.
- `TransformProcessType` is emitted in new `functions/ObjCSubsetFunctionsAppend.kt`.
- `ProcessSerialNumber` is additive in `types/ObjCSubsetTypes.kt`.
- `ObjCSubset_h.kt` differs only by the additive HIServices lookup line.
- `javap` confirms the five moved properties are back on `ObjCSubsetFunctions_12Kt` through `ObjCSubsetFunctions_16Kt`, and `TransformProcessType` is on `ObjCSubsetFunctionsAppendKt`.
- Generator `--check`, fresh JVM tests, time/memory measurement, and a newly regenerated disposable native activation probe pass. Older `/tmp` probe evidence was cleared by a runtime restart and is not claimed as current evidence.

## Verification

Use TDD and subagent reviews. Tests cover:

1. Golden files generated by the unmodified base revision, compared by full `KotlinSourceFile.getPath()` and documented LF whitespace-normalized contents. The test name says `normalized bytes`, not raw bytes.
2. A 301-declaration characterization of the current 300 boundary and the owner move caused by mid-sequence insertion.
3. Append stability for functions and variables, reordering, exact output file sets, complete global append order/membership, reversed-set input, mixed function/variable order, and append-pool overflow at 301 appended declarations.
4. Unknown names and wrong kinds for both options, independent filtered function/variable cases with message assertions, non-split use, multiplatform rejection, `useInitMethod` rejection, and missing/identical/shared reference rejection.
5. Differential rejection when an append declaration introduces availability or changes root/positional output; acceptance when the reference already has equivalent availability opt-in.
6. Identity-graph tests with recursive records, typedef enums, macro-recovered enums, external constants, and static consts. Every reachable `Type.Declared` must resolve inside its own pass; reference-first ordering is asserted with fresh parse pairs, and root attributes are preserved.
7. Double-parse determinism with fresh filters covering duplicates, active includes/frameworks, unsupported types, and missing dependencies; equivalent names/order/`Skip`/`JavaName` state is asserted.
8. Captured-logger tests proving no duplicated diagnostics, independent error gating, no false `SUCCESS`, and actual-only include dumping.
9. All spec path/content guard cases and API rejection cases.
10. CLI repeatability, active include filters, mixed declaration order, and the package-qualified path `org/graphiks/kffi/objc/functions/...`.
11. Focused tests plus the full suite. Authoritative baseline XML and SHA-256 manifest live in git-ignored `build/append-split-baseline-xml` and `build/append-split-baseline-xml-sha256.txt`. Baseline: 568 tests, 9 pre-existing `_xlocale has no Clang size` failures in `ObjCGeneratorTest`, 4 skipped.
12. XML comparison verifies the baseline manifest, normalizes JUnit trailing `()`, preserves duplicate testcase identities as multisets, checks expected classes for new tests, rejects unexpected final-only identities, and compares every baseline outcome/message. The expected final total is computed as `568 + len(NEW)`; any fix-wave test requires updating `NEW` before running the comparison.

RED evidence is staged: characterization tests run before new APIs exist; append tests first fail compilation, then fail behaviorally after signatures/forwarding are added but before emission is implemented; validation and CLI tests each have their own RED run.

## Scope and publication

Implementation occurs only in `/Users/chaos/workspace/kadre-dig/worktrees/kextract-append-only`. Local Conventional Commits are allowed after green tests and review. No push, upstream PR, kffi submodule pin update, kffi regeneration, or kffi PR is performed without separate user authorization. Never add `Generated by` or `Co-Authored-By` trailers.
