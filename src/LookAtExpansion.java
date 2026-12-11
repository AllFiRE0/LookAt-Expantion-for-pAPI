import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

import org.bukkit.Bukkit;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.OfflinePlayer;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.FileConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.metadata.MetadataValue;
import org.bukkit.permissions.PermissionAttachmentInfo;
import org.bukkit.plugin.Plugin;
import org.bukkit.scheduler.BukkitTask;
import org.bukkit.util.BoundingBox;
import org.bukkit.util.Vector;

import me.clip.placeholderapi.PlaceholderAPI;
import me.clip.placeholderapi.expansion.Configurable;
import me.clip.placeholderapi.expansion.PlaceholderExpansion;

/**
 * %lookat_...% - данные игрока, на которого смотрит зритель.
 *
 * Настройки лежат в config.yml PlaceholderAPI, секция expansions.lookat
 * (создаётся автоматически, /papi reload подхватывает правки).
 *
 * Права (LuckPerms или любой другой плагин прав, отдельной зависимости нет):
 *   lookat.enabled        - если ЯВНО выставлено false, другие игроки не видят ваш профиль.
 *                           Если права нет вовсе - профиль виден.
 *   lookat.delay.<тики>   - у ЗРИТЕЛЯ: сколько тиков держать профиль после потери цели.
 *   lookat.expand.<блоки> - у ЗРИТЕЛЯ: на сколько блоков расширять хитбокс цели при наведении
 *                           (например lookat.expand.0.5). Из нескольких прав берётся наибольшее.
 *
 * Цель НЕ показывается, если она: в режиме наблюдателя, невидима (эффект/невидимка),
 * в ванише (CMI, а также любой плагин, использующий hidePlayer или metadata "vanished"),
 * запретила lookat.enabled, либо за стеной (нет прямой видимости).
 *
 * Как это работает:
 *  - Значение каждого заполнителя кэшируется отдельно для каждого зрителя и обновляется
 *    не чаще, чем раз в N тиков (N задаётся на каждый заполнитель отдельно).
 *  - Запросы из асинхронных потоков (TAB и т.п.) никогда не ждут главный поток:
 *    они сразу получают последнее известное значение, а пересчёт ставится в очередь
 *    главного потока. Поиск цели - максимум раз за тик на зрителя и только для тех,
 *    кто реально запрашивает заполнители. Если никто рядом не двигался и зритель
 *    не повернулся, результат геометрии переиспользуется.
 */
public class LookAtExpansion extends PlaceholderExpansion implements Configurable {

    // ------------------------------------------------------------------ константы

    private static final String CONFIG_ROOT = "expansions.lookat";

    private static final String PERM_ENABLED = "lookat.enabled";
    private static final String PERM_DELAY = "lookat.delay.";
    private static final String PERM_EXPAND = "lookat.expand.";

    private static final double DEF_MAX_DISTANCE = 10.0;
    private static final double DEF_ANGLE_HORIZONTAL = 10.0;
    private static final double DEF_ANGLE_VERTICAL = 15.0;
    private static final double DEF_HITBOX_EXPAND = 0.25;
    private static final double DEF_HITBOX_EXPAND_MAX = 2.0;
    private static final int DEF_DELAY_TICKS = 20;
    private static final int DEF_DELAY_MAX_TICKS = 200;

    /** Интервалы обновления по умолчанию (в тиках) для каждого заполнителя. */
    private static final Map<String, Integer> DEF_TICKS = new LinkedHashMap<>();
    static {
        DEF_TICKS.put("has", 2);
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

    /** Награда за прямое попадание в хитбокс и в расширенный хитбокс (меньше = точнее). */
    private static final double SCORE_EXACT = 0.0;
    private static final double SCORE_EXPANDED = 0.05;

    private static final long PERMS_CACHE_MS = 5_000L;
    private static final long FINGERPRINT_REUSE_MS = 500L;
    private static final long SCAN_MEMO_MS = 25L;

    // ------------------------------------------------------------------ состояние

    /** Источник времени в мс (подменяется в тестах). */
    LongSupplier clock = () -> System.nanoTime() / 1_000_000L;

    private volatile Settings settings = Settings.defaults();

    private final Map<UUID, ViewerState> states = new ConcurrentHashMap<>();
    private final AtomicBoolean maintenanceRunning = new AtomicBoolean(false);
    private volatile BukkitTask maintenanceTask;
    private int idleRuns = 0;

    // мост к CMI (через рефлексию, без зависимости при компиляции)
    private boolean cmiInit = false;
    private boolean cmiOk = false;
    private Method cmiGetUser;
    private Method cmiIsVanished;

    private long nowMs() {
        return clock.getAsLong();
    }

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
        return "1.5.0";
    }

