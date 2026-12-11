import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * %lookat_...% - данные игрока, на которого смотрит зритель.
 *
 * Настройки лежат в config.yml PlaceholderAPI, секция expansions.lookat
 * (создаётся автоматически при первом запуске, /papi reload подхватывает правки).
 *
 * Как это работает:
 *  - Значение каждого заполнителя кэшируется отдельно для каждого зрителя и обновляется
 *    не чаще, чем раз в N тиков (N задаётся на каждый заполнитель отдельно).
 *  - Запросы из асинхронных потоков (TAB и т.п.) НИКОГДА не ждут главный поток:
 *    они сразу получают последнее известное значение, а пересчёт ставится в очередь
 *    главного потока. Поиск цели делается максимум один раз за тик на зрителя
 *    и только для тех, кто реально запрашивает заполнители.
 */
public class LookAtExpansion extends PlaceholderExpansion {

    // ------------------------------------------------------------------ значения по умолчанию

    private static final String CONFIG_ROOT = "expansions.lookat";

    private static final double DEF_MAX_DISTANCE = 10.0;
    private static final double DEF_ANGLE_HORIZONTAL = 10.0;
    private static final double DEF_ANGLE_VERTICAL = 15.0;

    /** Интервалы обновления по умолчанию (в тиках) для каждого заполнителя. */
    private static final Map<String, Integer> DEF_TICKS = new LinkedHashMap<>();
    static {
        DEF_TICKS.put("see", 2);
        DEF_TICKS.put("target_name", 2);
        DEF_TICKS.put("target_uuid", 2);
        DEF_TICKS.put("target_health", 2);
        DEF_TICKS.put("target_max_health", 10);
        DEF_TICKS.put("target_level", 10);
        DEF_TICKS.put("target_gamemode", 10);
        DEF_TICKS.put("target_world", 20);
        DEF_TICKS.put("target_food", 10);
        DEF_TICKS.put("target_xp", 20);
        DEF_TICKS.put("parse", 5);
    }

    private static final int MIN_TICKS = 1;
    private static final int MAX_TICKS = 1200;

    // ------------------------------------------------------------------ состояние

    private volatile Settings settings = Settings.defaults();

    private final Map<UUID, ViewerState> states = new ConcurrentHashMap<>();
    private final AtomicBoolean maintenanceRunning = new AtomicBoolean(false);
    private volatile BukkitTask maintenanceTask;
    private int idleRuns = 0;

    // ------------------------------------------------------------------ информация о расширении

    @Override
    public String getAuthor() {
        return "AllF1RE";
    }

    @Override
    public String getIdentifier() {
        return "lookat";
    }

    @Override
    public String getVersion() {
        return "1.4.0";
    }

    @Override
    public List<String> getPlaceholders() {
        List<String> placeholders = new ArrayList<>();

        placeholders.add("%lookat_see_\"false\"_\"true\"%");
        placeholders.add("%lookat_see_<false>_<true>%");
        placeholders.add("%lookat_see_[false]_[true]%");
        placeholders.add("%lookat_target_name%");
        placeholders.add("%lookat_target_uuid%");
        placeholders.add("%lookat_target_health%");
        placeholders.add("%lookat_target_max_health%");
        placeholders.add("%lookat_target_level%");
        placeholders.add("%lookat_target_gamemode%");
        placeholders.add("%lookat_target_world%");
        placeholders.add("%lookat_target_food%");
        placeholders.add("%lookat_target_xp%");
        placeholders.add("%lookat_parse_{placeholder}%");

        return placeholders;
    }

    @Override
    public boolean persist() {
        return true;
    }

    @Override
    public boolean canRegister() {
        return true;
    }

    @Override
    public boolean register() {
        boolean ok = super.register();
        if (ok) {
            // Конфиг PlaceholderAPI трогаем только из главного потока
            if (Bukkit.isPrimaryThread()) {
                initConfig();
            } else {
                Plugin papi = papi();
                if (papi != null) {
                    try {
                        Bukkit.getScheduler().runTask(papi, this::initConfig);
                    } catch (Exception ignored) {
                        // плагин выключается - настройки подхватятся позже
                    }
                }
            }
        }
        return ok;
    }

