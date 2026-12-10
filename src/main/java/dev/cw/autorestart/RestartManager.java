package dev.cw.autorestart;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.TreeSet;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Sound;
import org.bukkit.boss.BarColor;
import org.bukkit.boss.BarStyle;
import org.bukkit.boss.BossBar;
import org.bukkit.entity.Player;
import org.bukkit.scheduler.BukkitTask;

/**
 * Owns the schedule and the single shared countdown. All Bukkit operations are
 * performed by synchronous server-thread tasks.
 */
final class RestartManager {
    private final CWAutoRestart plugin;

    private ZoneId zone = ZoneId.of("Europe/Moscow");
    private LocalTime restartTime = LocalTime.of(4, 0);
    private int countdownSeconds = 180;
    private long checkIntervalTicks = 20L;

    private Instant nextScheduledAt;
    private LocalDate nextScheduledDate;
    private LocalDate cancelledDate;
    private LocalDate lastPlannedStartDate;

    private Countdown countdown;
    private BossBar bossBar;
    private BukkitTask ticker;
    private boolean stopping;

    private List<Integer> announcementSeconds = List.of(180, 120, 90, 60, 30, 5, 4, 3, 2, 1);
    private Sound announcementSound = Sound.BLOCK_NOTE_BLOCK_PLING;
    private Sound finalSound = Sound.BLOCK_NOTE_BLOCK_PLING;
    private float announcementVolume = 1.0F;
    private float announcementPitch = 1.0F;
    private float finalSoundVolume = 1.0F;
    private float finalSoundBasePitch = 0.8F;
    private float finalSoundPitchStep = 0.15F;

    RestartManager(CWAutoRestart plugin) {
        this.plugin = plugin;
        reloadSettings();
    }

    void start() {
        if (ticker != null) {
            return;
        }
        ensureScheduledRestart(Instant.now());
        ticker = Bukkit.getScheduler().runTaskTimer(
                plugin,
                this::tick,
                checkIntervalTicks,
                checkIntervalTicks
        );
    }

    void stop() {
        if (ticker != null) {
            ticker.cancel();
            ticker = null;
        }
        countdown = null;
        removeBossBar();
    }

    void reloadSettings() {
        long previousCheckIntervalTicks = checkIntervalTicks;
        String zoneName = plugin.getConfig().getString("schedule.timezone", "Europe/Moscow");
        try {
            zone = ZoneId.of(zoneName == null ? "Europe/Moscow" : zoneName);
        } catch (Exception exception) {
            plugin.getLogger().warning("Invalid schedule.timezone '" + zoneName
                    + "'; falling back to Europe/Moscow.");
            zone = ZoneId.of("Europe/Moscow");
        }

        String configuredTime = plugin.getConfig().getString("schedule.restart-time", "04:00:00");
        try {
            restartTime = LocalTime.parse(configuredTime == null ? "04:00:00" : configuredTime);
        } catch (DateTimeParseException exception) {
            plugin.getLogger().warning("Invalid schedule.restart-time '" + configuredTime
                    + "'; falling back to 04:00:00.");
            restartTime = LocalTime.of(4, 0);
        }

        countdownSeconds = Math.max(1, Math.min(
                86_400,
                plugin.getConfig().getInt("schedule.countdown-seconds", 180)
        ));
        checkIntervalTicks = Math.max(1L,
                plugin.getConfig().getLong("schedule.check-interval-ticks", 20L));

        TreeSet<Integer> configuredAnnouncements = new TreeSet<>(Comparator.reverseOrder());
        for (Integer seconds : plugin.getConfig().getIntegerList("announcements.seconds")) {
            if (seconds != null && seconds > 0) {
                configuredAnnouncements.add(seconds);
            }
        }
        announcementSeconds = List.copyOf(configuredAnnouncements);

        announcementSound = readSound(
                "announcements.sound",
                Sound.BLOCK_NOTE_BLOCK_PLING
        );
        finalSound = readSound(
                "countdown.final-sound",
                Sound.BLOCK_NOTE_BLOCK_PLING
        );
        announcementVolume = (float) plugin.getConfig().getDouble("announcements.sound-volume", 1.0);
        announcementPitch = (float) plugin.getConfig().getDouble("announcements.sound-pitch", 1.0);
        finalSoundVolume = (float) plugin.getConfig().getDouble("countdown.final-sound-volume", 1.0);
        finalSoundBasePitch = (float) plugin.getConfig().getDouble("countdown.final-sound-base-pitch", 0.8);
        finalSoundPitchStep = (float) plugin.getConfig().getDouble("countdown.final-sound-pitch-step", 0.15);

        if (countdown == null) {
            nextScheduledAt = null;
            nextScheduledDate = null;
            ensureScheduledRestart(Instant.now());
        } else {
            recreateBossBar();
            updateBossBar(getRemainingSeconds());
        }

        // A config reload may change the polling interval. Replace the old task
        // rather than leaving the previous period active until the next restart.
        if (ticker != null && previousCheckIntervalTicks != checkIntervalTicks) {
            ticker.cancel();
            ticker = Bukkit.getScheduler().runTaskTimer(
                    plugin,
                    this::tick,
                    checkIntervalTicks,
                    checkIntervalTicks
            );
        }
    }

