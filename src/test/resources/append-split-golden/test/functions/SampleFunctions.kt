package test

import java.lang.invoke.*
import java.lang.foreign.*
import java.lang.foreign.MemoryLayout.PathElement.*

/**
 * {@snippet lang=c : f0 Void()
 */
private val f0_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid()
private val f0_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("f0").orElseThrow() }
private val f0_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(f0_ADDR, f0_DESC) }

fun f0(): Unit {
    try {
        f0_HANDLE.invokeExact()
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : f1 Void()
 */
private val f1_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid()
private val f1_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("f1").orElseThrow() }
private val f1_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(f1_ADDR, f1_DESC) }

fun f1(): Unit {
    try {
        f1_HANDLE.invokeExact()
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}

/**
 * {@snippet lang=c : global0 Int
 */
private val global0_LAYOUT: ValueLayout by lazy { ValueLayout.JAVA_INT }
private val global0_SEGMENT: MemorySegment by lazy { SymbolLookup.loaderLookup().find("global0").orElseThrow().reinterpret(global0_LAYOUT.byteSize()) }
private val global0_VH: VarHandle by lazy { global0_LAYOUT.varHandle() }

var global0: Int
    get() = global0_VH.get(global0_SEGMENT, 0L) as Int
    set(value) = global0_VH.set(global0_SEGMENT, 0L, value)

/**
 * {@snippet lang=c : f2 Void()
 */
private val f2_DESC: FunctionDescriptor = FunctionDescriptor.ofVoid()
private val f2_ADDR: MemorySegment by lazy { SymbolLookup.loaderLookup().find("f2").orElseThrow() }
private val f2_HANDLE: MethodHandle by lazy { Linker.nativeLinker().downcallHandle(f2_ADDR, f2_DESC) }

fun f2(): Unit {
    try {
        f2_HANDLE.invokeExact()
    } catch (ex: Error) {
        throw ex
    } catch (ex: RuntimeException) {
        throw ex
    } catch (ex: Throwable) {
        throw AssertionError("should not reach here", ex)
    }
}