    // ------------------------------------------------------------------ конфиг

    private static Plugin papi() {
        return Bukkit.getPluginManager().getPlugin("PlaceholderAPI");
    }

    private void initConfig() {
        try {
            writeDefaults();
        } catch (Exception e) {
            Bukkit.getLogger().warning("[LookAt] Не удалось записать настройки по умолчанию: " + e.getMessage());
        }
        settings = loadSettings();
    }

    /** Дописывает в config.yml PlaceholderAPI недостающие ключи (существующие значения не трогает). */
    private void writeDefaults() {
        Plugin papi = papi();
        if (papi == null) return;

        FileConfiguration cfg = papi.getConfig();
        boolean changed = false;
        String b = CONFIG_ROOT + ".";

        changed |= addDefault(cfg, b + "max-distance", DEF_MAX_DISTANCE,
                "Максимальная дальность, на которой ищется игрок (в блоках).");
        changed |= addDefault(cfg, b + "ignore-spectators", true,
                "Не считать целью игроков в режиме наблюдателя.");
        changed |= addDefault(cfg, b + "view-angle.horizontal", DEF_ANGLE_HORIZONTAL,
                "Допустимое отклонение прицела от цели в градусах.",
                "horizontal - влево/вправо, vertical - вверх/вниз.",
                "Если курсор прямо на игроке (в его хитбоксе) - засчитывается всегда.",
                "Угол в 0 отключает допуск: цель только при наведении точно на хитбокс.");
        changed |= addDefault(cfg, b + "view-angle.vertical", DEF_ANGLE_VERTICAL);

        boolean ticksAdded = false;
        for (Map.Entry<String, Integer> e : DEF_TICKS.entrySet()) {
            boolean first = !ticksAdded;
            String[] comment = first
                    ? new String[]{
                        "Как часто (в тиках, 20 тиков = 1 сек) пересчитывается каждый заполнитель.",
                        "Чем больше число, тем меньше нагрузка, но тем дольше данные \"запаздывают\".",
                        "Минимум 1. Заполнитель из асинхронных плагинов (TAB) никогда не блокирует сервер."}
                    : new String[0];
            boolean added = addDefault(cfg, b + "update-ticks." + e.getKey(), e.getValue(), comment);
            if (added) ticksAdded = true;
            changed |= added;
        }

        if (!cfg.contains(b + "parse-overrides")) {
            cfg.set(b + "parse-overrides.statistic_hours_played", 200);
            cfg.set(b + "parse-overrides.auraskills_power", 100);
            setComments(cfg, b + "parse-overrides",
                    "Свой интервал (в тиках) для конкретных заполнителей в %lookat_parse_<имя>%.",
                    "Имя пишется так же, как после parse_, без процентов.",
                    "Пример: для %lookat_parse_statistic_hours_played% ключ statistic_hours_played.",
                    "Все остальные parse_ используют update-ticks.parse.");
            changed = true;
        }

        if (changed) {
            papi.saveConfig();
        }
    }

    private boolean addDefault(FileConfiguration cfg, String path, Object value, String... comments) {
        if (cfg.contains(path)) return false;
        cfg.set(path, value);
        if (comments.length > 0) setComments(cfg, path, comments);
        return true;
    }

    private void setComments(FileConfiguration cfg, String path, String... comments) {
        try {
            cfg.setComments(path, java.util.Arrays.asList(comments));
        } catch (Throwable ignored) {
            // старые версии API без комментариев - не критично
        }
    }

