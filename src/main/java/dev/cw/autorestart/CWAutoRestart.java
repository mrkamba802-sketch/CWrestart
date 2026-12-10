package dev.cw.autorestart;

import java.util.List;
import java.util.Locale;
import java.util.Objects;
import org.bukkit.ChatColor;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.plugin.java.JavaPlugin;

public final class CWAutoRestart extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private RestartManager restartManager;

    @Override
    public void onEnable() {
        saveDefaultConfig();

        restartManager = new RestartManager(this);

        Objects.requireNonNull(getCommand("restarttime"), "restarttime missing from plugin.yml")
                .setExecutor(this);
        Objects.requireNonNull(getCommand("cwautorestart"), "cwautorestart missing from plugin.yml")
                .setExecutor(this);
        getCommand("cwautorestart").setTabCompleter(this);

        getServer().getPluginManager().registerEvents(this, this);
        restartManager.start();

        getLogger().info("CW-AutoRestart enabled.");
    }

    @Override
    public void onDisable() {
        if (restartManager != null) {
            restartManager.stop();
        }
    }

    @EventHandler
    public void onPlayerJoin(PlayerJoinEvent event) {
        restartManager.onPlayerJoin(event.getPlayer());
    }

    @Override
    public boolean onCommand(
            CommandSender sender,
            Command command,
            String label,
            String[] args
    ) {
        String commandName = command.getName().toLowerCase(Locale.ROOT);

        if (commandName.equals("restarttime")) {
            if (restartManager.isActive()) {
                int seconds = restartManager.getRemainingSeconds();
                sendConfigured(sender, "messages.restarttime-active", 
                        "{seconds}", Integer.toString(seconds),
                        "{time}", RestartManager.formatClock(seconds));
            } else {
                sendConfigured(sender, "messages.restarttime-next",
                        "{duration}", restartManager.getNextRestartDuration());
            }
            return true;
        }

        if (!commandName.equals("cwautorestart")) {
            return false;
        }

        if (args.length == 0) {
            sendConfigured(sender, "messages.usage");
            return true;
        }

        String action = args[0].toLowerCase(Locale.ROOT);
        if (!sender.hasPermission("autorestart.admin")) {
            sendConfigured(sender, "messages.no-permission");
            return true;
        }

        switch (action) {
            case "now", "force" -> {
                if (!restartManager.startManualCountdown()) {
                    sendConfigured(sender, "messages.already-running");
                    return true;
                }
                String duration = DurationFormatter.format(
                        restartManager.getConfiguredCountdownSeconds(), getConfig());
                sendConfigured(sender, "messages.started", "{duration}", duration);
                return true;
            }
            case "cancel" -> {
                restartManager.cancelCountdown();
                return true;
            }
            case "reload" -> {
                reloadConfig();
                restartManager.reloadSettings();
                sendConfigured(sender, "messages.reloaded");
                return true;
            }
            default -> {
                sendConfigured(sender, "messages.usage");
                return true;
            }
        }
    }

    @Override
    public List<String> onTabComplete(
            CommandSender sender,
            Command command,
            String alias,
            String[] args
    ) {
        if (!sender.hasPermission("autorestart.admin") || args.length != 1) {
            return List.of();
        }

        String prefix = args[0].toLowerCase(Locale.ROOT);
        return List.of("now", "force", "cancel", "reload").stream()
                .filter(option -> option.startsWith(prefix))
                .toList();
    }

    private void sendConfigured(CommandSender sender, String path, String... replacements) {
        String message = getConfig().getString(path, "&cMissing message: " + path);
        for (int i = 0; i + 1 < replacements.length; i += 2) {
            message = message.replace(replacements[i], replacements[i + 1]);
        }
        sender.sendMessage(color(message));
    }

    static String color(String message) {
        return ChatColor.translateAlternateColorCodes('&', message == null ? "" : message);
    }
}
