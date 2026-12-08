package ru.loomhammer;

import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.format.NamedTextColor;
import org.bukkit.ChatColor;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Particle;
import org.bukkit.Sound;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.BlockFace;
import org.bukkit.block.data.BlockData;
import io.papermc.paper.entity.TeleportFlag;
import org.bukkit.Tag;
import org.bukkit.block.Container;
import org.bukkit.entity.ArmorStand;
import org.bukkit.scheduler.BukkitRunnable;
import java.lang.reflect.Method;
import org.bukkit.entity.BlockDisplay;
import org.bukkit.entity.Entity;
import org.bukkit.entity.Player;
import org.bukkit.entity.Snowball;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.PlayerDeathEvent;
import org.bukkit.event.entity.ProjectileHitEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.player.PlayerItemHeldEvent;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import java.util.Locale;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.event.player.PlayerToggleFlightEvent;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.Plugin;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.projectiles.ProjectileSource;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.ArrayList;
import java.util.ArrayDeque;
import java.util.Collection;
import java.util.Deque;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import java.util.UUID;

/**
 * LoomHammer 1.1
 *
 * Что изменилось по сравнению с 1.0:
 *  - садиться можно простым ПКМ по постройке (без шифта);
 *  - лежачая постройка: садишься на тот блок, на который нажал; стоячая (ствол вверх): садишься на самый верх;
 *  - игрок летит сам (creative-полёт), поэтому: не жмёшь WASD - стоишь на месте, жмёшь - летишь;
 *  - конструкция поворачивается в сторону движения и плавно наклоняется (вниз при спуске, вверх при подъёме);
 *  - F (смена рук) - слезть.
 */
public class LoomHammer extends JavaPlugin implements Listener {

    private static final BlockFace[] DIRS = {
            BlockFace.UP, BlockFace.DOWN, BlockFace.NORTH, BlockFace.SOUTH, BlockFace.EAST, BlockFace.WEST
    };
    // оси, вдоль которых может лежать перекладина
    private static final BlockFace[] AXES = {BlockFace.UP, BlockFace.EAST, BlockFace.SOUTH};

    /** ниже этой скорости (блоков/тик) считаем, что игрок висит на месте */
    private static final float MOVE_EPS = 0.03f;
    /** скорость, при которой наклон/раскачка достигает максимума (блоков/тик) */
    private static final float FULL_TILT_SPEED = 0.4f;

    private final Map<UUID, Ride> rides = new HashMap<>();
    private WGHook wg;
    private NamespacedKey projKey;
    private NamespacedKey radKey;
    /** 0 = дробовик, 1 = миниган, 2 = обычный */
    private final Map<UUID, Integer> modes = new HashMap<>();
    private static final String[] MODE_NAMES = {"Дробовик", "Миниган", "Обычный"};
    private final InputCompat input = new InputCompat();
    private final Set<Material> ignore = new HashSet<>();
    private final Random rnd = new Random();

    /** Чтение WASD/пробела/шифта через рефлексию (Player#getCurrentInput есть только в новых Paper). */
    private static final class InputCompat {
        Method get, fwd, back, left, right, jump, sneak;
        boolean ok;
        InputCompat() {
            try {
                get = Player.class.getMethod("getCurrentInput");
                Class<?> c = get.getReturnType();
                fwd = c.getMethod("isForward");
                back = c.getMethod("isBackward");
                left = c.getMethod("isLeft");
                right = c.getMethod("isRight");
                jump = c.getMethod("isJump");
                sneak = c.getMethod("isSneak");
                ok = true;
            } catch (Throwable t) {
                ok = false;
            }
        }
        /** биты: 1 вперёд, 2 назад, 4 влево, 8 вправо, 16 вверх, 32 вниз */
        int read(Player p) {
            try {
                Object in = get.invoke(p);
                int m = 0;
                if ((Boolean) fwd.invoke(in)) m |= 1;
                if ((Boolean) back.invoke(in)) m |= 2;
                if ((Boolean) left.invoke(in)) m |= 4;
                if ((Boolean) right.invoke(in)) m |= 8;
                if ((Boolean) jump.invoke(in)) m |= 16;
                if ((Boolean) sneak.invoke(in)) m |= 32;
                return m;
            } catch (Throwable t) {
                return 0;
            }
        }
    }

    /** Найденная форма: перекладина из 3 блоков + ствол. */
    private static final class Shape {
        Block junction;       // центр перекладины
        BlockFace crossAxis;  // ось перекладины
        BlockFace shaftDir;   // куда направлен ствол от перекладины
        int length;           // длина ствола
    }

    /** Состояние одного полёта. */
    private static final class Ride {
        Player player;
        final List<BlockDisplay> displays = new ArrayList<>();
        final List<Vector3f> centers = new ArrayList<>(); // центры блоков относительно точки сиденья

        boolean prevAllowFlight;
        boolean prevFlying;
        float prevFlySpeed;

        long lastShot = 0L;
        boolean auto;          // миниган включён
        long lastSwitch = 0L;
        int prevSlot;          // выбранный слот до посадки
        int age = 0;

        Location lastPos;
        final Vector3f smoothVel = new Vector3f();

        boolean seated;                 // true = сидим на невидимом сиденье (нужен Paper 1.21.2+)
        ArmorStand seat;
        Vector pivot;                   // точка сиденья (центр конструкции)
        final Vector vel = new Vector();
        Vector3f tipLocal = new Vector3f();   // центр самого дальнего блока (конец ствола)
        Location tip;                   // конец ствола в мире, обновляется каждый тик

