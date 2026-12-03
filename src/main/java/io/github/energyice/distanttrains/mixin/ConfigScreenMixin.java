package io.github.energyice.distanttrains.mixin;

import io.github.energyice.distanttrains.DistantTrains;
import net.createmod.catnip.config.ui.ConfigScreen;
import net.minecraft.client.resources.language.I18n;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

//Catnip's config screen labels settings and groups by splitting their key ("fullDetailPixels" -> "Full Detail
// Pixels") and never looks at language files. On our own screen, use distanttrains.configuration.<key> when the
// language has it, falling back to Catnip's label otherwise.
@Mixin(value = ConfigScreen.class, remap = false)
public abstract class ConfigScreenMixin {
    @Inject(method = "toHumanReadable", at = @At("HEAD"), cancellable = true)
    private static void distanttrains$translate(String key, CallbackInfoReturnable<String> cir) {
        if (!DistantTrains.MOD_ID.equals(ConfigScreen.modID)) return;
        String translation = DistantTrains.MOD_ID + ".configuration." + key;
        if (I18n.exists(translation)) cir.setReturnValue(I18n.get(translation));
    }
}
