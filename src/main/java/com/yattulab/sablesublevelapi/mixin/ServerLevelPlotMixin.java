package com.yattulab.sablesublevelapi.mixin;

import com.yattulab.sablesublevelapi.SubLevelChanges;
import net.minecraft.core.BlockPos;
import net.minecraft.world.level.block.state.BlockState;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Pseudo;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Sable calls {@code ServerLevelPlot#onBlockChange} for every block that changes
 * inside a sub-level's plot (it updates its own collision shape from there).
 * Marking the plot here lets the tracker rebuild a model only when it changed.
 *
 * {@code @Pseudo} and {@code require = 0}: when Sable is missing or renamed
 * this method, nothing is injected and the tracker falls back to rebuilding
 * every 30 seconds.
 */
@Pseudo
@Mixin(targets = "dev.ryanhcode.sable.sublevel.plot.ServerLevelPlot", remap = false)
public abstract class ServerLevelPlotMixin {

    @Inject(method = "<init>", at = @At("RETURN"), remap = false, require = 0)
    private void sablesublevelapi$onCreate(CallbackInfo ci) {
        SubLevelChanges.markHookActive();
    }

    @Inject(method = "onBlockChange", at = @At("HEAD"), remap = false, require = 0)
    private void sablesublevelapi$onBlockChange(BlockPos pos, BlockState state, CallbackInfo ci) {
        SubLevelChanges.markChanged(this);
    }
}
