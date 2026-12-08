package com.yattulab.sablesublevelapi;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

/** Gson ships with Minecraft, so the mod needs no JSON library of its own. */
final class Json {
    /** Compact output for the HTTP API. */
    static final Gson GSON = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeSpecialFloatingPointValues()
            .create();

    /** Indented output for the registry file in world/data. */
    static final Gson PRETTY = new GsonBuilder()
            .disableHtmlEscaping()
            .serializeSpecialFloatingPointValues()
            .setPrettyPrinting()
            .create();

    private Json() {
    }
}
