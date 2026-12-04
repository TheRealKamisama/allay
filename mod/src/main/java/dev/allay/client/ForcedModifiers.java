package dev.allay.client;

/**
 * Modifier keys that Screen.hasShiftDown()/hasControlDown()/hasAltDown() report as held, regardless of the real
 * keyboard. Vanilla and mod GUIs read modifiers from the window, not from key events, so synthetic input
 * (screen.key with ctrl, shift-clicks, "hold Shift" tooltips) only works when these are forced. Main thread only.
 */
public final class ForcedModifiers {
    public static boolean shift;
    public static boolean ctrl;
    public static boolean alt;

    private ForcedModifiers() {}

    /** Runs r with the given modifiers forced on, restoring the previous state afterwards. */
    public static void with(boolean shift, boolean ctrl, boolean alt, Runnable r) {
        boolean s = ForcedModifiers.shift, c = ForcedModifiers.ctrl, a = ForcedModifiers.alt;
        ForcedModifiers.shift = s || shift;
        ForcedModifiers.ctrl = c || ctrl;
        ForcedModifiers.alt = a || alt;
        try {
            r.run();
        } finally {
            ForcedModifiers.shift = s;
            ForcedModifiers.ctrl = c;
            ForcedModifiers.alt = a;
        }
    }
}
