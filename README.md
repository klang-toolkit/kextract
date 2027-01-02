# kextract

`kextract` generates **Kotlin/JVM bindings** from C and Objective-C headers.  
It parses headers via [libclang](https://clang.llvm.org/doxygen/group__CINDEX.html) and emits idiomatic Kotlin code that calls native libraries through the [Foreign Function & Memory API](https://openjdk.org/jeps/454) (Panama FFI) — no JNI, no stub generation.

---

## Requirements

| Dependency | Version |
|---|---|
| JDK | 25+ |
| LLVM / libclang | 13+ (download from [releases.llvm.org](https://releases.llvm.org/download.html)) |
| Gradle | 9.5.1 (fetched automatically by the wrapper) |

> **macOS shortcut** — `llvm_home` can point to the Xcode toolchain or the Homebrew LLVM:
> ```sh
> $(brew --prefix llvm)
> /Applications/Xcode.app/Contents/Developer/Toolchains/XcodeDefault.xctoolchain/usr
> ```

---

## Building

```sh
./gradlew -Pjdk_home=<jdk_dir> -Pllvm_home=<llvm_dir> clean kmainClasses
```

The build produces a self-contained `kextract` distribution under `build/kextract/`.

---

## Usage

```
kextract [OPTIONS] headers...
```

### Options

| Option | Short | Description |
|---|---|---|
| `--output <dir>` | `-o` | Output directory for generated files (default: `.`) |
| `--target-package <pkg>` | `-t` | Package for generated Kotlin classes |
| `--library <lib>` | `-l` | Library to link against (prefix `:` for a path, e.g. `:/usr/lib/libfoo.so`) |
| `--jvm-native-resources <dir>` | | Root containing platform native bundles for multiplatform JVM output |
| `--jvm-native-library <lib>` | | JVM-only library load order; defaults to `--library` |
| `--include-path <dir>` | `-I` | Add a directory to the clang include path |
| `-D <NAME[=VALUE]>` | | Add a preprocessor define |
| `--clang-arg <arg>` | `-A` | Forward an arbitrary argument to clang |
| `--use-system-load-library` | | Use `System.loadLibrary` instead of `SymbolLookup.libraryLookup` |
| `--symbols-class-name <name>` | | Class name for the shared symbols object |
| `--dump-includes <file>` | | Write a reusable `--include-*` filter file |
| `--objc` | | Enable Objective-C mode (`-x objective-c -fobjc-arc`) — macOS only |
| `--include-function <name>` | | Include a specific function |
| `--include-var <name>` | | Include a specific variable |
| `--include-constant <name>` | | Include a specific constant |
| `--include-struct <name>` | | Include a specific struct |
| `--include-union <name>` | | Include a specific union |
| `--include-typedef <name>` | | Include a specific typedef |
| `--include-objc-class <name>` | | Include a specific ObjC class |
| `--include-objc-protocol <name>` | | Include a specific ObjC protocol |
| `--objc-protocol-receiver <name>` | | Generate a pointer-backed adapter (`XxxPointerReceiver` + `MemorySegment.asXxx()`) for the named protocol; protocols with inherited parents emit the full inherited surface |
| `--objc-typed-return-protocol <name>` | | Opt-in (repeatable): emit direct single-protocol `id<P>` returns as the borrowed receiver type. Requires the matching `--objc-protocol-receiver <name>`; parameters/setters stay raw; rejected with `--multiplatform`. See "Typed returns" below |
| `--include-objc-category `*`ClassName_CategoryName`* | | Include a specific ObjC category |
| `--split-output` | | Generate one file per ObjC class + separate files for enums/options/types; required by `--append-function`/`--append-var` |
| `--append-function <name>` | | Route an included function to the append-only split pool (repeatable; requires `--split-output`) |
| `--append-var <name>` | | Route an included variable to the append-only split pool (repeatable; requires `--split-output`) |
| `--help` | `-h` | Print help and exit |
| `--version` | `-V` | Print version and exit |

GNU-style concatenated options (`-DFOO=1`, `-I/path`) are accepted.  
Argument files (`@args.txt`) are supported — one argument per line, `#` comments allowed.

### Append-only split output

With `--split-output`, top-level functions and variables are emitted into positional batch files (`<Header>Functions.kt`, `<Header>Functions_1.kt`, …, 300 declarations per file), so inserting one declaration can move later declarations to different files. `--append-function <name>` and `--append-var <name>` (both repeatable) route specific declarations into a dedicated append-only pool — `<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_1.kt`, and so on — instead of the positional main pool. Include options select which declarations are emitted; append options only route already-selected declarations, and they require `--split-output`.

```sh
kextract --split-output \
  --target-package test \
  --include-function inserted \
  --append-function inserted \
  Sample.h
```

The stability contract:

- Append-pool members retain their relative AST order; set iteration order never controls emission. Functions and variables share one independent append counter of 300 declarations per append file. Crossing a 300 boundary can move later append-pool members between append files; the main pool and its counters are unaffected.
- When either append set is non-empty, kextract performs two independent parses and generation passes: a reference pass (append-listed declarations removed before filtering, empty append sets) and — only after reference success — the actual pass with append deferral. Without append options there is no double parsing or generation.
- Only precomputed, immutable reference `KotlinSourceFile` values cross into the actual generator, never AST or type nodes.
- The differential guard compares the reference root file and positional function files against the actual output by full path and content. Only canonical append files (`<Header>FunctionsAppend.kt`, `<Header>FunctionsAppend_<N>.kt`) at their exact full paths may be added. Other reference files, including name-keyed ones, must remain present but their contents are not byte-pinned.
- Unknown names, wrong declaration kinds, and names removed by filters are generation errors, not silent no-ops. Append options are rejected for multiplatform generation (`--multiplatform`) and for `--init-method` (`useInitMethod`).
- Reference diagnostics are buffered and checked independently; actual parsing starts only after the reference pass succeeds, and a reference failure is reported once through the user logger.
- Direct `KotlinGenerator` callers that pass append options must independently preprocess (remove the append members) and generate the reference files first, then pass them as `referenceFiles`; the kextract CLI performs this orchestration automatically.
- Appended default parameters preserve existing Kotlin no-append source calls, but the changed generator JVM descriptors carry no Java source or binary compatibility promise.

This contract guards positional stability for emitted declarations; it is not a claim of unqualified whole-tree byte identity, and real-world kffi acceptance remains unverified until the separately authorized follow-up.

### KMP/JVM native library bootstrap

For multiplatform generation, every `--library` is loaded automatically on JVM before the first generated symbol lookup. When another platform needs a different library name, pass one or more `--jvm-native-library` entries; they replace `--library` for JVM loading only. Libraries are loaded once, in command-line order. Initialization is thread-safe; a failed load keeps the bootstrap retryable and the original exception is propagated unchanged.

To bundle libraries in the generated JVM artifact, copy them below `<output>/jvmMain/resources` before invoking kextract. If the artifact packages resources from another build directory, pass that root with `--jvm-native-resources <dir>` instead:

| Resource directory | `--library sample` entry |
|---|---|
| `darwin-aarch64` | `libsample.dylib` |
| `darwin-x86-64` | `libsample.dylib` |
| `linux-aarch64` | `libsample.so` |
| `linux-x86-64` | `libsample.so` |
| `win32-x86-64` | `sample.dll` |

kextract recursively indexes the selected platform directory and embeds each relative path and SHA-256 digest in the JVM source. At runtime the complete directory is extracted to a content-addressed cache so sibling native dependencies keep their layout. The default cache root is `${java.io.tmpdir}/kextract-native`; override it with the `kextract.native.cache.dir` system property. Extraction uses a cross-process file lock, validates cached content, and replaces stale files atomically when the filesystem supports it.

Named libraries missing from the bundle fall back to `System.loadLibrary`. A `--library :/absolute/path` entry uses `System.load` with a normalized absolute path. Declare dependencies that require an explicit load before their consumers, for example `--library dependency --library sample`. Libraries resolved by the operating-system loader should use relative loader paths (`$ORIGIN` on Linux or `@loader_path` on macOS); on Windows, declare dependent DLLs first.

The bootstrap runs only while a generated symbol address is first initialized. Once that address and its downcall handle are lazy-initialized, normal native calls add no bootstrap check.

### C example

```sh
# Generate Kotlin bindings for zlib
kextract \
  -t org.example.zlib \
  -o src/generated/kotlin \
  -l z \
  /usr/include/zlib.h
```

This produces `src/generated/kotlin/org/example/zlib/zlib_h.kt` with:

```kotlin
// Memory layout for z_stream
object z_stream_h {
    val layout: StructLayout = MemoryLayout.structLayout(...)

    fun next_in(seg: MemorySegment): MemorySegment = ...
    fun avail_in(seg: MemorySegment): Int = ...
    // ...
}

// Native function bindings
fun deflate(strm: MemorySegment, flush: Int): Int = ...
fun inflate(strm: MemorySegment, flush: Int): Int = ...
```

---

## Objective-C support (macOS)

Pass `--objc` to enable ObjC parsing. kextract maps the full ObjC surface to idiomatic Kotlin:

| ObjC construct | Generated Kotlin |
|---|---|
| `@interface Foo : Bar` | `open class Foo(val ptr: MemorySegment) : Bar(ptr)` |
| `@protocol Drawable` | `interface Drawable` |
| `@interface Foo (Utils)` | top-level extension functions `fun Foo.utilMethod()` |
| `NS_ENUM(NSInteger, Kind)` | `enum class Kind(val value: Long)` with `fromValue()` |
| `NS_OPTIONS(NSInteger, Flags)` | `@JvmInline value class Flags(val rawValue: Long)` with `+`/`in` operators |
| `NSString *` param / return | raw `MemorySegment` overload + `String` convenience overload |

All ObjC object references are `MemorySegment`; the ObjC runtime (`objc_msgSend`, `sel_registerName`, `objc_getClass`) is called via Panama FFI through a generated `ObjCRuntime.kt` helper. No Kotlin/Native required.

### Protocol receivers

`--objc-protocol-receiver <name>` emits, next to the protocol interface, a `private class XxxPointerReceiver(private val ptr: MemorySegment) : Xxx` adapter plus a `fun MemorySegment.asXxx(): Xxx` extension, so a borrowed Objective-C object can call the protocol surface without manual `msgSend`. Protocols that inherit other protocols are accepted: the adapter emits the full inherited surface (parents-first, a child's re-declaration wins), with names aligned to the declaring interfaces. Parent protocols need no receiver of their own — the child adapter is self-sufficient.

### Typed returns (opt-in)

`--objc-typed-return-protocol <name>` (repeatable) is the opt-in companion to `--objc-protocol-receiver <name>`. A return is typed only when it is a **direct single-protocol** `id<P>` return **and** `P` is named by **both** flags (and is actually emitted — not skipped, filtered, or colliding with a generated class name); every other return stays raw `MemorySegment`. Typed returns apply to every ObjC emission path — class wrappers, protocol interfaces, pointer receivers, protocol-requirement extensions on adopting classes, and category extensions — in both single-file and `--split-output` mode, and the append reference pass shares the same `Options`.

- **Scope and raw fallbacks.** Multi-protocol `id<P1, P2>`, indirect `id<P> *`, class pointers, lightweight generics, and unproven typedef forms stay raw. Override conflicts (invalid nullability widening or typed/raw mismatches across a redeclaration group, including co-parent protocol diamonds) force the whole connected group raw so the generated Kotlin always compiles.
- **Parameters and setters stay raw.** Only returns are affected — method parameters and property setters always remain raw `MemorySegment`, even when the getter is typed.
- **NULL policy.** A declared-`NON_NULL` return becomes `P`, and a native NULL throws `IllegalStateException` naming the selector and protocol; `NULLABLE`, `UNSPECIFIED`, and `INVALID` returns become `P?`, and a native NULL maps to `null` (UNSPECIFIED/INVALID also render a KDoc marker on the declaration).
- **Borrowed ownership.** Adapters are borrowed and non-retaining: the typed reconstruction wraps the single native message send and adds no `retain`/`release`/`autorelease` call. `new`/`alloc`/`copy`/`mutableCopy` results remain caller-released +1 through the explicit unwrap; no ownership is inferred from selector names or `NSReturns*` attributes.
- **Explicit unwrap.** When at least one protocol is active, `ObjCRuntime.kt` gains an internal `ObjCTypedReturnReceiver` carrier, generated pointer receivers implement it, and each active protocol gets `fun P.asMemorySegment(): MemorySegment` next to its `MemorySegment.asP()` wrapper. The unwrap returns the original borrowed segment without transferring ownership; a foreign Kotlin implementation of `P` that does not wrap a native receiver throws `IllegalArgumentException("Object does not wrap a native <P> receiver")`. No carrier or unwrap is emitted when the active set is empty (flag off, receiver-only, or unknown/filtered names), and flag-off output is byte-identical.
- **Modes.** Combining the flag with `--multiplatform` is rejected with `IllegalArgumentException: --objc-typed-return-protocol is not supported with --multiplatform`. Unknown, filtered, or unemitted protocol names are accepted no-ops with byte-identical output.

```bash
kextract --objc \
  --objc-protocol-receiver Drawable --objc-typed-return-protocol Drawable \
  --output gen Shape.h
```

### Example

Given this Objective-C header:

```objc
// Shape.h
typedef NS_OPTIONS(NSInteger, ShapeOptions) {
    ShapeOptionFilled   = 1,
    ShapeOptionBordered = 2,
};

typedef NS_ENUM(NSInteger, ShapeKind) {
    ShapeKindRectangle = 1,
    ShapeKindCircle    = 2,
};

@protocol Drawable
- (NSString *)draw;
@end

@interface Shape : NSObject
@property (nonatomic, readonly) double width;
@property (nonatomic, readonly) double height;
+ (instancetype)shapeWithWidth:(double)w height:(double)h;
- (double)area;
@end

@interface Shape (Geometry)
- (double)perimeter;
@end

@interface Rectangle : Shape <Drawable>
+ (instancetype)rectWithWidth:(double)w height:(double)h;
- (NSString *)draw;
@end
```

Run:

```sh
kextract --objc \
  --target-package org.example.shapes \
  --output generated \
  --library :libshapes.dylib \
  --include-objc-class Shape \
  --include-objc-class Rectangle \
  --include-objc-protocol Drawable \
  --include-objc-category Shape_Geometry \
  Shape.h
```

kextract generates:

```kotlin
// NS_OPTIONS — bitflags with + and in operators
@JvmInline value class ShapeOptions(val rawValue: Long) {
    companion object {
        val ShapeOptionFilled   = ShapeOptions(1L)
        val ShapeOptionBordered = ShapeOptions(2L)
    }
    operator fun plus(o: ShapeOptions) = ShapeOptions(rawValue or o.rawValue)
    operator fun contains(o: ShapeOptions) = (rawValue and o.rawValue) != 0L
}

// NS_ENUM — enum class with fromValue()
enum class ShapeKind(val value: Long) {
    ShapeKindRectangle(1L), ShapeKindCircle(2L);
    companion object {
        fun fromValue(v: Long): ShapeKind = entries.firstOrNull { it.value == v }
            ?: error("Unknown ShapeKind value: $v")
    }
}

// @protocol
interface Drawable {
    fun draw(): MemorySegment
}

// @interface with @property and factory class method
open class Shape(val ptr: MemorySegment) {
    companion object {
        fun shapeWithWidth_height(w: Double, h: Double): MemorySegment { ... }
    }
    fun area(): Double { ... }
    // @property width
    fun width(): Double { ... }
    // @property height
    fun height(): Double { ... }
}

// Category — extension functions on Shape
fun Shape.perimeter(): Double { ... }

// Inheritance — Rectangle extends Shape
open class Rectangle(ptr: MemorySegment) : Shape(ptr) {
    companion object {
        fun rectWithWidth_height(w: Double, h: Double): MemorySegment { ... }
    }
    fun draw(): MemorySegment { ... }
    /** Convenience overload — returns Kotlin String by converting the NSString via UTF8String. */
    fun drawAsString(): String = ObjCRuntime.toJavaString(draw())
}
```

Calling the bindings from Kotlin:

```kotlin
import org.example.shapes.*

fun main() {
    // NS_OPTIONS bitflags
    val opts = ShapeOptions.ShapeOptionFilled + ShapeOptions.ShapeOptionBordered
    println(ShapeOptions.ShapeOptionFilled in opts)  // true

    // NS_ENUM
    println(ShapeKind.fromValue(1L))  // ShapeKindRectangle

    // Factory + inherited methods + category extension
    val rect = Rectangle(Rectangle.rectWithWidth_height(4.0, 6.0))
    println(rect.area())        // 24.0  — inherited from Shape
    println(rect.perimeter())   // 20.0  — category extension, works on subtypes
    println(rect.drawAsString()) // Rectangle(4.0 x 6.0)
}
```

> **Always use `--include-objc-class` with system headers.**  
> Foundation, UIKit and AppKit headers pull in the entire framework tree (thousands of `@interface` declarations). Without an `--include-*` flag kextract will try to generate bindings for all of them.  
> Repeat the flag for multiple classes: `--include-objc-class NSString --include-objc-class NSArray`

### Multi-part selectors

ObjC selectors with multiple parts (`shapeWithWidth:height:`) become Kotlin function names with underscores between parts, trailing underscore stripped:

| ObjC selector | Kotlin name |
|---|---|
| `greetWithName:` | `greetWithName` |
| `shapeWithWidth:height:` | `shapeWithWidth_height` |
| `setObject:forKey:` | `setObject_forKey` |

### NSString convenience overloads

Methods and properties whose parameter or return type is `NSString *` get extra overloads that accept or return `kotlin.String` directly:

```kotlin
// Base method (raw):
fun greetWithName(name: MemorySegment): MemorySegment

// Auto-generated overloads:
fun greetWithNameAsString(name: MemorySegment): String   // NSString return → String
fun greetWithName(name: String): MemorySegment           // String param → NSString
fun greetWithNameAsString(name: String): String          // both
```

---

## Examples

| Example | What it covers |
|---|---|
| [`examples/helloworld-c`](examples/helloworld-c) | Generating and calling C bindings (`hello()`, `add()`) |
| [`examples/helloworld-objc`](examples/helloworld-objc) | Basic ObjC class — factory method, `NSString` parameter and return |
| [`examples/objc-comprehensive`](examples/objc-comprehensive) | `NS_OPTIONS` bitflags, `NS_ENUM`, `@protocol`, `@interface` inheritance, category extension functions |

Run any example end-to-end (builds kextract, generates bindings, compiles Kotlin, executes):

```sh
cd examples/helloworld-objc
./run.sh
```

---

## Project structure

```
org.graphiks.kextract          # public model — Declaration, Type, Position
org.graphiks.kextract.pipeline # extraction engine — parser, filters, name mangler, CLI
org.graphiks.kextract.clang    # low-level libclang bindings (auto-generated)
org.graphiks.kextract.kotlin   # Kotlin code generators
```

---

## Testing

```sh
./gradlew -Pjdk_home=<jdk_dir> -Pllvm_home=<llvm_dir> test
```

Tests are written with [JUnit 5](https://junit.org/junit5/) and [Kotest](https://kotest.io/).

---

## License

[MIT](LICENSE)
