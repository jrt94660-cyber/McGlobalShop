package com.manilamc.globalshop;

import net.milkbowl.vault.economy.Economy;
import io.papermc.paper.dialog.Dialog;
import io.papermc.paper.dialog.DialogResponseView;
import io.papermc.paper.connection.PlayerGameConnection;
import io.papermc.paper.event.player.PlayerCustomClickEvent;
import io.papermc.paper.registry.data.dialog.ActionButton;
import io.papermc.paper.registry.data.dialog.DialogBase;
import io.papermc.paper.registry.data.dialog.action.DialogAction;
import io.papermc.paper.registry.data.dialog.input.DialogInput;
import io.papermc.paper.registry.data.dialog.type.DialogType;
import net.kyori.adventure.key.Key;
import net.kyori.adventure.text.Component;
import net.md_5.bungee.api.ChatColor;
import org.bukkit.Bukkit;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.Registry;
import org.bukkit.command.*;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.enchantments.Enchantment;
import org.bukkit.entity.Player;
import org.bukkit.event.*;
import org.bukkit.event.inventory.*;
import org.bukkit.inventory.*;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

public final class McGlobalShop extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {
    private Economy economy;
    private YamlConfiguration data, prices, mainGui, selectionGui, enchantGui, messages, sounds;
    private File dataFile, priceFile;
    private NamespacedKey actionKey;
    private final Map<UUID, Map<Integer, ItemStack>> layouts = new HashMap<>();
    private final Map<UUID, Integer> selectionPage = new HashMap<>(), enchantPage = new HashMap<>();
    private final Map<UUID, String> selectionSearch = new HashMap<>(), mainSearch = new HashMap<>();
    private final Map<UUID, List<Material>> selectionResults = new HashMap<>();
    private final Map<UUID, Map<Enchantment,Integer>> pendingEnchants = new HashMap<>();
    private final Map<UUID, Material> pendingMaterial = new HashMap<>();
    private final Map<UUID, Boolean> deleteMode = new HashMap<>();
    private final Map<UUID, Integer> targetSlot = new HashMap<>();
    private final Map<UUID, Long> cooldowns = new ConcurrentHashMap<>();
    private final Map<UUID, ItemStack> pendingShopItems = new HashMap<>();
    private final Map<UUID, String> searchDialogTarget = new HashMap<>();
    private final Map<Material, Double> basePrices = new EnumMap<>(Material.class);
    private final Map<Material, Double> currentPrices = new EnumMap<>(Material.class);
    private static final Pattern HEX = Pattern.compile("&#([A-Fa-f0-9]{6})");
    private static final int[] ITEM_SLOTS = new int[45];
    static { for (int i=0;i<45;i++) ITEM_SLOTS[i]=i; }

    @Override public void onEnable() {
        saveDefaultConfig();
        saveResource("guis/main-gui.yml", false);
        saveResource("guis/item-selection-gui.yml", false);
        saveResource("guis/enchant-gui.yml", false);
        saveResource("messages.yml", false);
        saveResource("sounds.yml", false);
        saveResource("prices.yml", false);
        upgradeLegacyPricing();
        actionKey = new NamespacedKey(this, "gui_action");
        loadFiles();
        if (!setupEconomy()) {
            getLogger().severe("Vault economy provider not found. Install Vault and a supported economy plugin.");
            getServer().getPluginManager().disablePlugin(this); return;
        }
        loadPrices(); loadLayouts();
        Objects.requireNonNull(getCommand("shop")).setExecutor(this);
        Objects.requireNonNull(getCommand("shop")).setTabCompleter(this);
        Bukkit.getPluginManager().registerEvents(this, this);
        getLogger().info("McGlobalShop enabled. Independent implementation; no license system.");
    }

    @Override public void onDisable() { saveLayouts(); savePrices(); }

    private boolean setupEconomy() {
        RegisteredServiceProvider<Economy> rsp = getServer().getServicesManager().getRegistration(Economy.class);
        if (rsp == null) return false;
        economy = rsp.getProvider(); return economy != null;
    }

