package dev.virtopia.civ.mixin;

import dev.virtopia.civ.Civ;
import net.minecraft.core.Holder;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.world.level.gameevent.GameEvent;
import net.minecraft.world.phys.Vec3;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ServerLevel.class)
abstract class HearingMixin {
    @Inject(method = "gameEvent", at = @At("HEAD"))
    private void civ$listen(Holder<GameEvent> event, Vec3 pos, GameEvent.Context context, CallbackInfo ci) {
        Civ.hear((ServerLevel) (Object) this, event, pos, context.sourceEntity());
    }
}