    private Settings loadSettings() {
        Plugin papi = papi();
        if (papi == null) return settings;

        ConfigurationSection sec = papi.getConfig().getConfigurationSection(CONFIG_ROOT);
        if (sec == null) return Settings.defaults();

        double maxDistance = clamp(sec.getDouble("max-distance", DEF_MAX_DISTANCE), 1.0, 64.0);
        boolean ignoreSpectators = sec.getBoolean("ignore-spectators", true);
        double horizontal = clamp(sec.getDouble("view-angle.horizontal", DEF_ANGLE_HORIZONTAL), 0.0, 90.0);
        double vertical = clamp(sec.getDouble("view-angle.vertical", DEF_ANGLE_VERTICAL), 0.0, 90.0);

        Map<String, Integer> ticks = new HashMap<>();
        for (Map.Entry<String, Integer> e : DEF_TICKS.entrySet()) {
            int v = sec.getInt("update-ticks." + e.getKey(), e.getValue());
            ticks.put(e.getKey(), clampInt(v, MIN_TICKS, MAX_TICKS));
        }

        Map<String, Integer> overrides = new HashMap<>();
        ConfigurationSection po = sec.getConfigurationSection("parse-overrides");
        if (po != null) {
            for (String key : po.getKeys(false)) {
                int v = po.getInt(key, -1);
                if (v > 0) {
                    overrides.put(key.toLowerCase(Locale.ROOT), clampInt(v, MIN_TICKS, MAX_TICKS));
                }
            }
        }

        return new Settings(maxDistance, ignoreSpectators, horizontal, vertical, ticks, overrides);
    }

    private static double clamp(double v, double min, double max) {
        return Math.max(min, Math.min(max, v));
    }

    private static int clampInt(int v, int min, int max) {
        return Math.max(min, Math.min(max, v));
    }

    /** Неизменяемый снимок настроек. */
    private static final class Settings {
        final double maxDistance;
        final boolean ignoreSpectators;
        final double horizontal;
        final double vertical;
        final Map<String, Integer> ticks;
        final Map<String, Integer> parseOverrides;

        Settings(double maxDistance, boolean ignoreSpectators, double horizontal, double vertical,
                 Map<String, Integer> ticks, Map<String, Integer> parseOverrides) {
            this.maxDistance = maxDistance;
            this.ignoreSpectators = ignoreSpectators;
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.ticks = ticks;
            this.parseOverrides = parseOverrides;
        }

        static Settings defaults() {
            return new Settings(DEF_MAX_DISTANCE, true, DEF_ANGLE_HORIZONTAL, DEF_ANGLE_VERTICAL,
                    new HashMap<>(DEF_TICKS), new HashMap<>());
        }

        /** Интервал обновления в тиках для заполнителя с такими параметрами. */
        int intervalTicks(String params) {
            String key;
            if (params.startsWith("see_")) {
                key = "see";
            } else if (params.startsWith("target_")) {
                key = params.toLowerCase(Locale.ROOT);
            } else {
                Integer o = parseOverrides.get(params.substring(6).toLowerCase(Locale.ROOT));
                if (o != null) return o;
                key = "parse";
            }
            Integer v = ticks.get(key);
            return v != null ? v : DEF_TICKS.get("parse");
        }
    }

    // ------------------------------------------------------------------ кэш по зрителям

    private static final class Entry {
        volatile String value = "";
        volatile long updatedAt = 0L;
        volatile boolean computed = false;
    }

    private static final class ViewerState {
        final Map<String, Entry> entries = new ConcurrentHashMap<>();
        final AtomicBoolean pending = new AtomicBoolean(false);
        volatile long lastAccess = 0L;

        // кэш поиска цели (только главный поток)
        long scanAt = 0L;
        boolean scanned = false;
        Player target = null;
    }

    private static long nowMs() {
        return System.nanoTime() / 1_000_000L;
    }

    // ------------------------------------------------------------------ запрос заполнителя

