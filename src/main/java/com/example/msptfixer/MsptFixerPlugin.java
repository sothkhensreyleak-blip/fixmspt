package com.example.msptfixer;

import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Item;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitTask;
import org.jetbrains.annotations.NotNull;

import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

public class MsptFixerPlugin extends JavaPlugin {

    private BukkitTask monitorTask;
    private int currentStage = 0;
    private long lastActionTimeMillis = 0L;
    private long healthySinceMillis = 0L;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        startMonitor();
        getLogger().info("AutoMsptFixer enabled with smart non-important item filter!");
    }

    @Override
    public void onDisable() {
        if (monitorTask != null) {
            monitorTask.cancel();
        }
        getLogger().info("AutoMsptFixer disabled.");
    }

    private void startMonitor() {
        if (monitorTask != null) {
            monitorTask.cancel();
        }

        int intervalSeconds = Math.max(1, getConfig().getInt("check-interval-seconds", 5));
        long intervalTicks = intervalSeconds * 20L;

        monitorTask = Bukkit.getScheduler().runTaskTimer(this, this::checkAndMitigate, intervalTicks, intervalTicks);
    }

    private double getCurrentMspt() {
        try {
            return Bukkit.getAverageTickTime();
        } catch (Throwable ignored) {
            return 0.0;
        }
    }

    private void checkAndMitigate() {
        double mspt = getCurrentMspt();
        long now = System.currentTimeMillis();

        double warningMspt = getConfig().getDouble("warning-mspt", 15.0);
        double step1Mspt = getConfig().getDouble("step1-mspt", 25.0);
        double step2Mspt = getConfig().getDouble("step2-mspt", 35.0);
        double step3Mspt = getConfig().getDouble("step3-mspt", 45.0);

        long cooldownMillis = Math.max(5, getConfig().getLong("cooldown-seconds", 20)) * 1000L;
        long recoveryGraceMillis = Math.max(5, getConfig().getLong("recovery-grace-seconds", 30)) * 1000L;

        if (mspt < warningMspt) {
            if (currentStage > 0) {
                if (healthySinceMillis == 0L) {
                    healthySinceMillis = now;
                } else if (now - healthySinceMillis >= recoveryGraceMillis) {
                    runCommandList("recover-commands");
                    currentStage = 0;
                    healthySinceMillis = 0L;
                    getLogger().info(String.format("MSPT recovered (%.2fms). Reset mitigation stage to 0.", mspt));
                }
            } else {
                healthySinceMillis = 0L;
            }
            return;
        }

        healthySinceMillis = 0L;

        if (now - lastActionTimeMillis < cooldownMillis) {
            return;
        }

        int targetStage = 0;
        if (mspt >= step3Mspt) {
            targetStage = 3;
        } else if (mspt >= step2Mspt) {
            targetStage = 2;
        } else if (mspt >= step1Mspt) {
            targetStage = 1;
        }

        if (targetStage > currentStage) {
            int nextStage = currentStage + 1;
            applyStage(nextStage, mspt);
            currentStage = nextStage;
            lastActionTimeMillis = now;
        }
    }

    private void applyStage(int stage, double mspt) {
        getLogger().warning(String.format("High MSPT detected (%.2fms). Applying gradual fix Stage %d...", mspt, stage));

        int removedCount = clearNonImportantDroppedItems(stage);
        if (removedCount > 0) {
            getLogger().info(String.format("Stage %d cleared %d non-important dropped items (protected important items).", stage, removedCount));
        }

        String key = switch (stage) {
            case 1 -> "step-1-commands";
            case 2 -> "step-2-commands";
            case 3 -> "step-3-commands";
            default -> null;
        };

        if (key != null) {
            runCommandList(key);
        }
    }

    private int clearNonImportantDroppedItems(int stage) {
        int minAgeTicks = Math.max(0, getConfig().getInt("smart-item-clear.min-item-age-ticks", 600));
        int baseMaxClear = Math.max(1, getConfig().getInt("smart-item-clear.max-clear-per-stage", 80));
        int maxClear = baseMaxClear * stage;
        boolean protectNamedOrEnchanted = getConfig().getBoolean("smart-item-clear.protect-named-or-enchanted-items", true);

        Set<String> clearableMaterials = new HashSet<>();
        for (String mat : getConfig().getStringList("smart-item-clear.clearable-materials")) {
            if (mat != null && !mat.isBlank()) {
                clearableMaterials.add(mat.trim().toUpperCase(Locale.ROOT));
            }
        }

        Set<String> protectKeywords = new HashSet<>();
        for (String kw : getConfig().getStringList("smart-item-clear.protect-keywords")) {
            if (kw != null && !kw.isBlank()) {
                protectKeywords.add(kw.trim().toUpperCase(Locale.ROOT));
            }
        }

        int cleared = 0;

        for (World world : Bukkit.getWorlds()) {
            for (Entity entity : world.getEntitiesByClass(Item.class)) {
                if (cleared >= maxClear) {
                    return cleared;
                }

                Item itemEntity = (Item) entity;
                if (itemEntity.getTicksLived() < minAgeTicks) {
                    continue;
                }

                ItemStack stack = itemEntity.getItemStack();
                if (stack.getType() == Material.AIR || stack.getAmount() <= 0) {
                    continue;
                }

                if (isImportantItem(stack, protectNamedOrEnchanted, protectKeywords)) {
                    continue;
                }

                String typeName = stack.getType().name().toUpperCase(Locale.ROOT);
                if (clearableMaterials.contains(typeName)) {
                    itemEntity.remove();
                    cleared++;
                }
            }
        }

        return cleared;
    }

    private boolean isImportantItem(ItemStack stack, boolean protectNamedOrEnchanted, Set<String> protectKeywords) {
        String matName = stack.getType().name().toUpperCase(Locale.ROOT);

        if (protectNamedOrEnchanted) {
            if (stack.hasItemMeta()) {
                ItemMeta meta = stack.getItemMeta();
                if (meta != null) {
                    if (meta.hasDisplayName() || meta.hasEnchants() || meta.hasLore()) {
                        return true;
                    }
                }
            }
            if (!stack.getEnchantments().isEmpty()) {
                return true;
            }
        }

        for (String keyword : protectKeywords) {
            if (matName.contains(keyword)) {
                return true;
            }
        }

        if (stack.getType().getMaxDurability() > 0) {
            return true;
        }

        return false;
    }

    private void runCommandList(String configKey) {
        List<String> commands = getConfig().getStringList(configKey);
        for (String cmd : commands) {
            if (cmd != null && !cmd.isBlank()) {
                String cleanCmd = cmd.startsWith("/") ? cmd.substring(1) : cmd;
                Bukkit.dispatchCommand(Bukkit.getConsoleSender(), cleanCmd);
            }
        }
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (!command.getName().equalsIgnoreCase("msptfix")) {
            return false;
        }

        if (args.length == 0 || args[0].equalsIgnoreCase("status")) {
            sender.sendMessage(String.format("§aCurrent MSPT: §e%.2fms §7| §aStage: §e%d/3", getCurrentMspt(), currentStage));
            return true;
        }

        if (args[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            startMonitor();
            sender.sendMessage("§aAutoMsptFixer config reloaded!");
            return true;
        }

        if (args[0].equalsIgnoreCase("reset")) {
            runCommandList("recover-commands");
            currentStage = 0;
            healthySinceMillis = 0L;
            sender.sendMessage("§aMitigation stage reset to 0.");
            return true;
        }

        sender.sendMessage("§eUsage: /" + label + " <status|reload|reset>");
        return true;
    }
}
