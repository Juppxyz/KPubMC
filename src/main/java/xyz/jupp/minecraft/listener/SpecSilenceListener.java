package xyz.jupp.minecraft.listener;

import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.player.PlayerAdvancementDoneEvent;
import xyz.jupp.minecraft.commands.SpecCommand;

/**
 * A player in spec mode (/spec, or the owner's second account) is not given away by the chat: no advancement message,
 * no death message for him or for a player he killed (the arena's own message: DeathListener). HIGHEST: after
 * CombatListener wrote its combat-logout message, which runs while he is still in spec mode (its quit is LOWEST).
 */
public class SpecSilenceListener implements Listener {

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onAdvancement(PlayerAdvancementDoneEvent event) {
        if (SpecCommand.isHidden(event.getPlayer())) event.message(null);
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void onDeath(PlayerDeathEvent event) {
        if (SpecCommand.isHidden(event.getEntity()) || SpecCommand.isHidden(event.getEntity().getKiller())) {
            event.deathMessage(null);
        }
    }

}