    boolean isActive() {
        return countdown != null;
    }

    int getConfiguredCountdownSeconds() {
        return countdownSeconds;
    }

    int getRemainingSeconds() {
        if (countdown == null) {
            return 0;
        }
        return secondsUntil(countdown.deadline, Instant.now());
    }

    String getNextRestartDuration() {
        ZonedDateTime now = ZonedDateTime.now(zone);
        ZonedDateTime target = now.toLocalDate().atTime(restartTime).atZone(zone);
        if (!target.isAfter(now)) {
            target = target.plusDays(1);
        }

        long seconds = secondsUntil(target.toInstant(), Instant.now());
        return DurationFormatter.format(seconds, plugin.getConfig());
    }

    void onPlayerJoin(Player player) {
        if (bossBar != null && bossBar.isVisible() && countdown != null) {
            bossBar.addPlayer(player);
        }
    }

    boolean startManualCountdown() {
        if (countdown != null || stopping) {
            return false;
        }
        Instant deadline = Instant.now().plusSeconds(countdownSeconds);
        return startCountdown(deadline, countdownSeconds, false);
    }

    void cancelCountdown() {
        if (stopping) {
            return;
        }

        cancelledDate = ZonedDateTime.now(zone).toLocalDate();
        countdown = null;
        removeBossBar();

        String message = plugin.getConfig().getString(
                "messages.cancelled",
                "&a&l[Рестарт] &fПерезагрузка отменена администратором."
        );
        Bukkit.broadcastMessage(CWAutoRestart.color(message));
    }

    private void tick() {
        if (stopping) {
            return;
        }

        Instant now = Instant.now();
        if (countdown != null) {
            tickCountdown(now);
            return;
        }

        ensureScheduledRestart(now);

        if (cancelledDate != null && cancelledDate.equals(nextScheduledDate)) {
            if (!now.isBefore(nextScheduledAt)) {
                advanceScheduledRestart();
            }
            return;
        }

        if (lastPlannedStartDate != null && lastPlannedStartDate.equals(nextScheduledDate)) {
            return;
        }

        long millisecondsUntilRestart = Duration.between(now, nextScheduledAt).toMillis();
        if (millisecondsUntilRestart <= countdownSeconds * 1_000L) {
            lastPlannedStartDate = nextScheduledDate;
            startCountdown(nextScheduledAt, countdownSeconds, true);
        }
    }

    private void ensureScheduledRestart(Instant now) {
        if (nextScheduledAt != null) {
            return;
        }

        ZonedDateTime localNow = now.atZone(zone);
        LocalDate date = localNow.toLocalDate();
        ZonedDateTime target = date.atTime(restartTime).atZone(zone);
        if (!target.toInstant().isAfter(now)) {
            target = date.plusDays(1).atTime(restartTime).atZone(zone);
        }

        nextScheduledAt = target.toInstant();
        nextScheduledDate = target.toLocalDate();
    }

    private void advanceScheduledRestart() {
        LocalDate date = nextScheduledDate.plusDays(1);
        ZonedDateTime target = date.atTime(restartTime).atZone(zone);
        nextScheduledAt = target.toInstant();
        nextScheduledDate = target.toLocalDate();
    }

    private boolean startCountdown(Instant deadline, int seconds, boolean planned) {
        if (countdown != null || stopping) {
            return false;
        }

        countdown = new Countdown(deadline, seconds, planned);
        recreateBossBar();
        tickCountdown(Instant.now());

        if (!stopping) {
            plugin.getLogger().info((planned ? "Scheduled" : "Manual")
                    + " restart countdown started (" + seconds + " seconds).");
        }
        return true;
    }