    @Override
    public String onRequest(OfflinePlayer p, String params) {
        if (p == null || !p.isOnline()) {
            return "";
        }

        Player viewer = p.getPlayer();
        if (viewer == null) return "";

        if (!(params.startsWith("see_") || params.startsWith("target_") || params.startsWith("parse_"))) {
            return null;
        }

        ensureMaintenance();

        long now = nowMs();
        ViewerState st = states.computeIfAbsent(viewer.getUniqueId(), k -> new ViewerState());
        st.lastAccess = now;
        Entry entry = st.entries.computeIfAbsent(params, k -> new Entry());

        long intervalMs = settings.intervalTicks(params) * 50L;
        boolean due = !entry.computed || now - entry.updatedAt >= intervalMs;

        if (due) {
            if (Bukkit.isPrimaryThread()) {
                refreshEntry(viewer, st, params, entry, settings, now);
            } else {
                scheduleRefresh(viewer, st);
            }
        }

        return entry.value;
    }

    /** Ставит пересчёт в главный поток (не ждёт его). Один пересчёт на зрителя за раз. */
    private void scheduleRefresh(Player viewer, ViewerState st) {
        if (!st.pending.compareAndSet(false, true)) return;

        Plugin papi = papi();
        if (papi == null) {
            st.pending.set(false);
            return;
        }

        try {
            Bukkit.getScheduler().runTask(papi, () -> {
                try {
                    refreshViewer(viewer, st);
                } finally {
                    st.pending.set(false);
                }
            });
        } catch (Exception e) {
            st.pending.set(false);
        }
    }

    /** Главный поток: пересчитывает все просроченные заполнители зрителя за один проход. */
    private void refreshViewer(Player viewer, ViewerState st) {
        if (!viewer.isOnline()) return;

        Settings s = settings;
        long now = nowMs();

        for (Map.Entry<String, Entry> en : st.entries.entrySet()) {
            Entry e = en.getValue();
            long intervalMs = s.intervalTicks(en.getKey()) * 50L;
            if (e.computed && now - e.updatedAt < intervalMs) continue;
            refreshEntry(viewer, st, en.getKey(), e, s, now);
        }
    }

    /** Главный поток: пересчитывает один заполнитель. */
    private void refreshEntry(Player viewer, ViewerState st, String params, Entry e, Settings s, long now) {
        Player target = resolveTarget(viewer, st, s, now);
        String value;
        try {
            value = compute(viewer, target, params);
        } catch (Exception ex) {
            value = "";
        }
        e.value = value == null ? "" : value;
        e.updatedAt = now;
        e.computed = true;
    }

    /** Главный поток: цель зрителя, не чаще одного поиска за ~тик. */
    private Player resolveTarget(Player viewer, ViewerState st, Settings s, long now) {
        if (st.scanned && now - st.scanAt < 25L) {
            Player t = st.target;
            return (t != null && t.isOnline()) ? t : null;
        }
        st.target = findTarget(viewer, s);
        st.scanAt = now;
        st.scanned = true;
        return st.target;
    }

    // ------------------------------------------------------------------ вычисление значений

    private String compute(Player viewer, Player target, String params) {
        if (params.startsWith("see_")) {
            return handleSeePlaceholder(viewer, target, params);
        }

        if (target == null) return "";

        if (params.startsWith("target_")) {
            String dataType = params.substring(7);

            switch (dataType.toLowerCase(Locale.ROOT)) {
                case "name":
                    return target.getName();
                case "uuid":
                    return target.getUniqueId().toString();
                case "health":
                    return String.format("%.1f", target.getHealth());
                case "max_health":
                    return String.format("%.1f", target.getMaxHealth());
                case "level":
                    return String.valueOf(target.getLevel());
                case "gamemode":
                    return target.getGameMode().name();
                case "world":
                    return target.getWorld().getName();
                case "food":
                    return String.valueOf(target.getFoodLevel());
                case "xp":
                    return String.valueOf(target.getTotalExperience());
                default:
                    return "";
            }
        }

        // parse_
        String placeholder = "%" + params.substring(6) + "%";
        return PlaceholderAPI.setPlaceholders(target, placeholder);
    }

    // ------------------------------------------------------------------ поиск цели

