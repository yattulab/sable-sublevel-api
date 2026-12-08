package com.yattulab.sablesublevelapi.model;

import java.util.ArrayList;
import java.util.List;

/**
 * The blocks of a sub-level. The id is a hash of the blocks and the origin offset,
 * so sub-levels built the same way share one model and an id never changes meaning.
 */
public class SubLevelModelData {
    public String id;
    public int blockCount;
    public double originOffsetX;
    public double originOffsetY;
    public double originOffsetZ;
    public List<SubLevelBlockData> blocks;

    public SubLevelModelData() {
        this.blocks = new ArrayList<>();
    }

    public SubLevelModelData(
            String id,
            double originOffsetX,
            double originOffsetY,
            double originOffsetZ,
            List<SubLevelBlockData> blocks
    ) {
        this.id = id;
        this.originOffsetX = originOffsetX;
        this.originOffsetY = originOffsetY;
        this.originOffsetZ = originOffsetZ;
        this.blocks = List.copyOf(blocks);
        this.blockCount = blocks.size();
    }
}
