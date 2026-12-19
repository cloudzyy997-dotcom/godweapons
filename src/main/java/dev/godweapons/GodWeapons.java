package dev.godweapons;

import com.google.common.collect.Multimap;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.minimessage.MiniMessage;
import net.kyori.adventure.title.Title;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.block.Block;
import org.bukkit.attribute.AttributeModifier;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.*;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.scheduler.BukkitRunnable;
import org.bukkit.util.RayTraceResult;
import org.bukkit.util.Transformation;
import org.bukkit.util.Vector;
import org.joml.AxisAngle4f;
import org.joml.Quaternionf;
import org.joml.Vector3f;

import java.util.*;

/**
 * GodWeapons - /godweapons menu with the God Spear, God Mace and God Sword.
 *
 * CONTROLS
 *  God Spear : passive (Lunge scales with kills, every 3rd hit = Frozen Prison)
 *  God Mace  : Right-click = Time Stop (5 kills)
 *              Shift + Right-click = Divine Dash (20 kills)
 *              F (swap hand) = Heaven's Wrath (30 kills)
 *  God Sword : Right-click = Giant Spinning Sword (1 kill)
 *              F (swap hand) = Heaven's Wrath smash (2 kills)
 */
public final class GodWeapons extends JavaPlugin implements Listener, CommandExecutor {

    // ------------------------------------------------------------------
    // Damage calibration.
    // These are RAW damage values chosen so that a victim wearing full,
    // max-enchanted netherite (armor 20, toughness 12, Protection IV on
    // all pieces, no potion effects) takes exactly 8 hearts / 4 hearts
    // after armor + enchantment reduction. Tweak here if you like.
    // ------------------------------------------------------------------
    static final double RAW_8_HEARTS = 63.0;   // -> 16 damage vs maxed netherite
    static final double RAW_4_HEARTS = 41.7;   // ->  8 damage vs maxed netherite
    static final double BONUS_ATTACK_DAMAGE = 2.0;

    enum WType { SPEAR, MACE, SWORD }

    NamespacedKey keyType, keyKills, keyReach, keyBonusDmg, keyAtkSpeed;
    final Map<UUID, Long> frozenPlayers = new HashMap<>();
    final Set<UUID> frozenMobs = new HashSet<>();
    final Map<UUID, Integer> spearHits = new HashMap<>();
    final Map<String, Long> cooldowns = new HashMap<>();
    final Set<Entity> tempEntities = new HashSet<>();
    static final MiniMessage MM = MiniMessage.miniMessage();

    static final class MenuHolder implements InventoryHolder {
        @Override public Inventory getInventory() { return null; }
    }

