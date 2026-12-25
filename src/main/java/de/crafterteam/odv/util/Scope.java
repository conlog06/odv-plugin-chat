package de.crafterteam.odv.util;

import de.crafterteam.odv.OdvPlugin;
import de.crafterteam.odv.world.SpawnManager;
import net.kyori.adventure.text.Component;
import org.bukkit.Bukkit;
import org.bukkit.World;
import org.bukkit.attribute.Attribute;
import org.bukkit.command.CommandExecutor;
import org.bukkit.entity.Player;
import org.bukkit.entity.Projectile;
import org.bukkit.event.Event;
import org.bukkit.event.EventException;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockDropItemEvent;
import org.bukkit.event.block.BlockEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityEvent;
import org.bukkit.event.inventory.InventoryEvent;
import org.bukkit.event.inventory.InventoryInteractEvent;
import org.bukkit.event.player.AsyncPlayerPreLoginEvent;
import org.bukkit.event.player.PlayerEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.vehicle.VehicleEnterEvent;
import org.bukkit.event.vehicle.VehicleEvent;
import org.bukkit.event.world.WorldEvent;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.EventExecutor;
import org.bukkit.potion.PotionEffect;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.logging.Level;

/**
 * Gemeinsamer Server mit dem Turnier-Plugin: Meetup steuert sonst den ganzen Server (alle Spieler, alle Events).
 * Hier gilt es nur noch für seine <b>Mitglieder</b> – Spieler, die mit <code>/odv join</code> (oder vom Turnier)
 * beigetreten sind – und für seine eigenen Arena-Welten.
 * <p>
 * Der Trick: Beitreten und Verlassen sehen für den Rest des Plugins aus wie das Betreten und Verlassen des Servers
 * (eigene Join-/Quit-Events nur an die Meetup-Listener). So bleibt der Spielcode unverändert, und auf einem
 * eigenen Meetup-Server ist diese Klasse wirkungslos: dort sind alle Spieler Mitglieder.
 */
public final class Scope {
    private Scope() {}

    private record Handler(Listener listener, Method method, EventPriority priority, Class<? extends Event> type) {}

    private record Snapshot(ItemStack[] contents, double health, int food, int level, float exp) {}

    private static OdvPlugin plugin;
    private static final Set<UUID> members = new HashSet<>();
    /** Mitglieder, die den Server mitten in einer Runde verlassen haben – beim Wiederkommen gehören sie wieder dazu */
    private static final Set<UUID> quitAsMember = new HashSet<>();
    private static final Map<UUID, Snapshot> saved = new HashMap<>();
    private static final List<Handler> handlers = new ArrayList<>();

    public static boolean shared() {
        return TurnierHook.shared();
    }

    public static boolean has(Player p) {
        return !shared() || members.contains(p.getUniqueId());
    }

    /** Alle Spieler, für die Meetup zuständig ist – auf einem eigenen Server alle, sonst nur die Mitglieder. */
    public static Collection<? extends Player> players() {
        if (!shared()) return Bukkit.getOnlinePlayers();
        List<Player> list = new ArrayList<>();
        for (UUID id : members) {
            Player p = Bukkit.getPlayer(id);
            if (p != null) list.add(p);
        }
        return list;
    }

    public static void broadcast(Component message) {
        if (!shared()) {
            Bukkit.broadcast(message);
            return;
        }
        for (Player p : players()) p.sendMessage(message);
        Bukkit.getConsoleSender().sendMessage(message);
    }

    private static boolean ownWorld(World w) {
        return w != null && (SpawnManager.isOwnWorld(w.getName()) || w.equals(plugin.arena().getWorld()));
    }

    // ---------------------------------------------------------------- Events

    /** Gehört dieses Event zu Meetup? */
    private static boolean allows(Listener listener, Event e) {
        if (e instanceof AsyncPlayerPreLoginEvent) return true;   // Banns gelten für den ganzen Server
        if (e instanceof PlayerJoinEvent) return false;           // beigetreten wird mit /odv join
        // Einrichtung: die Meetup-Menüs (/odv, Setup, Host) und der Auswahlstab funktionieren auch ohne Beitritt
        if (e instanceof InventoryEvent ie && ownMenu(ie)) return true;
        if (listener instanceof de.crafterteam.odv.schematic.Wand && e instanceof org.bukkit.event.player.PlayerInteractEvent) return true;
        Player p = subject(e);
        if (p != null) return members.contains(p.getUniqueId());
        if (e instanceof EntityEvent ee) return ownWorld(ee.getEntity().getWorld());
        if (e instanceof BlockEvent be) return ownWorld(be.getBlock().getWorld());
        if (e instanceof WorldEvent we) return ownWorld(we.getWorld());
        if (e instanceof VehicleEvent ve) return ownWorld(ve.getVehicle().getWorld());
        return false;
    }

