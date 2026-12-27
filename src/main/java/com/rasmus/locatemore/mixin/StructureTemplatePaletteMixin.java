package com.rasmus.locatemore.mixin;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.levelgen.structure.templatesystem.StructureTemplate;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

/**
 * Before 26.4 a template palette caches its blocks per type in a plain HashMap,
 * which several searches (and chunk workers) fill at the same time. Vanilla
 * uses a ConcurrentHashMap from 26.4 on; this does the same for the earlier
 * versions.
 */
@Mixin(StructureTemplate.Palette.class)
public class StructureTemplatePaletteMixin {

    @Shadow
    @Final
    @Mutable
    private Map<Block, List<StructureTemplate.StructureBlockInfo>> cache;

    @Inject(method = "<init>", at = @At("RETURN"))
    private void locatemore$concurrentCache(CallbackInfo ci) {
        cache = new ConcurrentHashMap<>();
    }
}
