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

    // Changes smaller than this are physics jitter, not movement. Values are
    // already rounded; the margin also absorbs values flipping at a rounding edge.
    private static final double POSITION_EPSILON = 0.0025; // blocks
    private static final double ROTATION_EPSILON = 0.00003; // quaternion component
    private static final double SCALE_EPSILON = 0.0003;

    /** True if nothing but lastSeen and sub-visible jitter differs. */
    public boolean sameStateAs(SubLevelData other) {
        return other != null
                && Objects.equals(id, other.id)
                && Objects.equals(dimension, other.dimension)
                && Objects.equals(name, other.name)
                && Objects.equals(modelId, other.modelId)
                && loaded == other.loaded
                && near(x, other.x, POSITION_EPSILON)
                && near(y, other.y, POSITION_EPSILON)
                && near(z, other.z, POSITION_EPSILON)
                && near(quaternionX, other.quaternionX, ROTATION_EPSILON)
                && near(quaternionY, other.quaternionY, ROTATION_EPSILON)
                && near(quaternionZ, other.quaternionZ, ROTATION_EPSILON)
                && near(quaternionW, other.quaternionW, ROTATION_EPSILON)
                && near(scaleX, other.scaleX, SCALE_EPSILON)
                && near(scaleY, other.scaleY, SCALE_EPSILON)
                && near(scaleZ, other.scaleZ, SCALE_EPSILON);
    }

    private static boolean near(double a, double b, double epsilon) {
        return Math.abs(a - b) <= epsilon;
    }
}
