package id.my.farelhanafi.discordbridge.mixin;

import com.llamalad7.mixinextras.injector.wrapmethod.WrapMethod;
import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import id.my.farelhanafi.discordbridge.DiscordBridge;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementProgress;
import net.minecraft.server.PlayerAdvancements;
import net.minecraft.server.level.ServerPlayer;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;

@Mixin(PlayerAdvancements.class)
public abstract class PlayerAdvancementsMixin {
    @Shadow private ServerPlayer player;

    @Shadow public abstract AdvancementProgress getOrStartProgress(AdvancementHolder holder);

    @WrapMethod(method = "award")
    private boolean discordbridge$award(AdvancementHolder holder, String criterion, Operation<Boolean> original) {
        boolean wasDone = getOrStartProgress(holder).isDone();
        boolean result = original.call(holder, criterion);
        // Only on the transition "not done" -> "done".
        if (!wasDone && getOrStartProgress(holder).isDone()) {
            DiscordBridge.onAdvancement(player, holder);
        }
        return result;
    }
}
