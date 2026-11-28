package com.vbuser.genshin.tool.ime;

import com.sun.jna.Pointer;
import com.sun.jna.ptr.IntByReference;

/**
 * Suspends the input method while the player is in the world and gives it back on GUI
 * screens.
 *
 * <p>Instead of faking CapsLock key presses (the old native library called
 * {@code keybd_event}), this detaches the window's IME context with
 * {@code ImmAssociateContext(hwnd, NULL)} and re-attaches the very same context when a
 * screen opens. A window without an IME context receives all keys directly, so no
 * composition window can eat movement or hotbar keys, and no global CapsLock state is
 * touched. The previous context is restored untouched, which also preserves the user's
 * Chinese/English mode.
 *
 * <p>All calls must happen on the thread that created the LWJGL window; the client tick
 * runs there.
 */
final class ImeController {


    /** Window class registered by LWJGL 2 (Minecraft 1.12.2). */
    private static final String WINDOW_CLASS = "LWJGL";

    private static Pointer gameWindow;
    private static Pointer detachedContext;
    private static boolean suppressed;
    private static boolean broken;
    private static boolean unavailableLogged;

    private ImeController() {
    }

    /** Detaches the IME from the game window. Idempotent and cheap when already detached. */
    static void suppress() {
        if (broken) {
            return;
        }
        if (!ImeNative.AVAILABLE) {
            logUnavailableOnce();
            return;
        }
        try {
            Pointer window = resolveWindow();
            if (window == null) {
                return;
            }
            if (suppressed && window.equals(gameWindow)) {
                ensureStillDetached(window);
                return;
            }
            if (suppressed) {
                // The window was recreated (LWJGL recreates it on fullscreen changes), so the
                // saved context belongs to a window that no longer exists. Drop it and save the
                // new window's context instead. The old handle is owned by the thread and will
                // be released when the process exits; destroying it here would risk touching a
                // handle the window manager may already have cleaned up.
                detachedContext = null;
            }
            detachedContext = ImeNative.IMM32.ImmAssociateContext(window, null);
            gameWindow = window;
            suppressed = true;
        } catch (Throwable t) {
            disableAfterFailure("suspend the IME", t);
        }
    }

    /** Re-attaches the context saved by {@link #suppress()}. Idempotent. */
    static void restore() {
        if (broken || !suppressed) {
            return;
        }
        try {
            if (detachedContext != null && gameWindow != null && ImeNative.USER32.IsWindow(gameWindow)) {
                ImeNative.IMM32.ImmAssociateContext(gameWindow, detachedContext);
            }
        } catch (Throwable t) {
            disableAfterFailure("restore the IME", t);
            return;
        } finally {
            detachedContext = null;
            suppressed = false;
        }
    }

    /**
     * Re-detaches the IME if something re-associated a context while the player is in the
     * world. Switching the input language (Ctrl+Shift / Win+Space) can make Windows hand the
     * window a fresh IME context, which would bring the candidate window back mid-game; the
     * check is a single cheap call and keeps the state honest.
     */
    private static void ensureStillDetached(Pointer window) {
        Pointer current = ImeNative.IMM32.ImmGetContext(window);
        if (current == null) {
            return;
        }
        ImeNative.IMM32.ImmReleaseContext(window, current);
        detachedContext = ImeNative.IMM32.ImmAssociateContext(window, null);
    }

    /**
     * Returns the game window, re-resolving it when the cached handle is no longer a window
     * (for example after toggling fullscreen).
     */
    private static Pointer resolveWindow() {
        if (gameWindow != null && ImeNative.USER32.IsWindow(gameWindow)) {
            return gameWindow;
        }
        gameWindow = findGameWindow();
        return gameWindow;
    }

    /**
     * Finds the visible top-level window of this process whose class is LWJGL's.
     * Filtering by process id keeps other Minecraft instances (or a launcher) out.
     */
    private static Pointer findGameWindow() {
        final int processId = ImeNative.KERNEL32.GetCurrentProcessId();
        final Pointer[] found = new Pointer[1];

        ImeNative.USER32.EnumWindows(new ImeNative.EnumWindowsProc() {
            @Override
            public boolean callback(Pointer hwnd, Pointer lParam) {
                IntByReference owner = new IntByReference();
                ImeNative.USER32.GetWindowThreadProcessId(hwnd, owner);
                if (owner.getValue() != processId || !ImeNative.USER32.IsWindowVisible(hwnd)) {
                    return true;
                }
                char[] name = new char[32];
                int length = ImeNative.USER32.GetClassNameW(hwnd, name, name.length);
                if (length > 0 && WINDOW_CLASS.equals(new String(name, 0, length))) {
                    found[0] = hwnd;
                    return false;
                }
                return true;
            }
        }, null);

        return found[0];
    }

    private static void logUnavailableOnce() {
        if (unavailableLogged) {
            return;
        }
        unavailableLogged = true;
    }

    private static void disableAfterFailure(String action, Throwable t) {
        broken = true;
        detachedContext = null;
        suppressed = false;
    }
}