    /** Ist das geöffnete Menü eines von Meetup? */
    private static boolean ownMenu(InventoryEvent e) {
        org.bukkit.inventory.InventoryHolder holder = e.getView().getTopInventory().getHolder();
        return holder != null && holder.getClass().getClassLoader() == Scope.class.getClassLoader();
    }

    private static Player subject(Event e) {
        if (e instanceof PlayerEvent pe) return pe.getPlayer();
        if (e instanceof InventoryInteractEvent ie) return ie.getWhoClicked() instanceof Player p ? p : null;
        if (e instanceof InventoryEvent ie) return ie.getView().getPlayer() instanceof Player p ? p : null;
        if (e instanceof BlockBreakEvent b) return b.getPlayer();
        if (e instanceof BlockPlaceEvent b) return b.getPlayer();
        if (e instanceof BlockDropItemEvent b) return b.getPlayer();
        if (e instanceof EntityDamageByEntityEvent d) {
            if (d.getEntity() instanceof Player p) return p;
            if (d.getDamager() instanceof Player p) return p;
            if (d.getDamager() instanceof Projectile pr && pr.getShooter() instanceof Player p) return p;
            return null;
        }
        if (e instanceof EntityEvent ee) return ee.getEntity() instanceof Player p ? p : null;
        if (e instanceof VehicleEnterEvent v) return v.getEntered() instanceof Player p ? p : null;
        return null;
    }

