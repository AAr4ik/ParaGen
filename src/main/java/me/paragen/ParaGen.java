package me.paragen;

import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.command.*;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.plugin.java.JavaPlugin;
import org.jetbrains.annotations.NotNull;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

public class ParaGen extends JavaPlugin implements CommandExecutor, TabCompleter {

    private boolean isRunning = false;
    private long startTime;
    private int totalChunks;
    private final AtomicInteger processedChunks = new AtomicInteger(0);

    private World currentWorld;
    private int centerX, centerZ, chunkRadius;
    private File dataFile;
    private YamlConfiguration dataConfig;

    // Переменные аналитики
    private double currentCPS = 0;
    private int lastProcessed = 0;
    private long lastTickTime;

    @Override
    public void onEnable() {
        saveDefaultConfig();
        initDataFile();

        PluginCommand cmd = getCommand("paragen");
        if (cmd != null) {
            cmd.setExecutor(this);
            cmd.setTabCompleter(this);
        }

        if (dataConfig.getBoolean("active", false)) {
            getLogger().info("§6[ParaGen] Found active task. Resuming in 5 seconds...");
            Bukkit.getScheduler().runTaskLater(this, this::resumeGeneration, 100L);
        }

        getLogger().info(getMsg("startup-log"));
    }

    private void initDataFile() {
        dataFile = new File(getDataFolder(), "data.yml");
        if (!dataFile.exists()) {
            try {
                getDataFolder().mkdirs();
                dataFile.createNewFile();
            } catch (IOException ignored) {}
        }
        dataConfig = YamlConfiguration.loadConfiguration(dataFile);
    }

    private String getMsg(String path) {
        String lang = getConfig().getString("settings.language", "ru");
        String message = getConfig().getString("messages." + lang + "." + path);
        if (message == null) return "§cMissing key: " + path;
        return message.replace("&", "§");
    }

    @Override
    public boolean onCommand(@NotNull CommandSender sender, @NotNull Command command, @NotNull String label, @NotNull String[] args) {
        if (args.length == 0) return sendHelp(sender);

        switch (args[0].toLowerCase()) {
            case "stop" -> {
                isRunning = false;
                saveProgress(false);
                sender.sendMessage(getMsg("prefix") + getMsg("stop-msg"));
            }
            case "stats" -> showStats(sender);
            case "start" -> {
                if (isRunning) {
                    sender.sendMessage(getMsg("prefix") + "§cTask is already running!");
                    return true;
                }
                if (args.length < 5) {
                    sender.sendMessage(getMsg("prefix") + "§c/paragen start <world> <x> <z> <radius>");
                    return true;
                }
                startNewGeneration(sender, args);
            }
            default -> sendHelp(sender);
        }
        return true;
    }

    private void startNewGeneration(CommandSender sender, String[] args) {
        World world = Bukkit.getWorld(args[1]);
        if (world == null) {
            sender.sendMessage(getMsg("prefix") + getMsg("world-error"));
            return;
        }

        try {
            this.currentWorld = world;
            this.centerX = Integer.parseInt(args[2]) >> 4;
            this.centerZ = Integer.parseInt(args[3]) >> 4;
            this.chunkRadius = Integer.parseInt(args[4]) >> 4;
            this.totalChunks = (chunkRadius * 2 + 1) * (chunkRadius * 2 + 1);
            this.processedChunks.set(0);
            this.isRunning = true;
            this.startTime = System.currentTimeMillis();
            this.lastTickTime = startTime;
            this.lastProcessed = 0;

            saveProgress(true);
            runTask(sender);
        } catch (NumberFormatException e) {
            sender.sendMessage(getMsg("prefix") + "§cInvalid numbers!");
        }
    }

    private void runTask(CommandSender sender) {
        int batchSize = getConfig().getInt("settings.batch-size", 40);
        double minTps = getConfig().getDouble("settings.min-tps", 15.0);
        int maxRam = getConfig().getInt("settings.max-ram-percent", 85);

        sender.sendMessage(getMsg("prefix") + getMsg("start-msg").replace("{chunks}", String.valueOf(totalChunks)));

        Bukkit.getScheduler().runTaskTimer(this, (task) -> {
            if (!isRunning || processedChunks.get() >= totalChunks) {
                if (processedChunks.get() >= totalChunks) finish(sender);
                task.cancel();
                return;
            }

            // Защита по TPS
            if (Bukkit.getTPS()[0] < minTps) return;

            // Защита по RAM
            long maxMem = Runtime.getRuntime().maxMemory();
            long usedMem = Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory();
            if ((usedMem * 100 / maxMem) > maxRam) return;

            // Генерация чанков
            for (int i = 0; i < batchSize && isRunning; i++) {
                int index = processedChunks.get();
                if (index >= totalChunks) break;

                int[] coords = getSpiralCoords(index);
                int x = centerX + coords[0];
                int z = centerZ + coords[1];

                currentWorld.getChunkAtAsync(x, z, true).thenAccept(chunk -> {
                    processedChunks.incrementAndGet();
                    currentWorld.unloadChunkRequest(x, z);
                });
            }

            // Аналитика и интерфейс каждые 2 сек
            if (Bukkit.getCurrentTick() % 40 == 0) {
                calculateAnalytics();
                showProgress(sender);
                saveProgress(true);
            }

        }, 20L, 1L);
    }

