package com.yattulab.sablesublevelapi.model;

import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.world.level.block.state.BlockState;

import java.util.Map;
import java.util.TreeMap;

/** One block of a sub-level model, relative to the center of the sub-level's plot. */
public class SubLevelBlockData {
    public int x;
    public int y;
    public int z;
    /** Block id, e.g. "minecraft:oak_planks". */
    public String block;
    /** Block-state properties, sorted by name so equal states hash equally. */
    public Map<String, String> properties = new TreeMap<>();

    /** For Gson. */
    public SubLevelBlockData() {
    }

    public SubLevelBlockData(int relX, int relY, int relZ, BlockState state) {
        x = relX;
        y = relY;
        z = relZ;
        block = BuiltInRegistries.BLOCK.getKey(state.getBlock()).toString();
        state.getValues().forEach((property, value) -> properties.put(property.getName(), String.valueOf(value)));
    }

    /** Stable text used when hashing a whole model into its id. */
    public String hashKey() {
        return x + "," + y + "," + z + "|" + block + "|" + properties;
    }
}
