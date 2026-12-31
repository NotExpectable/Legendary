package gilded;

import java.util.*;
import org.bukkit.*;
import org.bukkit.damage.DamageType;
import org.bukkit.entity.*;
import org.bukkit.event.*;
import org.bukkit.event.block.Action;
import org.bukkit.event.entity.*;
import org.bukkit.event.inventory.ClickType;
import org.bukkit.event.inventory.CraftItemEvent;
import org.bukkit.event.player.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.SkullMeta;
import org.bukkit.util.Vector;

/** The haunted blade: normal weapon, or ability mode (sneak + swap hands). */
final class Thanatos implements Listener {
    private final GildedChains g;
    private final NamespacedKey key;
    private final Set<UUID> ability = new HashSet<>(), busy = new HashSet<>();
    private final Map<String, Long> cooldowns = new HashMap<>();
    private final Map<UUID, Long> borrowed = new HashMap<>(), dropped = new HashMap<>();
    private static final class Mark { int count; long until; }
    private final Map<String, Mark> marks = new HashMap<>(); // owner + target
    private final Map<UUID, List<LivingEntity>> risen = new HashMap<>();
    private final Map<UUID, Integer> risenStrike = new HashMap<>();
    private Player reaping; // set only while a Grave Mark bursts

    Thanatos(GildedChains g) {
        this.g = g;
        key = new NamespacedKey(g, "thanatos");
    }

    boolean is(ItemStack i) {
        return i != null && i.hasItemMeta() && i.getItemMeta().getPersistentDataContainer().has(key);
    }

    ItemStack item() {
        ItemStack i = new ItemStack(Material.NETHERITE_SWORD);
        i.editMeta(m -> {
            String head = "" + ChatColor.GREEN + ChatColor.BOLD, w = "" + ChatColor.WHITE;
            String grey = "" + ChatColor.DARK_GRAY, it = "" + ChatColor.GRAY + ChatColor.ITALIC;
            m.setDisplayName(head + "Thanatos");
            m.setLore(List.of(it + "Every cut it makes is made twice.", "",
                    head + "Ability Mode " + grey + "[Sneak + Swap Hands]",
                    w + "Phantom Edge " + grey + "[Left Click]", w + "Ghost Step " + grey + "[Right Click]",
                    w + "Thousand Echoes " + grey + "[Sneak + Left Click]",
                    w + "Raise the Fallen " + grey + "[Sneak + Right Click]", "",
                    head + "Passives", w + "Unfinished Business", w + "Borrowed Time"));
            m.setItemModel(new NamespacedKey("gilded", "thanatos"));
            m.setUnbreakable(true);
            m.getPersistentDataContainer().set(key, org.bukkit.persistence.PersistentDataType.BYTE, (byte) 1);
            g.stamp(m);
        });
        return i;
    }

    void addRecipe() {
        Bukkit.removeRecipe(key);
        if (g.getConfig().getBoolean("thanatosCrafted")) return;
        ShapedRecipe r = new ShapedRecipe(key, item());
        r.shape("CKC", "LSL", "CKC");
        r.setIngredient('C', Material.CRYING_OBSIDIAN);
        r.setIngredient('K', Material.WITHER_SKELETON_SKULL);
        r.setIngredient('L', Material.SOUL_LANTERN);
        r.setIngredient('S', Material.NETHERITE_SWORD);
        Bukkit.addRecipe(r);
    }

    void clear() {
        cooldowns.clear();
        marks.clear();
        risen.clear();
        ability.clear();
    }

    private boolean has(Player p) { return Arrays.stream(p.getInventory().getContents()).anyMatch(this::is); }

    private boolean holds(Player p) { return is(p.getInventory().getItemInMainHand()); }

    private boolean casting(Player p) { return holds(p) && ability.contains(p.getUniqueId()); }