    /** Upgrades old installed price files without silently retaining obsolete bargain prices. */
    private void upgradeLegacyPricing() {
        File existingPrices = new File(getDataFolder(), "prices.yml");
        if (existingPrices.exists()) {
            YamlConfiguration oldPrices = YamlConfiguration.loadConfiguration(existingPrices);
            boolean legacy = oldPrices.contains("STONE.base-price")
                    && (oldPrices.getDouble("STONE.base-price") <= 2.0
                    || oldPrices.getDouble("DIAMOND.base-price") <= 250.0
                    || oldPrices.getDouble("NETHERITE_INGOT.base-price") <= 1500.0
                    || oldPrices.getDouble("IRON_INGOT.base-price") <= 25.0);
            if (legacy) {
                try {
                    File backup = new File(getDataFolder(), "prices.yml.legacy-backup");
                    java.nio.file.Files.copy(existingPrices.toPath(), backup.toPath(),
                            java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    try (var in = getResource("prices.yml")) {
                        if (in == null) throw new IllegalStateException("Bundled prices.yml is missing");
                        java.nio.file.Files.copy(in, existingPrices.toPath(),
                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                    }
                    getLogger().warning("Upgraded outdated prices.yml to the survival-rarity price table. Previous file backed up as prices.yml.legacy-backup.");
                } catch (Exception ex) {
                    getLogger().severe("Could not upgrade legacy prices.yml: " + ex.getMessage());
                }
            }
        }

        // Existing installations keep their old config.yml when saveDefaultConfig() runs.
        // Raise only the obsolete fallback; leave all other administrator settings untouched.
        if (getConfig().getDouble("pricing.default-item-price", 25.0) < 2500.0) {
            getConfig().set("pricing.default-item-price", 2500.0);
            saveConfig();
            getLogger().warning("Raised outdated default-item-price to 2500.0.");
        }
    }

    private void loadFiles() {
        reloadConfig();
        dataFile = new File(getDataFolder(), "players.yml");
        priceFile = new File(getDataFolder(), "prices.yml");
        data = YamlConfiguration.loadConfiguration(dataFile);
        prices = YamlConfiguration.loadConfiguration(priceFile);
        mainGui = YamlConfiguration.loadConfiguration(new File(getDataFolder(),"guis/main-gui.yml"));
        selectionGui = YamlConfiguration.loadConfiguration(new File(getDataFolder(),"guis/item-selection-gui.yml"));
        enchantGui = YamlConfiguration.loadConfiguration(new File(getDataFolder(),"guis/enchant-gui.yml"));
        messages = YamlConfiguration.loadConfiguration(new File(getDataFolder(),"messages.yml"));
        sounds = YamlConfiguration.loadConfiguration(new File(getDataFolder(),"sounds.yml"));
    }

    private String color(String input) {
        if (input == null) return "";
        Matcher m=HEX.matcher(input); StringBuffer b=new StringBuffer();
        while(m.find()) m.appendReplacement(b, ChatColor.of("#"+m.group(1)).toString());
        m.appendTail(b);
        return ChatColor.translateAlternateColorCodes('&', b.toString());
    }
    private String plain(String s) { return ChatColor.stripColor(color(s)); }
    private void msg(Player p,String key,Map<String,String> values) {
        String text=messages.getString(key+".module.chat.message.0",
                messages.getString(key+".module.chat.message", "&c"+key));
        List<String> lines=messages.getStringList(key+".module.chat.message");
        if(!lines.isEmpty()) text=lines.get(0);
        if(messages.getBoolean(key+".module.chat.enabled",true)) {
            if(values!=null) for(var e:values.entrySet()) text=text.replace("%"+e.getKey()+"%",e.getValue());
            p.sendMessage(color(text));
        }
        String sound=sounds.getString("sounds."+(key.equals("purchase-successful")?"purchase-success":key.equals("purchase-fail")?"purchase-fail":"click")+".sound");
        if(sounds.getBoolean("enabled",true)&&sound!=null) try { p.playSound(p.getLocation(),org.bukkit.Sound.valueOf(sound), (float)sounds.getDouble("sounds."+sound+".volume",1), (float)sounds.getDouble("sounds."+sound+".pitch",1)); } catch(Exception ignored){}
    }
    private String currency() { return getConfig().getString("economy.currency-symbol",getConfig().getString("currency-symbol","$")); }
    private String money(double v) {
        if(!getConfig().getBoolean("formatting.compact-numbers",true)) return String.format(Locale.US,"%,.2f",v);
        if(v>=1_000_000_000_000d) return String.format(Locale.US,"%.2fT",v/1_000_000_000_000d);
        if(v>=1_000_000_000d) return String.format(Locale.US,"%.2fB",v/1_000_000_000d);
        if(v>=1_000_000d) return String.format(Locale.US,"%.2fM",v/1_000_000d);
        if(v>=1_000d) return String.format(Locale.US,"%.2fK",v/1_000d);
        return String.format(Locale.US,"%.2f",v).replaceAll("\\.00$","");
    }
    private void loadPrices() {
        basePrices.clear(); currentPrices.clear();
        for(String key:prices.getKeys(false)) {
            Material m=Material.matchMaterial(key);
            if(m==null || !m.isItem() || m.isAir()) continue;
            double base=prices.getDouble(key+".base-price", estimateBasePrice(m));
            basePrices.put(m,base);
            currentPrices.put(m,prices.getDouble(key+".current-price",base));
        }

        // Populate every item material exposed by the server API. This makes the
        // generated prices.yml complete for the exact Minecraft/Paper version in use,
        // including materials introduced after this plugin was compiled.
        int added=0;
        for(Material material:Material.values()) {
            if(!material.isItem() || material.isAir() || material.name().startsWith("LEGACY_")) continue;
            if(!basePrices.containsKey(material)) {
                double price=estimateBasePrice(material);
                basePrices.put(material,price);
                currentPrices.put(material,price);
                added++;
            }
        }
        savePrices();
        getLogger().info("Loaded individual prices for "+basePrices.size()+" item materials; generated "+added+" missing entries for this server version.");
    }

    private double estimateBasePrice(Material material) {
        String n=material.name();

        // High-value progression and structure/boss rewards.
        return switch(n) {
            case "DRAGON_EGG" -> 250000.0;
            case "NETHER_STAR" -> 85000.0;
            case "BEACON" -> 120000.0;
            case "ELYTRA" -> 45000.0;
            case "NETHERITE_BLOCK" -> 324000.0;
            case "NETHERITE_INGOT" -> 36000.0;
            case "NETHERITE_SCRAP", "ANCIENT_DEBRIS" -> 9000.0;
            case "HEAVY_CORE" -> 45000.0;
            case "MACE" -> 65000.0;
            case "TOTEM_OF_UNDYING" -> 12500.0;
            case "SHULKER_SHELL" -> 6500.0;
            case "SHULKER_BOX" -> 15000.0;
            case "WITHER_SKELETON_SKULL" -> 9000.0;
            case "DRAGON_BREATH" -> 3500.0;
            case "TRIDENT" -> 18000.0;
            case "HEART_OF_THE_SEA" -> 9000.0;
            case "CONDUIT" -> 16000.0;
            case "ENCHANTED_GOLDEN_APPLE" -> 22000.0;
            case "DIAMOND" -> 4500.0;
            case "DIAMOND_BLOCK" -> 40500.0;
            case "EMERALD" -> 1600.0;
            case "EMERALD_BLOCK" -> 14500.0;
            case "GOLD_INGOT" -> 650.0;
            case "IRON_INGOT" -> 420.0;
            case "COPPER_INGOT" -> 220.0;
            case "BAMBOO" -> 450.0;
            case "BLAZE_ROD" -> 1800.0;
            case "BLAZE_POWDER" -> 1000.0;
            case "ENDER_PEARL" -> 1200.0;
            case "GHAST_TEAR" -> 2600.0;
            case "SLIME_BALL" -> 450.0;
            case "GUNPOWDER" -> 500.0;
            case "BREEZE_ROD" -> 3500.0;
            case "WIND_CHARGE" -> 900.0;
            case "ECHO_SHARD" -> 8000.0;
            case "RECOVERY_COMPASS" -> 14000.0;
            case "OMINOUS_BOTTLE" -> 5000.0;
            case "TRIAL_KEY" -> 4500.0;
            case "OMINOUS_TRIAL_KEY" -> 12000.0;
            case "MUSIC_DISC_PIGSTEP", "MUSIC_DISC_RELIC", "MUSIC_DISC_CREATOR_MUSIC_BOX" -> 18000.0;
            default -> estimateByCategory(n,material);
        };
    }

    private double estimateByCategory(String n, Material material) {
        if(n.contains("SPAWN_EGG")) return 25000.0;
        if(n.contains("NETHERITE_UPGRADE")) return 65000.0;
        if(n.contains("SMITHING_TEMPLATE")) return 18000.0;
        if(n.contains("ARMOR_TRIM")) return 18000.0;
        if(n.contains("BANNER_PATTERN")) return 10000.0;
        if(n.startsWith("MUSIC_DISC_")) return 1600.0;
        if(n.contains("SPAWNER")) return 50000.0;
        if(n.contains("ORE")) {
            if(n.contains("DIAMOND") || n.contains("EMERALD")) return 5000.0;
            if(n.contains("ANCIENT")) return 8500.0;
            if(n.contains("GOLD")) return 900.0;
            if(n.contains("IRON")) return 500.0;
            if(n.contains("COPPER")) return 300.0;
            return 350.0;
        }
        if(n.contains("NETHERITE")) return 36000.0;
        if(n.contains("DIAMOND")) return 4500.0;
        if(n.contains("EMERALD")) return 1600.0;
        if(n.contains("GOLD")) return 650.0;
        if(n.contains("IRON")) return 420.0;
        if(n.contains("COPPER")) return 220.0;
        if(n.contains("AMETHYST")) return 500.0;
        if(n.contains("PRISMARINE") || n.contains("SEA_LANTERN")) return 1200.0;
        if(n.contains("END_CRYSTAL")) return 3000.0;
        if(n.contains("OBSIDIAN")) return 650.0;
        if(n.contains("QUARTZ")) return 240.0;
        if(n.contains("REDSTONE")) return 160.0;
        if(n.contains("LAPIS")) return 220.0;
        if(n.contains("COAL")) return 120.0;
        if(n.contains("LOG") || n.contains("WOOD") || n.contains("STEM") || n.contains("HYPHAE")) return 65.0;
        if(n.contains("PLANKS")) return 45.0;
        if(n.contains("SAPLING") || n.contains("PROPAGULE")) return 75.0;
        if(n.contains("LEAVES")) return 35.0;
        if(n.contains("FLOWER") || n.contains("TULIP") || n.contains("BLOSSOM") || n.contains("BUSH")) return 120.0;
        if(n.contains("MUSHROOM")) return 100.0;
        if(n.contains("WOOL") || n.contains("CARPET")) return 180.0;
        if(n.contains("CONCRETE") || n.contains("TERRACOTTA") || n.contains("GLAZED")) return 160.0;
        if(n.contains("STAIRS") || n.contains("SLAB") || n.contains("WALL") || n.contains("FENCE")
                || n.contains("DOOR") || n.contains("TRAPDOOR") || n.contains("BUTTON")
                || n.contains("PRESSURE_PLATE") || n.contains("SIGN")) return 80.0;
        if(n.contains("BED")) return 250.0;
        if(n.contains("ARMOR") || n.contains("HELMET") || n.contains("CHESTPLATE")
                || n.contains("LEGGINGS") || n.contains("BOOTS")) {
            if(n.contains("NETHERITE")) return 30000.0;
            if(n.contains("DIAMOND")) return 18000.0;
            if(n.contains("IRON")) return 3500.0;
            if(n.contains("GOLD")) return 2800.0;
            return 1200.0;
        }
        if(n.contains("SWORD") || n.contains("PICKAXE") || n.contains("AXE")
                || n.contains("SHOVEL") || n.contains("HOE")) {
            if(n.contains("NETHERITE")) return 22000.0;
            if(n.contains("DIAMOND")) return 12000.0;
            if(n.contains("IRON")) return 2200.0;
            if(n.contains("GOLD")) return 1600.0;
            return 500.0;
        }
        if(n.contains("RAW_")) return 280.0;
        if(n.contains("COOKED_")) return 180.0;
        if(n.contains("BEEF") || n.contains("PORKCHOP") || n.contains("CHICKEN")
                || n.contains("MUTTON") || n.contains("RABBIT") || n.contains("COD")
                || n.contains("SALMON") || n.contains("BREAD") || n.contains("POTATO")
                || n.contains("CARROT") || n.contains("APPLE")) return 120.0;
        if(n.contains("SKULL") || n.contains("HEAD")) return 2500.0;
        if(n.contains("POTION") || n.contains("TIPPED_ARROW")) return 1200.0;
        if(n.contains("BOOK")) return 900.0;
        if(n.contains("RAIL")) return 180.0;
        if(n.contains("MINECART")) return 600.0;
        if(n.contains("BUCKET")) return 450.0;
        if(n.contains("BOAT") || n.contains("CHEST_BOAT")) return 500.0;
        if(n.contains("BANNER")) return 350.0;
        if(n.contains("BLOCK")) return 300.0;
        if(material.isBlock()) {
            if(n.contains("STONE") || n.contains("DIRT") || n.contains("SAND")
                    || n.contains("GRAVEL") || n.contains("NETHERRACK")) return 25.0;
            return 150.0;
        }
        return 500.0;
    }
    private void savePrices() {
        for(var e:basePrices.entrySet()) {
            prices.set(e.getKey().name()+".base-price",e.getValue());
            prices.set(e.getKey().name()+".current-price",currentPrices.getOrDefault(e.getKey(),e.getValue()));
        }
        try { prices.save(priceFile); } catch(Exception ex) { getLogger().warning("Could not save prices.yml: "+ex.getMessage()); }
    }
    private double unitPrice(ItemStack item) {
        double base=currentPrices.getOrDefault(item.getType(),basePrices.getOrDefault(item.getType(),getConfig().getDouble("pricing.default-item-price",50d)));
        if(item.getItemMeta()!=null && item.getItemMeta().hasEnchants()) {
            ConfigurationSection custom=enchantGui.getConfigurationSection("enchantment-pricing.custom-prices-per-level");
            for(var e:item.getEnchantments().entrySet()) {
                String key=e.getKey().getKey().getKey().toUpperCase(Locale.ROOT);
                base += custom==null?enchantGui.getDouble("enchantment-pricing.default-price-per-level",50)*e.getValue()
                        :custom.getDouble(key,enchantGui.getDouble("enchantment-pricing.default-price-per-level",50))*e.getValue();
            }
        }
        return Math.max(getConfig().getDouble("dynamic-pricing.min-price",1),base);
    }
    private boolean blacklisted(Material m) {
        if(!getConfig().getBoolean("blacklist.enabled",true)) return false;
        for(String rule:getConfig().getStringList("blacklist.items")) {
            String r=rule.toUpperCase(Locale.ROOT), n=m.name();
            if(r.startsWith("*")&&r.endsWith("*")&&n.contains(r.substring(1,r.length()-1))) return true;
            if(r.startsWith("*")&&n.endsWith(r.substring(1))) return true;
            if(r.endsWith("*")&&n.startsWith(r.substring(0,r.length()-1))) return true;
            if(n.equals(r)) return true;
        }
        return false;
    }
    private void loadLayouts() {
        layouts.clear();
        ConfigurationSection root=data.getConfigurationSection("players");
        if(root==null) return;
        for(String id:root.getKeys(false)) {
            try {
                UUID uuid=UUID.fromString(id); Map<Integer,ItemStack> map=new HashMap<>();
                ConfigurationSection slots=root.getConfigurationSection(id+".slots");
                if(slots!=null) for(String s:slots.getKeys(false)) {
                    ItemStack it=slots.getItemStack(s); if(it!=null&&it.getType()!=Material.AIR) map.put(Integer.parseInt(s),it);
                }
                layouts.put(uuid,map);
            } catch(Exception ignored){}
        }
    }
    private void saveLayouts() {
        if(data==null) return;
        data.set("players",null);
        for(var entry:layouts.entrySet()) for(var slot:entry.getValue().entrySet())
            data.set("players."+entry.getKey()+".slots."+slot.getKey(),slot.getValue());
        try { data.save(dataFile); } catch(Exception ex) { getLogger().warning("Could not save player layouts: "+ex.getMessage()); }
    }
    private int slotLimit(Player p) {
        int limit=getConfig().getInt("slots.default-limit",7);
        String prefix=getConfig().getString("slots.permission-prefix","globalshop.slots.");
        for(org.bukkit.permissions.PermissionAttachmentInfo info:p.getEffectivePermissions()) {
            String perm=info.getPermission().toLowerCase(Locale.ROOT);
            if(info.getValue()&&perm.startsWith(prefix.toLowerCase(Locale.ROOT))) {
                try { limit=Math.max(limit,Integer.parseInt(perm.substring(prefix.length()))); } catch(Exception ignored){}
            }
        }
        if(p.hasPermission("globalshop.admin")) limit=45;
        return Math.max(0,Math.min(45,limit));
    }
    private ItemStack button(Material mat,String name,List<String> lore,String action) {
        ItemStack it=new ItemStack(mat); ItemMeta meta=it.getItemMeta();
        meta.setDisplayName(color(name)); if(lore!=null&&!lore.isEmpty()) meta.setLore(lore.stream().map(this::color).toList());
        meta.getPersistentDataContainer().set(actionKey,PersistentDataType.STRING,action); it.setItemMeta(meta); return it;
    }
    private List<String> replaceLore(List<String> lore,Map<String,String> values) {
        List<String> out=new ArrayList<>();
        for(String line:lore) { for(var e:values.entrySet()) line=line.replace("%"+e.getKey()+"%",e.getValue()); out.add(color(line)); }
        return out;
    }
    private void openMain(Player p) {
        UUID id=p.getUniqueId(); Map<Integer,ItemStack> map=layouts.computeIfAbsent(id,k->new HashMap<>());
        int rows=Math.max(2,Math.min(6,mainGui.getInt("rows",6))), size=rows*9;
        Inventory inv=Bukkit.createInventory(null,size,color(mainGui.getString("titel","&7▷ Quick Buy")));
        int limit=slotLimit(p);
        String mainQuery=mainSearch.getOrDefault(id,"").toLowerCase(Locale.ROOT);
        for(int slot=0;slot<Math.min(45,size-9);slot++) {
            if(slot>=limit) {
                String path="locked-slot"; inv.setItem(slot,button(mat(mainGui.getString(path+".item"),Material.RED_STAINED_GLASS_PANE),
                    mainGui.getString(path+".titel","&cSLOT LOCKED"),replaceLore(mainGui.getStringList(path+".lore"),Map.of("slot",String.valueOf(slot+1),"permission",getConfig().getString("slots.permission-prefix","globalshop.slots.")+(slot+1))),"locked"));
            } else if(map.containsKey(slot) && (mainQuery.isEmpty() || map.get(slot).getType().name().toLowerCase(Locale.ROOT).contains(mainQuery))) {
                ItemStack it=map.get(slot).clone(); ItemMeta meta=it.getItemMeta();
                if(meta!=null) {
                    List<String> lore=mainGui.getStringList(deleteMode.getOrDefault(id,false)?"shop-item.delete-mode-lore":"shop-item.lore");
                    if(lore.isEmpty()) lore=List.of("&7Price: %currency%%total_price%","&eClick to buy");
                    double price=unitPrice(it);
                    meta.setLore(replaceLore(lore,Map.of("item",it.getType().name(),"amount",String.valueOf(it.getAmount()),
                        "currency",currency(),"unit_base_price",money(currentPrices.getOrDefault(it.getType(),basePrices.getOrDefault(it.getType(),25d))),
                        "unit_enchant_price",money(Math.max(0,price-currentPrices.getOrDefault(it.getType(),basePrices.getOrDefault(it.getType(),25d)))),
                        "total_price",money(price*it.getAmount()))));
                    meta.getPersistentDataContainer().set(actionKey,PersistentDataType.STRING,"buy:"+slot); it.setItemMeta(meta);
                }
                inv.setItem(slot,it);
            } else {
                String path="empty-slot"; inv.setItem(slot,button(mat(mainGui.getString(path+".item"),Material.GRAY_STAINED_GLASS_PANE),
                    mainGui.getString(path+".titel","&7EMPTY SLOT"),replaceLore(mainGui.getStringList(path+".lore"),Map.of("slot",String.valueOf(slot+1))),"add:"+slot));
            }
        }
        addMainControls(inv,p,size);
        p.openInventory(inv);
    }
    private void addMainControls(Inventory inv,Player p,int size) {
        int bottom=size-9;
        addControl(inv,"previous-page",bottom,Material.RED_STAINED_GLASS_PANE,"prev");
        addControl(inv,"sort",bottom,Material.HOPPER,"sort");
        addControl(inv,"auction-house",bottom,Material.ENDER_CHEST,"ah");
        addControl(inv,"refresh",bottom,Material.ANVIL,"refresh");
        addControl(inv,"search",bottom,Material.OAK_SIGN,"search");
        addControl(inv,"next-page",bottom,Material.LIME_STAINED_GLASS_PANE,"next");
        addControl(inv,"delete-mode",bottom,Material.STICK,"delete");
        // Use configured slots when present; fall back to the original default row.
        for(String key:List.of("previous-page","sort","auction-house","refresh","search","next-page","delete-mode")) {
            ConfigurationSection sec=mainGui.getConfigurationSection(key);
            if(sec!=null&&sec.getBoolean("enabled",true)) {
                int slot=sec.getInt("slot",bottom);
                if(slot>=bottom&&slot<size) inv.setItem(slot,button(mat(sec.getString("item"),Material.PAPER),sec.getString("titel","&f"+key),
                    sec.getStringList("lore"),"control:"+key));
            }
        }
    }
    private void addControl(Inventory inv,String key,int bottom,Material fallback,String action) {}
    private Material mat(String s,Material fallback) { Material m=s==null?null:Material.matchMaterial(s); return m==null?fallback:m; }
    private void openSelection(Player p,int slot) {
        targetSlot.put(p.getUniqueId(),slot); selectionPage.put(p.getUniqueId(),0);
        selectionSearch.putIfAbsent(p.getUniqueId(),""); renderSelection(p);
    }
    private void renderSelection(Player p) {
        UUID id=p.getUniqueId(); int page=selectionPage.getOrDefault(id,0);
        String title=color(selectionGui.getString("titel","&7▷ Select Item"));
        Inventory inv=Bukkit.createInventory(null,54,title);
        String query=selectionSearch.getOrDefault(id,"").toLowerCase(Locale.ROOT);
        List<Material> all=new ArrayList<>();
        for(Material m:Material.values()) if(m.isItem()&&!m.isAir()&&!blacklisted(m)&&m!=Material.KNOWLEDGE_BOOK
            &&m!=Material.COMMAND_BLOCK&&m!=Material.CHAIN_COMMAND_BLOCK&&m!=Material.REPEATING_COMMAND_BLOCK
            &&(query.isEmpty()||m.name().toLowerCase(Locale.ROOT).contains(query))) all.add(m);
        all.sort(Comparator.comparing(Material::name));
        selectionResults.put(id,all);
        int pages=Math.max(1,(all.size()+44)/45);
        for(int i=0;i<45;i++) { int index=page*45+i; if(index>=all.size()) break;
            Material m=all.get(index); ItemStack it=new ItemStack(m); ItemMeta meta=it.getItemMeta();
            if(meta!=null) { meta.setDisplayName(color(selectionGui.getString("item-display.name","&b&l%item%").replace("%item%",pretty(m.name()))));
                meta.setLore(replaceLore(selectionGui.getStringList("item-display.lore"),Map.of("item",pretty(m.name()),"price",money(currentPrices.getOrDefault(m,basePrices.getOrDefault(m,25d))),
                    "currency",currency(),"type",m.isBlock()?"BLOCK":"ITEM","enchantable",m.getMaxDurability()>0?"Yes":"No")));
                meta.getPersistentDataContainer().set(actionKey,PersistentDataType.STRING,"select:"+m.name()); it.setItemMeta(meta); }
            inv.setItem(i,it);
        }
        renderingPlayer=id;
        setSelectionButton(inv,"previous-page",45,"prev-select",page,pages);
        setSelectionButton(inv,"cancel",48,"cancel-select",page,pages);
        setSelectionButton(inv,"search",50,"search-select",page,pages);
        setSelectionButton(inv,"next-page",53,"next-select",page,pages);
        renderingPlayer=null;
        p.openInventory(inv);
    }
    private void setSelectionButton(Inventory inv,String path,int fallback,String action,int page,int pages) {
        ConfigurationSection sec=selectionGui.getConfigurationSection(path); if(sec==null||!sec.getBoolean("enabled",true)) return;
        int slot=sec.getInt("slot",fallback); if(slot<0||slot>=54)return;
        inv.setItem(slot,button(mat(sec.getString("item"),Material.PAPER),
            sec.getString("titel","&f"+path),replaceLore(sec.getStringList("lore"),Map.of("current_page",String.valueOf(page+1),"max_pages",String.valueOf(pages),"query",selectionSearch.getOrDefault(currentPlayer(),""))),action));
    }
    private UUID renderingPlayer;
    private UUID currentPlayer(){return renderingPlayer==null?new UUID(0,0):renderingPlayer;}
    private String pretty(String s) { String[] a=s.toLowerCase(Locale.ROOT).split("_"); StringJoiner j=new StringJoiner(" "); for(String x:a)j.add(Character.toUpperCase(x.charAt(0))+x.substring(1)); return j.toString(); }
    private void openEnchant(Player p,Material material) {
        UUID id=p.getUniqueId(); pendingMaterial.put(id,material); pendingEnchants.put(id,new LinkedHashMap<>()); enchantPage.put(id,0); renderEnchant(p);
    }
    private void renderEnchant(Player p) {
        UUID id=p.getUniqueId(); int page=enchantPage.getOrDefault(id,0);
        Inventory inv=Bukkit.createInventory(null,36,color(enchantGui.getString("titel","&7▷ Enchant Equipment")));
        List<Enchantment> enchants=new ArrayList<>();
        try { for(Enchantment e:Registry.ENCHANTMENT) if(e.canEnchantItem(new ItemStack(pendingMaterial.getOrDefault(id,Material.DIAMOND_SWORD)))) enchants.add(e); }
        catch(Exception ignored){}
        enchants.sort(Comparator.comparing(e->e.getKey().getKey()));
        Map<Enchantment,Integer> selected=pendingEnchants.computeIfAbsent(id,k->new LinkedHashMap<>());
        for(int i=0;i<27;i++) { int ix=page*27+i; if(ix>=enchants.size())break;
            Enchantment e=enchants.get(ix); int level=selected.getOrDefault(e,0);
            ItemStack it=new ItemStack(Material.ENCHANTED_BOOK); ItemMeta meta=it.getItemMeta();
            String name=e.getKey().getKey().toUpperCase(Locale.ROOT);
            meta.setDisplayName(color(enchantGui.getString("book-display.titel","&d%enchantment% %level%").replace("%enchantment%",name).replace("%level%",String.valueOf(level))));
            double per=enchantGui.getDouble("enchantment-pricing.custom-prices-per-level."+name,enchantGui.getDouble("enchantment-pricing.default-price-per-level",50));
            meta.setLore(replaceLore(enchantGui.getStringList("book-display.lore"),Map.of("enchantment",name,"level",String.valueOf(level),"max_level",String.valueOf(e.getMaxLevel()),"currency",currency(),"price_per_level",money(per),"current_cost",money(per*level))));
            meta.getPersistentDataContainer().set(actionKey,PersistentDataType.STRING,"ench:"+name); it.setItemMeta(meta); inv.setItem(i,it);
        }
        inv.setItem(27,button(Material.RED_STAINED_GLASS_PANE,"&cPrevious",List.of("&7Page "+(page+1)),"prev-ench"));
        inv.setItem(30,button(Material.RED_STAINED_GLASS_PANE,"&cCancel",List.of("&7Return to item selection"),"cancel-ench"));
        inv.setItem(31,button(Material.LIME_STAINED_GLASS_PANE,"&aConfirm & Save",List.of("&7Save selected item and enchantments"),"confirm-ench"));
        inv.setItem(35,button(Material.LIME_STAINED_GLASS_PANE,"&aNext",List.of("&7Page "+(page+1)),"next-ench"));
        p.openInventory(inv);
    }
    private Enchantment findEnchant(String key) {
        try { return Registry.ENCHANTMENT.get(NamespacedKey.minecraft(key.toLowerCase(Locale.ROOT))); } catch(Exception e){return null;}
    }
    private void openSearchDialog(Player player, boolean mainShop) {
        String title = mainShop ? "Search your Quick Buy" : "Search items";
        Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(Component.text(title))
                .body(List.of(io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                    Component.text("Enter an item name. The shop list will be filtered."))))
                .inputs(List.of(DialogInput.text("query", 300, Component.text("Item name"), true, "", 64, null)))
                .canCloseWithEscape(true)
                .build())
            .type(DialogType.confirmation(
                ActionButton.create(Component.text("Search"), Component.text("Apply this search"), 150,
                    DialogAction.customClick(Key.key("mcglobalshop:search"), null)),
                ActionButton.create(Component.text("Cancel"), Component.text("Close without changing the search"), 150, null)
            ))
        );
        searchDialogTarget.put(player.getUniqueId(), mainShop ? "main" : "selection");
        player.showDialog(dialog);
    }

    private void openQuantityDialog(Player player, ItemStack item) {
        UUID id = player.getUniqueId();
        pendingShopItems.put(id, item.clone());
        Dialog dialog = Dialog.create(builder -> builder.empty()
            .base(DialogBase.builder(Component.text("Set shop item amount"))
                .body(List.of(
                    io.papermc.paper.registry.data.dialog.body.DialogBody.item(item.clone()).build(),
                    io.papermc.paper.registry.data.dialog.body.DialogBody.plainMessage(
                        Component.text("Choose how many this Quick Buy button purchases each time. Maximum: " + item.getMaxStackSize()))
                ))
                .inputs(List.of(DialogInput.text("amount", 220, Component.text("Amount (1-" + item.getMaxStackSize() + ")"), true, String.valueOf(item.getAmount()), 3, null)))
                .canCloseWithEscape(true)
                .build())
            .type(DialogType.confirmation(
                ActionButton.create(Component.text("Save to Quick Buy"), Component.text("Save item and purchase amount"), 180,
                    DialogAction.customClick(Key.key("mcglobalshop:save_amount"), null)),
                ActionButton.create(Component.text("Cancel"), Component.text("Do not add this item"), 120, null)
            ))
        );
        player.showDialog(dialog);
    }

    @EventHandler
    public void onDialogClick(PlayerCustomClickEvent event) {
        if (!(event.getCommonConnection() instanceof PlayerGameConnection connection)) return;
        Player player = connection.getPlayer();
        if (player == null) return;
        Key action = event.getIdentifier();
        DialogResponseView response = event.getDialogResponseView();
        if (response == null) return;

        if (action.equals(Key.key("mcglobalshop:search"))) {
            String query = response.getText("query");
            if (query == null) query = "";
            String target = searchDialogTarget.remove(player.getUniqueId());
            if ("main".equals(target)) {
                mainSearch.put(player.getUniqueId(), query.trim());
                openMain(player);
            } else if ("selection".equals(target)) {
                selectionSearch.put(player.getUniqueId(), query.trim());
                selectionPage.put(player.getUniqueId(), 0);
                renderSelection(player);
            }
            return;
        }

        if (action.equals(Key.key("mcglobalshop:save_amount"))) {
            UUID id = player.getUniqueId();
            ItemStack item = pendingShopItems.remove(id);
            if (item == null) return;
            String raw = response.getText("amount");
            int amount;
            try {
                amount = Integer.parseInt(raw == null ? "" : raw.trim());
            } catch (NumberFormatException ex) {
                player.sendMessage(color("&cEnter a whole-number amount."));
                openQuantityDialog(player, item);
                return;
            }
            if (amount < 1 || amount > item.getMaxStackSize()) {
                player.sendMessage(color("&cAmount must be between 1 and " + item.getMaxStackSize() + "."));
                openQuantityDialog(player, item);
                return;
            }
            item.setAmount(amount);
            finalizeSelectedItem(player, item);
        }
    }

    private boolean canFit(Player p, ItemStack item) {
        int remaining=item.getAmount();
        for(ItemStack stack:p.getInventory().getStorageContents()) {
            if(stack==null || stack.getType().isAir()) remaining-=item.getMaxStackSize();
            else if(stack.isSimilar(item)) remaining-=Math.max(0,stack.getMaxStackSize()-stack.getAmount());
            if(remaining<=0) return true;
        }
        return false;
    }
    private void purchase(Player p,ItemStack item) {
        long now=System.currentTimeMillis(), delay=getConfig().getLong("buy-cooldown-ms",50);
        if(!p.hasPermission("globalshop.bypass")&&now-cooldowns.getOrDefault(p.getUniqueId(),0L)<delay)return;
        if(blacklisted(item.getType()))return;
        double unit=unitPrice(item), total=unit*item.getAmount();
        if(!Double.isFinite(total)||total<0)return;
        if(economy.getBalance(p)<total) { msg(p,"insufficient-funds",Map.of("currency",currency(),"price",money(total))); return; }
        ItemStack deliver=item.clone();
        boolean allowDrop=getConfig().getBoolean("drop-if-inventory-full",true);
        if(!allowDrop && !canFit(p,deliver)) { msg(p,"inventory-full",Map.of()); return; }
        var response=economy.withdrawPlayer(p,total);
        if(!response.transactionSuccess()) { p.sendMessage(color("&cPayment failed; no items were delivered.")); return; }
        Map<Integer,ItemStack> overflow=p.getInventory().addItem(deliver);
        if(!overflow.isEmpty()) {
            if(allowDrop) for(ItemStack left:overflow.values()) p.getWorld().dropItemNaturally(p.getLocation(),left);
            else { economy.depositPlayer(p,total); p.sendMessage(color("&cDelivery failed; your payment was refunded.")); return; }
        }
        cooldowns.put(p.getUniqueId(),now);
        if(getConfig().getBoolean("dynamic-pricing.enabled",true)) {
            double change=getConfig().getDouble("dynamic-pricing.price-change-per-trade",2);
            double min=getConfig().getDouble("dynamic-pricing.min-price",1), max=getConfig().getDouble("dynamic-pricing.max-price",100000);
            currentPrices.put(item.getType(),Math.max(min,Math.min(max,currentPrices.getOrDefault(item.getType(),unit)+change)));
            savePrices();
        }
        msg(p,"purchase-successful",Map.of("amount",String.valueOf(item.getAmount()),"item",pretty(item.getType().name()),"currency",currency(),"price",money(total)));
        openMain(p);
    }
    @EventHandler public void onClick(InventoryClickEvent e) {
        if(!(e.getWhoClicked() instanceof Player p))return;
        String title=plain(e.getView().getTitle());
        if(!title.equals(plain(mainGui.getString("titel","&7▷ Quick Buy"))) &&
           !title.equals(plain(selectionGui.getString("titel","&7▷ Select Item"))) &&
           !title.equals(plain(enchantGui.getString("titel","&7▷ Enchant Equipment")))) return;
        e.setCancelled(true);
        if(e.getClickedInventory()!=e.getView().getTopInventory())return;
        UUID id=p.getUniqueId(); ItemStack clicked=e.getCurrentItem(); if(clicked==null||clicked.getType().isAir())return;
        ItemMeta meta=clicked.getItemMeta(); String action=meta==null?null:meta.getPersistentDataContainer().get(actionKey,PersistentDataType.STRING);
        if(title.equals(plain(mainGui.getString("titel","&7▷ Quick Buy")))) {
            if(action==null)return;
            if(action.startsWith("add:")) {openSelection(p,Integer.parseInt(action.substring(4)));return;}
            if(action.startsWith("buy:")) {
                int slot=Integer.parseInt(action.substring(4)); Map<Integer,ItemStack> map=layouts.getOrDefault(id,Map.of());
                if(deleteMode.getOrDefault(id,false)){map.remove(slot);saveLayouts();msg(p,"item-deleted",Map.of("item",pretty(clicked.getType().name()),"slot",String.valueOf(slot+1)));openMain(p);return;}
                ItemStack buy=map.get(slot); if(buy!=null) purchase(p,buy.clone()); return;
            }
            if(action.startsWith("control:")) {
                String c=action.substring(8);
                switch(c) {
                    case "delete-mode" -> {deleteMode.put(id,!deleteMode.getOrDefault(id,false));msg(p,deleteMode.get(id)?"delete-mode-enabled":"delete-mode-disabled",Map.of());openMain(p);}
                    case "sort" -> {Map<Integer,ItemStack> map=layouts.get(id); if(map!=null){List<ItemStack> list=new ArrayList<>(map.values());list.sort(Comparator.comparing(x->x.getType().name()));map.clear();for(int i=0;i<list.size()&&i<slotLimit(p);i++)map.put(i,list.get(i));saveLayouts();}msg(p,"sorted",Map.of());openMain(p);}
                    case "search" -> { if(e.isRightClick()) { mainSearch.put(id,""); openMain(p); } else openSearchDialog(p,true); }
                    case "refresh" -> openMain(p);
                    case "auction-house" -> {String cmd=mainGui.getString("auction-house.command","ah");p.closeInventory();p.performCommand(cmd);}
                    default -> { }
                }
                return;
            }
        } else if(title.equals(plain(selectionGui.getString("titel","&7▷ Select Item")))) {
            if(action==null)return;
            switch(action) {
                case "prev-select" -> {selectionPage.put(id,Math.max(0,selectionPage.getOrDefault(id,0)-1));renderSelection(p);}
                case "next-select" -> {selectionPage.put(id,selectionPage.getOrDefault(id,0)+1);renderSelection(p);}
                case "cancel-select" -> openMain(p);
                case "search-select" -> openSearchDialog(p,false);
                default -> { if(action.startsWith("select:")) {
                    Material m=Material.matchMaterial(action.substring(7)); if(m==null)return;
                    if(m.getMaxDurability()>0)openEnchant(p,m);
                    else {saveSelectedItem(p,new ItemStack(m));}
                }}
            }
        } else if(title.equals(plain(enchantGui.getString("titel","&7▷ Enchant Equipment")))) {
            if(action==null)return;
            switch(action) {
                case "prev-ench" -> {enchantPage.put(id,Math.max(0,enchantPage.getOrDefault(id,0)-1));renderEnchant(p);}
                case "next-ench" -> {enchantPage.put(id,enchantPage.getOrDefault(id,0)+1);renderEnchant(p);}
                case "cancel-ench" -> openSelection(p,targetSlot.getOrDefault(id,0));
                case "confirm-ench" -> {
                    ItemStack item=new ItemStack(pendingMaterial.get(id)); ItemMeta im=item.getItemMeta();
                    for(var en:pendingEnchants.getOrDefault(id,Map.of()).entrySet()) if(en.getValue()>0)im.addEnchant(en.getKey(),en.getValue(),true);
                    item.setItemMeta(im);saveSelectedItem(p,item);
                }
                default -> { if(action.startsWith("ench:")) {
                    Enchantment en=findEnchant(action.substring(5)); if(en==null)return;
                    Map<Enchantment,Integer> selected=pendingEnchants.get(id); int level=selected.getOrDefault(en,0)+1;
                    if(level>en.getMaxLevel())level=0;
                    if(level==0)selected.remove(en);else selected.put(en,level);
                    renderEnchant(p);
                }}
            }
        }
    }
    private void saveSelectedItem(Player p,ItemStack item) {
        openQuantityDialog(p, item);
    }
    private void finalizeSelectedItem(Player p,ItemStack item) {
        UUID id=p.getUniqueId(); int slot=targetSlot.getOrDefault(id,0);
        if(slot>=slotLimit(p)){msg(p,"no-permission-slot",Map.of("slot",String.valueOf(slot+1)));openMain(p);return;}
        layouts.computeIfAbsent(id,k->new HashMap<>()).put(slot,item.clone());saveLayouts();
        msg(p,"item-added",Map.of("item",pretty(item.getType().name()),"amount",String.valueOf(item.getAmount()),"slot",String.valueOf(slot+1)));
        openMain(p);
    }
    @EventHandler public void onDrag(InventoryDragEvent e) {
        String title=plain(e.getView().getTitle());
        if(title.equals(plain(mainGui.getString("titel","&7▷ Quick Buy")))||
           title.equals(plain(selectionGui.getString("titel","&7▷ Select Item")))||
           title.equals(plain(enchantGui.getString("titel","&7▷ Enchant Equipment")))) e.setCancelled(true);
    }
    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args) {
        if(!(sender instanceof Player p)) {
            if(args.length>0&&args[0].equalsIgnoreCase("reload")&&sender.hasPermission("globalshop.admin")){reloadPlugin();sender.sendMessage("McGlobalShop reloaded.");return true;}
            sender.sendMessage("Players only.");return true;
        }
        if(args.length>0&&args[0].equalsIgnoreCase("reload")) {
            if(!p.hasPermission("globalshop.admin")){msg(p,"no-permission",Map.of());return true;}
            reloadPlugin();msg(p,"reload-success",Map.of());return true;
        }
        if(args.length>0&&args[0].equalsIgnoreCase("economy")) {
            if(!p.hasPermission("globalshop.admin")){msg(p,"no-permission",Map.of());return true;}
            p.sendMessage(color("&bGlobalShop economy: &f"+economy.getName()+" &7| Balance: &a"+money(economy.getBalance(p))));return true;
        }
        openMain(p);return true;
    }
    private void reloadPlugin() { reloadConfig();loadFiles();loadPrices();loadLayouts(); }
    @Override public List<String> onTabComplete(CommandSender s,Command c,String a,String[] args) {
        if(args.length==1)return Arrays.asList("reload","economy").stream().filter(x->x.startsWith(args[0].toLowerCase(Locale.ROOT))).toList();
        return List.of();
    }
}
