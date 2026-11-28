package com.vbuser.genshin.tool.ime;

import com.sun.jna.Native;
import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;
import com.sun.jna.win32.StdCallLibrary;
import com.sun.jna.win32.StdCallLibrary.StdCallCallback;
import com.sun.jna.win32.W32APIOptions;

import java.util.Locale;

/**
 * Hand-written JNA bindings for the handful of Win32 calls needed to suspend and
 * resume the input method of the game window.
 *
 * <p>Only jna-core is embedded in the mod, so jna-platform's {@code User32}/{@code Imm32}
 * wrappers are not available; the few functions used here are declared directly instead of
 * adding another multi-megabyte dependency.
 *
 * <p>Nothing is loaded on non-Windows platforms, and any linker problem is reported through
 * {@link #AVAILABLE} instead of being thrown into the game loop.
 */
public final class ImeNative {

    /** user32.dll entry points. */
    public interface User32 extends StdCallLibrary {
        boolean EnumWindows(EnumWindowsProc callback, Pointer lParam);

        int GetWindowThreadProcessId(Pointer hwnd, IntByReference processId);

        boolean IsWindow(Pointer hwnd);

        boolean IsWindowVisible(Pointer hwnd);

        int GetClassNameW(Pointer hwnd, char[] className, int maxCount);
    }

    /** imm32.dll entry points. */
    public interface Imm32 extends StdCallLibrary {
        Pointer ImmGetContext(Pointer hwnd);

        boolean ImmReleaseContext(Pointer hwnd, Pointer himc);

        Pointer ImmAssociateContext(Pointer hwnd, Pointer himc);
    }

    /** kernel32.dll entry points. */
    public interface Kernel32 extends StdCallLibrary {
        int GetCurrentProcessId();
    }

    /** Callback used by {@link User32#EnumWindows}. Returning false stops the enumeration. */
    public interface EnumWindowsProc extends StdCallCallback {
        boolean callback(Pointer hwnd, Pointer lParam);
    }

    public static final User32 USER32;
    public static final Imm32 IMM32;
    public static final Kernel32 KERNEL32;

    /** True when all three libraries were bound successfully. */
    public static final boolean AVAILABLE;

    /** The reason {@link #AVAILABLE} is false, or {@code null} when it is true. */
    public static final Throwable FAILURE;

    static {
        User32 user32 = null;
        Imm32 imm32 = null;
        Kernel32 kernel32 = null;
        Throwable failure = null;

        if (isWindows()) {
            try {
                user32 = Native.load("user32", User32.class, W32APIOptions.DEFAULT_OPTIONS);
                imm32 = Native.load("imm32", Imm32.class, W32APIOptions.DEFAULT_OPTIONS);
                kernel32 = Native.load("kernel32", Kernel32.class, W32APIOptions.DEFAULT_OPTIONS);
            } catch (Throwable t) {
                user32 = null;
                imm32 = null;
                kernel32 = null;
                failure = t;
            }
        } else {
            failure = new UnsupportedOperationException(
                    "IME suspension is only implemented on Windows (os.name=" + System.getProperty("os.name") + ")");
        }

        USER32 = user32;
        IMM32 = imm32;
        KERNEL32 = kernel32;
        AVAILABLE = failure == null;
        FAILURE = failure;
    }

    private ImeNative() {
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }
}
