package dev.cw.autorestart;

import java.util.ArrayList;
import java.util.List;
import org.bukkit.configuration.file.FileConfiguration;

final class DurationFormatter {
    private DurationFormatter() {
    }

    static String format(long totalSeconds, FileConfiguration config) {
        long remaining = Math.max(0L, totalSeconds);
        long hours = remaining / 3600L;
        long minutes = (remaining % 3600L) / 60L;
        long seconds = remaining % 60L;

        List<String> parts = new ArrayList<>(3);
        if (hours > 0) {
            parts.add(withUnit(hours, config, "hour", "час", "часа", "часов"));
        }
        if (minutes > 0) {
            parts.add(withUnit(minutes, config, "minute", "минуту", "минуты", "минут"));
        }
        if (seconds > 0 || parts.isEmpty()) {
            parts.add(withUnit(seconds, config, "second", "секунду", "секунды", "секунд"));
        }
        return String.join(" ", parts);
    }

    private static String withUnit(
            long value,
            FileConfiguration config,
            String path,
            String one,
            String few,
            String many
    ) {
        List<String> configured = config.getStringList("format.units." + path);
        if (configured.size() < 3) {
            configured = List.of(one, few, many);
        }

        long mod100 = value % 100;
        long mod10 = value % 10;
        int form;
        if (mod100 >= 11 && mod100 <= 14) {
            form = 2;
        } else if (mod10 == 1) {
            form = 0;
        } else if (mod10 >= 2 && mod10 <= 4) {
            form = 1;
        } else {
            form = 2;
        }

        return value + " " + configured.get(form);
    }
}