    private void tickCountdown(Instant now) {
        if (countdown == null || stopping) {
            return;
        }

        int remaining = secondsUntil(countdown.deadline, now);
        if (remaining <= 0) {
            finishRestart();
            return;
        }

        updateBossBar(remaining);

        if (remaining < countdown.lastObservedSeconds) {
            int previous = countdown.lastObservedSeconds;
            for (int threshold : announcementSeconds) {
                if (previous > threshold && remaining <= threshold) {
                    announce(threshold);
                }
            }

            if (remaining <= 5) {
                showFinalCountdown(remaining);
            }
            countdown.lastObservedSeconds = remaining;
        }
    }

    private void announce(int threshold) {
        String path = "announcements.messages." + threshold;
        String template = plugin.getConfig().getString(
                path,
                plugin.getConfig().getString(
                        "announcements.default-message",
                        "&c&l[Рестарт] &fПерезагрузка через &e{duration}&f!"
                )
        );
        String duration = DurationFormatter.format(threshold, plugin.getConfig());
        String message = replacePlaceholders(template, threshold, duration);
        Bukkit.broadcastMessage(CWAutoRestart.color(message));

        if (announcementSound != null) {
            playSoundForEveryone(announcementSound, announcementVolume, announcementPitch);
        }
    }

    private void showFinalCountdown(int remaining) {
        String title = plugin.getConfig().getString("countdown.final-title", "&c&l{seconds}");
        String subtitle = plugin.getConfig().getString(
                "countdown.final-subtitle",
                "&fСервер перезагружается..."
        );
        title = replacePlaceholders(title, remaining,
                DurationFormatter.format(remaining, plugin.getConfig()));
        subtitle = replacePlaceholders(subtitle, remaining,
                DurationFormatter.format(remaining, plugin.getConfig()));

        var serializer = LegacyComponentSerializer.legacyAmpersand();
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.showTitle(net.kyori.adventure.title.Title.title(
                    serializer.deserialize(title),
                    serializer.deserialize(subtitle)
            ));
        }