    @Override
    public List<String> getPlaceholders() {
        List<String> placeholders = new ArrayList<>();

        placeholders.add("%lookat_has%");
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

    void initConfig() {
        try {
            writeDefaults();
        } catch (Exception e) {
            Bukkit.getLogger().warning("[LookAt] Не удалось записать настройки по умолчанию: " + e.getMessage());
        }
        settings = loadSettings();
    }

    /**
     * Штатный механизм PlaceholderAPI: эти значения PAPI сама записывает в свой config.yml
     * (секция expansions.lookat) ещё до регистрации расширения, если ключей там нет.
     */
    @Override
    public Map<String, Object> getDefaults() {
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("max-distance", DEF_MAX_DISTANCE);
        d.put("view-angle.horizontal", DEF_ANGLE_HORIZONTAL);
        d.put("view-angle.vertical", DEF_ANGLE_VERTICAL);
        d.put("hitbox-expand", DEF_HITBOX_EXPAND);
        d.put("hitbox-expand-max", DEF_HITBOX_EXPAND_MAX);
        d.put("delay-ticks", DEF_DELAY_TICKS);
        d.put("delay-max-ticks", DEF_DELAY_MAX_TICKS);
        for (Map.Entry<String, Integer> e : DEF_TICKS.entrySet()) {
            d.put("update-ticks." + e.getKey(), e.getValue());
        }
        return d;
    }

    /** Комментарии к ключам (PAPI через getDefaults() их записать не умеет, дописываем сами). */
    private static final Map<String, String[]> COMMENTS = new LinkedHashMap<>();
    static {
        COMMENTS.put("max-distance", new String[]{
                "Максимальная дальность, на которой ищется игрок (в блоках)."});
        COMMENTS.put("view-angle.horizontal", new String[]{
                "Допустимое отклонение прицела от цели в градусах.",
                "horizontal - влево/вправо, vertical - вверх/вниз.",
                "Угол в 0 отключает допуск по углу: остаётся только наведение на хитбокс."});
        COMMENTS.put("hitbox-expand", new String[]{
                "На сколько блоков расширять хитбокс цели при наведении (во все стороны).",
                "Это не зависит от расстояния, поэтому и вблизи, и вдали целиться удобно.",
                "Зритель может задать своё значение правом lookat.expand.<блоки>, например lookat.expand.0.5.",
                "0 - не расширять."});
        COMMENTS.put("hitbox-expand-max", new String[]{
                "Верхний предел расширения хитбокса, даже если право даёт больше."});
        COMMENTS.put("delay-ticks", new String[]{
                "Сколько тиков профиль остаётся, когда игрок перестал смотреть на цель или она убежала.",
                "Зритель может задать своё значение правом lookat.delay.<тики>, например lookat.delay.40.",
                "Если у зрителя несколько таких прав, берётся наибольшее.",
                "Задержка не действует, если цель стала невидимой, ушла в ваниш, в наблюдатели",
                "или запретила показ правом lookat.enabled - тогда профиль пропадает сразу."});
        COMMENTS.put("delay-max-ticks", new String[]{
                "Верхний предел задержки, даже если право даёт больше."});
        COMMENTS.put("update-ticks.has", new String[]{
                "Как часто (в тиках, 20 тиков = 1 сек) пересчитывается каждый заполнитель.",
                "Чем больше число, тем меньше нагрузка, но тем дольше данные \"запаздывают\".",
                "Минимум 1. Запросы из асинхронных плагинов (TAB) никогда не блокируют сервер.",
                "has - дешёвый yes/no (есть ли цель), удобен в display-condition."});
    }

    /**
     * Дописывает в config.yml PlaceholderAPI недостающие ключи и комментарии
     * (существующие значения не трогает).
     */
    private void writeDefaults() {
        Plugin papi = papi();
        if (papi == null) return;

        FileConfiguration cfg = papi.getConfig();
        boolean changed = false;
        String b = CONFIG_ROOT + ".";

        for (Map.Entry<String, Object> e : getDefaults().entrySet()) {
            changed |= addDefault(cfg, b + e.getKey(), e.getValue(), COMMENTS.get(e.getKey()));
        }

        if (!cfg.contains(b + "parse-overrides")) {
            cfg.set(b + "parse-overrides.statistic_hours_played", 200);
            cfg.set(b + "parse-overrides.auraskills_power", 100);
            changed = true;
        }
        if (!hasComments(cfg, b + "parse-overrides")) {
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

    /** Добавляет ключ, если его нет, и комментарий, если у ключа ещё нет комментариев. */
    private boolean addDefault(FileConfiguration cfg, String path, Object value, String[] comments) {
        boolean changed = false;
        if (!cfg.contains(path)) {
            cfg.set(path, value);
            changed = true;
        }
        if (comments != null && comments.length > 0 && !hasComments(cfg, path)) {
            setComments(cfg, path, comments);
            changed = true;
        }
        return changed;
    }

    private boolean hasComments(FileConfiguration cfg, String path) {
        try {
            List<String> c = cfg.getComments(path);
            return c != null && !c.isEmpty();
        } catch (Throwable t) {
            return true; // API без комментариев - не трогаем
        }
    }

    private void setComments(FileConfiguration cfg, String path, String... comments) {
        try {
            cfg.setComments(path, Arrays.asList(comments));
        } catch (Throwable ignored) {
            // API без комментариев - не критично
        }
    }

    private Settings loadSettings() {
        Plugin papi = papi();
        if (papi == null) return settings;

        ConfigurationSection sec = papi.getConfig().getConfigurationSection(CONFIG_ROOT);
        if (sec == null) return Settings.defaults();

        double maxDistance = clamp(sec.getDouble("max-distance", DEF_MAX_DISTANCE), 1.0, 64.0);
        double horizontal = clamp(sec.getDouble("view-angle.horizontal", DEF_ANGLE_HORIZONTAL), 0.0, 90.0);
        double vertical = clamp(sec.getDouble("view-angle.vertical", DEF_ANGLE_VERTICAL), 0.0, 90.0);
        double expandMax = clamp(sec.getDouble("hitbox-expand-max", DEF_HITBOX_EXPAND_MAX), 0.0, 8.0);
        double expand = clamp(sec.getDouble("hitbox-expand", DEF_HITBOX_EXPAND), 0.0, expandMax);
        int delayMax = clampInt(sec.getInt("delay-max-ticks", DEF_DELAY_MAX_TICKS), 0, 1200);
        int delay = clampInt(sec.getInt("delay-ticks", DEF_DELAY_TICKS), 0, delayMax);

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

        return new Settings(maxDistance, horizontal, vertical, expand, expandMax, delay, delayMax, ticks, overrides);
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
        final double horizontal;
        final double vertical;
        final double hitboxExpand;
        final double hitboxExpandMax;
        final int delayTicks;
        final int delayMaxTicks;
        final Map<String, Integer> ticks;
        final Map<String, Integer> parseOverrides;

        Settings(double maxDistance, double horizontal, double vertical,
                 double hitboxExpand, double hitboxExpandMax, int delayTicks, int delayMaxTicks,
                 Map<String, Integer> ticks, Map<String, Integer> parseOverrides) {
            this.maxDistance = maxDistance;
            this.horizontal = horizontal;
            this.vertical = vertical;
            this.hitboxExpand = hitboxExpand;
            this.hitboxExpandMax = hitboxExpandMax;
            this.delayTicks = delayTicks;
            this.delayMaxTicks = delayMaxTicks;
            this.ticks = ticks;
            this.parseOverrides = parseOverrides;
        }

        static Settings defaults() {
            return new Settings(DEF_MAX_DISTANCE, DEF_ANGLE_HORIZONTAL, DEF_ANGLE_VERTICAL,
                    DEF_HITBOX_EXPAND, DEF_HITBOX_EXPAND_MAX, DEF_DELAY_TICKS, DEF_DELAY_MAX_TICKS,
                    new HashMap<>(DEF_TICKS), new HashMap<>());
        }

        /** Интервал обновления в тиках для заполнителя с такими параметрами. */
        int intervalTicks(String params) {
            String key;
            if (params.startsWith("see_")) {
                key = "see";
            } else if (params.startsWith("target_")) {
                key = params.toLowerCase(Locale.ROOT);
            } else if (params.equals("has")) {
                key = "has";
            } else {
                if (params.startsWith("parse_")) {
                    Integer o = parseOverrides.get(params.substring(6).toLowerCase(Locale.ROOT));
                    if (o != null) return o;
                }
                key = "parse";
            }
            Integer v = ticks.get(key);
            return v != null ? v : DEF_TICKS.get("parse");
        }
    }

    // ------------------------------------------------------------------ кэш по зрителям

    private static final class Entry {
        volatile String value;
        volatile long updatedAt = 0L;
        volatile boolean computed = false;

        Entry(String initial) {
            this.value = initial;
        }
    }

    private static final class Match {
        final Player player;
        final double score;
        final double distSq;

        Match(Player player, double score, double distSq) {
            this.player = player;
            this.score = score;
            this.distSq = distSq;
        }
    }

    private static final class ViewerState {
        final Map<String, Entry> entries = new ConcurrentHashMap<>();
        final AtomicBoolean pending = new AtomicBoolean(false);
        volatile long lastAccess = 0L;

        // Всё ниже - только главный поток
        long scanAt = 0L;
        boolean scanned = false;
        Player target = null;

        // задержка потери цели
        Player sticky = null;
        long stickyAt = 0L;

        // права зрителя (кэш)
        boolean permsLoaded = false;
        long permsAt = 0L;
        int delayTicks = DEF_DELAY_TICKS;
        double expand = DEF_HITBOX_EXPAND;

        // пропуск поиска, если ничего не изменилось
        boolean fpValid = false;
        long fp = 0L;
        long fpAt = 0L;
        Player fpResult = null;

        final List<Player> candidates = new ArrayList<>();
        final List<Match> matches = new ArrayList<>();
    }

    // ------------------------------------------------------------------ запрос заполнителя

    @Override
    public String onRequest(OfflinePlayer p, String params) {
        if (p == null || !p.isOnline()) {
            return "";
        }

        Player viewer = p.getPlayer();
        if (viewer == null) return "";

        if (!(params.equals("has") || params.startsWith("see_")
                || params.startsWith("target_") || params.startsWith("parse_"))) {
            return null;
        }

        ensureMaintenance();

        long now = nowMs();
        ViewerState st = states.computeIfAbsent(viewer.getUniqueId(), k -> new ViewerState());
        st.lastAccess = now;
        Entry entry = st.entries.computeIfAbsent(params, k -> new Entry(params.equals("has") ? "no" : ""));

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
            value = params.equals("has") ? "no" : "";
        }
        e.value = value == null ? "" : value;
        e.updatedAt = now;
        e.computed = true;
    }

    /** Главный поток: цель зрителя, не чаще одного поиска за ~тик. */
    private Player resolveTarget(Player viewer, ViewerState st, Settings s, long now) {
        if (st.scanned && now - st.scanAt < SCAN_MEMO_MS) {
            Player t = st.target;
            return (t != null && isEligible(viewer, t)) ? t : null;
        }
        st.target = findTarget(viewer, st, s, now);
        st.scanAt = now;
        st.scanned = true;
        return st.target;
    }

    // ------------------------------------------------------------------ вычисление значений

    private String compute(Player viewer, Player target, String params) {
        if (params.equals("has")) {
            return target != null ? "yes" : "no";
        }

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

    // ------------------------------------------------------------------ допустимость цели

    /**
     * Главный поток. Можно ли вообще показывать этого игрока зрителю
     * (без учёта того, куда смотрит зритель).
     */
    private boolean isEligible(Player viewer, Player other) {
        if (other == viewer || !other.isOnline() || other.isDead()) return false;
        if (other.getWorld() != viewer.getWorld()) return false;
        if (other.getGameMode() == GameMode.SPECTATOR) return false;
        if (other.isInvisible()) return false;           // эффект невидимости и невидимка по API
        if (!viewer.canSee(other)) return false;         // hidePlayer: ваниш большинства плагинов
        if (isVanished(other)) return false;             // ваниш для тех, кто видит скрытых (права staff)
        if (other.isPermissionSet(PERM_ENABLED) && !other.hasPermission(PERM_ENABLED)) return false;
        return true;
    }

    private boolean isVanished(Player p) {
        if (p.hasMetadata("vanished")) {
            for (MetadataValue v : p.getMetadata("vanished")) {
                if (v.asBoolean()) return true;
            }
        }
        return isCmiVanished(p);
    }

    /** CMI: CMIUser.getUser(player).isVanished() через рефлексию. */
    private boolean isCmiVanished(Player p) {
        if (!cmiInit) {
            Plugin cmi = Bukkit.getPluginManager().getPlugin("CMI");
            if (cmi == null || !cmi.isEnabled()) return false; // повторим позже
            cmiInit = true;
            try {
                Class<?> userClass = Class.forName("com.Zrips.CMI.Containers.CMIUser", true,
                        cmi.getClass().getClassLoader());
                cmiGetUser = userClass.getMethod("getUser", Player.class);
                cmiIsVanished = userClass.getMethod("isVanished");
                cmiOk = true;
            } catch (Throwable t) {
                cmiOk = false;
                Bukkit.getLogger().warning("[LookAt] CMI найден, но его API ваниша недоступен ("
                        + t.getClass().getSimpleName() + "). Ваниш определяется только через canSee/metadata.");
            }
        }
        if (!cmiOk) return false;

        try {
            Object user = cmiGetUser.invoke(null, p);
            return user != null && Boolean.TRUE.equals(cmiIsVanished.invoke(user));
        } catch (Throwable t) {
            return false;
        }
    }

    // ------------------------------------------------------------------ права зрителя

    /** Читает права lookat.delay.* и lookat.expand.* зрителя (кэш на несколько секунд). */
    private void refreshPerms(Player viewer, ViewerState st, Settings s, long now) {
        if (st.permsLoaded && now - st.permsAt < PERMS_CACHE_MS) return;

        int bestDelay = -1;
        double bestExpand = -1.0;

        for (PermissionAttachmentInfo info : viewer.getEffectivePermissions()) {
            if (!info.getValue()) continue;
            String perm = info.getPermission();

            if (perm.startsWith(PERM_DELAY)) {
                int v = parsePermInt(perm, PERM_DELAY);
                if (v > bestDelay) bestDelay = v;
            } else if (perm.startsWith(PERM_EXPAND)) {
                double v = parsePermDouble(perm, PERM_EXPAND);
                if (v > bestExpand) bestExpand = v;
            }
        }

        st.delayTicks = bestDelay >= 0 ? Math.min(bestDelay, s.delayMaxTicks) : s.delayTicks;
        st.expand = bestExpand >= 0.0 ? Math.min(bestExpand, s.hitboxExpandMax) : s.hitboxExpand;
        st.permsLoaded = true;
        st.permsAt = now;
    }

    /** "lookat.delay.40" -> 40, мусор -> -1. */
    static int parsePermInt(String perm, String prefix) {
        try {
            int v = Integer.parseInt(perm.substring(prefix.length()).trim());
            return v >= 0 ? v : -1;
        } catch (NumberFormatException e) {
            return -1;
        }
    }

    /** "lookat.expand.0.5" -> 0.5, мусор/NaN/отрицательное -> -1. */
    static double parsePermDouble(String perm, String prefix) {
        try {
            double v = Double.parseDouble(perm.substring(prefix.length()).trim());
            return (!Double.isNaN(v) && !Double.isInfinite(v) && v >= 0.0) ? v : -1.0;
        } catch (NumberFormatException e) {
            return -1.0;
        }
    }

    // ------------------------------------------------------------------ поиск цели

    /** Главный поток. Цель зрителя с учётом личной задержки потери цели. */
    private Player findTarget(Player viewer, ViewerState st, Settings s, long now) {
        refreshPerms(viewer, st, s, now);

        Player aimed = findAimed(viewer, st, s, now);
        if (aimed != null) {
            st.sticky = aimed;
            st.stickyAt = now;
            return aimed;
        }

        // Цель потеряна: держим прошлую, пока не истекла личная задержка зрителя.
        // Но только если она всё ещё допустима (не ваниш/невидима/наблюдатель/запретила показ).
        Player sticky = st.sticky;
        long delayMs = st.delayTicks * 50L;
        if (sticky != null && delayMs > 0 && now - st.stickyAt <= delayMs && isEligible(viewer, sticky)) {
            return sticky;
        }

        st.sticky = null;
        return null;
    }

    /**
     * Главный поток. Игрок, на которого наведён прицел прямо сейчас.
     *
     * Допустимые цели: isEligible. Наведение засчитывается, если курсор попадает в хитбокс,
     * в расширенный хитбокс (hitbox-expand) или в допуск по углу (view-angle) - как в
     * ProPlayerHolo, по нескольким точкам роста цели. Сквозь блоки цель не засчитывается.
     */
    private Player findAimed(Player viewer, ViewerState st, Settings s, long now) {
        Location eye = viewer.getEyeLocation();
        Vector eyePos = eye.toVector();
        Vector dir = eye.getDirection();

        double expand = st.expand;
        double reach = s.maxDistance + 2.0 + expand;
        double reachSq = reach * reach;

        // Проход 1: допустимые кандидаты рядом + отпечаток состояния
        long fp = mix(0L, System.identityHashCode(s));
        fp = mix(fp, bits(eyePos.getX()));
        fp = mix(fp, bits(eyePos.getY()));
        fp = mix(fp, bits(eyePos.getZ()));
        fp = mix(fp, bits(dir.getX()));
        fp = mix(fp, bits(dir.getY()));
        fp = mix(fp, bits(dir.getZ()));
        fp = mix(fp, bits(expand));

        List<Player> cands = st.candidates;
        cands.clear();

        for (Player other : viewer.getWorld().getPlayers()) {
            if (other == viewer) continue;
            Location loc = other.getLocation();
            if (loc.distanceSquared(eye) > reachSq) continue;
            if (!isEligible(viewer, other)) continue;

            cands.add(other);
            fp = mix(fp, other.getEntityId());
            fp = mix(fp, bits(loc.getX()));
            fp = mix(fp, bits(loc.getY()));
            fp = mix(fp, bits(loc.getZ()));
            fp = mix(fp, bits(other.getHeight())); // меняется при приседании/плавании
        }

        if (cands.isEmpty()) {
            st.fpValid = false;
            return null;
        }

        // Ничего не изменилось - переиспользуем прошлый результат
        if (st.fpValid && st.fp == fp && now - st.fpAt < FINGERPRINT_REUSE_MS) {
            Player prev = st.fpResult;
            return (prev != null && cands.contains(prev)) ? prev : null;
        }

        // Проход 2: полноценная оценка
        boolean useAngle = s.horizontal > 0.0 && s.vertical > 0.0;
        double viewYaw = Aim.yaw(dir.getX(), dir.getZ());
        double viewPitch = Aim.pitch(dir.getX(), dir.getY(), dir.getZ());
        double maxSq = s.maxDistance * s.maxDistance;

        List<Match> matches = st.matches;
        matches.clear();

        for (Player other : cands) {
            Location feet = other.getLocation();
            double distSq = feet.distanceSquared(eye);
            double score = Double.MAX_VALUE;

            BoundingBox box = other.getBoundingBox();
            if (box.rayTrace(eyePos, dir, s.maxDistance) != null) {
                score = SCORE_EXACT;
            } else if (expand > 0.0) {
                box.expand(expand);
                if (box.rayTrace(eyePos, dir, s.maxDistance) != null) {
                    score = SCORE_EXPANDED;
                }
            }

            if (score == Double.MAX_VALUE && useAngle) {
                double h = other.getHeight();
                double[] offsets = {0.0, h * 0.5, h, h + 0.5};
                double best = Double.MAX_VALUE;
                for (double off : offsets) {
                    double dx = feet.getX() - eye.getX();
                    double dy = feet.getY() + off - eye.getY();
                    double dz = feet.getZ() - eye.getZ();
                    if (dx * dx + dy * dy + dz * dz > maxSq) continue;

                    double sc = Aim.score(viewYaw, viewPitch, dx, dy, dz, s.horizontal, s.vertical);
                    if (sc < best) best = sc;
                }
                if (best <= 1.0) {
                    score = Math.max(best, SCORE_EXPANDED);
                }
            }

            if (score != Double.MAX_VALUE) {
                matches.add(new Match(other, score, distSq));
            }
        }

        Player result = null;
        if (!matches.isEmpty()) {
            matches.sort((a, b) -> {
                int c = Double.compare(a.score, b.score);
                return c != 0 ? c : Double.compare(a.distSq, b.distSq);
            });
            // Сквозь стены нельзя: берём лучшего, до кого есть прямая видимость
            for (Match m : matches) {
                if (viewer.hasLineOfSight(m.player)) {
                    result = m.player;
                    break;
                }
            }
        }

        st.fpValid = true;
        st.fp = fp;
        st.fpAt = now;
        st.fpResult = result;
        return result;
    }

    private static long mix(long h, long v) {
        return h ^ (v + 0x9E3779B97F4A7C15L + (h << 6) + (h >>> 2));
    }

    private static long bits(double d) {
        return Double.doubleToLongBits(d);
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

    void maintenance() {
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
