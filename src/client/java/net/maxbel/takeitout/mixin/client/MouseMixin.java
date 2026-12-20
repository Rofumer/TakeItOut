package net.maxbel.takeitout.mixin.client;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.util.RayTraceUtils;
import fi.dy.masa.litematica.util.WorldUtils;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import net.maxbel.takeitout.client.SchematicBlockState;
import net.maxbel.takeitout.client.TakeItOutFilters;
import net.maxbel.takeitout.client.TakeitoutClient;
import net.minecraft.client.Minecraft;
import net.minecraft.client.MouseHandler;
import net.minecraft.client.input.MouseButtonInfo;
import net.minecraft.world.phys.BlockHitResult;
import com.mojang.blaze3d.platform.InputConstants;
import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(MouseHandler.class)
public class MouseMixin {

    @Shadow
    @Final
    private Minecraft minecraft;

    @Inject(
            method = "onButton(JLnet/minecraft/client/input/MouseButtonInfo;I)V",
            at = @At("HEAD"),
            cancellable = true,
            require = 0
    )
    private void takeitout$onButton(long window, MouseButtonInfo input, int action, CallbackInfo ci) {
        if (input.button() != InputConstants.MOUSE_BUTTON_RIGHT) {
            return;
        }

        if (action != InputConstants.PRESS) {
            return;
        }

        if (this.minecraft == null) {
            return;
        }

        if (!TakeitoutClient.AUTOTAKEOUT) {
            return;
        }

        if (this.minecraft.player == null || this.minecraft.level == null) {
            return;
        }

        if (this.minecraft.gui.screen() != null) {
            return;
        }

        // Held item is on the user's ignore list (e.g. minecarts): let the right-click use it normally.
        if (TakeItOutFilters.isIgnoredHeldItem(this.minecraft.player.getMainHandItem())) {
            return;
        }

        WorldSchematic schematicWorld = SchematicWorldHandler.getSchematicWorld();
        if (schematicWorld == null) {
            return;
        }

        if (Configs.Generic.EASY_PLACE_MODE.getBooleanValue()) {
            return;
        }

        double range = WorldUtils.getValidBlockRange(this.minecraft);
        var schematicPos = RayTraceUtils.getSchematicWorldTraceIfClosestNoFluids(
                this.minecraft.level,
                this.minecraft.player,
                range
        );
        if (schematicPos == null) {
            return;
        }

        SchematicBlockState st = new SchematicBlockState(
                this.minecraft.level,
                schematicWorld,
                schematicPos
        );

        if (st.targetState == null || st.targetState.isAir()) {
            return;
        }

        if (st.currentState != null && st.targetState.equals(st.currentState)) {
            return;
        }

        // A block is already there (e.g. a rail with a different shape): nothing could be placed at this
        // position anyway, so don't swap the held item away. Same check as the Easy Place path.
        if (st.currentState != null && !st.currentState.canBeReplaced()) {
            return;
        }

        WorldUtils.doSchematicWorldPickBlock(true, this.minecraft);
    }
}