    private void calculateAnalytics() {
        long now = System.currentTimeMillis();
        long timePassed = now - lastTickTime;
        int diff = processedChunks.get() - lastProcessed;

        if (timePassed > 0) {
            currentCPS = (diff / (timePassed / 1000.0));
        }

        lastTickTime = now;
        lastProcessed = processedChunks.get();
    }

    private void showProgress(CommandSender sender) {
        double percent = (double) processedChunks.get() / totalChunks;
        if (percent > 1.0) percent = 1.0;

        int filledBars = (int) (20 * percent);
        String bar = "§a■".repeat(Math.max(0, filledBars)) + "§7□".repeat(Math.max(0, 20 - filledBars));

        String etaStr = "N/A";
        if (currentCPS > 0) {
            long remaining = (long) ((totalChunks - processedChunks.get()) / currentCPS);
            etaStr = String.format("%02d:%02d:%02d", remaining / 3600, (remaining % 3600) / 60, remaining % 60);
        }

        String status = String.format(
                "§8[§7%s§8] §f%.1f%% §8| §eCPS: %.1f §8| §bETA: %s §8| §aTPS: %.1f",
                bar, percent * 100, currentCPS, etaStr, Bukkit.getTPS()[0]
        );

        sender.sendMessage(status);
    }

    private void showStats(CommandSender sender) {
        World world = (sender instanceof org.bukkit.entity.Player p) ? p.getWorld() : Bukkit.getWorlds().get(0);
        sender.sendMessage(getMsg("prefix") + "§7Disk analysis for: §e" + world.getName());

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            File regionFolder = new File(world.getWorldFolder(), "region");
            long bytes = getFolderSize(regionFolder);
            double megabytes = bytes / (1024.0 * 1024.0);
            sender.sendMessage(getMsg("prefix") + String.format("§fSize: §a%.2f MB §8(%.2f GB)", megabytes, megabytes / 1024.0));
        });
    }

    private long getFolderSize(File folder) {
        if (!folder.exists()) return 0;
        try (Stream<Path> paths = Files.walk(folder.toPath())) {
            return paths.filter(Files::isRegularFile).mapToLong(p -> p.toFile().length()).sum();
        } catch (IOException e) { return 0; }
    }

    private int[] getSpiralCoords(int n) {
        int k = (int) Math.ceil((Math.sqrt(n + 1) - 1) / 2);
        int t = 2 * k + 1;
        int m = t * t;
        t--;
        if (n >= m - t) return new int[]{k - (m - n), -k};
        m -= t;
        if (n >= m - t) return new int[]{-k, -k + (m - n)};
        m -= t;
        if (n >= m - t) return new int[]{-k + (m - n), k};
        return new int[]{k, k - (m - n - t)};
    }

    private void finish(CommandSender sender) {
        isRunning = false;
        saveProgress(false);
        long time = (System.currentTimeMillis() - startTime) / 1000;
        sender.sendMessage(getMsg("prefix") + getMsg("finish-msg") + " §8(Total Time: " + time + "s)");
    }

    private void saveProgress(boolean active) {
        dataConfig.set("active", active);
        if (active && currentWorld != null) {
            dataConfig.set("world", currentWorld.getName());
            dataConfig.set("cx", centerX);
            dataConfig.set("cz", centerZ);
            dataConfig.set("radius", chunkRadius);
            dataConfig.set("total", totalChunks);
            dataConfig.set("processed", processedChunks.get());
        }
        try { dataConfig.save(dataFile); } catch (IOException ignored) {}
    }

    private void resumeGeneration() {
        String worldName = dataConfig.getString("world");
        if (worldName == null) return;
        this.currentWorld = Bukkit.getWorld(worldName);
        if (currentWorld == null) return;

        this.centerX = dataConfig.getInt("cx");
        this.centerZ = dataConfig.getInt("cz");
        this.chunkRadius = dataConfig.getInt("radius");
        this.totalChunks = dataConfig.getInt("total");
        this.processedChunks.set(dataConfig.getInt("processed"));
        this.isRunning = true;
        this.startTime = System.currentTimeMillis();
        this.lastTickTime = startTime;
        this.lastProcessed = processedChunks.get();

        runTask(Bukkit.getConsoleSender());
    }

    private boolean sendHelp(CommandSender sender) {
        sender.sendMessage(getMsg("help-header"));
        sender.sendMessage(getMsg("help-start"));
        sender.sendMessage(getMsg("help-stop"));
        sender.sendMessage("§e/paragen stats §7- Disk usage");
        return true;
    }

    @Override
    public List<String> onTabComplete(@NotNull CommandSender s, @NotNull Command c, @NotNull String a, String[] args) {
        if (args.length == 1) return List.of("start", "stop", "stats");
        if (args.length == 2 && args[0].equalsIgnoreCase("start")) return Bukkit.getWorlds().stream().map(World::getName).toList();
        return new ArrayList<>();
    }
}