    @EventHandler public void craft(CraftItemEvent e) {
        if (!is(e.getRecipe().getResult())) return;
        if (g.getConfig().getBoolean("thanatosCrafted") || !e.getCursor().isEmpty()
                || (e.getClick() != ClickType.LEFT && e.getClick() != ClickType.RIGHT)) {
            e.setCancelled(true);
            return;
        }
        g.getConfig().set("thanatosCrafted", true);
        g.saveConfig();
        Bukkit.getScheduler().runTask(g, () -> Bukkit.removeRecipe(key));
        Bukkit.broadcastMessage(ChatColor.GREEN + e.getWhoClicked().getName() + " has awakened Thanatos...");
        for (Player p : Bukkit.getOnlinePlayers()) sound(p.getLocation(), "entity.wither.spawn", 0.5f, 0.6f);
    }

    // ---- input ----
    @EventHandler public void swap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        if (!holds(p) || !p.isSneaking() || g.aegis.isStunned(p)) return;
        e.setCancelled(true);
        boolean on = ability.add(p.getUniqueId());
        if (!on) ability.remove(p.getUniqueId());
        sound(p.getLocation(), on ? "block.sculk_shrieker.shriek" : "block.soul_sand.break", 0.7f, on ? 1.4f : 0.7f);
        soul(p.getLocation().add(0, 1, 0), 30, 0.5);
    }

    @EventHandler public void use(PlayerInteractEvent e) {
        Player p = e.getPlayer();
        if (e.getHand() != EquipmentSlot.HAND || e.getAction() == Action.PHYSICAL || !casting(p)
                || g.aegis.isStunned(p)) return;
        e.setCancelled(true);
        if (e.getAction().isRightClick()) right(p);
        else if (System.currentTimeMillis() - dropped.getOrDefault(p.getUniqueId(), 0L) > 100) left(p);
    }

    @EventHandler public void useOn(PlayerInteractEntityEvent e) {
        if (e.getHand() != EquipmentSlot.HAND || !casting(e.getPlayer()) || g.aegis.isStunned(e.getPlayer())) return;
        e.setCancelled(true);
        right(e.getPlayer());
    }

    @EventHandler public void drop(PlayerDropItemEvent e) {
        dropped.put(e.getPlayer().getUniqueId(), System.currentTimeMillis());
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void melee(EntityDamageByEntityEvent e) {
        if (g.dealing || !(e.getDamager() instanceof Player p) || !(e.getEntity() instanceof LivingEntity v)
                || e.getCause() != EntityDamageEvent.DamageCause.ENTITY_ATTACK || !holds(p)) return;
        if (ability.contains(p.getUniqueId())) {
            e.setCancelled(true);
            left(p);
            return;
        }
        risenCopy(p);
        if (borrowed.getOrDefault(p.getUniqueId(), 0L) > System.currentTimeMillis()) {
            double amount = e.getDamage() * 0.3;
            Bukkit.getScheduler().runTaskLater(g, () -> {
                if (v.isDead() || !p.isOnline()) return;
                slashLook(p.getEyeLocation(), p.getEyeLocation().getDirection(), 2.5f);
                g.strike(v, p, amount, DamageType.PLAYER_ATTACK);
            }, 10);
        }
    }

    // ---- Borrowed Time ----
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void borrowedTime(EntityDamageEvent e) {
        if (!(e.getEntity() instanceof Player p) || !has(p)) return;
        long now = System.currentTimeMillis();
        if (borrowed.getOrDefault(p.getUniqueId(), 0L) > now) {
            e.setDamage(e.getDamage() * 0.7);
        } else if (p.getHealth() - e.getFinalDamage() <= 8 && p.getHealth() > e.getFinalDamage()
                && ready(p, "borrowed")) {
            start(p, "borrowed", 120);
            borrowed.put(p.getUniqueId(), now + 5000);
            sound(p.getLocation(), "entity.warden.heartbeat", 2, 0.8f);
            sound(p.getLocation(), "particle.soul_escape", 3, 0.6f);
            g.every(t -> {
                soul(p.getLocation().add(0, 1, 0), 4, 0.4);
                return t < 100 && p.isOnline() && !p.isDead();
            });
        }
    }

    @EventHandler(priority = EventPriority.HIGHEST)
    public void death(PlayerDeathEvent e) {
        if (reaping != null) e.setDeathMessage(e.getEntity().getName() + " was claimed by " + reaping.getName()
                + "'s " + ChatColor.GREEN + "[Thanatos]" + ChatColor.RESET + ".");
    }

    // ---- cooldowns and display ----
    private boolean ready(Player p, String move) {
        return cooldowns.getOrDefault(p.getUniqueId() + move, 0L) <= System.currentTimeMillis();
    }

    private void start(Player p, String move, int seconds) {
        cooldowns.put(p.getUniqueId() + move, System.currentTimeMillis() + seconds * 1000L);
    }

    private String time(Player p, String move) {
        long ms = cooldowns.getOrDefault(p.getUniqueId() + move, 0L) - System.currentTimeMillis();
        return ChatColor.WHITE + " " + (ms <= 0 ? "Ready" : (ms + 999) / 1000 + "s") + "  " + ChatColor.GREEN;
    }

    void tick(int t) {
        if (t % 5 != 0) return;
        for (Player p : Bukkit.getOnlinePlayers()) {
            if (!casting(p)) continue;
            p.sendActionBar(net.kyori.adventure.text.Component.text(ChatColor.GREEN + "Edge" + time(p, "edge")
                    + "Step" + time(p, "step") + "Echoes" + time(p, "echoes") + "Fallen" + time(p, "fallen")));
            if (!p.isInvisible()) soul(p.getLocation().add(0, 0.2, 0), 2, 0.35);
        }
    }

    // ---- helpers ----
    private void sound(Location l, String s, float volume, float pitch) {
        l.getWorld().playSound(l, s, volume, pitch);
    }

    private void soul(Location l, int n, double spread) {
        l.getWorld().spawnParticle(Particle.SOUL_FIRE_FLAME, l, n, spread, spread, spread, 0.01);
        l.getWorld().spawnParticle(Particle.DUST, l, n, spread, spread, spread,
                new Particle.DustOptions(Color.fromRGB(200, 255, 225), 0.8f));
    }

    private void slashLook(Location eye, Vector dir, float size) {
        g.fx.slash(eye.clone().add(dir.clone().multiply(2)), dir, size, (float) ((Math.random() - 0.5) * 1.6));
        sound(eye, "entity.player.attack.sweep", 1, 0.7f);
        sound(eye, "entity.vex.charge", 0.6f, 0.7f);
    }

    /** Hits everything in a wide arc in front of the origin. */
    private Set<LivingEntity> arc(Player p, Location eye, Vector dir, double damage) {
        slashLook(eye, dir, 4.5f);
        Set<LivingEntity> hit = new HashSet<>();
        for (LivingEntity e : eye.getNearbyLivingEntities(5)) {
            if (e == p || e instanceof ArmorStand) continue;
            Vector to = e.getLocation().add(0, e.getHeight() / 2, 0).toVector().subtract(eye.toVector());
            if (to.length() > 5 || (to.length() > 1.2 && to.normalize().dot(dir) < 0.45)) continue;
            g.strike(e, p, damage, DamageType.PLAYER_ATTACK);
            hit.add(e);
        }
        return hit;
    }

    /** A see-through copy of the wielder: floating head, ribs and blade. */
    private ArmorStand spirit(Player p, Location at) {
        ItemStack head = new ItemStack(Material.PLAYER_HEAD);
        head.editMeta(SkullMeta.class, m -> m.setOwningPlayer(p));
        ArmorStand stand = at.getWorld().spawn(at, ArmorStand.class, a -> {
            a.setInvisible(true);
            a.setMarker(true);
            a.setPersistent(false);
            a.getEquipment().setHelmet(head);
            a.getEquipment().setChestplate(new ItemStack(Material.CHAINMAIL_CHESTPLATE));
            a.getEquipment().setItemInMainHand(item());
        });
        soul(at.clone().add(0, 1, 0), 25, 0.35);
        sound(at, "particle.soul_escape", 2, 1.2f);
        return stand;
    }

    private void mark(Player p, LivingEntity v) {
        long now = System.currentTimeMillis();
        Mark m = marks.computeIfAbsent("" + p.getUniqueId() + v.getUniqueId(), k -> new Mark());
        if (m.until < now) m.count = 0;
        m.count++;
        m.until = now + 8000;
        soul(v.getLocation().add(0, v.getHeight() + 0.4, 0), 6 * m.count, 0.15);
        sound(v.getLocation(), "block.soul_sand.place", 1, 0.6f);
        if (m.count < 3) return;
        m.count = 0;
        m.until = 0;
        g.fx.slash(v.getLocation().add(0, 1, 0), p.getEyeLocation().getDirection(), 4, 0.8f);
        g.fx.slash(v.getLocation().add(0, 1, 0), p.getEyeLocation().getDirection(), 4, -0.8f);
        sound(v.getLocation(), "entity.wither.break_block", 0.8f, 0.6f);
        reaping = p;
        g.hurt(v, p, 4);
        reaping = null;
        p.setHealth(Math.min(p.getAttribute(org.bukkit.attribute.Attribute.MAX_HEALTH).getValue(), p.getHealth() + 2));
    }

    // ---- abilities ----
    private void left(Player p) {
        if (busy.contains(p.getUniqueId())) return;
        if (p.isSneaking()) echoes(p);
        else edge(p);
    }

    private void right(Player p) {
        if (busy.contains(p.getUniqueId())) return;
        if (p.isSneaking()) raise(p);
        else step(p);
    }

    private void edge(Player p) {
        if (!ready(p, "edge")) return;
        start(p, "edge", 4);
        Location eye = p.getEyeLocation(), feet = p.getLocation();
        Vector dir = eye.getDirection();
        Set<LivingEntity> first = arc(p, eye, dir, 8);
        risenCopy(p);
        ArmorStand echo = spirit(p, feet);
        g.every(t -> {
            if (t < 10) {
                soul(feet.clone().add(0, 1, 0), 2, 0.3);
                return true;
            }
            if (p.isOnline() && !p.isDead() && p.getWorld() == eye.getWorld())
                for (LivingEntity v : arc(p, eye, dir, 6)) if (first.contains(v) && !v.isDead()) mark(p, v);
            echo.remove();
            return false;
        });
    }

    private void cut(Player p, Location at, Set<LivingEntity> hit) {
        for (LivingEntity e : at.getNearbyLivingEntities(2))
            if (e != p && !(e instanceof ArmorStand) && hit.add(e)) g.strike(e, p, 6, DamageType.PLAYER_ATTACK);
    }

    private void step(Player p) {
        if (!ready(p, "step")) return;
        start(p, "step", 14);
        busy.add(p.getUniqueId());
        Vector dir = p.getEyeLocation().getDirection().setY(0);
        if (dir.lengthSquared() < 0.01) dir = new Vector(1, 0, 0);
        dir.normalize();
        Vector push = dir.clone().multiply(1.8).setY(0.15);
        List<Location> path = new ArrayList<>();
        path.add(p.getLocation());
        Set<LivingEntity> first = new HashSet<>(), second = new HashSet<>();
        ArmorStand echo = spirit(p, p.getLocation());
        sound(p.getLocation(), "entity.wither.shoot", 0.7f, 1.6f);
        g.every(t -> {
            if (!p.isOnline() || p.isDead()) { echo.remove(); busy.remove(p.getUniqueId()); return false; }
            if (t < 7) {
                p.setVelocity(push);
                path.add(p.getLocation());
                cut(p, p.getLocation(), first);
                soul(p.getLocation().add(0, 1, 0), 10, 0.3);
                if (t % 2 == 0) g.fx.slash(p.getLocation().add(0, 1, 0), push.clone().normalize(), 3, t * 0.7f);
                return true;
            }
            if (t == 7) busy.remove(p.getUniqueId());
            if (t < 16) return true;
            int i = (t - 16) * 2;
            if (i < path.size() && echo.getWorld() == path.get(i).getWorld()) {
                echo.teleport(path.get(i));
                cut(p, path.get(i), second);
                soul(path.get(i).clone().add(0, 1, 0), 14, 0.3);
                sound(path.get(i), "entity.player.attack.sweep", 0.8f, 0.6f);
                return true;
            }
            echo.remove();
            for (LivingEntity v : second) if (first.contains(v) && !v.isDead()) mark(p, v);
            return false;
        });
    }

    private void echoes(Player p) {
        if (!ready(p, "echoes")) return;
        start(p, "echoes", 35);
        busy.add(p.getUniqueId());
        sound(p.getLocation(), "block.sculk_shrieker.shriek", 1, 0.8f);
        g.every(t -> {
            if (!p.isOnline() || p.isDead() || t >= 30) { busy.remove(p.getUniqueId()); return false; }
            p.setVelocity(new Vector(0, Math.min(0, p.getVelocity().getY()), 0)); // rooted
            if (t % 3 == 0) {
                arc(p, p.getEyeLocation(), p.getEyeLocation().getDirection(), 2.4);
                if (t % 9 == 0) risenCopy(p);
            }
            return true;
        });
    }

    private void raise(Player p) {
        if (!ready(p, "fallen")) return;
        long now = System.currentTimeMillis();
        List<LivingEntity> targets = new ArrayList<>();
        for (LivingEntity e : p.getLocation().getNearbyLivingEntities(30)) {
            Mark m = marks.get("" + p.getUniqueId() + e.getUniqueId());
            if (m != null && m.count > 0 && m.until > now) targets.add(e);
        }
        if (targets.isEmpty()) {
            p.sendMessage(ChatColor.GRAY + "No Grave Marks answer you.");
            return;
        }
        start(p, "fallen", 75);
        risen.put(p.getUniqueId(), targets);
        sound(p.getLocation(), "entity.wither.ambient", 1.5f, 0.6f);
        List<ArmorStand> stands = new ArrayList<>();
        for (LivingEntity e : targets) stands.add(spirit(p, e.getLocation().add(1.5, 0, 0)));
        g.every(t -> {
            for (int i = 0; i < stands.size(); i++) {
                LivingEntity e = targets.get(i);
                ArmorStand s = stands.get(i);
                if (e.isDead() || !e.isValid()) { s.setVisibleByDefault(false); continue; }
                double a = t * 0.08 + i;
                Location at = e.getLocation().add(Math.cos(a) * 1.6, 0.2, Math.sin(a) * 1.6);
                at.setDirection(e.getLocation().toVector().subtract(at.toVector()));
                s.teleport(at);
                if (t % 4 == 0) soul(at.add(0, 0.6, 0), 3, 0.2);
            }
            if (t < 200 && p.isOnline() && !p.isDead()) return true;
            stands.forEach(ArmorStand::remove);
            risen.remove(p.getUniqueId());
            return false;
        });
    }

    /** Risen spirits copy a slash, at most twice a second. */
    private void risenCopy(Player p) {
        List<LivingEntity> targets = risen.get(p.getUniqueId());
        if (targets == null || Bukkit.getCurrentTick() - risenStrike.getOrDefault(p.getUniqueId(), 0) < 10) return;
        risenStrike.put(p.getUniqueId(), Bukkit.getCurrentTick());
        Bukkit.getScheduler().runTaskLater(g, () -> {
            for (LivingEntity e : targets) {
                if (e.isDead() || !e.isValid() || !p.isOnline()) continue;
                g.fx.slash(e.getLocation().add(0, 1, 0), p.getEyeLocation().getDirection(), 3, -0.5f);
                g.strike(e, p, 4, DamageType.PLAYER_ATTACK);
            }
        }, 4);
    }
}
