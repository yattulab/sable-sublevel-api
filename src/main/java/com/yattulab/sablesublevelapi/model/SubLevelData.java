package com.yattulab.sablesublevelapi.model;

import java.util.Objects;
import java.util.UUID;

/** Where one Sable sub-level is and which model it uses. Serialized as-is by the API. */
public class SubLevelData {
    public UUID id;
    /** Dimension id, e.g. "minecraft:overworld". */
    public String dimension;
    /** Name set with a nameplate or /sable sub_level set_name, or null. */
    public String name;
    /** Id of the block model, see /sublevelModels/{modelId}. */
    public String modelId;

    // Logical pose: position, rotation (quaternion) and scale.
    public double x;
    public double y;
    public double z;
    public double quaternionX;
    public double quaternionY;
    public double quaternionZ;
    public double quaternionW = 1.0;
    public double scaleX = 1.0;
    public double scaleY = 1.0;
    public double scaleZ = 1.0;

    /** False while the sub-level's chunks are unloaded; the pose is then the last known one. */
    public boolean loaded;
    /** Epoch milliseconds of the last time the server saw it loaded. */
    public long lastSeen;

    public SubLevelData() {
    }

    public SubLevelData(SubLevelData source) {
        id = source.id;
        dimension = source.dimension;
        name = source.name;
        modelId = source.modelId;
        x = source.x;
        y = source.y;
        z = source.z;
        quaternionX = source.quaternionX;
        quaternionY = source.quaternionY;
        quaternionZ = source.quaternionZ;
        quaternionW = source.quaternionW;
        scaleX = source.scaleX;
        scaleY = source.scaleY;
        scaleZ = source.scaleZ;
        loaded = source.loaded;
        lastSeen = source.lastSeen;
    }

    /** True if everything except lastSeen is equal. */
    public boolean sameStateAs(SubLevelData other) {
        return other != null
                && Objects.equals(id, other.id)
                && Objects.equals(dimension, other.dimension)
                && Objects.equals(name, other.name)
                && Objects.equals(modelId, other.modelId)
                && x == other.x && y == other.y && z == other.z
                && quaternionX == other.quaternionX && quaternionY == other.quaternionY
                && quaternionZ == other.quaternionZ && quaternionW == other.quaternionW
                && scaleX == other.scaleX && scaleY == other.scaleY && scaleZ == other.scaleZ
                && loaded == other.loaded;
    }
}
