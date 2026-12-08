package com.yattulab.sablesublevelapi;

import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * Remembers which Sable plots had a block change since their model was last
 * built. Filled by {@link com.yattulab.sablesublevelapi.mixin.ServerLevelPlotMixin},
 * read by {@link SubLevelTracker}.
 *
 * Plots are held weakly, so removed sub-levels don't stay in memory.
 */
public final class SubLevelChanges {
    private static final Set<Object> CHANGED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    /** True once the hook has run, i.e. block changes are actually being reported. */
    private static volatile boolean hookActive;

    private SubLevelChanges() {
    }

    /** Called by the hook whenever a block inside the plot changes. */
    public static void markChanged(Object plot) {
        CHANGED.add(plot);
    }

    /** Called by the hook when a plot is created, proving the hook is installed. */
    public static void markHookActive() {
        hookActive = true;
    }

    public static boolean isHookActive() {
        return hookActive;
    }

    static boolean isChanged(Object plot) {
        return CHANGED.contains(plot);
    }

    static void clear(Object plot) {
        CHANGED.remove(plot);
    }
}
