package dev.virtopia.civ.mixin;

import dev.virtopia.civ.Civ;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.item.trading.MerchantOffer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(Villager.class)
abstract class TradeMixin {
    @Inject(method = "rewardTradeXp", at = @At("TAIL"))
    private void civ$rememberCustomer(MerchantOffer offer, CallbackInfo ci) {
        Civ.traded((Villager) (Object) this);
    }
}
