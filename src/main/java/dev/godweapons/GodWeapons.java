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
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityDamageByEntityEvent;
import org.bukkit.event.entity.EntityDamageEvent;
import org.bukkit.event.entity.ProjectileLaunchEvent;
import org.bukkit.event.entity.EntityDeathEvent;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerDropItemEvent;
import org.bukkit.event.player.PlayerInteractEntityEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerVelocityEvent;
import org.bukkit.event.player.PlayerMoveEvent;
import org.bukkit.event.player.PlayerSwapHandItemsEvent;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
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
 *  God Mace  : Right-click = Temporal Stasis (5 kills)
 *              Shift + Right-click = Divine Dash (20 kills)
 *              F (swap hand) = Heaven's Wrath (30 kills)
 *  God Sword : Right-click = Giant Spinning Sword (1 kill)
 *              F (swap hand) = Sword Rain (2 kills)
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
    static final double RAW_6_HEARTS = 53.2;   // -> 12 damage vs maxed netherite (each falling sword)
    static final boolean LIGHTNING_ON_MOB_KILLS = false; // lightning always strikes when you kill a PLAYER
    static final int MACE_DEBUFF_TICKS = 100;  // Blindness III + Slowness III on every mace hit
    static final double BONUS_ATTACK_DAMAGE = 2.0;

    enum WType { SPEAR, MACE, SWORD }

    NamespacedKey keyType, keyKills, keyReach, keyBonusDmg, keyAtkSpeed;
    final Map<UUID, Long> frozenPlayers = new HashMap<>();
    final Set<UUID> frozenMobs = new HashSet<>();
    final Set<UUID> stopped = new HashSet<>();                 // entities caught in Temporal Stasis
    final Map<UUID, Double> pendingDmg = new HashMap<>();      // damage stored during stasis
    final Map<UUID, UUID> pendingBy = new HashMap<>();
    final Map<UUID, Integer> spearHits = new HashMap<>();
    final Map<String, Long> cooldowns = new HashMap<>();
    final Set<Entity> tempEntities = new HashSet<>();
    static final MiniMessage MM = MiniMessage.miniMessage();

    static final class MenuHolder implements InventoryHolder {
        int page = 0;
        Inventory inv;
        @Override public Inventory getInventory() { return inv; }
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
                    lore.add(c(line(k, 5, "Temporal Stasis (10s)", "Right-click")));
                    lore.add(c(line(k, 20, "Divine Dash", "Shift + Right-click")));
                    lore.add(c(line(k, 30, "Heaven's Wrath", "F")));
                    lore.add(c("<gray>Every hit: <white>Blindness III + Slowness III <gray>(5s)"));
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
                    lore.add(c(line(k, 2, "Sword Rain", "F")));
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
        MenuHolder h = new MenuHolder();
        Inventory inv = Bukkit.createInventory(h, 54, c("<gradient:#ff9a00:#ffdd00><bold>God Weapons"));
        h.inv = inv;
        renderMenu(inv, 0);
        p.openInventory(inv);
        p.playSound(p.getLocation(), Sound.BLOCK_ENDER_CHEST_OPEN, 0.8f, 1.4f);
        return true;
    }

    // ------------------------------------------------------------------
    // Menu: 54-slot dashboard. Sidebar tabs on the left, content on the right.
    // ------------------------------------------------------------------
    ItemStack pane(Material m) {
        ItemStack it = new ItemStack(m);
        it.editMeta(x -> { x.displayName(Component.empty()); x.setHideTooltip(true); });
        return it;
    }

    ItemStack btn(Material m, String name, String... lore) {
        ItemStack it = new ItemStack(m);
        it.editMeta(x -> {
            x.displayName(c(name));
            List<Component> l = new ArrayList<>();
            for (String line : lore) l.add(c(line));
            x.lore(l);
            x.addItemFlags(ItemFlag.values());
        });
        return it;
    }

    ItemStack tab(Material m, String name, String sub, boolean selected) {
        ItemStack it = btn(m, (selected ? "<yellow>\u25B6 " : "") + name, sub, "",
                selected ? "<green>Currently open" : "<yellow>Click to open");
        if (selected) it.editMeta(x -> x.setEnchantmentGlintOverride(true));
        return it;
    }

    ItemStack weaponCard(WType t, String... lore) {
        ItemStack it = create(t);
        it.editMeta(x -> {
            List<Component> l = new ArrayList<>();
            for (String line : lore) l.add(c(line));
            x.lore(l);
        });
        return it;
    }

    String accent(WType t) {
        return switch (t) { case SPEAR -> "<aqua>"; case MACE -> "<gold>"; case SWORD -> "<red>"; };
    }

    Material accentPane(WType t) {
        return switch (t) {
            case SPEAR -> Material.LIGHT_BLUE_STAINED_GLASS_PANE;
            case MACE -> Material.ORANGE_STAINED_GLASS_PANE;
            case SWORD -> Material.RED_STAINED_GLASS_PANE;
        };
    }

    Material baseMat(WType t) {
        return switch (t) { case SPEAR -> spearMaterial(); case MACE -> Material.MACE; case SWORD -> Material.NETHERITE_SWORD; };
    }

    String weaponName(WType t) {
        return switch (t) { case SPEAR -> "God Spear"; case MACE -> "God Mace"; case SWORD -> "God Sword"; };
    }

    List<ItemStack> abilityIcons(WType t) {
        List<ItemStack> l = new ArrayList<>();
        switch (t) {
            case SPEAR -> {
                l.add(btn(Material.ARROW, "<aqua><bold>Lunge", "<gray>Unlocks: <white>every 2 kills", "", "<gray>+1 Lunge level per 2 kills (max 5)", "<gray>+1 block of reach per level"));
                l.add(btn(Material.BLUE_ICE, "<aqua><bold>Frozen Prison", "<gray>Trigger: <white>every 3rd hit", "", "<gray>Freezes the target in ice for 3s.", "<gray>No movement, no knockback,", "<gray>but you can hit through the ice."));
                l.add(btn(Material.ANVIL, "<aqua><bold>Unbreakable", "<gray>This spear never loses durability."));
            }
            case MACE -> {
                l.add(btn(Material.ENCHANTED_BOOK, "<gold><bold>Density & Breach", "<gray>Unlocks: <white>every 5 kills", "", "<gray>+1 Density and +1 Breach per level", "<gray>Max Density 5, max Breach 4"));
                l.add(btn(Material.CLOCK, "<gold><bold>Temporal Stasis", "<gray>Unlocks: <white>5 kills", "<gray>Use: <white>Right-click", "", "<gray>Freezes time for 10 seconds.", "<gray>Everything within 60 blocks stops."));
                l.add(btn(Material.FEATHER, "<gold><bold>Divine Dash", "<gray>Unlocks: <white>20 kills", "<gray>Use: <white>Shift + Right-click", "", "<gray>Dash about 10 blocks forward."));
                l.add(btn(Material.LIGHTNING_ROD, "<gold><bold>Heaven's Wrath", "<gray>Unlocks: <white>30 kills", "<gray>Use: <white>F (swap hand)", "", "<gray>Charged slam and a huge shockwave:", "<gray>8 hearts vs maxed netherite armor.", "<gray>Flying blocks never grief."));
                l.add(btn(Material.WITHER_ROSE, "<gold><bold>Crippling Hits", "<gray>Passive", "", "<gray>Every hit gives Blindness III", "<gray>and Slowness III for 5 seconds."));
            }
            case SWORD -> {
                l.add(btn(Material.SHIELD, "<red><bold>Shield Breaker", "<gray>Passive", "", "<gray>Acts as an axe: disables shields.", "<gray>Swings at sword speed."));
                l.add(btn(Material.GRINDSTONE, "<red><bold>Giant Spinning Sword", "<gray>Unlocks: <white>1 kill", "<gray>Use: <white>Right-click", "", "<gray>A giant blade spins around you.", "<gray>4 hearts per hit vs maxed armor."));
                l.add(btn(Material.TRIDENT, "<red><bold>Sword Rain", "<gray>Unlocks: <white>2 kills", "<gray>Use: <white>F (swap hand)", "", "<gray>Giant swords fall from the sky.", "<gray>6 hearts per sword vs maxed armor."));
            }
        }
        return l;
    }

    void renderMenu(Inventory inv, int page) {
        inv.clear();
        ItemStack dark = pane(Material.BLACK_STAINED_GLASS_PANE), bg = pane(Material.GRAY_STAINED_GLASS_PANE);
        for (int i = 0; i < 54; i++) inv.setItem(i, (i % 9) < 2 ? dark : bg);

        inv.setItem(0, tab(Material.NETHER_STAR, "<white><bold>Home", "<gray>All weapons at a glance", page == 0));
        inv.setItem(9, tab(baseMat(WType.SPEAR), "<aqua><bold>God Spear", "<gray>Lunge and Frozen Prison", page == 1));
        inv.setItem(18, tab(baseMat(WType.MACE), "<gold><bold>God Mace", "<gray>Stasis, Dash and Wrath", page == 2));
        inv.setItem(27, tab(baseMat(WType.SWORD), "<red><bold>God Sword", "<gray>Spin and Sword Rain", page == 3));
        inv.setItem(45, btn(Material.BARRIER, "<red><bold>Close", "<gray>Close this menu"));

        if (page == 0) {
            inv.setItem(2, btn(Material.NETHER_STAR, "<gradient:#ff9a00:#ffdd00><bold>God Weapons",
                    "<gray>Three god-tier weapons that", "<gray>grow stronger with every kill.", "", "<yellow>Pick a weapon to see its abilities."));
            String[][] tags = {
                    {"<gray>Reach grows with kills.", "<gray>Every 3rd hit freezes the target."},
                    {"<gray>Levels up every 5 kills.", "<gray>Stops time and calls down wrath."},
                    {"<gray>Axe that breaks shields.", "<gray>Spins, and rains swords."}};
            WType[] ts = WType.values();
            for (int r = 0; r < 3; r++) {
                WType t = ts[r];
                int base = (r + 1) * 9 + 2;
                inv.setItem(base, weaponCard(t, tags[r][0], tags[r][1], "", "<yellow>Click to open"));
                List<ItemStack> ab = abilityIcons(t);
                int off = (t == WType.MACE) ? 1 : 0;
                for (int k = 0; k < 3 && off + k < ab.size(); k++) inv.setItem(base + 1 + k, ab.get(off + k));
            }
            inv.setItem(49, btn(Material.WRITTEN_BOOK, "<yellow><bold>How it works",
                    "<gray>Kill things while holding a weapon", "<gray>to level it up and unlock abilities.", "",
                    "<gray>Killing a <white>player<gray> strikes lightning", "<gray>on the spot where they fell.", "",
                    "<gray>Use the resource pack for the", "<gray>animated weapon textures."));
        } else {
            WType t = WType.values()[page - 1];
            String ac = accent(t);
            ItemStack accentPane = pane(accentPane(t));
            for (int col = 2; col < 9; col++) inv.setItem(col, accentPane);
            inv.setItem(2, btn(baseMat(t), ac + "<bold>" + weaponName(t), "<gray>Abilities and how to use them."));
            List<ItemStack> ab = abilityIcons(t);
            for (int i = 0; i < ab.size() && i < 5; i++) inv.setItem((i + 1) * 9 + 2, ab.get(i));
            // showcase frame
            for (int r = 1; r <= 3; r++) for (int col = 5; col <= 7; col++) inv.setItem(r * 9 + col, accentPane);
            ItemStack show = create(t);
            show.editMeta(x -> {
                List<Component> l = new ArrayList<>(Objects.requireNonNull(x.lore()));
                l.add(Component.empty());
                l.add(c("<green><bold>\u25B6 Click to receive"));
                x.lore(l);
            });
            inv.setItem(24, show);
            inv.setItem(42, btn(Material.EMERALD, "<green><bold>Receive " + weaponName(t),
                    "<gray>Adds a fresh copy to your inventory."));
        }
    }

    void give(Player p, WType t) {
        ItemStack item = create(t);
        Map<Integer, ItemStack> left = p.getInventory().addItem(item);
        left.values().forEach(i -> p.getWorld().dropItemNaturally(p.getLocation(), i));
        p.playSound(p.getLocation(), Sound.ENTITY_PLAYER_LEVELUP, 1f, 1.2f);
        p.sendMessage(c("<gold>You received the <white>" + weaponName(t) + "<gold>!"));
    }

    @EventHandler
    public void onMenuClick(InventoryClickEvent e) {
        if (!(e.getView().getTopInventory().getHolder() instanceof MenuHolder h)) return;
        e.setCancelled(true);
        if (!(e.getWhoClicked() instanceof Player p)) return;
        if (e.getClickedInventory() != e.getView().getTopInventory()) return;
        int slot = e.getSlot(), page = h.page;
        if (slot == 45) { p.closeInventory(); return; }
        int target = page;
        if (slot == 0) target = 0;
        else if (slot == 9) target = 1;
        else if (slot == 18) target = 2;
        else if (slot == 27) target = 3;
        else if (page == 0) {
            int row = slot / 9, col = slot % 9;
            if (row >= 1 && row <= 3 && col >= 2 && col <= 5) target = row;
        } else if (slot == 24 || slot == 42) {
            give(p, WType.values()[page - 1]);
            return;
        }
        if (target != page) {
            h.page = target;
            renderMenu(h.inv, target);
            p.playSound(p.getLocation(), Sound.UI_BUTTON_CLICK, 0.8f, 1.3f);
        }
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

        if (e.getEntity() instanceof Player || LIGHTNING_ON_MOB_KILLS) {
            Location dl = e.getEntity().getLocation();
            dl.getWorld().strikeLightningEffect(dl);   // cosmetic: no fire, no damage
        }

        List<String> msgs = new ArrayList<>();
        switch (t) {
            case SPEAR -> { if (now % 2 == 0 && now / 2 <= 5) msgs.add("Lunge level " + (now / 2) + "!"); }
            case MACE -> {
                if (now % 5 == 0 && now / 5 <= 5) msgs.add("Density " + Math.min(5, now / 5) + " / Breach " + Math.min(4, now / 5) + "!");
                if (now == 5) msgs.add("Unlocked: Temporal Stasis (right-click)");
                if (now == 20) msgs.add("Unlocked: Divine Dash (shift + right-click)");
                if (now == 30) msgs.add("Unlocked: Heaven's Wrath (F)");
            }
            case SWORD -> {
                if (now == 1) msgs.add("Unlocked: Giant Spinning Sword (right-click)");
                if (now == 2) msgs.add("Unlocked: Sword Rain (F)");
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
        WType held = typeOf(p.getInventory().getItemInMainHand());
        if (held == WType.MACE) {
            v.addPotionEffect(new PotionEffect(PotionEffectType.BLINDNESS, MACE_DEBUFF_TICKS, 2));
            v.addPotionEffect(new PotionEffect(PotionEffectType.SLOWNESS, MACE_DEBUFF_TICKS, 2));
            v.getWorld().spawnParticle(Particle.SMOKE, v.getLocation().add(0, 1, 0), 25, 0.3, 0.5, 0.3, 0.02);
            return;
        }
        if (held != WType.SPEAR) return;
        int n = spearHits.merge(p.getUniqueId(), 1, Integer::sum);
        if (n % 3 == 0) {
            freeze(v, 60, true);
            p.playSound(p.getLocation(), Sound.BLOCK_GLASS_BREAK, 1f, 0.6f);
        }
    }

    void freeze(LivingEntity v, int ticks, boolean ice) { freeze(v, ticks, ice, false); }

    void freeze(LivingEntity v, int ticks, boolean ice, boolean timeStop) {
        if (v instanceof ArmorStand) return;
        v.setVelocity(new Vector(0, 0, 0));
        if (timeStop) stopped.add(v.getUniqueId());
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
        v.getWorld().spawnParticle(Particle.SNOWFLAKE, v.getLocation().add(0, 1, 0), 60, 0.6, 0.9, 0.6, 0.03);
        v.getWorld().spawnParticle(Particle.BLOCK, v.getLocation().add(0, 1, 0), 40, 0.5, 0.8, 0.5, 0.1, Material.BLUE_ICE.createBlockData());
        v.getWorld().playSound(v.getLocation(), Sound.BLOCK_GLASS_PLACE, 1.5f, 0.6f);
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (!v.isValid() || t >= ticks) {
                    tempEntities.remove(shell);
                    if (shell.isValid()) shell.remove();
                    if (v.isValid()) {
                        v.setFreezeTicks(0);
                        Location l = v.getLocation().add(0, v.getHeight() / 2, 0);
                        v.getWorld().spawnParticle(Particle.BLOCK, l, 80, 0.5, 0.8, 0.5, 0.15, Material.ICE.createBlockData());
                        v.getWorld().spawnParticle(Particle.SNOWFLAKE, l, 30, 0.5, 0.8, 0.5, 0.1);
                        v.getWorld().playSound(l, Sound.BLOCK_GLASS_BREAK, 1.5f, 0.8f);
                    }
                    cancel();
                    return;
                }
                if (t % 2 == 0) {
                    double a = t * 0.5;
                    Location l = v.getLocation();
                    for (int k = 0; k < 3; k++) {
                        double aa = a + k * 2.094, hh = (t * 0.07 + k * 0.6) % v.getHeight();
                        v.getWorld().spawnParticle(Particle.SNOWFLAKE, l.clone().add(Math.cos(aa) * (v.getWidth() + 0.3), hh, Math.sin(aa) * (v.getWidth() + 0.3)), 1, 0, 0, 0, 0);
                    }
                }
                t++;
            }
        }.runTaskTimer(this, 0, 1);
    }

    boolean isFrozenEntity(Entity e) {
        if (e instanceof Player pl) return isFrozen(pl);
        return frozenMobs.contains(e.getUniqueId());
    }

    // frozen players: cannot move at all (they can still turn their head) and take NO knockback
    @EventHandler
    public void onMove(PlayerMoveEvent e) {
        if (!isFrozen(e.getPlayer())) return;
        Location from = e.getFrom(), to = e.getTo();
        if (to == null) return;
        Location nt = from.clone();
        nt.setYaw(to.getYaw());
        nt.setPitch(to.getPitch());
        e.setTo(nt);
    }

    @EventHandler
    public void onVelocity(PlayerVelocityEvent e) {
        if (isFrozen(e.getPlayer())) e.setCancelled(true);   // no knockback on frozen players
    }

    // belt and braces: wipe any knockback a frozen entity still received from a hit
    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onFrozenHit(EntityDamageByEntityEvent e) {
        Entity v = e.getEntity();
        if (v instanceof LivingEntity && isFrozenEntity(v)) {
            Bukkit.getScheduler().runTask(this, () -> { if (v.isValid()) v.setVelocity(new Vector(0, 0, 0)); });
        }
    }

    // Temporal Stasis: time is frozen, so damage is stored and lands when time resumes
    @EventHandler(priority = EventPriority.LOW)
    public void onStoppedDamage(EntityDamageEvent e) {
        UUID id = e.getEntity().getUniqueId();
        if (!stopped.contains(id)) return;
        e.setCancelled(true);
        if (e instanceof EntityDamageByEntityEvent be) {
            Entity d = be.getDamager();
            if (d instanceof Projectile pr && pr.getShooter() instanceof Entity sh) d = sh;
            if (d instanceof Player dp) {
                pendingDmg.merge(id, e.getDamage(), Double::sum);
                pendingBy.put(id, dp.getUniqueId());
            }
        }
    }

    void releaseStasis(Collection<UUID> ids) {
        for (UUID id : ids) {
            stopped.remove(id);
            Double dmg = pendingDmg.remove(id);
            UUID by = pendingBy.remove(id);
            if (dmg == null || dmg <= 0) continue;
            Entity en = Bukkit.getEntity(id);
            if (!(en instanceof LivingEntity le) || le.isDead()) continue;
            Player att = by == null ? null : Bukkit.getPlayer(by);
            le.setNoDamageTicks(0);
            if (att != null) le.damage(dmg, att); else le.damage(dmg);
        }
    }

    // frozen players can't act at all
    @EventHandler public void onFrozenInteract(PlayerInteractEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenInteractEntity(PlayerInteractEntityEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenDrop(PlayerDropItemEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenBreak(BlockBreakEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenPlace(BlockPlaceEvent e) { if (isFrozen(e.getPlayer())) e.setCancelled(true); }
    @EventHandler public void onFrozenLaunch(ProjectileLaunchEvent e) {
        if (e.getEntity().getShooter() instanceof Player pl && isFrozen(pl)) e.setCancelled(true);
    }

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
                if (k < 5) locked(p, "Temporal Stasis", 5, k);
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
            if (k < 2) locked(p, "Sword Rain", 2, k);
            else if (ready(p, "rain", 30)) swordRain(p);
        }
    }

    // ------------------------------------------------------------------
    // Mace: Time Stop
    // ------------------------------------------------------------------
    void timeStop(Player p) {
        final int ticks = 200; // 10 seconds
        World w = p.getWorld();
        List<UUID> affected = new ArrayList<>();
        List<Runnable> restores = new ArrayList<>();
        for (Entity en : p.getNearbyEntities(60, 60, 60)) {
            if (en instanceof ArmorStand) continue;
            if (en instanceof LivingEntity le) {
                freeze(le, ticks, false, true);
                affected.add(le.getUniqueId());
                if (le instanceof Player o) {
                    o.showTitle(Title.title(c("<dark_aqua><bold>TEMPORAL STASIS"), c("<gray>Time has been frozen")));
                }
            } else if (en instanceof TNTPrimed tnt) {
                int fuse = tnt.getFuseTicks();
                Vector vel = tnt.getVelocity();
                tnt.setGravity(false);
                tnt.setVelocity(new Vector(0, 0, 0));
                tnt.setFuseTicks(1_000_000);
                restores.add(() -> { if (tnt.isValid()) { tnt.setGravity(true); tnt.setFuseTicks(fuse); tnt.setVelocity(vel); } });
            } else if (en instanceof Projectile || en instanceof Item || en instanceof FallingBlock || en instanceof Vehicle) {
                Vector vel = en.getVelocity();
                en.setGravity(false);
                en.setVelocity(new Vector(0, 0, 0));
                restores.add(() -> { if (en.isValid()) { en.setGravity(true); en.setVelocity(vel); } });
            }
        }
        w.playSound(p.getLocation(), Sound.BLOCK_BEACON_DEACTIVATE, 3f, 0.5f);
        w.playSound(p.getLocation(), Sound.ENTITY_WARDEN_SONIC_CHARGE, 2f, 1.5f);
        p.showTitle(Title.title(c("<dark_aqua><bold>TEMPORAL STASIS"), c("<gray>Time is frozen for 10 seconds")));

        // when the 10 seconds are up: time resumes, stored damage lands
        new BukkitRunnable() {
            @Override public void run() {
                releaseStasis(affected);
                for (Runnable r : restores) r.run();
                w.playSound(p.getLocation(), Sound.BLOCK_BEACON_ACTIVATE, 3f, 1.5f);
            }
        }.runTaskLater(this, ticks);

        // visuals: expanding shockwave ring, then a ticking clock aura on the caster
        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (t >= ticks || !p.isOnline()) { cancel(); return; }
                Location pl = p.getLocation();
                if (t < 25) {
                    double r = t * 1.6;
                    for (int i = 0; i < 90; i++) {
                        double a = i * Math.PI * 2 / 90;
                        w.spawnParticle(Particle.END_ROD, pl.clone().add(Math.cos(a) * r, 0.3, Math.sin(a) * r), 1, 0, 0, 0, 0);
                    }
                }
                if (t % 2 == 0) {
                    double a = t * 0.3;
                    w.spawnParticle(Particle.ELECTRIC_SPARK, pl.clone().add(Math.cos(a) * 1.6, 1.0 + Math.sin(t * 0.1) * 0.6, Math.sin(a) * 1.6), 3, 0.05, 0.05, 0.05, 0.02);
                }
                {   // clock face on the ground around the caster, with two sweeping hands
                    Particle.DustOptions clk = new Particle.DustOptions(Color.fromRGB(255, 215, 90), 1.2f);
                    Location g = pl.clone().add(0, 0.1, 0);
                    for (int i = 0; i < 12; i++) {
                        double a = i * Math.PI / 6;
                        w.spawnParticle(Particle.DUST, g.clone().add(Math.cos(a) * 3.2, 0, Math.sin(a) * 3.2), 1, 0, 0, 0, 0, clk);
                        w.spawnParticle(Particle.DUST, g.clone().add(Math.cos(a) * 2.9, 0, Math.sin(a) * 2.9), 1, 0, 0, 0, 0, clk);
                    }
                    double minute = -t * 0.12, hour = -t * 0.01;
                    for (int i = 1; i <= 8; i++) {
                        w.spawnParticle(Particle.DUST, g.clone().add(Math.cos(minute) * i * 0.38, 0, Math.sin(minute) * i * 0.38), 1, 0, 0, 0, 0, clk);
                    }
                    for (int i = 1; i <= 5; i++) {
                        w.spawnParticle(Particle.DUST, g.clone().add(Math.cos(hour) * i * 0.4, 0, Math.sin(hour) * i * 0.4), 1, 0, 0, 0, 0, clk);
                    }
                }
                if (t % 20 == 0) {
                    p.sendActionBar(c("<dark_aqua>Stasis: <white>" + ((ticks - t) / 20) + "s"));
                    w.playSound(pl, Sound.BLOCK_NOTE_BLOCK_HAT, 1f, 0.5f);
                }
                t++;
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
        World w = p.getWorld();
        Particle.DustOptions gold = new Particle.DustOptions(Color.fromRGB(255, 210, 60), 1.8f);
        Particle.DustOptions white = new Particle.DustOptions(Color.fromRGB(255, 255, 255), 1.4f);
        w.playSound(p.getLocation(), Sound.ENTITY_ENDER_DRAGON_FLAP, 1.5f, 1.5f);
        w.playSound(p.getLocation(), Sound.ITEM_TRIDENT_RIPTIDE_3, 2f, 1.2f);
        w.spawnParticle(Particle.SONIC_BOOM, p.getLocation().add(0, 1, 0), 1);
        ring(w, p.getLocation().add(0, 0.2, 0), 1.5, 24, gold);
        ring(w, p.getLocation().add(0, 0.2, 0), 2.5, 36, white);
        new BukkitRunnable() {
            int i = 0;
            @Override public void run() {
                if (!p.isOnline() || p.isDead() || i++ >= 5) { finish(); return; }
                Location from = p.getLocation();
                Location eye = from.clone().add(0, 1, 0);
                RayTraceResult r = w.rayTraceBlocks(eye, dir, 2.0, FluidCollisionMode.NEVER, true);
                double step = 2.0;
                if (r != null) step = Math.max(0, eye.toVector().distance(r.getHitPosition()) - 0.7);
                if (step < 0.3) { finish(); return; }
                Location to = from.clone().add(dir.clone().multiply(step));
                if (!to.getBlock().isPassable() || !to.clone().add(0, 1, 0).getBlock().isPassable()) { finish(); return; }
                for (int s2 = 0; s2 <= 10; s2++) {                    // golden afterimage trail
                    Location tp = from.clone().add(dir.clone().multiply(step * s2 / 10.0)).add(0, 1, 0);
                    w.spawnParticle(Particle.DUST, tp, 2, 0.25, 0.5, 0.25, 0, gold);
                    w.spawnParticle(Particle.END_ROD, tp, 1, 0.15, 0.4, 0.15, 0.02);
                    if (s2 % 3 == 0) w.spawnParticle(Particle.CLOUD, tp, 1, 0.2, 0.3, 0.2, 0.01);
                }
                p.teleport(to);
                p.setFallDistance(0);
                p.setVelocity(new Vector(0, 0, 0));
            }
            void finish() {
                Location l = p.getLocation().add(0, 1, 0);
                w.spawnParticle(Particle.END_ROD, l, 50, 0.5, 0.8, 0.5, 0.3);
                ring(w, p.getLocation().add(0, 0.2, 0), 2.0, 30, gold);
                ring(w, p.getLocation().add(0, 0.2, 0), 3.0, 40, white);
                w.playSound(l, Sound.ENTITY_PLAYER_ATTACK_SWEEP, 1.5f, 0.7f);
                cancel();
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
            x.setBrightness(new Display.Brightness(15, 15));
            x.setGlowing(true);
            x.setGlowColorOverride(Color.fromRGB(255, 60, 60));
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
                for (int k = 1; k <= 8; k++) {           // blazing blade trail
                    Location bl = center.clone().add(Math.sin(a) * k * 0.75, 0, Math.cos(a) * k * 0.75);
                    p.getWorld().spawnParticle(Particle.DUST, bl, 1, 0.1, 0.1, 0.1, 0, new Particle.DustOptions(Color.fromRGB(255, 70 + k * 15, 60), 1.6f));
                    if (k % 2 == 0) p.getWorld().spawnParticle(Particle.CRIT, bl, 1, 0.15, 0.15, 0.15, 0.05);
                }
                for (int k = 1; k <= 6; k++) {           // sweeping trail behind the blade
                    double ba = a - k * 0.12;
                    Location bl = center.clone().add(Math.sin(ba) * length, 0, Math.cos(ba) * length);
                    p.getWorld().spawnParticle(Particle.END_ROD, bl, 1, 0, 0, 0, 0);
                }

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
    // Sword: Sword Rain - giant swords fall from the sky (visual only, no block damage)
    // ------------------------------------------------------------------
    void swordRain(Player p) {
        final int total = 18, interval = 3;
        Random rnd = new Random();
        p.getWorld().playSound(p.getLocation(), Sound.ITEM_TRIDENT_THUNDER, 3f, 0.6f);
        p.getWorld().playSound(p.getLocation(), Sound.BLOCK_BEACON_POWER_SELECT, 2f, 0.7f);
        new BukkitRunnable() {
            int spawned = 0, t = 0;
            @Override public void run() {
                if (!p.isOnline() || p.isDead()) { cancel(); return; }
                if (t++ % interval == 0) {
                    dropSword(p, pickTarget(p, rnd, spawned));
                    spawned++;
                }
                if (spawned >= total) cancel();
            }
        }.runTaskTimer(this, 0, 1);
    }

    Location pickTarget(Player p, Random rnd, int n) {
        Location c = p.getLocation();
        List<LivingEntity> foes = new ArrayList<>();
        for (Entity en : p.getNearbyEntities(14, 8, 14)) {
            if (!(en instanceof LivingEntity le) || en instanceof ArmorStand) continue;
            if (le instanceof Player o && (o.getGameMode() == GameMode.SPECTATOR || o.getGameMode() == GameMode.CREATIVE)) continue;
            foes.add(le);
        }
        if (!foes.isEmpty() && n % 3 != 2) {
            return foes.get(rnd.nextInt(foes.size())).getLocation();
        }
        double a = rnd.nextDouble() * Math.PI * 2, r = 3 + rnd.nextDouble() * 9;
        double x = c.getX() + Math.cos(a) * r, z = c.getZ() + Math.sin(a) * r;
        double y = c.getY();
        World w = c.getWorld();
        for (int yy = c.getBlockY() + 2; yy > c.getBlockY() - 12; yy--) {
            if (w.getBlockAt((int) Math.floor(x), yy, (int) Math.floor(z)).getType().isSolid()) { y = yy + 1; break; }
        }
        return new Location(w, x, y, z);
    }

    void dropSword(Player p, Location land) {
        World w = land.getWorld();
        final float scale = 7f;
        final double half = 0.575 * scale;           // sprite centre -> blade tip
        final double startY = land.getY() + half + 28;
        final double endY = land.getY() + half;
        Location spawn = new Location(w, land.getX(), startY, land.getZ());
        List<ItemDisplay> parts = new ArrayList<>();
        for (int k = 0; k < 2; k++) {                // two crossed planes so it looks 3D from every side
            final int kk = k;
            ItemDisplay d = w.spawn(spawn, ItemDisplay.class, x -> {
                x.setItemStack(new ItemStack(Material.NETHERITE_SWORD));
                x.setPersistent(false);
                x.setTeleportDuration(1);
                x.setBrightness(new Display.Brightness(15, 15));
                Quaternionf rot = new Quaternionf().rotateY((float) Math.toRadians(90 * kk)).rotateZ((float) Math.toRadians(225));
                x.setTransformation(new Transformation(new Vector3f(), rot, new Vector3f(scale, scale, scale), new Quaternionf()));
            });
            tempEntities.add(d);
            parts.add(d);
        }
        Particle.DustOptions red = new Particle.DustOptions(Color.fromRGB(255, 70, 70), 1.4f);
        new BukkitRunnable() {
            double y = startY;
            boolean landed = false;
            int stuck = 0;
            @Override public void run() {
                if (!landed) {
                    y -= 2.4;
                    // warning ring on the ground
                    for (int i = 0; i < 24; i++) {
                        double a = i * Math.PI * 2 / 24;
                        w.spawnParticle(Particle.DUST, land.clone().add(Math.cos(a) * 3.5, 0.15, Math.sin(a) * 3.5), 1, 0, 0, 0, 0, red);
                    }
                    for (int k = 0; k < 12; k += 2) {      // glowing light trail above the sword
                        w.spawnParticle(Particle.END_ROD, new Location(w, land.getX(), y + half + k, land.getZ()), 1, 0.35, 0, 0.35, 0);
                    }
                    if (y <= endY) {
                        y = endY;
                        landed = true;
                        impact();
                    }
                    for (ItemDisplay d : parts) d.teleport(new Location(w, land.getX(), y, land.getZ()));
                } else if (++stuck > 14) {
                    for (ItemDisplay d : parts) { tempEntities.remove(d); if (d.isValid()) d.remove(); }
                    cancel();
                }
            }
            void impact() {
                w.playSound(land, Sound.ENTITY_GENERIC_EXPLODE, 3f, 0.8f);
                w.playSound(land, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 3f, 0.7f);
                for (double rr = 1; rr <= 4; rr += 1.0) ring(w, land.clone().add(0, 0.2, 0), rr, (int) (rr * 14), red);
                w.spawnParticle(Particle.EXPLOSION_EMITTER, land.clone().add(0, 0.5, 0), 1);
                w.spawnParticle(Particle.CRIT, land.clone().add(0, 0.5, 0), 70, 1.5, 0.3, 1.5, 0.6);
                w.spawnParticle(Particle.CLOUD, land.clone().add(0, 0.3, 0), 30, 1.5, 0.2, 1.5, 0.1);
                w.spawnParticle(Particle.ELECTRIC_SPARK, land.clone().add(0, 0.5, 0), 40, 1.5, 0.5, 1.5, 0.3);
                for (Entity en : w.getNearbyEntities(land, 3.5, 5, 3.5)) {
                    if (!(en instanceof LivingEntity le)) continue;
                    double dx = le.getLocation().getX() - land.getX(), dz = le.getLocation().getZ() - land.getZ();
                    if (Math.hypot(dx, dz) > 3.5) continue;
                    hit(p, le, RAW_6_HEARTS);
                    Vector kb = new Vector(dx, 0, dz);
                    if (kb.lengthSquared() > 0) kb.normalize();
                    le.setVelocity(kb.multiply(0.5).setY(0.45));
                }
            }
        }.runTaskTimer(this, 0, 1);
    }

    // ------------------------------------------------------------------
    // Heaven's Wrath (mace, 30 kills)
    //   charge: golden energy converges, blocks spiral up, a beam of light
    //           shoots into the sky
    //   slam:   huge shockwave + lightning ring + blocks blast outward
    // Flying blocks are visual BlockDisplay entities -> nothing is destroyed.
    // ------------------------------------------------------------------
    void placeBlock(BlockDisplay d, Location l, float size, double spin) {
        Quaternionf q = new Quaternionf().rotationXYZ((float) spin, (float) (spin * 0.7), (float) (spin * 0.4));
        Vector3f tr = new Vector3f(size / 2f, size / 2f, size / 2f);
        q.transform(tr);
        tr.negate();
        d.setInterpolationDelay(0);
        d.setInterpolationDuration(1);
        d.setTransformation(new Transformation(tr, q, new Vector3f(size, size, size), new Quaternionf()));
        d.teleport(l);
    }

    void ring(World w, Location c, double r, int pts, Particle.DustOptions dust) {
        for (int i = 0; i < pts; i++) {
            double a = i * Math.PI * 2 / pts;
            w.spawnParticle(Particle.DUST, c.clone().add(Math.cos(a) * r, 0, Math.sin(a) * r), 1, 0, 0, 0, 0, dust);
        }
    }

    void heavensWrath(Player p) {
        World w = p.getWorld();
        Random rnd = new Random();
        final int n = 30, charge = 45, total = 78;
        final double[] ang = new double[n], rad = new double[n], baseH = new double[n], spin = new double[n];
        final float[] size = new float[n];
        final BlockDisplay[] ds = new BlockDisplay[n];
        final Location[] pos = new Location[n];
        final Vector[] vel = new Vector[n];
        Location c0 = p.getLocation();
        for (int i = 0; i < n; i++) {
            ang[i] = rnd.nextDouble() * Math.PI * 2;
            rad[i] = 2.5 + rnd.nextDouble() * 4.5;
            baseH[i] = 0.3 + rnd.nextDouble() * 3.0;
            size[i] = 0.45f + rnd.nextFloat() * 0.8f;
            spin[i] = 0.12 + rnd.nextDouble() * 0.25;
            Block b = w.getHighestBlockAt((int) Math.floor(c0.getX() + Math.cos(ang[i]) * rad[i]),
                                          (int) Math.floor(c0.getZ() + Math.sin(ang[i]) * rad[i]));
            Material m = b.getType();
            if (!m.isSolid() || !m.isOccluding()) m = Material.STONE;
            final Material fm = m;
            ds[i] = w.spawn(c0, BlockDisplay.class, x -> {
                x.setBlock(fm.createBlockData());
                x.setPersistent(false);
                x.setTeleportDuration(1);
            });
            tempEntities.add(ds[i]);
            pos[i] = c0.clone();
        }
        Particle.DustOptions gold = new Particle.DustOptions(Color.fromRGB(255, 200, 40), 1.6f);
        Particle.DustOptions white = new Particle.DustOptions(Color.fromRGB(255, 255, 255), 1.3f);
        w.playSound(c0, Sound.BLOCK_BEACON_POWER_SELECT, 3f, 0.5f);
        w.playSound(c0, Sound.ENTITY_WARDEN_SONIC_CHARGE, 3f, 0.6f);

        new BukkitRunnable() {
            int t = 0;
            @Override public void run() {
                if (!p.isOnline() || p.isDead()) { cleanup(); return; }
                Location pl = p.getLocation();
                if (t < charge) {
                    double prog = t / (double) charge;
                    for (int i = 0; i < n; i++) {
                        double a = ang[i] + t * (0.09 + i * 0.0015);
                        double r = rad[i] * (1.0 - 0.35 * prog);
                        double h = baseH[i] + prog * (2.0 + (i % 5) * 0.7);
                        pos[i] = pl.clone().add(Math.cos(a) * r, h, Math.sin(a) * r);
                        placeBlock(ds[i], pos[i], size[i], t * spin[i] + i);
                    }
                    ring(w, pl.clone().add(0, 0.15, 0), 9 * (1 - prog) + 1.5, 40, gold);
                    ring(w, pl.clone().add(0, 0.15, 0), 5 * (1 - prog) + 1.0, 28, white);
                    for (int k = 0; k < 3; k++) {
                        double a2 = t * 0.35 + k * 2.094, hh = (t * 0.3) % 6;
                        w.spawnParticle(Particle.END_ROD, pl.clone().add(Math.cos(a2) * 1.3, hh, Math.sin(a2) * 1.3), 1, 0, 0, 0, 0);
                    }
                    if (t % 2 == 0) {
                        for (int y = 2; y < 40; y += 2) {
                            w.spawnParticle(Particle.END_ROD, pl.clone().add(0, y, 0), 1, 0.12, 0, 0.12, 0);
                        }
                    }
                    if (t % 9 == 0) w.playSound(pl, Sound.BLOCK_BEACON_AMBIENT, 2f, 0.6f + (float) prog);
                } else if (t == charge) {
                    // ---------------- SLAM ----------------
                    for (Entity en : p.getNearbyEntities(9, 5, 9)) {
                        if (!(en instanceof LivingEntity le)) continue;
                        double dx = le.getLocation().getX() - pl.getX(), dz = le.getLocation().getZ() - pl.getZ();
                        if (Math.hypot(dx, dz) > 9) continue;
                        hit(p, le, RAW_8_HEARTS);
                        Vector kb = new Vector(dx, 0, dz);
                        if (kb.lengthSquared() > 0) kb.normalize();
                        le.setVelocity(kb.multiply(1.4).setY(0.75));
                    }
                    w.playSound(pl, Sound.ENTITY_GENERIC_EXPLODE, 4f, 0.5f);
                    w.playSound(pl, Sound.ITEM_MACE_SMASH_GROUND_HEAVY, 4f, 0.6f);
                    w.playSound(pl, Sound.ENTITY_WARDEN_SONIC_BOOM, 3f, 0.8f);
                    w.spawnParticle(Particle.EXPLOSION_EMITTER, pl.clone().add(0, 0.5, 0), 2, 1, 0.3, 1, 0);
                    w.spawnParticle(Particle.SONIC_BOOM, pl.clone().add(0, 1, 0), 1);
                    w.spawnParticle(Particle.END_ROD, pl.clone().add(0, 1, 0), 150, 1.2, 1.2, 1.2, 0.45);
                    for (int i = 0; i < 6; i++) {          // ring of cosmetic lightning
                        double a = i * Math.PI / 3;
                        w.strikeLightningEffect(pl.clone().add(Math.cos(a) * 6, 0, Math.sin(a) * 6));
                    }
                    for (int i = 0; i < n; i++) {
                        Vector out = pos[i].toVector().subtract(pl.toVector()).setY(0);
                        if (out.lengthSquared() < 0.01) out = new Vector(rnd.nextDouble() - 0.5, 0, rnd.nextDouble() - 0.5);
                        vel[i] = out.normalize().multiply(0.55 + rnd.nextDouble() * 0.7).setY(0.6 + rnd.nextDouble() * 0.5);
                    }
                } else if (t < total) {
                    // ---------------- AFTERMATH ----------------
                    double r = (t - charge) * 0.65;
                    ring(w, pl.clone().add(0, 0.2, 0), r, 90, gold);
                    ring(w, pl.clone().add(0, 0.2, 0), Math.max(0, r - 1.2), 70, white);
                    if (t % 2 == 0) {
                        for (int i = 0; i < 30; i++) {
                            double a = i * Math.PI * 2 / 30;
                            w.spawnParticle(Particle.CLOUD, pl.clone().add(Math.cos(a) * r, 0.3, Math.sin(a) * r), 1, 0.1, 0.1, 0.1, 0.02);
                        }
                    }
                    for (int i = 0; i < n; i++) {
                        pos[i].add(vel[i]);
                        vel[i].setY(vel[i].getY() - 0.08);
                        placeBlock(ds[i], pos[i], size[i], (t * 0.4 + i) * 0.5);
                        if (t % 3 == 0) w.spawnParticle(Particle.CLOUD, pos[i], 1, 0.1, 0.1, 0.1, 0.01);
                    }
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
