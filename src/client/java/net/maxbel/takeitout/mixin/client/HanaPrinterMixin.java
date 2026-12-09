package net.maxbel.takeitout.mixin.client;

import net.maxbel.takeitout.client.HanaPrinterSupport;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Coerce;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

@Mixin(targets = "me.aleksilassila.litematica.printer.integration.inventory.TakeItOutAdapter")
public class HanaPrinterMixin {

    @Unique
    private long takeitout$lastRequestedToken = Long.MIN_VALUE;

    @Inject(
            method = "request(Lme/aleksilassila/litematica/printer/integration/inventory/MaterialRequest;)Lme/aleksilassila/litematica/printer/integration/inventory/MaterialReservation;",
            at = @At("HEAD"),
            remap = false
    )
    private void takeitout$onRequest(@Coerce Object request, CallbackInfoReturnable<?> cir) {
        this.takeitout$lastRequestedToken = HanaPrinterSupport.tryRequest(request, this.takeitout$lastRequestedToken);
    }
}