        if (finalSound != null) {
            float pitch = finalSoundBasePitch + ((5 - remaining) * finalSoundPitchStep);
            playSoundForEveryone(finalSound, finalSoundVolume, Math.min(2.0F, pitch));
        }
    }

    private String replacePlaceholders(String message, int seconds, String duration) {
        return message
                .replace("{seconds}", Integer.toString(seconds))
                .replace("{duration}", duration)
                .replace("{time}", formatClock(seconds));
    }

    private void recreateBossBar() {
        removeBossBar();
        if (countdown == null || !plugin.getConfig().getBoolean("bossbar.enabled", true)) {
            return;
        }

        BarColor color = enumValue(
                BarColor.class,
                plugin.getConfig().getString("bossbar.color", "RED"),
                BarColor.RED
        );
        BarStyle style = enumValue(
                BarStyle.class,
                plugin.getConfig().getString("bossbar.style", "SOLID"),
                BarStyle.SOLID
        );

        String title = plugin.getConfig().getString(
                "bossbar.title",
                "&c&lПЕРЕЗАГРУЗКА СЕРВЕРА ЧЕРЕЗ: &e{time}"
        );
        bossBar = Bukkit.createBossBar(
                CWAutoRestart.color(title.replace("{time}", formatClock(getRemainingSeconds()))),
                color,
                style
        );
        bossBar.setProgress(1.0);
        bossBar.setVisible(true);
        for (Player player : Bukkit.getOnlinePlayers()) {
            bossBar.addPlayer(player);
        }
    }

    private void updateBossBar(int remaining) {
        if (bossBar == null) {
            return;
        }

        String title = plugin.getConfig().getString(
                "bossbar.title",
                "&c&lПЕРЕЗАГРУЗКА СЕРВЕРА ЧЕРЕЗ: &e{time}"
        );
        bossBar.setTitle(CWAutoRestart.color(title.replace("{time}", formatClock(remaining))));

        double progress = remaining / (double) Math.max(1, countdown.totalSeconds);
        bossBar.setProgress(Math.max(0.0, Math.min(1.0, progress)));
    }

    private void removeBossBar() {
        if (bossBar != null) {
            bossBar.removeAll();
            bossBar.setVisible(false);
            bossBar = null;
        }
    }

    private void finishRestart() {
        if (stopping) {
            return;
        }
        stopping = true;
        countdown = null;

        String finalMessage = plugin.getConfig().getString(
                "restart.final-message",
                "&c&l[Рестарт] &fПерезагрузка сервера..."
        );
        Bukkit.broadcastMessage(CWAutoRestart.color(finalMessage));
        removeBossBar();

        try {
            Bukkit.savePlayers();
        } catch (Exception exception) {
            plugin.getLogger().severe("Could not save player data: " + exception.getMessage());
        }

        for (var world : Bukkit.getWorlds()) {
            try {
                world.save();
            } catch (Exception exception) {
                plugin.getLogger().severe("Could not save world '" + world.getName()
                        + "': " + exception.getMessage());
            }
        }

        String kickReason = plugin.getConfig().getString(
                "restart.kick-reason",
                "&c&lСЕРВЕР ПЕРЕЗАГРУЖАЕТСЯ\n&7Плановый ежедневный рестарт. Заходите через 1 минуту!"
        );
        var component = LegacyComponentSerializer.legacyAmpersand().deserialize(kickReason);
        for (Player player : new ArrayList<>(Bukkit.getOnlinePlayers())) {
            try {
                player.kick(component);
            } catch (Exception exception) {
                plugin.getLogger().warning("Could not kick " + player.getName()
                        + ": " + exception.getMessage());
            }
        }

        long delay = Math.max(0L, plugin.getConfig().getLong("restart.shutdown-delay-ticks", 10L));
        Bukkit.getScheduler().runTaskLater(plugin, this::shutdownServer, delay);
    }

    private void shutdownServer() {
        String command = plugin.getConfig().getString("restart.shutdown-command", "").trim();
        if (command.isEmpty()) {
            Bukkit.shutdown();
            return;
        }

        if (command.startsWith("/")) {
            command = command.substring(1);
        }
        try {
            boolean dispatched = Bukkit.dispatchCommand(Bukkit.getConsoleSender(), command);
            if (!dispatched) {
                plugin.getLogger().severe("Configured shutdown command was not found; using Bukkit.shutdown().");
                Bukkit.shutdown();
            }
        } catch (Exception exception) {
            plugin.getLogger().severe("Configured shutdown command failed: " + exception.getMessage());
            Bukkit.shutdown();
        }
    }

    private void playSoundForEveryone(Sound sound, float volume, float pitch) {
        for (Player player : Bukkit.getOnlinePlayers()) {
            player.playSound(player.getLocation(), sound, volume, pitch);
        }
    }

    private Sound readSound(String path, Sound fallback) {
        String configured = plugin.getConfig().getString(path, fallback.name());
        try {
            return Sound.valueOf(configured.toUpperCase(Locale.ROOT));
        } catch (Exception exception) {
            plugin.getLogger().warning("Invalid sound at " + path + ": " + configured
                    + "; using " + fallback.name() + ".");
            return fallback;
        }
    }

    private static <T extends Enum<T>> T enumValue(Class<T> type, String value, T fallback) {
        try {
            return Enum.valueOf(type, value.toUpperCase(Locale.ROOT));
        } catch (Exception exception) {
            return fallback;
        }
    }

    private static int secondsUntil(Instant deadline, Instant now) {
        long milliseconds = Duration.between(now, deadline).toMillis();
        if (milliseconds <= 0L) {
            return 0;
        }
        long seconds = (milliseconds + 999L) / 1_000L;
        return (int) Math.min(Integer.MAX_VALUE, seconds);
    }

    static String formatClock(int totalSeconds) {
        int seconds = Math.max(0, totalSeconds);
        int hours = seconds / 3600;
        int minutes = (seconds % 3600) / 60;
        int remainder = seconds % 60;

        if (hours > 0) {
            return String.format(Locale.ROOT, "%02d:%02d:%02d", hours, minutes, remainder);
        }
        return String.format(Locale.ROOT, "%02d:%02d", seconds / 60, remainder);
    }

    private static final class Countdown {
        private final Instant deadline;
        private final int totalSeconds;
        @SuppressWarnings("unused")
        private final boolean planned;
        private int lastObservedSeconds;

        private Countdown(Instant deadline, int totalSeconds, boolean planned) {
            this.deadline = deadline;
            this.totalSeconds = totalSeconds;
            this.planned = planned;
            this.lastObservedSeconds = totalSeconds + 1;
        }
    }
}