    // ------------------------------------------------------------------
    // Lifecycle
    // ------------------------------------------------------------------
    @Override
    public void onEnable() {
        keyType = new NamespacedKey(this, "godweapon");
        keyKills = new NamespacedKey(this, "kills");
        keyReach = new NamespacedKey(this, "lunge_reach");
        keyBonusDmg = new NamespacedKey(this, "bonus_damage");
        keyAtkSpeed = new NamespacedKey(this, "sword_attack_speed");
        getServer().getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("godweapons")).setExecutor(this);
        if (getCommand("maxlevel") != null) getCommand("maxlevel").setExecutor(this);
        if (spearMaterial() == Material.NETHERITE_SWORD) {
            getLogger().warning("NETHERITE_SPEAR not found - this server is older than 1.21.11. Using a sword as the spear.");
        }
    }

    @Override
    public void onDisable() {
        for (Entity e : tempEntities) if (e.isValid()) e.remove();
        tempEntities.clear();
        for (UUID id : frozenMobs) {
            Entity e = Bukkit.getEntity(id);
            if (e instanceof Mob m) m.setAI(true);
        }
        frozenMobs.clear();
    }

    // ------------------------------------------------------------------
    // Helpers
    // ------------------------------------------------------------------
    static Component c(String s) { return MM.deserialize("<!italic>" + s); }

    Material spearMaterial() {
        Material m = Material.matchMaterial("NETHERITE_SPEAR");
        return m != null ? m : Material.NETHERITE_SWORD;
    }

    Enchantment ench(String key) { return Registry.ENCHANTMENT.get(NamespacedKey.minecraft(key)); }

    WType typeOf(ItemStack it) {
        if (it == null || !it.hasItemMeta()) return null;
        String s = it.getItemMeta().getPersistentDataContainer().get(keyType, PersistentDataType.STRING);
        if (s == null) return null;
        try { return WType.valueOf(s); } catch (IllegalArgumentException e) { return null; }
    }

    int kills(ItemStack it) {
        Integer k = it.getItemMeta().getPersistentDataContainer().get(keyKills, PersistentDataType.INTEGER);
        return k == null ? 0 : k;
    }

    boolean ready(Player p, String key, int seconds) {
        long now = System.currentTimeMillis();
        String k = p.getUniqueId() + key;
        Long until = cooldowns.get(k);
        if (until != null && until > now) {
            p.sendActionBar(c("<red>On cooldown: " + ((until - now) / 1000 + 1) + "s"));
            return false;
        }
        cooldowns.put(k, now + seconds * 1000L);
        return true;
    }

    void locked(Player p, String ability, int needed, int have) {
        p.sendActionBar(c("<red>" + ability + " unlocks at " + needed + " kills <gray>(" + have + "/" + needed + ")"));
    }

    boolean isFrozen(Player p) {
        Long u = frozenPlayers.get(p.getUniqueId());
        if (u == null) return false;
        if (u <= System.currentTimeMillis()) { frozenPlayers.remove(p.getUniqueId()); return false; }
        return true;
    }

    /** Armor-calibrated ability damage (see RAW_* constants). */
    void hit(Player source, LivingEntity victim, double raw) {
        if (victim.equals(source) || victim.isDead() || victim instanceof ArmorStand) return;
        if (victim instanceof Player o && (o.getGameMode() == GameMode.SPECTATOR || o.getGameMode() == GameMode.CREATIVE)) return;
        victim.setNoDamageTicks(0);
        victim.damage(raw, source);
    }

    // ------------------------------------------------------------------
    // Item creation / refresh
    // ------------------------------------------------------------------
    ItemStack create(WType t) {
        Material mat = switch (t) {
            case SPEAR -> spearMaterial();
            case MACE -> Material.MACE;
            case SWORD -> Material.NETHERITE_AXE;
        };
        ItemStack item = new ItemStack(mat);
        item.editMeta(m -> {
            m.setUnbreakable(true);
            m.addItemFlags(ItemFlag.HIDE_UNBREAKABLE);
            m.getPersistentDataContainer().set(keyType, PersistentDataType.STRING, t.name());
            m.getPersistentDataContainer().set(keyKills, PersistentDataType.INTEGER, 0);
        });
        refresh(item);
        return item;
    }

    void setMod(ItemMeta m, Material mat, Attribute a, NamespacedKey key, double amt) {
        // adding a custom modifier replaces the item's default ones, so copy them first
        if (!m.hasAttributeModifiers()) {
            Multimap<Attribute, AttributeModifier> defs = mat.getDefaultAttributeModifiers(EquipmentSlot.HAND);
            for (Map.Entry<Attribute, AttributeModifier> en : defs.entries()) m.addAttributeModifier(en.getKey(), en.getValue());
        }
        Collection<AttributeModifier> ex = m.getAttributeModifiers(a);
        if (ex != null) for (AttributeModifier x : new ArrayList<>(ex)) if (x.getKey().equals(key)) m.removeAttributeModifier(a, x);
        if (amt != 0) m.addAttributeModifier(a, new AttributeModifier(key, amt, AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.MAINHAND));
    }

    String line(int kills, int need, String name, String how) {
        boolean ok = kills >= need;
        return (ok ? "<green>\u2714 " : "<dark_gray>\uD83D\uDD12 ") + (ok ? "<white>" : "<gray>") + name
                + " <dark_gray>[" + how + "] " + (ok ? "" : "<red>(" + need + " kills)");
    }

    void refresh(ItemStack item) {
        WType t = typeOf(item);
        if (t == null) return;
        int k = kills(item);
        Material mat = item.getType();
        item.editMeta(m -> {
            m.setItemModel(new NamespacedKey("godweapons", switch (t) {
                case SPEAR -> "god_spear";
                case MACE -> "god_mace";
                case SWORD -> "god_sword";
            }));
            List<Component> lore = new ArrayList<>();
            lore.add(c("<gray>Kills: <white>" + k));
            lore.add(Component.empty());
            switch (t) {
                case SPEAR -> {
                    m.displayName(c("<gradient:#7df9ff:#ffffff><bold>God Spear"));
                    int lvl = Math.min(5, k / 2);
                    Enchantment l = ench("lunge");
                    if (l != null) { m.removeEnchant(l); if (lvl > 0) m.addEnchant(l, lvl, true); }
                    setMod(m, mat, Attribute.ENTITY_INTERACTION_RANGE, keyReach, lvl);
                    setMod(m, mat, Attribute.ATTACK_DAMAGE, keyBonusDmg, BONUS_ATTACK_DAMAGE);
                    lore.add(c("<aqua>Lunge " + lvl + "/5 <gray>(+" + lvl + " block reach)"));
                    lore.add(c(lvl >= 5 ? "<gold>Max Lunge reached" : "<gray>Next Lunge level in <white>" + (2 - (k % 2)) + "<gray> kill(s)"));
                    lore.add(c("<aqua>Every 3rd hit: <white>Frozen Prison <gray>(3s)"));
                    lore.add(c("<gray>Unbreakable"));
                }
                case MACE -> {
                    m.displayName(c("<gradient:#ffd700:#ff8c00><bold>God Mace"));
                    int tier = k / 5;
                    Enchantment d = ench("density"), b = ench("breach");
                    if (d != null) { m.removeEnchant(d); if (tier > 0) m.addEnchant(d, Math.min(5, tier), true); }
                    if (b != null) { m.removeEnchant(b); if (tier > 0) m.addEnchant(b, Math.min(4, tier), true); }
                    setMod(m, mat, Attribute.ATTACK_DAMAGE, keyBonusDmg, BONUS_ATTACK_DAMAGE);
                    lore.add(c("<gold>Density " + Math.min(5, tier) + "/5  <gold>Breach " + Math.min(4, tier) + "/4"));
                    lore.add(c("<gray>Levels up every 5 kills"));
                    lore.add(Component.empty());
                    lore.add(c(line(k, 5, "Time Stop (10s)", "Right-click")));
                    lore.add(c(line(k, 20, "Divine Dash", "Shift + Right-click")));
                    lore.add(c(line(k, 30, "Heaven's Wrath", "F")));
                    lore.add(c("<gray>Unbreakable"));
                }
                case SWORD -> {
                    m.displayName(c("<gradient:#ff4d4d:#8b0000><bold>God Sword"));
                    setMod(m, mat, Attribute.ATTACK_DAMAGE, keyBonusDmg, BONUS_ATTACK_DAMAGE);
                    // force attack speed to exactly 1.6 (sword): player base 4.0 + (-2.4)
                    m.removeAttributeModifier(Attribute.ATTACK_SPEED);
                    m.addAttributeModifier(Attribute.ATTACK_SPEED, new AttributeModifier(
                            NamespacedKey.minecraft("base_attack_speed"), -2.4,
                            AttributeModifier.Operation.ADD_NUMBER, EquipmentSlotGroup.MAINHAND));
                    lore.add(c("<red>Axe-type: disables shields"));
                    lore.add(c("<gray>Every kill unlocks an ability"));
                    lore.add(Component.empty());
                    lore.add(c(line(k, 1, "Giant Spinning Sword", "Right-click")));
                    lore.add(c(line(k, 2, "Heaven's Wrath", "F")));
                    lore.add(c("<gray>Unbreakable"));
                }
            }
            m.lore(lore);
        });
    }

    // ------------------------------------------------------------------
    // Command + menu
    // ------------------------------------------------------------------
    @Override
    public boolean onCommand(CommandSender s, Command cmd, String label, String[] args) {
        if (cmd.getName().equalsIgnoreCase("maxlevel")) {
            if (!(s instanceof Player mp)) { s.sendMessage("Players only."); return true; }
            PlayerInventory pinv = mp.getInventory();
            int count = 0;
            for (int i = 0; i < pinv.getSize(); i++) {
                ItemStack it = pinv.getItem(i);
                WType t = typeOf(it);
                if (t == null) continue;
                int max = switch (t) { case SPEAR -> 10; case MACE -> 30; case SWORD -> 2; };
                int nk = Math.max(kills(it), max);
                it.editMeta(m -> m.getPersistentDataContainer().set(keyKills, PersistentDataType.INTEGER, nk));
                refresh(it);
                pinv.setItem(i, it);
                count++;
            }
            mp.updateInventory();
            mp.sendMessage(c(count == 0 ? "<red>You have no God Weapons in your inventory."
                    : "<gold>\u2726 Maxed out <white>" + count + "<gold> God Weapon(s)!"));
            return true;
        }
        if (!(s instanceof Player p)) { s.sendMessage("Players only."); return true; }
        Inventory inv = Bukkit.createInventory(new MenuHolder(), 27, c("<dark_purple><bold>God Weapons"));
        ItemStack filler = new ItemStack(Material.BLACK_STAINED_GLASS_PANE);
        filler.editMeta(m -> m.displayName(Component.empty()));
        for (int i = 0; i < 27; i++) inv.setItem(i, filler);
        inv.setItem(11, icon(WType.SPEAR));
        inv.setItem(13, icon(WType.MACE));
        inv.setItem(15, icon(WType.SWORD));
        p.openInventory(inv);
        return true;
    }

    ItemStack icon(WType t) {
        ItemStack it = create(t);
        it.editMeta(m -> {
            List<Component> l = new ArrayList<>(Objects.requireNonNull(m.lore()));
            l.add(Component.empty());
            l.add(c("<yellow>Click to receive"));
            m.lore(l);
        });
        return it;
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof MenuHolder)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        WType t = switch (e.getSlot()) { case 11 -> WType.SPEAR; case 13 -> WType.MACE; case 15 -> WType.SWORD; default -> null; };
        if (t == null) return;
        ItemStack item = create(t);
        Map<Integer, ItemStack> left = p.getInventory().addItem(item);
        left.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
        p.sendMessage(c("<gold>You received the <white>God " + t.name().charAt(0) + t.name().substring(1).toLowerCase() + "<gold>!"));
    }

    @EventHandler
    public void onMenuDrag(InventoryDragEvent e) {
        if (e.getView().getTopInventory().getHolder() instanceof MenuHolder) e.setCancelled(true);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        PlayerInventory inv = e.getPlayer().getInventory();
        for (int i = 0; i < inv.getSize(); i++) {
            ItemStack it = inv.getItem(i);
            if (typeOf(it) == null) continue;
            refresh(it);          // updates old weapons to the newest stats/models
            inv.setItem(i, it);
        }
    }

    // ------------------------------------------------------------------
    // Kills / progression
    // ------------------------------------------------------------------
    @EventHandler
    public void onKill(EntityDeathEvent e) {
        Player p = e.getEntity().getKiller();
        if (p == null) return;
        ItemStack it = p.getInventory().getItemInMainHand();
        WType t = typeOf(it);
        if (t == null) return;
        int old = kills(it), now = old + 1;
        it.editMeta(m -> m.getPersistentDataContainer().set(keyKills, PersistentDataType.INTEGER, now));
        refresh(it);
        p.getInventory().setItemInMainHand(it);

        List<String> msgs = new ArrayList<>();
        switch (t) {
            case SPEAR -> { if (now % 2 == 0 && now / 2 <= 5) msgs.add("Lunge level " + (now / 2) + "!"); }
            case MACE -> {
                if (now % 5 == 0 && now / 5 <= 5) msgs.add("Density " + Math.min(5, now / 5) + " / Breach " + Math.min(4, now / 5) + "!");
                if (now == 5) msgs.add("Unlocked: Time Stop (right-click)");
                if (now == 20) msgs.add("Unlocked: Divine Dash (shift + right-click)");
                if (now == 30) msgs.add("Unlocked: Heaven's Wrath (F)");
            }
            case SWORD -> {
                if (now == 1) msgs.add("Unlocked: Giant Spinning Sword (right-click)");
                if (now == 2) msgs.add("Unlocked: Heaven's Wrath (F)");
            }
        }
        for (String s : msgs) {
            p.sendMessage(c("<gold>\u2726 " + s));
            p.playSound(p.getLocation(), Sound.UI_TOAST_CHALLENGE_COMPLETE, 1f, 1f);
        }
    }

    // ------------------------------------------------------------------
    // Spear: every 3rd hit -> Frozen Prison
    // ------------------------------------------------------------------
    @EventHandler(ignoreCancelled = true)
    public void onHit(EntityDamageByEntityEvent e) {
        if (!(e.getDamager() instanceof Player p)) return;
        if (isFrozen(p)) { e.setCancelled(true); return; }
        if (!(e.getEntity() instanceof LivingEntity v)) return;
        if (typeOf(p.getInventory().getItemInMainHand()) != WType.SPEAR) return;
        int n = spearHits.merge(p.getUniqueId(), 1, Integer::sum);
        if (n % 3 == 0) {
            freeze(v, 60, true);
            p.playSound(p.getLocation(), Sound.BLOCK_GLASS_BREAK, 1f, 0.6f);
        }
    }

    void freeze(LivingEntity v, int ticks, boolean ice) {
        if (v instanceof ArmorStand) return;
        if (v instanceof Player pl) {
            long until = System.currentTimeMillis() + ticks * 50L;
            frozenPlayers.merge(pl.getUniqueId(), until, Math::max);
        } else if (v instanceof Mob mob && mob.hasAI() && frozenMobs.add(mob.getUniqueId())) {
            mob.setAI(false);
            new BukkitRunnable() {
                @Override public void run() {
                    frozenMobs.remove(mob.getUniqueId());
                    if (mob.isValid()) mob.setAI(true);
                }
            }.runTaskLater(this, ticks);
        }
        if (!ice) return;

        v.setFreezeTicks(Math.min(v.getMaxFreezeTicks() - 5, ticks));
        double w = v.getWidth() + 0.5, h = v.getHeight() + 0.4;
        BlockDisplay shell = v.getWorld().spawn(v.getLocation(), BlockDisplay.class, d -> {
            d.setBlock(Material.ICE.createBlockData());
            d.setPersistent(false);
            d.setTransformation(new Transformation(
                    new Vector3f((float) (-w / 2), -0.1f, (float) (-w / 2)),
                    new AxisAngle4f(), new Vector3f((float) w, (float) h, (float) w), new AxisAngle4f()));
        });
        tempEntities.add(shell);
        v.getWorld().spawnParticle(Particle.SNOWFLAKE, v.getLocation().add(0, 1, 0), 40, 0.5, 0.8, 0.5, 0.02);
        new BukkitRunnable() {
            @Override public void run() {
                tempEntities.remove(shell);
                if (shell.isValid()) shell.remove();
                if (v.isValid()) v.setFreezeTicks(0);
            }
        }.runTaskLater(this, ticks);
    }

    // frozen players: no moving / jumping / acting (but they CAN be hit)
    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        if (!isFrozen(e.getPlayer())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        to.setX(from.getX());
        to.setZ(from.getZ());
        if (to.getY() > from.getY()) to.setY(from.getY());
    }

    @EventHandler public void onFrozenBreak(BlockBreakEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenPlace(BlockPlaceEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }

    // ------------------------------------------------------------------
    // Ability triggers
    // ------------------------------------------------------------------
    @EventHandler
    public void onInteract(PlayerInteractEvent e) {
        if (e.getHand() != EquipmentSlot.HAND) return;
        if (e.getAction() != Action.RIGHT_CLICK_AIR && e.getAction() != Action.RIGHT_CLICK_BLOCK) return;
        Player p = e.getPlayer();
        ItemStack it = p.getInventory().getItemInMainHand();
        WType t = typeOf(it);
        if (t == null) return;
        if (isFrozen(p)) { e.setCancelled(true); return; }
        int k = kills(it);

        if (t == WType.MACE) {
            e.setCancelled(true);
            if (p.isSneaking()) {
                if (k < 20) locked(p, "Divine Dash", 20, k);
                else if (ready(p, "dash", 8)) divineDash(p);
            } else {
                if (k < 5) locked(p, "Time Stop", 5, k);
                else if (ready(p, "timestop", 60)) timeStop(p);
            }
        } else if (t == WType.SWORD) {
            e.setCancelled(true); // no log stripping
            if (k < 1) locked(p, "Giant Spinning Sword", 1, k);
            else if (ready(p, "spin", 15)) spin(p);
        }
    }

    @EventHandler
    public void onSwap(PlayerSwapHandItemsEvent e) {
        Player p = e.getPlayer();
        ItemStack it = e.getOffHandItem(); // the item that was in the main hand
        WType t = typeOf(it);
        if (t == null || t == WType.SPEAR) return;
        e.setCancelled(true);
        if (isFrozen(p)) return;
        int k = kills(it);
        if (t == WType.MACE) {
            if (k < 30) locked(p, "Heaven's Wrath", 30, k);
            else if (ready(p, "wrath", 45)) heavensWrath(p);
        } else {
            if (k < 2) locked(p, "Heaven's Wrath", 2, k);
            else if (ready(p, "wrath", 45)) heavensWrath(p);
        }
    }

    // ------------------------------------------------------------------
    // Mace: Time Stop
    // ------------------------------------------------------------------
    void timeStop(Player p) {
        final int ticks = 200; // 10 seconds
        for (Entity en : p.getNearbyEntities(60, 60, 60)) {
            if (en instanceof LivingEntity le) {
                freeze(le, ticks, false);
                if (le instanceof Player o) {
                    o.showTitle(Title.title(c("<gray><bold>TIME STOPPED"), Component.empty()));
                }
            } else if (en instanceof Projectile pr) {
                Vector vel = pr.getVelocity();
                pr.setGravity(false);
                pr.setVelocity(new Vector(0, 0, 0));
                new BukkitRunnable() {
                    @Override public void run() {
                        if (!pr.isValid()) return;
                        pr.setGravity(true);
                        pr.setVelocity(vel);
                    }
                }.runTaskLater(this, ticks);
            }
        }
        p.getWorld().playSound(p.getLocation(), Sound.BLOCK_BEACON_DEACTIVATE, 3f, 0.5f);
        p.showTitle(Title.title(c("<gold><bold>ZA WARUDO"), c("<gray>Time stopped for 10 seconds")));
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (t++ >= ticks || !p.isOnline()) { cancel(); return; }
                if (t % 4 == 0) p.getWorld().spawnParticle(Particle.ENCHANT, p.getLocation().add(0, 1, 0), 20, 1.5, 1, 1.5, 0.5);
            }
        }.runTaskTimer(this, 0, 1);
    }

    // ------------------------------------------------------------------
    // Mace: Divine Dash (~10 blocks)
    // ------------------------------------------------------------------
    void divineDash(Player p) {
        Vector dir = p.getLocation().getDirection().clone();
        dir.setY(dir.getY() * 0.3);
        dir.normalize();
        p.getWorld().playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_FLAP, 1.5f, 1.5f);
        new BukkitRunnable() {
            int i = 0;
            @Override public void run() {
                if (!p.isOnline() || p.isDead() || i++ >= 5) { cancel(); return; }
                Location from = p.getLocation();
                Location eye = from.clone().add(0, 1, 0);
                RayTraceResult r = p.getWorld().rayTraceBlocks(eye, dir, 2.0, FluidCollisionMode.NEVER, true);
                double step = 2.0;
                if (r != null) step = Math.max(0, eye.toVector().distance(r.getHitPosition()) - 0.7);
                if (step < 0.3) { cancel(); return; }
                Location to = from.clone().add(dir.clone().multiply(step));
                if (!to.getBlock().isPassable() || !to.clone().add(0, 1, 0).getBlock().isPassable()) { cancel(); return; }
                p.getWorld().spawnParticle(Particle.CLOUD, from.clone().add(0, 1, 0), 15, 0.3, 0.5, 0.3, 0.05);
                p.teleport(to);
                p.setFallDistance(0);
                p.setVelocity(new Vector(0, 0, 0));
            }
        }.runTaskTimer(this, 0, 1);
    }

    // ------------------------------------------------------------------
    // Sword: Giant Spinning Sword
    // ------------------------------------------------------------------
    void spin(Player p) {
        final double length = 6.0;
        final int duration = 80;
        final double speed = 0.45; // radians per tick
        final Map<UUID, Integer> lastHit = new HashMap<>();
        ItemDisplay d = p.getWorld().spawn(p.getLocation().add(0, 1, 0), ItemDisplay.class, x -> {
            x.setItemStack(new ItemStack(Material.NETHERITE_SWORD));
            x.setPersistent(false);
            x.setTeleportDuration(1);
            x.setInterpolationDuration(1);
            x.setInterpolationDelay(0);
        });
        tempEntities.add(d);
        p.getWorld().playSound(p.getLocation(), Sound.ITEM_TRIDENT_RIPTIDE_3, 2f, 0.7f);

        new BukkitRunnable() {
            int t = 0;
            double a = p.getLocation().getYaw() * Math.PI / 180.0;
            @Override public void run() {
                if (!p.isOnline() || p.isDead() || t++ >= duration) {
                    tempEntities.remove(d);
                    if (d.isValid()) d.remove();
                    cancel();
                    return;
                }
                a += speed;
                Location center = p.getLocation().add(0, 1, 0);
                d.teleport(center);

                Quaternionf rot = new Quaternionf().rotateY((float) a).rotateX((float) Math.toRadians(-90)).rotateZ((float) Math.toRadians(-45));
                Vector3f tr = new Vector3f((float) (Math.sin(a) * length / 2), 0f, (float) (Math.cos(a) * length / 2));
                d.setTransformation(new Transformation(tr, rot, new Vector3f(4.5f, 4.5f, 4.5f), new Quaternionf()));

                if (t % 3 == 0) {
                    Location tip = center.clone().add(Math.sin(a) * length, 0, Math.cos(a) * length);
                    p.getWorld().spawnParticle(Particle.SWEEP_ATTACK, tip, 1);
                }
                for (Entity en : p.getNearbyEntities(length, 2.5, length)) {
                    if (!(en instanceof LivingEntity le)) continue;
                    Vector rel = le.getLocation().toVector().subtract(p.getLocation().toVector());
                    double dist = Math.hypot(rel.getX(), rel.getZ());
                    if (dist > length) continue;
                    double ang = Math.atan2(rel.getX(), rel.getZ());
                    double diff = Math.atan2(Math.sin(ang - a), Math.cos(ang - a));
                    if (Math.abs(diff) > 0.6 && dist > 1.2) continue;
                    Integer last = lastHit.get(le.getUniqueId());
                    if (last != null && t - last < 12) continue;
                    lastHit.put(le.getUniqueId(), t);
                    hit(p, le, RAW_4_HEARTS);
                    p.getWorld().playSound(le.getLocation(), Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1f, 0.8f);
                }
            }
        }.runTaskTimer(this, 0, 1);
    }

    // ------------------------------------------------------------------
    // Heaven's Wrath (mace 30 kills / sword 2nd ability)
    // Flying blocks are visual BlockDisplay entities -> nothing is destroyed.
    // ------------------------------------------------------------------
    void heavensWrath(Player p) {
        World w = p.getWorld();
        Location c0 = p.getLocation();
        Random rnd = new Random();
        final int n = 22;
        List<BlockDisplay> ds = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            int bx = c0.getBlockX() + rnd.nextInt(9) - 4, bz = c0.getBlockZ() + rnd.nextInt(9) - 4;
            Block b = w.getHighestBlockAt(bx, bz);
            Material m = (b.getType().isAir() || b.isLiquid() || !b.getType().isBlock()) ? Material.STONE : b.getType();
            BlockDisplay bd = w.spawn(c0, BlockDisplay.class, x -> {
                x.setBlock(m.createBlockData());
                x.setPersistent(false);
                x.setTeleportDuration(1);
                x.setTransformation(new Transformation(new Vector3f(-0.35f, -0.35f, -0.35f),
                        new AxisAngle4f(), new Vector3f(0.7f, 0.7f, 0.7f), new AxisAngle4f()));
            });
            ds.add(bd);
            tempEntities.add(bd);
        }
        w.playSound(c0, Sound.ENTITY_WARDEN_SONIC_CHARGE, 3f, 0.8f);

        new BukkitRunnable() {
            int t = 0;
            final List<Vector> outward = new ArrayList<>();
            @Override public void run() {
                if (!p.isOnline()) { cleanup(); return; }
                Location pl = p.getLocation();
                if (t < 60) {
                    for (int i = 0; i < ds.size(); i++) {
                        double ang = t * 0.2 + i * (2 * Math.PI / ds.size());
                        double r = 2.5 + (i % 3) * 0.7;
                        double h = 1 + (i % 4) * 0.5 + Math.sin(t * 0.1 + i) * 0.3;
                        ds.get(i).teleport(pl.clone().add(Math.cos(ang) * r, h, Math.sin(ang) * r));
                    }
                } else if (t == 60) {
                    w.playSound(pl, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.6f);
                    w.playSound(pl, Sound.ENTITY_LIGHTNING_BOLT_THUNDER, 4f, 0.8f);
                    w.spawnParticle(Particle.EXPLOSION_EMITTER, pl.clone().add(0, 1, 0), 3, 1, 0.5, 1, 0);
                    for (Entity en : p.getNearbyEntities(8, 4, 8)) {
                        if (!(en instanceof LivingEntity le)) continue;
                        hit(p, le, RAW_8_HEARTS);
                        Vector kb = le.getLocation().toVector().subtract(pl.toVector()).setY(0);
                        if (kb.lengthSquared() > 0) kb.normalize();
                        le.setVelocity(kb.multiply(1.2).setY(0.6));
                    }
                    for (BlockDisplay bd : ds) {
                        Vector v = bd.getLocation().toVector().subtract(pl.toVector()).setY(0.3);
                        if (v.lengthSquared() == 0) v = new Vector(rnd.nextDouble() - 0.5, 0.3, rnd.nextDouble() - 0.5);
                        outward.add(v.normalize().multiply(0.9));
                    }
                } else if (t < 72) {
                    double radius = (t - 60) * 0.75;
                    for (int i = 0; i < 40; i++) {
                        double ang = i * Math.PI * 2 / 40;
                        w.spawnParticle(Particle.CLOUD, pl.clone().add(Math.cos(ang) * radius, 0.2, Math.sin(ang) * radius), 1, 0, 0, 0, 0);
                    }
                    for (int i = 0; i < ds.size(); i++) ds.get(i).teleport(ds.get(i).getLocation().add(outward.get(i)));
                } else { cleanup(); return; }
                t++;
            }
            void cleanup() {
                for (BlockDisplay bd : ds) { tempEntities.remove(bd); if (bd.isValid()) bd.remove(); }
                cancel();
            }
        }.runTaskTimer(this, 0, 1);
    }
}