    /** Listener anmelden: auf dem gemeinsamen Server läuft jeder Handler nur für Meetup-Mitglieder und -Welten. */
    public static void register(OdvPlugin owner, Listener listener) {
        plugin = owner;
        if (!shared()) {
            Bukkit.getPluginManager().registerEvents(listener, owner);
            return;
        }
        for (Class<?> c = listener.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                EventHandler eh = m.getAnnotation(EventHandler.class);
                if (eh == null || m.getParameterCount() != 1 || !Event.class.isAssignableFrom(m.getParameterTypes()[0])) continue;
                Class<? extends Event> type = m.getParameterTypes()[0].asSubclass(Event.class);
                m.setAccessible(true);
                handlers.add(new Handler(listener, m, eh.priority(), type));
                EventExecutor executor = (l, event) -> {
                    if (!type.isInstance(event) || !allows(l, event)) return;
                    invoke(l, m, event);
                };
                Bukkit.getPluginManager().registerEvent(type, listener, eh.priority(), executor, owner, eh.ignoreCancelled());
            }
        }
    }

    private static void invoke(Listener l, Method m, Event event) throws EventException {
        try {
            m.invoke(l, event);
        } catch (InvocationTargetException ex) {
            throw new EventException(ex.getCause());
        } catch (IllegalAccessException ex) {
            throw new EventException(ex);
        }
    }

    /** Eigenes Join-/Quit-Event nur an die Meetup-Listener (nicht an andere Plugins). */
    private static void dispatch(Event event) {
        List<Handler> list = new ArrayList<>();
        for (Handler h : handlers) if (h.type().isInstance(event)) list.add(h);
        list.sort(Comparator.comparing(Handler::priority));
        for (Handler h : list) {
            try {
                invoke(h.listener(), h.method(), event);
            } catch (EventException | RuntimeException ex) {
                plugin.getLogger().log(Level.WARNING, "Fehler beim Beitreten/Verlassen von Meetup", ex);
            }
        }
    }

    /** Einmal nach allen Listenern aufrufen: räumt beim echten Verlassen/Betreten des Servers auf. */
    public static void start(OdvPlugin owner) {
        plugin = owner;
        if (!shared()) return;
        Bukkit.getPluginManager().registerEvents(new Listener() {
            @EventHandler(priority = EventPriority.MONITOR)
            public void onQuit(PlayerQuitEvent e) {
                UUID id = e.getPlayer().getUniqueId();
                if (members.remove(id) && plugin.game().getState().isIngame() && plugin.game().isAlive(id)) quitAsMember.add(id);
                saved.remove(id);
            }

            @EventHandler(priority = EventPriority.MONITOR)
            public void onJoin(PlayerJoinEvent e) {
                Player p = e.getPlayer();
                boolean was = quitAsMember.remove(p.getUniqueId());
                if (!was && !ownWorld(p.getWorld())) return;
                // war beim Verlassen des Servers in einer Meetup-Runde
                Bukkit.getScheduler().runTask(plugin, () -> {
                    if (!p.isOnline()) return;
                    if (plugin.game().getState().isIngame()) {
                        join(p);
                    } else {
                        reset(p);
                        home(p);
                    }
                });
            }
        }, owner);
        owner.getLogger().info("Gemeinsamer Server mit dem Turnier-Plugin erkannt – Meetup gilt nur für Spieler, die mit /odv join beitreten.");
    }

    // ---------------------------------------------------------------- Beitreten / Verlassen

    public static void join(Player p) {
        if (!shared() || !members.add(p.getUniqueId())) return;
        Snapshot snapshot = saved.remove(p.getUniqueId());
        dispatch(new PlayerJoinEvent(p, (Component) null));
        if (snapshot != null && plugin.game().getState().isIngame() && plugin.game().isAlive(p)) {
            // mitten in der Runde kurz raus und wieder rein: Ausrüstung zurückgeben
            p.getInventory().setContents(snapshot.contents());
            p.setHealth(Math.min(snapshot.health(), maxHealth(p)));
            p.setFoodLevel(snapshot.food());
            p.setLevel(snapshot.level());
            p.setExp(snapshot.exp());
        }
    }

    /** Meetup verlassen: für das Plugin wie ein Verlassen des Servers; der Spieler kommt zurück in die Turnier-Lobby. */
    public static void leave(Player p) {
        if (!shared() || !members.contains(p.getUniqueId())) return;
        ItemStack[] contents = p.getInventory().getContents();
        Snapshot snapshot = new Snapshot(contents.clone(), p.getHealth(), p.getFoodLevel(), p.getLevel(), p.getExp());
        dispatch(new PlayerQuitEvent(p, (Component) null, PlayerQuitEvent.QuitReason.DISCONNECTED));
        members.remove(p.getUniqueId());
        // noch in der Runde (Wiederkommen möglich)? Dann die Ausrüstung aufheben.
        if (plugin.game().getState().isIngame() && plugin.game().isAlive(p)) saved.put(p.getUniqueId(), snapshot);
        reset(p);
        home(p);
    }

    /** Nach dem Rundenende: alle zurück in die Turnier-Lobby. */
    public static void leaveAll() {
        if (!shared()) return;
        for (Player p : new ArrayList<>(players())) leave(p);
        saved.clear();
        quitAsMember.clear();
    }

    private static double maxHealth(Player p) {
        var attribute = p.getAttribute(Attribute.MAX_HEALTH);
        return attribute == null ? 20 : attribute.getValue();
    }

    private static void reset(Player p) {
        p.closeInventory();
        plugin.game().releaseDisplay(p);
        p.getInventory().clear();
        p.getInventory().setArmorContents(null);
        for (PotionEffect effect : p.getActivePotionEffects()) p.removePotionEffect(effect.getType());
        p.setGameMode(Bukkit.getDefaultGameMode());
        p.setHealth(maxHealth(p));
        p.setFoodLevel(20);
        p.setFireTicks(0);
        p.setLevel(0);
        p.setExp(0);
        p.setAllowFlight(false);
        p.setFlying(false);
        p.setInvulnerable(false);
        p.setGlowing(false);
        p.setWalkSpeed(0.2f);
        p.setFlySpeed(0.1f);
        p.playerListName(null);
        p.setWorldBorder(null);
        p.setScoreboard(Bukkit.getScoreboardManager().getMainScoreboard());
        for (Player other : Bukkit.getOnlinePlayers()) {
            p.showPlayer(plugin, other);
            other.showPlayer(plugin, p);
        }
    }

    private static void home(Player p) {
        if (!TurnierHook.toLobby(p)) p.teleport(Bukkit.getWorlds().get(0).getSpawnLocation());
    }

    // ---------------------------------------------------------------- Befehle

    /** Befehle, die nur im Spiel Sinn ergeben */
    private static final Set<String> MEMBER_ONLY = Set.of("team", "practice", "szenarios", "backpack", "coords", "mod", "spec", "teamliste", "sc");

    /** Gemeinsamer Server: /odv join und /odv leave treten Meetup bei bzw. verlassen es; Spielbefehle nur für Mitglieder. */
    public static CommandExecutor guard(CommandExecutor inner) {
        return (sender, cmd, label, args) -> {
            if (shared() && sender instanceof Player p) {
                String name = cmd.getName().toLowerCase(Locale.ROOT);
                boolean member = members.contains(p.getUniqueId());
                if (name.equals("odv") && args.length > 0) {
                    String sub = args[0].toLowerCase(Locale.ROOT);
                    if (sub.equals("join") && !member) {
                        if (!p.hasPermission("odv.play")) {
                            p.sendMessage(Txt.c("§cDu darfst bei Meetup nicht mitspielen."));
                            return true;
                        }
                        join(p);
                        return true;
                    }
                    if ((sub.equals("leave") || sub.equals("verlassen") || sub.equals("quit")) && member) {
                        leave(p);
                        p.sendMessage(Txt.c("§7Du hast Meetup verlassen."));
                        return true;
                    }
                }
                if (!member && MEMBER_ONLY.contains(name)) {
                    p.sendMessage(Txt.c("§7Dafür musst du bei Meetup sein: §b/odv join"));
                    return true;
                }
            }
            return inner.onCommand(sender, cmd, label, args);
        };
    }
}