    /**
     * Главный поток. Ищет игрока, на которого смотрит зритель.
     *
     * Как в ProPlayerHolo, проверяются несколько точек по высоте цели (ноги, центр, голова,
     * чуть выше головы), чтобы разный рост игроков не мешал. Допуск задаётся отдельно
     * по горизонтали и вертикали в градусах. Прямое попадание курсором в хитбокс
     * засчитывается всегда (так работал исходный raytrace).
     *
     * Из подходящих игроков выбирается тот, на кого прицел наведён точнее,
     * при равенстве - ближайший.
     */
    private Player findTarget(Player viewer, Settings s) {
        Location eye = viewer.getEyeLocation();
        Vector eyePos = eye.toVector();
        Vector dir = eye.getDirection();

        double viewYaw = Aim.yaw(dir.getX(), dir.getZ());
        double viewPitch = Aim.pitch(dir.getX(), dir.getY(), dir.getZ());

        boolean useAngle = s.horizontal > 0.0 && s.vertical > 0.0;
        double reach = s.maxDistance + 2.0;
        double reachSq = reach * reach;

        Player best = null;
        double bestScore = Double.MAX_VALUE;
        double bestDistSq = Double.MAX_VALUE;

        for (Player other : viewer.getWorld().getPlayers()) {
            if (other == viewer || !other.isOnline()) continue;
            if (s.ignoreSpectators && other.getGameMode() == GameMode.SPECTATOR) continue;

            Location feet = other.getLocation();
            double distSq = feet.distanceSquared(eye);
            if (distSq > reachSq) continue;

            double score = Double.MAX_VALUE;

            // 1) прямое попадание в хитбокс
            BoundingBox box = other.getBoundingBox();
            if (box.rayTrace(eyePos, dir, s.maxDistance) != null) {
                score = 0.0;
            }

            // 2) допуск по углу
            if (score > 0.0 && useAngle) {
                double h = other.getHeight();
                double[] offsets = {0.0, h * 0.5, h, h + 0.5};
                for (double off : offsets) {
                    double dx = feet.getX() - eye.getX();
                    double dy = feet.getY() + off - eye.getY();
                    double dz = feet.getZ() - eye.getZ();
                    if (dx * dx + dy * dy + dz * dz > s.maxDistance * s.maxDistance) continue;

                    double sc = Aim.score(viewYaw, viewPitch, dx, dy, dz, s.horizontal, s.vertical);
                    if (sc < score) score = sc;
                }
                if (score > 1.0) score = Double.MAX_VALUE;
            }

            if (score == Double.MAX_VALUE) continue;

            if (score < bestScore || (score == bestScore && distSq < bestDistSq)) {
                best = other;
                bestScore = score;
                bestDistSq = distSq;
            }
        }

        return best;
    }

    /** Чистая математика углов (без Bukkit). Углы в градусах. */
    static final class Aim {
        private Aim() {}

        static double yaw(double dx, double dz) {
            return Math.toDegrees(Math.atan2(-dx, dz));
        }

        static double pitch(double dx, double dy, double dz) {
            double horizontal = Math.sqrt(dx * dx + dz * dz);
            return Math.toDegrees(-Math.atan2(dy, horizontal));
        }

        static double wrap(double angle) {
            angle %= 360.0;
            if (angle > 180.0) angle -= 360.0;
            if (angle < -180.0) angle += 360.0;
            return angle;
        }

        /**
         * Насколько точка (dx,dy,dz) относительно глаз выходит за допуск.
         * &lt;= 1.0 - точка внутри допуска, 0.0 - ровно по центру прицела.
         */
        static double score(double viewYaw, double viewPitch,
                            double dx, double dy, double dz,
                            double maxHorizontal, double maxVertical) {
            if (dx * dx + dy * dy + dz * dz < 1.0e-9) return 0.0;
            double dYaw = Math.abs(wrap(yaw(dx, dz) - viewYaw));
            double dPitch = Math.abs(pitch(dx, dy, dz) - viewPitch);
            return Math.max(dYaw / maxHorizontal, dPitch / maxVertical);
        }
    }