        boolean upright;   // ствол вертикальный
        float f0Angle;     // угол "переда" конструкции в исходной ориентации
        float heading;     // текущий угол, в который смотрит перед
        float pitch;       // текущий наклон (рад), >0 = нос вверх
    }

    // ------------------------------------------------------------------ жизненный цикл

    @Override
    public void onEnable() {
        saveDefaultConfig();
        projKey = new NamespacedKey(this, "hammer_shot");
        radKey = new NamespacedKey(this, "hammer_radius");

        Plugin wgPlugin = getServer().getPluginManager().getPlugin("WorldGuard");
        if (wgPlugin != null) {
            try {
                wg = new WGHook();
                getLogger().info("WorldGuard найден - защита регионов включена.");
            } catch (Throwable t) {
                wg = null;
                getLogger().warning("WorldGuard найден, но не удалось подключиться: " + t);
            }
        } else {
            getLogger().warning("WorldGuard не найден - защита регионов отключена!");
        }

        loadIgnore();
        if (input.ok) {
            getLogger().info("Режим сидения включён (найден Player#getCurrentInput).");
        } else {
            getLogger().warning("Player#getCurrentInput не найден (нужен Paper 1.21.2+) - работает старый режим полёта стоя.");
        }

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, this::tick, 1L, 1L);
    }

    @Override
    public void onDisable() {
        for (Ride r : new ArrayList<>(rides.values())) {
            finish(r);
        }
        rides.clear();
    }

    // ------------------------------------------------------------------ утилиты

    private String msg(String path) {
        return ChatColor.translateAlternateColorCodes('&', getConfig().getString(path, ""));
    }

    private void loadIgnore() {
        ignore.clear();
        for (String n : getConfig().getStringList("ignore-materials")) {
            Material m = Material.matchMaterial(n);
            if (m != null) ignore.add(m);
        }
    }

    /** Можно ли считать блок частью конструкции (любой цвет/материал, кроме природного ландшафта). */
    private boolean accept(Block b, Material clickedType) {
        Material m = b.getType();
        if (m.isAir() || !m.isSolid()) return false;
        if (m == clickedType) return true;
        if (ignore.contains(m) || Tag.LEAVES.isTagged(m)) return false;
        if (b.getState() instanceof Container) return false;
        return true;
    }

    private boolean inList(String path, Player p) {
        String n = p.getName().toLowerCase(Locale.ROOT);
        for (String s : getConfig().getStringList(path)) {
            if (s.trim().toLowerCase(Locale.ROOT).equals(n)) return true;
        }
        return false;
    }

    /** Может ломать чужие регионы и спавн. */
    private boolean isBreaker(Player p) {
        return p != null && inList("breakers", p);
    }

    /** Может садиться на конструкцию (из списка riders, а также все из breakers). */
    private boolean canRide(Player p) {
        return inList("riders", p) || inList("breakers", p);
    }

    /** true = в этой точке ломать нельзя (спавн или чужой регион). Игроки из breakers ломают везде. */
    private boolean blocked(Player p, Location loc) {
        if (isBreaker(p)) return false;
        World w = loc.getWorld();
        int sr = getConfig().getInt("spawn-protect-radius", 100);
        if (sr > 0 && w != null) {
            Location sp = w.getSpawnLocation();
            if (Math.abs(loc.getX() - sp.getX()) <= sr && Math.abs(loc.getZ() - sp.getZ()) <= sr) return true;
        }
        return wg != null && wg.isProtectedFor(loc, p);
    }

    // ------------------------------------------------------------------ команды

    private static int parseStyle(String t) {
        switch (t.toLowerCase(Locale.ROOT)) {
            case "1": case "shotgun": case "дробовик": return 0;
            case "2": case "minigun": case "миниган": return 1;
            case "3": case "normal": case "default": case "обычный": return 2;
            default: return -1;
        }
    }

    @Override
    public List<String> onTabComplete(CommandSender sender, Command cmd, String alias, String[] a) {
        List<String> out = new ArrayList<>();
        if (a.length == 1) {
            for (String x : new String[]{"style", "reload", "list", "ride", "break"}) {
                if (x.startsWith(a[0].toLowerCase(Locale.ROOT))) out.add(x);
            }
        } else if (a.length == 2 && a[0].equalsIgnoreCase("style")) {
            for (String x : new String[]{"shotgun", "minigun", "normal"}) {
                if (x.startsWith(a[1].toLowerCase(Locale.ROOT))) out.add(x);
            }
        } else if (a.length == 2 && (a[0].equalsIgnoreCase("ride") || a[0].equalsIgnoreCase("break"))) {
            out.add("add");
            out.add("remove");
        }
        return out;
    }

    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] a) {
        if (a.length >= 1 && a[0].equalsIgnoreCase("style")) {
            if (!(sender instanceof Player)) {
                sender.sendMessage("Только для игроков.");
                return true;
            }
            Player pl = (Player) sender;
            if (!canRide(pl)) {
                sender.sendMessage(msg("no-ride-message"));
                return true;
            }
            if (a.length < 2) {
                int cur = modes.getOrDefault(pl.getUniqueId(), 2);
                sender.sendMessage(ChatColor.YELLOW + "Сейчас стиль: " + MODE_NAMES[cur]
                        + ChatColor.GRAY + "  (/lh style дробовик | миниган | обычный)");
                return true;
            }
            int m = parseStyle(a[1]);
            if (m < 0) {
                sender.sendMessage(ChatColor.RED + "Стили: shotgun (дробовик), minigun (миниган), normal (обычный)");
                return true;
            }
            modes.put(pl.getUniqueId(), m);
            Ride rr = rides.get(pl.getUniqueId());
            if (rr != null) rr.auto = false;
            pl.sendMessage(ChatColor.GREEN + "Стиль: " + MODE_NAMES[m]);
            pl.sendActionBar(Component.text("Стиль " + (m + 1) + "/3: " + MODE_NAMES[m], NamedTextColor.GREEN));
            return true;
        }
        if (!sender.hasPermission("loomhammer.admin")) {
            sender.sendMessage(ChatColor.RED + "Нет прав.");
            return true;
        }
        if (a.length == 1 && a[0].equalsIgnoreCase("reload")) {
            reloadConfig();
            loadIgnore();
            sender.sendMessage(ChatColor.GREEN + "Конфиг перезагружен.");
            return true;
        }
        if (a.length == 1 && a[0].equalsIgnoreCase("list")) {
            sender.sendMessage(ChatColor.YELLOW + "riders: " + getConfig().getStringList("riders"));
            sender.sendMessage(ChatColor.YELLOW + "breakers: " + getConfig().getStringList("breakers"));
            return true;
        }
        if (a.length == 3 && (a[0].equalsIgnoreCase("ride") || a[0].equalsIgnoreCase("break"))) {
            String path = a[0].equalsIgnoreCase("ride") ? "riders" : "breakers";
            List<String> l = new ArrayList<>(getConfig().getStringList(path));
            if (a[1].equalsIgnoreCase("add")) {
                if (!l.contains(a[2])) l.add(a[2]);
            } else if (a[1].equalsIgnoreCase("remove")) {
                l.removeIf(x -> x.equalsIgnoreCase(a[2]));
            } else {
                return false;
            }
            getConfig().set(path, l);
            saveConfig();
            sender.sendMessage(ChatColor.GREEN + path + ": " + l);
            return true;
        }
        sender.sendMessage(ChatColor.YELLOW + "/lh reload | list | ride add/remove <ник> | break add/remove <ник>");
        return true;
    }

    // ------------------------------------------------------------------ события

    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != org.bukkit.inventory.EquipmentSlot.HAND) return;
        Player p = e.getPlayer();
        Action action = e.getAction();
        Ride ride = rides.get(p.getUniqueId());

        // уже летим: любой клик (кроме физического) = выстрел
        if (ride != null) {
            e.setCancelled(true);
            if (action != Action.PHYSICAL) click(p, ride, action);
            return;
        }

        // садимся: просто ПКМ по постройке
        if (action != Action.RIGHT_CLICK_BLOCK) return;
        if (getConfig().getBoolean("require-empty-hand", true)
                && !p.getInventory().getItemInMainHand().getType().isAir()) return;
        if (p.getGameMode() == GameMode.SPECTATOR) return;
        Block clicked = e.getClickedBlock();
        if (clicked == null) return;

        if (tryMount(p, clicked)) {
            e.setCancelled(true);
        }
    }

    /** F (смена рук) = слезть. */
    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Ride r = rides.remove(e.getPlayer().getUniqueId());
        if (r == null) return;
        e.setCancelled(true);
        finish(r);
        e.getPlayer().sendActionBar(Component.text("Ты слез", NamedTextColor.YELLOW));
    }

    /** Не даём случайно выключить полёт двойным нажатием пробела. */
    @EventHandler
    public void onToggleFlight(PlayerToggleFlightEvent e) {
        if (rides.containsKey(e.getPlayer().getUniqueId()) && !e.isFlying()) {
            e.setCancelled(true);
        }
    }

    @EventHandler
    public void onDeath(PlayerDeathEvent e) {
        Ride r = rides.remove(e.getEntity().getUniqueId());
        if (r != null) finish(r);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        Ride r = rides.remove(e.getPlayer().getUniqueId());
        if (r != null) finish(r);
    }

    // ------------------------------------------------------------------ поиск постройки

    private Set<Block> flood(Block start, Material type, int cap) {
        final Material clickedType = type;
        Set<Block> seen = new HashSet<>();
        Deque<Block> queue = new ArrayDeque<>();
        seen.add(start);
        queue.add(start);
        while (!queue.isEmpty()) {
            Block b = queue.poll();
            for (BlockFace f : DIRS) {
                Block n = b.getRelative(f);
                if (accept(n, clickedType) && seen.add(n)) {
                    if (seen.size() > cap) return null;
                    queue.add(n);
                }
            }
        }
        return seen;
    }

    /** Проверяет, что набор блоков = перекладина (3) + прямой ствол, перпендикулярный перекладине. */
    private Shape analyze(Set<Block> set) {
        int len = set.size() - 3;
        for (Block j : set) {
            for (BlockFace a : AXES) {
                if (!set.contains(j.getRelative(a)) || !set.contains(j.getRelative(a.getOppositeFace()))) continue;
                for (BlockFace d : DIRS) {
                    int dot = d.getModX() * a.getModX() + d.getModY() * a.getModY() + d.getModZ() * a.getModZ();
                    if (dot != 0) continue;
                    boolean ok = true;
                    for (int k = 1; k <= len; k++) {
                        if (!set.contains(j.getRelative(d, k))) {
                            ok = false;
                            break;
                        }
                    }
                    if (ok) {
                        Shape s = new Shape();
                        s.junction = j;
                        s.crossAxis = a;
                        s.shaftDir = d;
                        s.length = len;
                        return s;
                    }
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------ посадка

    private boolean tryMount(Player p, Block clicked) {
        Material type = clicked.getType();
        if (type.isAir() || !type.isSolid()) return false;

        int min = getConfig().getInt("min-shaft-height", 3);
        int max = getConfig().getInt("max-shaft-height", 12);

        Set<Block> set = flood(clicked, type, max + 3);
        if (set == null) return false;
        int len = set.size() - 3;
        if (len < min || len > max) return false;

        Shape shape = analyze(set);
        if (shape == null) return false;

        if (!canRide(p)) {
            p.sendMessage(msg("no-ride-message"));
            return true;
        }
        for (Block b : set) {
            if (blocked(p, b.getLocation())) {
                p.sendMessage(msg("no-build-message"));
                return true;
            }
        }

        // Стоячая постройка (ствол вверх) - сидим на самом верху.
        // Лежачая - сидим на том блоке, по которому кликнули.
        Block seat = (shape.shaftDir == BlockFace.UP)
                ? shape.junction.getRelative(BlockFace.UP, shape.length)
                : clicked;

        mount(p, shape, seat, set);
        return true;
    }

    private void mount(Player p, Shape shape, Block seat, Set<Block> set) {
        World world = seat.getWorld();
        Location pivot = new Location(world, seat.getX() + 0.5, seat.getY() + 1.0, seat.getZ() + 0.5);

        Ride r = new Ride();
        r.player = p;

        // экземпляры BlockDisplay: по одному на блок, все в точке pivot, смещение задаётся трансформацией
        for (Block b : set) {
            Vector3f c = new Vector3f(
                    (float) (b.getX() + 0.5 - pivot.getX()),
                    (float) (b.getY() + 0.5 - pivot.getY()),
                    (float) (b.getZ() + 0.5 - pivot.getZ()));
            final BlockData data = b.getBlockData();
            final Vector3f startTranslation = new Vector3f(c).sub(0.5f, 0.5f, 0.5f);

            BlockDisplay d = world.spawn(pivot, BlockDisplay.class, disp -> {
                disp.setBlock(data);
                disp.setTeleportDuration(2);
                disp.setInterpolationDuration(2);
                disp.setPersistent(false);
                disp.setTransformation(new Transformation(
                        startTranslation, new Quaternionf(), new Vector3f(1f, 1f, 1f), new Quaternionf()));
            });
            r.displays.add(d);
            r.centers.add(c);
        }

        // "перед" конструкции: у лежачей - направление ствола, у стоячей - горизонталь, перпендикулярная перекладине
        r.upright = shape.shaftDir == BlockFace.UP || shape.shaftDir == BlockFace.DOWN;
        float fx;
        float fz;
        if (!r.upright) {
            fx = shape.shaftDir.getModX();
            fz = shape.shaftDir.getModZ();
        } else {
            fx = -shape.crossAxis.getModZ();
            fz = shape.crossAxis.getModX();
        }
        r.f0Angle = (float) Math.atan2(fz, fx);
        r.heading = r.f0Angle;
        r.pitch = 0f;

        // конец ствола: у лежачей - самый дальний блок по направлению ствола, у стоячей - самый верхний
        float bestDot = -Float.MAX_VALUE;
        for (Vector3f c : r.centers) {
            float dot = r.upright ? c.y : (c.x * (float) Math.cos(r.f0Angle) + c.z * (float) Math.sin(r.f0Angle));
            if (dot > bestDot) {
                bestDot = dot;
                r.tipLocal = new Vector3f(c);
            }
        }

        // убираем настоящие блоки
        for (Block b : set) {
            b.setType(Material.AIR);
        }

        r.prevSlot = p.getInventory().getHeldItemSlot();
        p.getInventory().setHeldItemSlot(8);
        modes.putIfAbsent(p.getUniqueId(), getConfig().getInt("default-style", 3) - 1);
        r.pivot = pivot.toVector();
        r.lastPos = pivot.clone();
        r.seated = input.ok;

        if (r.seated) {
            // сидим на невидимом сиденье, которое двигаем сами по WASD/пробелу/шифту
            double seatOffset = getConfig().getDouble("seat-offset", 0.3);
            Location seatLoc = pivot.clone().add(0, seatOffset, 0);
            seatLoc.setYaw(p.getLocation().getYaw());
            seatLoc.setPitch(p.getLocation().getPitch());
            r.seat = world.spawn(seatLoc, ArmorStand.class, a -> {
                a.setInvisible(true);
                a.setMarker(true);
                a.setGravity(false);
                a.setSilent(true);
                a.setInvulnerable(true);
                a.setPersistent(false);
            });
            p.teleport(seatLoc);
            r.seat.addPassenger(p);
            p.setFallDistance(0f);
            rides.put(p.getUniqueId(), r);
            p.sendMessage(ChatColor.GREEN + "Ты сидишь! WASD/пробел/шифт - лететь, куда смотришь, ЛКМ - выстрел, /lh style - сменить стиль стрельбы, F - слезть.");
            return;
        }

        // старый режим: игрок летит сам стоя
        r.prevAllowFlight = p.getAllowFlight();
        r.prevFlying = p.isFlying();
        r.prevFlySpeed = p.getFlySpeed();

        double speed = getConfig().getDouble("speed", 0.5);
        float flySpeed = (float) Math.max(0.01, Math.min(1.0, speed * 0.18));

        Location tp = pivot.clone().add(0, 0.1, 0);
        tp.setYaw(p.getLocation().getYaw());
        tp.setPitch(p.getLocation().getPitch());

        p.setAllowFlight(true);
        p.teleport(tp);
        p.setFlySpeed(flySpeed);
        p.setFlying(true);
        p.setFallDistance(0f);

        r.lastPos = p.getLocation();
        rides.put(p.getUniqueId(), r);

        p.sendMessage(ChatColor.GREEN + "Ты на борту! WASD/пробел/шифт - лететь, ЛКМ - выстрел, /lh style - сменить стиль стрельбы, F - слезть.");
    }

    // ------------------------------------------------------------------ каждый тик

    private static float wrapPi(float a) {
        while (a > Math.PI) a -= (float) (2 * Math.PI);
        while (a <= -Math.PI) a += (float) (2 * Math.PI);
        return a;
    }

    private static float clamp(float v, float lo, float hi) {
        return Math.max(lo, Math.min(hi, v));
    }

    private void tick() {
        if (rides.isEmpty()) return;

        float maxTurn = (float) Math.toRadians(getConfig().getDouble("turn-speed-deg", 14.0));
        float maxTilt = (float) Math.toRadians(getConfig().getDouble("max-tilt-deg", 35.0));
        float leanMax = (float) Math.toRadians(getConfig().getDouble("lean-deg", 18.0));
        float smooth = (float) getConfig().getDouble("tilt-smoothing", 0.12);
        double speed = getConfig().getDouble("speed", 0.5);

        for (Iterator<Ride> it = rides.values().iterator(); it.hasNext(); ) {
            Ride r = it.next();
            Player p = r.player;
            r.age++;

            if (p == null || !p.isOnline() || p.isDead()
                    || p.getGameMode() == GameMode.SPECTATOR
                    || !p.getWorld().equals(r.lastPos.getWorld())
                    || (r.seated && (r.seat == null || !r.seat.isValid()))) {
                it.remove();
                finish(r);
                continue;
            }

            World world = p.getWorld();
            Vector3f v;
            Location base;

            if (r.seated) {
                // --- управление: куда смотрим, туда и летим
                int in = input.read(p);
                Location pl = p.getLocation();
                Vector look = p.getEyeLocation().getDirection().normalize();
                double yawRad = Math.toRadians(pl.getYaw());
                Vector right = new Vector(-Math.cos(yawRad), 0, -Math.sin(yawRad));

                Vector target = new Vector();
                if ((in & 1) != 0) target.add(look);
                if ((in & 2) != 0) target.subtract(look);
                if ((in & 8) != 0) target.add(right);
                if ((in & 4) != 0) target.subtract(right);
                if ((in & 16) != 0) target.add(new Vector(0, 1, 0));
                if ((in & 32) != 0) target.subtract(new Vector(0, 1, 0));
                if (target.lengthSquared() > 1.0E-6) target.normalize().multiply(speed);

                r.vel.add(target.subtract(r.vel).multiply(0.25));
                r.pivot.add(r.vel);
                double minY = world.getMinHeight() + 1;
                double maxY = world.getMaxHeight() - 2;
                if (r.pivot.getY() < minY) r.pivot.setY(minY);
                if (r.pivot.getY() > maxY) r.pivot.setY(maxY);

                double seatOffset = getConfig().getDouble("seat-offset", 0.3);
                Location seatLoc = new Location(world, r.pivot.getX(), r.pivot.getY() + seatOffset, r.pivot.getZ(),
                        pl.getYaw(), pl.getPitch());
                r.seat.teleport(seatLoc, TeleportFlag.EntityState.RETAIN_PASSENGERS);
                // шифт в ваниле выкидывает с сиденья - сажаем обратно (слезть можно только на F)
                if (!r.seat.getPassengers().contains(p)) r.seat.addPassenger(p);

                r.lastPos = seatLoc;
                v = new Vector3f((float) r.vel.getX(), (float) r.vel.getY(), (float) r.vel.getZ());
                base = new Location(world, r.pivot.getX(), r.pivot.getY(), r.pivot.getZ());
            } else {
                Location pos = p.getLocation();
                if (pos.distanceSquared(r.lastPos) > 100.0) {
                    it.remove();
                    finish(r);
                    continue;
                }
                Vector3f m = new Vector3f(
                        (float) (pos.getX() - r.lastPos.getX()),
                        (float) (pos.getY() - r.lastPos.getY()),
                        (float) (pos.getZ() - r.lastPos.getZ()));
                r.smoothVel.mul(0.6f);
                m.mul(0.4f);
                r.smoothVel.add(m);
                r.lastPos = pos;
                v = new Vector3f(r.smoothVel);
                base = pos.clone().add(r.smoothVel.x, r.smoothVel.y, r.smoothVel.z);
            }
            base.setYaw(0f);
            base.setPitch(0f);

            float hs = (float) Math.sqrt(v.x * v.x + v.z * v.z);

            // 1) конструкция поворачивается туда, куда смотрит игрок
            Location pl = p.getLocation();
            float yawRad = (float) Math.toRadians(pl.getYaw());
            float targetHeading = (float) Math.atan2(Math.cos(yawRad), -Math.sin(yawRad));
            float diff = wrapPi(targetHeading - r.heading);
            r.heading = wrapPi(r.heading + clamp(diff * 0.3f, -maxTurn, maxTurn));

            // 2) наклон: вверх/вниз вместе со взглядом
            float lookTilt = clamp(-(float) Math.toRadians(pl.getPitch()), -maxTilt, maxTilt);
            float targetPitch;
            if (r.upright) {
                float lean = Math.min(hs * (leanMax / 0.4f), leanMax);
                targetPitch = -lean + lookTilt * 0.5f;
            } else {
                targetPitch = lookTilt;
            }
            r.pitch += (targetPitch - r.pitch) * smooth;

            // 3) итоговое вращение
            Quaternionf yaw = new Quaternionf().rotationY(r.f0Angle - r.heading);
            Quaternionf pitchQ = new Quaternionf(new AxisAngle4f(
                    r.pitch, -(float) Math.sin(r.heading), 0f, (float) Math.cos(r.heading)));
            Quaternionf rot = new Quaternionf(pitchQ).mul(yaw);

            Vector3f half = new Vector3f(0.5f, 0.5f, 0.5f);
            rot.transform(half);

            for (int i = 0; i < r.displays.size(); i++) {
                BlockDisplay d = r.displays.get(i);
                if (!d.isValid()) continue;

                Vector3f t = rot.transform(new Vector3f(r.centers.get(i))).sub(half);
                d.setInterpolationDelay(0);
                d.setInterpolationDuration(2);
                d.setTransformation(new Transformation(
                        t, new Quaternionf(rot), new Vector3f(1f, 1f, 1f), new Quaternionf()));
                d.teleport(base);
            }

            // конец ствола в мире (для выстрела)
            Vector3f tipW = rot.transform(new Vector3f(r.tipLocal));
            r.tip = new Location(world, base.getX() + tipW.x, base.getY() + tipW.y, base.getZ() + tipW.z);

            // всё, что впереди, сносится
            float moving = v.length();
            if (moving > 0.05f && getConfig().getBoolean("smash-enabled", true)) {
                smash(p, base, p.getEyeLocation().getDirection().normalize());
            }

            // миниган: очередь без остановки, пока не кликнешь ещё раз
            int mode = modes.getOrDefault(p.getUniqueId(), 2);
            if (r.auto && mode == 1) {
                int every = Math.max(1, getConfig().getInt("minigun.interval-ticks", 2));
                if (r.age % every == 0) fire(p, r, 1);
            } else if (r.auto) {
                r.auto = false;
            }

            // какой стиль выбран
            if (r.age % 10 == 1) {
                p.sendActionBar(Component.text("Стиль " + (mode + 1) + "/3: " + MODE_NAMES[mode]
                        + (mode == 1 ? (r.auto ? " [ОГОНЬ]" : " [ЛКМ - старт]") : "")
                        + "   |  /lh style ...", NamedTextColor.AQUA));
            }

            p.setFallDistance(0f);
        }
    }

    /** Сносит блоки перед конструкцией, пока она летит. */
    private void smash(Player p, Location base, Vector look) {
        double rad = getConfig().getDouble("smash-radius", 2.0);
        double fwd = getConfig().getDouble("smash-forward", 2.5);
        Location c = base.clone().add(look.clone().multiply(fwd));
        int ri = (int) Math.ceil(rad);
        World w = c.getWorld();
        int broken = 0;
        for (int dx = -ri; dx <= ri; dx++) {
            for (int dy = -ri; dy <= ri; dy++) {
                for (int dz = -ri; dz <= ri; dz++) {
                    if (dx * dx + dy * dy + dz * dz > rad * rad) continue;
                    Block b = w.getBlockAt(c.getBlockX() + dx, c.getBlockY() + dy, c.getBlockZ() + dz);
                    Material m = b.getType();
                    if (m.isAir() || m.getHardness() < 0) continue;
                    if (blocked(p, b.getLocation())) continue;
                    b.setType(Material.AIR);
                    broken++;
                }
            }
        }
        if (broken > 0 && rnd.nextInt(3) == 0) {
            w.spawnParticle(Particle.CLOUD, c, 6, rad / 2, rad / 2, rad / 2, 0.02);
        }
    }

    /** Убирает конструкцию и возвращает игроку исходное состояние. */
    private void finish(Ride r) {
        r.auto = false;
        if (r.player != null && r.player.isOnline()) r.player.getInventory().setHeldItemSlot(r.prevSlot);
        for (BlockDisplay d : r.displays) {
            if (d.isValid()) d.remove();
        }
        Player p = r.player;

        if (r.seated) {
            if (r.seat != null && r.seat.isValid()) {
                if (p != null) r.seat.removePassenger(p);
                r.seat.remove();
            }
            if (p == null || !p.isOnline()) return;
            Location out = new Location(r.lastPos.getWorld(), r.pivot.getX(), r.pivot.getY() + 0.1, r.pivot.getZ(),
                    p.getLocation().getYaw(), p.getLocation().getPitch());
            p.teleport(out);
        } else {
            if (p == null || !p.isOnline()) return;
            p.setFlySpeed(r.prevFlySpeed);
            GameMode gm = p.getGameMode();
            boolean creativeLike = gm == GameMode.CREATIVE || gm == GameMode.SPECTATOR;
            if (!r.prevAllowFlight && !creativeLike) {
                p.setFlying(false);
                p.setAllowFlight(false);
            }
        }
        p.setFallDistance(0f);

        GameMode gm2 = p.getGameMode();
        boolean cl = gm2 == GameMode.CREATIVE || gm2 == GameMode.SPECTATOR;
        int slow = getConfig().getInt("dismount-slowfall-ticks", 100);
        if (slow > 0 && !cl) {
            p.addPotionEffect(new PotionEffect(PotionEffectType.SLOW_FALLING, slow, 0));
        }
    }

    // ------------------------------------------------------------------ стрельба

    /** ПКМ - сменить стиль, ЛКМ - выстрел (у минигана - включить/выключить очередь). */
    private void click(Player p, Ride r, Action action) {
        int mode = modes.getOrDefault(p.getUniqueId(), 2);
        boolean right = action == Action.RIGHT_CLICK_AIR || action == Action.RIGHT_CLICK_BLOCK;
        if (right) {
            long now = System.currentTimeMillis();
            if (now - r.lastSwitch < 250L) return; // защита от дребезга при зажатой кнопке
            r.lastSwitch = now;
            mode = (mode + 1) % 3;
            modes.put(p.getUniqueId(), mode);
            r.auto = false;
            p.sendActionBar(Component.text("Стиль " + (mode + 1) + "/3: " + MODE_NAMES[mode], NamedTextColor.GREEN));
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 1f, 1.2f);
            return;
        }
        if (mode == 1) {
            r.auto = !r.auto;
            p.sendActionBar(Component.text("Миниган: " + (r.auto ? "ОГОНЬ" : "стоп"), NamedTextColor.AQUA));
        } else {
            fire(p, r, mode);
        }
    }

    /** Выстрел в заданном стиле: 0 дробовик, 1 миниган, 2 обычный. */
    private void fire(Player p, Ride r, int mode) {
        long now = System.currentTimeMillis();
        long cd;
        int pellets;
        double spread;
        int radius;
        double base = getConfig().getInt("explosion-radius", 4);
        if (mode == 0) {
            cd = getConfig().getLong("shotgun.cooldown-ms", 900L);
            pellets = Math.max(1, getConfig().getInt("shotgun.pellets", 7));
            spread = getConfig().getDouble("shotgun.spread", 0.12);
            radius = getConfig().getInt("shotgun.explosion-radius", 2);
        } else if (mode == 1) {
            cd = 0L;
            pellets = 1;
            spread = getConfig().getDouble("minigun.spread", 0.04);
            radius = getConfig().getInt("minigun.explosion-radius", 2);
        } else {
            cd = getConfig().getLong("cooldown-ms", 600L);
            pellets = 1;
            spread = 0.0;
            radius = (int) base;
        }
        if (now - r.lastShot < cd) return;
        r.lastShot = now;

        final Vector dir = p.getEyeLocation().getDirection().normalize();
        // снаряд вылетает из конца ствола конструкции
        Location from = (r.tip != null ? r.tip.clone() : p.getEyeLocation()).add(dir.clone().multiply(0.8));
        final int rad = radius;

        for (int i = 0; i < pellets; i++) {
            final Vector d = dir.clone();
            if (spread > 0) {
                d.add(new Vector((rnd.nextDouble() - 0.5) * 2 * spread,
                        (rnd.nextDouble() - 0.5) * 2 * spread,
                        (rnd.nextDouble() - 0.5) * 2 * spread)).normalize();
            }
            Snowball ball = p.getWorld().spawn(from, Snowball.class, sb -> {
                sb.setShooter(p);
                sb.setVelocity(d.clone().multiply(2.5));
                sb.getPersistentDataContainer().set(projKey, PersistentDataType.BYTE, (byte) 1);
                sb.getPersistentDataContainer().set(radKey, PersistentDataType.INTEGER, rad);
            });
            trail(ball);
        }

        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_SNOWBALL_THROW, 1f, mode == 1 ? 1.4f : 0.6f);
        p.getWorld().spawnParticle(Particle.SNOWFLAKE, from, 12, 0.2, 0.2, 0.2, 0.03);
        p.getWorld().spawnParticle(Particle.CLOUD, from, 6, 0.2, 0.2, 0.2, 0.02);
    }

    /** Цифры 1/2/3 во время полёта выбирают стиль стрельбы. */
    @EventHandler
    public void onHeld(PlayerItemHeldEvent e) {
        Player p = e.getPlayer();
        Ride r = rides.get(p.getUniqueId());
        if (r == null) return;
        e.setCancelled(true);
        int slot = e.getNewSlot();
        if (slot > 2) return;
        modes.put(p.getUniqueId(), slot);
        r.auto = false;
        p.sendActionBar(Component.text("Стиль " + (slot + 1) + "/3: " + MODE_NAMES[slot], NamedTextColor.GREEN));
    }

    /** Снежный шлейф за снежком. */
    private void trail(final Snowball ball) {
        new BukkitRunnable() {
            Location prev = ball.getLocation();

            @Override
            public void run() {
                if (!ball.isValid() || ball.isDead()) {
                    cancel();
                    return;
                }
                Location cur = ball.getLocation();
                World w = cur.getWorld();
                if (prev.getWorld().equals(w)) {
                    Vector step = cur.toVector().subtract(prev.toVector());
                    for (int i = 0; i < 6; i++) {
                        Location l = prev.clone().add(step.clone().multiply(i / 6.0));
                        w.spawnParticle(Particle.SNOWFLAKE, l, 4, 0.1, 0.1, 0.1, 0.01, null, true);
                        w.spawnParticle(Particle.END_ROD, l, 1, 0.03, 0.03, 0.03, 0.0, null, true);
                    }
                }
                w.spawnParticle(Particle.CLOUD, cur, 3, 0.08, 0.08, 0.08, 0.0, null, true);
                prev = cur;
            }
        }.runTaskTimer(this, 0L, 1L);
    }

    @EventHandler
    public void onHit(ProjectileHitEvent e) {
        if (!(e.getEntity() instanceof Snowball)) return;
        Snowball sb = (Snowball) e.getEntity();
        if (!sb.getPersistentDataContainer().has(projKey, PersistentDataType.BYTE)) return;

        Location loc;
        if (e.getHitBlock() != null) {
            loc = e.getHitBlock().getLocation().add(0.5, 0.5, 0.5);
        } else if (e.getHitEntity() != null) {
            loc = e.getHitEntity().getLocation();
        } else {
            loc = sb.getLocation();
        }

        ProjectileSource src = sb.getShooter();
        Player shooter = (src instanceof Player) ? (Player) src : null;
        Integer radObj = sb.getPersistentDataContainer().get(radKey, PersistentDataType.INTEGER);
        int radius = radObj != null ? radObj : getConfig().getInt("explosion-radius", 4);

        if (blocked(shooter, loc)) {
            if (shooter != null) shooter.sendMessage(msg("region-message"));
            loc.getWorld().spawnParticle(Particle.CLOUD, loc, 15, 0.3, 0.3, 0.3, 0.02);
            return;
        }
        explode(loc, shooter, radius);
    }

    private void explode(Location loc, Player shooter, int r) {
        World w = loc.getWorld();
        double baseR = Math.max(1, getConfig().getInt("explosion-radius", 4));
        double scale = Math.max(0.3, Math.min(1.0, r / baseR));

        // разрушение блоков; часть превращается в снег
        int ring = getConfig().getInt("snow-ring", 2);
        double snowIn = getConfig().getDouble("snow-chance", 0.3);
        double snowOut = getConfig().getDouble("snow-ring-chance", 0.35);
        int rr = r + Math.max(0, ring);
        for (int dx = -rr; dx <= rr; dx++) {
            for (int dy = -rr; dy <= rr; dy++) {
                for (int dz = -rr; dz <= rr; dz++) {
                    int d2 = dx * dx + dy * dy + dz * dz;
                    if (d2 > rr * rr) continue;
                    Block b = w.getBlockAt(loc.getBlockX() + dx, loc.getBlockY() + dy, loc.getBlockZ() + dz);
                    Material m = b.getType();
                    if (m.isAir()) continue;
                    if (m.getHardness() < 0) continue; // бедрок и т.п.
                    if (blocked(shooter, b.getLocation())) continue;
                    if (d2 <= r * r) {
                        b.setType(rnd.nextDouble() < snowIn ? Material.SNOW_BLOCK : Material.AIR);
                    } else if (m.isSolid() && m != Material.SNOW_BLOCK && rnd.nextDouble() < snowOut) {
                        b.setType(Material.SNOW_BLOCK);
                    }
                }
            }
        }
        w.spawnParticle(Particle.SNOWFLAKE, loc, 80, r / 2.0, r / 2.0, r / 2.0, 0.08);
        w.spawnParticle(Particle.CLOUD, loc, 60, r / 2.0, r / 2.0, r / 2.0, 0.05);
        w.playSound(loc, Sound.ENTITY_GENERIC_EXPLODE, 1.5f, 1f);

        // огонь
        boolean fire = getConfig().getBoolean("fire-enabled", true);
        if (fire) {
            int fr = Math.min(getConfig().getInt("fire-radius", 5), r + 1);
            double chance = getConfig().getDouble("fire-chance", 0.35);
            for (int dx = -fr; dx <= fr; dx++) {
                for (int dy = -fr; dy <= fr; dy++) {
                    for (int dz = -fr; dz <= fr; dz++) {
                        if (dx * dx + dy * dy + dz * dz > fr * fr) continue;
                        if (rnd.nextDouble() > chance) continue;
                        Block b = w.getBlockAt(loc.getBlockX() + dx, loc.getBlockY() + dy, loc.getBlockZ() + dz);
                        if (!b.getType().isAir()) continue;
                        if (!b.getRelative(BlockFace.DOWN).getType().isSolid()) continue;
                        if (b.getRelative(BlockFace.DOWN).getType() == Material.SNOW_BLOCK) continue;
                        if (blocked(shooter, b.getLocation())) continue;
                        b.setType(Material.FIRE);
                    }
                }
            }
            w.playSound(loc, Sound.ITEM_FIRECHARGE_USE, 1f, 1f);
        }

        // урон игрокам
        double dr = getConfig().getDouble("damage-radius", 5.0) * scale;
        double maxDmg = getConfig().getDouble("max-damage", 12.0) * scale;
        boolean selfDamage = getConfig().getBoolean("self-damage", false);

        Collection<Entity> near = w.getNearbyEntities(loc, dr, dr, dr);
        for (Entity en : near) {
            if (!(en instanceof Player)) continue;
            Player t = (Player) en;
            if (t.equals(shooter) && !selfDamage) continue;
            if (t.getGameMode() == GameMode.CREATIVE || t.getGameMode() == GameMode.SPECTATOR) continue;
            if (blocked(shooter, t.getLocation())) continue;

            double dist = t.getLocation().add(0, 1, 0).distance(loc);
            if (dist > dr) continue;

            double dmg = Math.max(1.0, (1.0 - dist / dr) * maxDmg);
            if (shooter != null) t.damage(dmg, shooter);
            else t.damage(dmg);

            if (fire && getConfig().getBoolean("fire-players", true)) {
                t.setFireTicks(getConfig().getInt("fire-players-ticks", 80));
            }

            Vector away = t.getLocation().toVector().subtract(loc.toVector());
            if (away.lengthSquared() > 1.0E-4) {
                t.setVelocity(t.getVelocity().add(away.normalize().multiply(0.6).setY(0.4)));
            }
        }
    }
}
