package com.yattulab.sablesublevelapi.model;

import java.util.ArrayList;
import java.util.List;

/** Content of world/data/sablesublevelapi-sublevels.json. */
public class SubLevelRegistryData {
    public List<SubLevelData> subLevels = new ArrayList<>();
    public List<SubLevelModelData> models = new ArrayList<>();

    public SubLevelRegistryData() {
    }

    public SubLevelRegistryData(List<SubLevelData> subLevels, List<SubLevelModelData> models) {
        this.subLevels = subLevels;
        this.models = models;
    }
}