    // ------------------------------------------------------------------ обслуживание

    /** Лениво запускает фоновую задачу: перечитывает настройки и чистит кэш. Сама останавливается без нагрузки. */
    private void ensureMaintenance() {
        if (maintenanceRunning.get() || !maintenanceRunning.compareAndSet(false, true)) return;

        Plugin papi = papi();
        if (papi == null) {
            maintenanceRunning.set(false);
            return;
        }

        try {
            idleRuns = 0;
            maintenanceTask = Bukkit.getScheduler().runTaskTimer(papi, this::maintenance, 20L, 20L);
        } catch (Exception e) {
            maintenanceRunning.set(false);
        }
    }

    private void maintenance() {
        settings = loadSettings();

        long now = nowMs();
        states.entrySet().removeIf(en ->
                Bukkit.getPlayer(en.getKey()) == null || now - en.getValue().lastAccess > 10_000L);

        if (states.isEmpty()) {
            if (++idleRuns >= 30) {
                BukkitTask t = maintenanceTask;
                if (t != null) t.cancel();
                maintenanceTask = null;
                maintenanceRunning.set(false);
            }
        } else {
            idleRuns = 0;
        }
    }

    // ------------------------------------------------------------------ заполнитель see

    private char[] detectBracketType(String input) {
        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);
            if (c == '"') return new char[]{'"', '"'};
            if (c == '<') return new char[]{'<', '>'};
            if (c == '[') return new char[]{'[', ']'};
        }
        return new char[]{'"', '"'};
    }

    private String handleSeePlaceholder(Player viewer, Player target, String params) {
        String remaining = params.substring(4);

        char[] brackets = detectBracketType(remaining);
        char openBracket = brackets[0];
        char closeBracket = brackets[1];

        List<String> parts = extractBracketedStrings(remaining, openBracket, closeBracket);

        if (parts.size() == 0) {
            return "";
        }

        String falseValue = parts.get(0);
        String trueValue = parts.size() > 1 ? parts.get(1) : "";

        // Сначала разворачиваем {} плейсхолдеры
        falseValue = parseInlinePlaceholders(viewer, falseValue);
        trueValue = parseInlinePlaceholders(viewer, trueValue);

        if (target != null) {
            return PlaceholderAPI.setPlaceholders(target, trueValue);
        } else {
            return PlaceholderAPI.setPlaceholders(viewer, falseValue);
        }
    }

    private List<String> extractBracketedStrings(String input, char openBracket, char closeBracket) {
        List<String> result = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean insideBrackets = false;

        for (int i = 0; i < input.length(); i++) {
            char c = input.charAt(i);

            if (c == openBracket) {
                if (!insideBrackets) {
                    insideBrackets = true;
                    current = new StringBuilder();
                } else if (openBracket == closeBracket) {
                    result.add(current.toString());
                    current = new StringBuilder();
                    insideBrackets = false;
                }
            } else if (c == closeBracket && insideBrackets) {
                result.add(current.toString());
                current = new StringBuilder();
                insideBrackets = false;
            } else if (insideBrackets) {
                current.append(c);
            }
        }

        if (current.length() > 0) {
            result.add(current.toString());
        }

        return result;
    }

    private String parseInlinePlaceholders(Player viewer, String text) {
        StringBuilder result = new StringBuilder();
        StringBuilder braceContent = new StringBuilder();
        boolean insideBraces = false;

        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);

            if (c == '{') {
                insideBraces = true;
                braceContent = new StringBuilder();
            } else if (c == '}') {
                insideBraces = false;
                String placeholder = "%" + braceContent.toString() + "%";
                String parsed = PlaceholderAPI.setPlaceholders(viewer, placeholder);
                result.append(parsed);
            } else if (insideBraces) {
                braceContent.append(c);
            } else {
                result.append(c);
            }
        }

        return result.toString();
    }
}
