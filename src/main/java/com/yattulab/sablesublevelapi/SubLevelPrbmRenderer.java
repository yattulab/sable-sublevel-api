package com.yattulab.sablesublevelapi;

import net.neoforged.fml.ModList;
import org.jetbrains.annotations.Nullable;

/**
 * Builds BlueMap PRBM models of sub-levels when BlueMap is installed.
 *
 * This class must not mention any BlueMap type. The JVM checks a class's methods when it
 * loads the class, and that check loads every type the methods pass around. The BlueMap
 * code is in {@link BlueMapPrbm}, which is loaded only if BlueMap is present.
 */
public final class SubLevelPrbmRenderer {
    private static final boolean BLUEMAP = ModList.get().isLoaded("bluemap");

    private SubLevelPrbmRenderer() {
    }

    public static void install() {
        if (!BLUEMAP) {
            SableSubLevelApiMod.LOGGER.info("BlueMap not found; .prbm models are unavailable");
            return;
        }
        BlueMapPrbm.install();
    }

    public static boolean isReady() {
        return BLUEMAP && BlueMapPrbm.isReady();
    }

    public static @Nullable byte[] getOrCreate(String modelId, String dimension) {
        return BLUEMAP ? BlueMapPrbm.getOrCreate(modelId, dimension) : null;
    }
}
