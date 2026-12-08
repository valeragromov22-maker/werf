package ru.loomhammer;

import com.sk89q.worldedit.bukkit.BukkitAdapter;
import com.sk89q.worldguard.LocalPlayer;
import com.sk89q.worldguard.WorldGuard;
import com.sk89q.worldguard.bukkit.WorldGuardPlugin;
import com.sk89q.worldguard.protection.ApplicableRegionSet;
import com.sk89q.worldguard.protection.regions.RegionContainer;
import com.sk89q.worldguard.protection.regions.RegionQuery;
import org.bukkit.Location;
import org.bukkit.entity.Player;

public class WGHook {
    private final RegionContainer container;

    public WGHook() {
        this.container = WorldGuard.getInstance().getPlatform().getRegionContainer();
    }

    /** Есть ли в точке регион, в котором игрок НЕ владелец и НЕ участник (свои регионы ломать можно). */
    public boolean isProtectedFor(Location loc, Player p) {
        RegionQuery query = container.createQuery();
        ApplicableRegionSet set = query.getApplicableRegions(BukkitAdapter.adapt(loc));
        if (set.size() == 0) return false;
        if (p == null) return true;
        LocalPlayer lp = WorldGuardPlugin.inst().wrapPlayer(p);
        return !set.isMemberOfAll(lp);
    }
}
