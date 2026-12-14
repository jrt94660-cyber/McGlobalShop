package com.manilamc.quickbuy;

import net.milkbowl.vault.economy.Economy;
import org.bukkit.Bukkit;
import org.bukkit.ChatColor;
import org.bukkit.Material;
import org.bukkit.NamespacedKey;
import org.bukkit.command.Command;
import org.bukkit.command.CommandSender;
import org.bukkit.configuration.ConfigurationSection;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.inventory.InventoryClickEvent;
import org.bukkit.event.inventory.InventoryDragEvent;
import org.bukkit.inventory.Inventory;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.persistence.PersistentDataType;
import org.bukkit.plugin.RegisteredServiceProvider;
import org.bukkit.plugin.java.JavaPlugin;

import java.io.File;
import java.sql.*;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;

public final class ManilaMCQuickBuy extends JavaPlugin implements Listener {
    private Economy economy;
    private Connection database;
    private YamlConfiguration catalogue;
    private File catalogueFile;
    private final Map<UUID, Long> lastPurchase = new ConcurrentHashMap<>();
    private final Map<String, Double> multipliers = new ConcurrentHashMap<>();
    private NamespacedKey itemIdKey;

    @Override public void onEnable() {
        saveDefaultConfig();
        saveResource("items.yml", false);
        saveResource("pricing.yml", false);
        catalogueFile = new File(getDataFolder(), "items.yml");
        catalogue = YamlConfiguration.loadConfiguration(catalogueFile);
        itemIdKey = new NamespacedKey(this, "catalogue_id");
        if (!setupEconomy()) {
            getLogger().severe("Vault economy provider not found. Disabling ManilaMCQuickBuy.");
            getServer().getPluginManager().disablePlugin(this);
            return;
        }
        try { openDatabase(); loadPrices(); }
        catch (Exception ex) { getLogger().severe("Could not initialize QuickBuy storage: " + ex.getMessage()); getServer().getPluginManager().disablePlugin(this); return; }
        Bukkit.getPluginManager().registerEvents(this, this);
        Objects.requireNonNull(getCommand("quickbuy")).setExecutor(this);
        Objects.requireNonNull(getCommand("shop")).setExecutor(this);
        getLogger().info("ManilaMCQuickBuy enabled. Vault economy connected.");
    }

    @Override public void onDisable() {
        savePrices();
        try { if (database != null) database.close(); } catch (SQLException ignored) {}
    }

    private boolean setupEconomy() {
        if (getServer().getPluginManager().getPlugin("Vault") == null) return false;
        RegisteredServiceProvider<Economy> provider = getServer().getServicesManager().getRegistration(Economy.class);
        if (provider == null) return false;
        economy = provider.getProvider();
        return economy != null;
    }

    private void openDatabase() throws SQLException {
        File dbFile = new File(getDataFolder(), getConfig().getString("storage.file", "quickbuy.db"));
        database = DriverManager.getConnection("jdbc:sqlite:" + dbFile.getAbsolutePath());
        try (Statement st = database.createStatement()) {
            st.executeUpdate("CREATE TABLE IF NOT EXISTS player_pins (uuid TEXT NOT NULL, slot INTEGER NOT NULL, item_id TEXT NOT NULL, PRIMARY KEY(uuid, slot))");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS transactions (id INTEGER PRIMARY KEY AUTOINCREMENT, uuid TEXT NOT NULL, player TEXT NOT NULL, item_id TEXT NOT NULL, amount INTEGER NOT NULL, unit_price REAL NOT NULL, total REAL NOT NULL, created_at INTEGER NOT NULL)");
            st.executeUpdate("CREATE TABLE IF NOT EXISTS dynamic_prices (item_id TEXT PRIMARY KEY, multiplier REAL NOT NULL, last_decay INTEGER NOT NULL)");
        }
    }

    private void loadPrices() throws SQLException {
        try (Statement st = database.createStatement(); ResultSet rs = st.executeQuery("SELECT item_id,multiplier FROM dynamic_prices")) {
            while (rs.next()) multipliers.put(rs.getString(1), rs.getDouble(2));
        }
    }
    private void savePrices() {
        if (database == null) return;
        try (PreparedStatement ps = database.prepareStatement("INSERT INTO dynamic_prices(item_id,multiplier,last_decay) VALUES(?,?,?) ON CONFLICT(item_id) DO UPDATE SET multiplier=excluded.multiplier,last_decay=excluded.last_decay")) {
            for (var e : multipliers.entrySet()) { ps.setString(1,e.getKey()); ps.setDouble(2,e.getValue()); ps.setLong(3,System.currentTimeMillis()); ps.addBatch(); }
            ps.executeBatch();
        } catch (SQLException ex) { getLogger().warning("Could not save dynamic prices: " + ex.getMessage()); }
    }

    private String color(String text) { return ChatColor.translateAlternateColorCodes('&', text == null ? "" : text); }
    private String msg(String key) { return color(getConfig().getString("messages.prefix", "") + getConfig().getString("messages." + key, "")); }
    private void tell(Player p, String key) { p.sendMessage(msg(key)); }
    private Set<String> itemIds() {
        ConfigurationSection sec = catalogue.getConfigurationSection("items");
        return sec == null ? Collections.emptySet() : sec.getKeys(false);
    }
    private ItemStack getItem(String id) {
        ItemStack item = catalogue.getItemStack("items." + id + ".item");
        if (item != null && item.getType() != Material.AIR) return item.clone();
        String mat = catalogue.getString("items." + id + ".material", "STONE");
        Material material = Material.matchMaterial(mat);
        if (material == null) return new ItemStack(Material.BARRIER);
        ItemStack result = new ItemStack(material);
        ItemMeta meta = result.getItemMeta();
        if (meta != null) {
            String name = catalogue.getString("items." + id + ".name");
            if (name != null) meta.setDisplayName(color(name));
            List<String> lore = catalogue.getStringList("items." + id + ".lore");
            if (!lore.isEmpty()) meta.setLore(lore.stream().map(this::color).toList());
            result.setItemMeta(meta);
        }
        return result;
    }
    private double basePrice(String id) { return catalogue.getDouble("items." + id + ".price", -1); }
    private boolean dynamic(String id) { return catalogue.getBoolean("items." + id + ".dynamic", false) && getConfig().getBoolean("pricing.dynamic.enabled", true); }
    private double price(String id) {
        double base = basePrice(id);
        if (base < 0) return -1;
        if (!dynamic(id)) return base;
        decay(id);
        return base * multipliers.getOrDefault(id, 1.0);
    }
    private void decay(String id) {
        // Decay is performed on access and persisted; purchase activity alone raises the multiplier.
        try (PreparedStatement ps = database.prepareStatement("SELECT last_decay FROM dynamic_prices WHERE item_id=?")) {
            ps.setString(1,id);
            try (ResultSet rs = ps.executeQuery()) {
                if (rs.next()) {
                    long last = rs.getLong(1), interval = getConfig().getLong("pricing.dynamic.decrease-interval-minutes",30) * 60000L;
                    if (interval > 0 && System.currentTimeMillis() - last >= interval) {
                        long steps = (System.currentTimeMillis()-last)/interval;
                        double drop = steps * getConfig().getDouble("pricing.dynamic.decrease-per-interval",1.0) / 100.0;
                        double min = getConfig().getDouble("pricing.dynamic.minimum-multiplier",0.5);
                        multipliers.put(id, Math.max(min, multipliers.getOrDefault(id,1.0)-drop));
                        try (PreparedStatement up = database.prepareStatement("UPDATE dynamic_prices SET last_decay=? WHERE item_id=?")) { up.setLong(1,System.currentTimeMillis()); up.setString(2,id); up.executeUpdate(); }
                    }
                }
            }
        } catch (SQLException ex) { getLogger().warning("Price decay failed: " + ex.getMessage()); }
    }

    private void openMenu(Player player) {
        int size = Math.max(9, Math.min(54, getConfig().getInt("menu.rows",6)*9));
        Inventory inv = Bukkit.createInventory(null,size,color(getConfig().getString("menu.title","&8ManilaMC QuickBuy")));
        List<String> ids = new ArrayList<>(itemIds()); ids.sort(String.CASE_INSENSITIVE_ORDER);
        int limit = Math.min(45, size-9);
        for (int i=0;i<Math.min(limit,ids.size());i++) {
            String id=ids.get(i); ItemStack item=getItem(id); ItemMeta meta=item.getItemMeta();
            if (meta != null) {
                List<String> lore=meta.hasLore()?new ArrayList<>(meta.getLore()):new ArrayList<>();
                lore.add(color("&7Price: &a"+format(price(id))));
                lore.add(color("&8Left-click: buy 1 | Right-click: buy 64"));
                lore.add(color("&8Shift-click: pin to your QuickBuy"));
                meta.setLore(lore); meta.getPersistentDataContainer().set(itemIdKey,PersistentDataType.STRING,id); item.setItemMeta(meta);
            }
            inv.setItem(i,item);
        }
        ItemStack info = new ItemStack(Material.NETHER_STAR); ItemMeta im=info.getItemMeta();
        if(im!=null){im.setDisplayName(color("&bYour QuickBuy"));im.setLore(List.of(color("&7Shift-click an item to pin it."),color("&7Use /quickbuy pins to view pinned items.")));info.setItemMeta(im);}
        inv.setItem(size-5,info);
        ItemStack close=new ItemStack(Material.BARRIER);ItemMeta cm=close.getItemMeta();if(cm!=null){cm.setDisplayName(color("&cClose"));close.setItemMeta(cm);}inv.setItem(size-1,close);
        player.openInventory(inv);
    }
    private String format(double amount) { return String.format(Locale.US,"%,.2f",amount).replaceAll("\\.00$",""); }

    @EventHandler public void onClick(InventoryClickEvent event) {
        if (!(event.getWhoClicked() instanceof Player player)) return;
        if (!ChatColor.stripColor(event.getView().getTitle()).equals(ChatColor.stripColor(color(getConfig().getString("menu.title","&8ManilaMC QuickBuy"))))) return;
        event.setCancelled(true);
        if (event.getClickedInventory()==null || event.getClickedInventory()!=event.getView().getTopInventory()) return;
        ItemStack clicked=event.getCurrentItem(); if(clicked==null || clicked.getType()==Material.AIR) return;
        if(clicked.getType()==Material.BARRIER) { player.closeInventory(); return; }
        ItemMeta meta=clicked.getItemMeta(); if(meta==null) return;
        String id=meta.getPersistentDataContainer().get(itemIdKey,PersistentDataType.STRING);
        if(id==null) return;
        if(event.isShiftClick()) { pin(player,id); player.sendMessage(color("&aPinned "+id+" to your QuickBuy.")); return; }
        int amount=event.isRightClick()?64:1; purchase(player,id,amount);
    }
    @EventHandler public void onDrag(InventoryDragEvent event) {
        if (ChatColor.stripColor(event.getView().getTitle()).equals(ChatColor.stripColor(color(getConfig().getString("menu.title","&8ManilaMC QuickBuy"))))) event.setCancelled(true);
    }

    private void pin(Player p,String id) {
        try {
            int slots=getConfig().getInt("menu.personal-slots",45);
            try(PreparedStatement check=database.prepareStatement("SELECT slot FROM player_pins WHERE uuid=? AND item_id=?")) {
                check.setString(1,p.getUniqueId().toString());check.setString(2,id);
                try(ResultSet rs=check.executeQuery()){if(rs.next()){try(PreparedStatement del=database.prepareStatement("DELETE FROM player_pins WHERE uuid=? AND item_id=?")){del.setString(1,p.getUniqueId().toString());del.setString(2,id);del.executeUpdate();}return;}}
            }
            try(PreparedStatement find=database.prepareStatement("SELECT slot FROM player_pins WHERE uuid=?")) {
                find.setString(1,p.getUniqueId().toString());boolean[] used=new boolean[slots];
                try(ResultSet rs=find.executeQuery()){while(rs.next()){int s=rs.getInt(1);if(s>=0&&s<slots)used[s]=true;}}
                int free=-1;for(int i=0;i<slots;i++)if(!used[i]){free=i;break;}
                if(free<0){p.sendMessage(color("&cYour QuickBuy pin slots are full."));return;}
                try(PreparedStatement ins=database.prepareStatement("INSERT INTO player_pins(uuid,slot,item_id) VALUES(?,?,?)")){ins.setString(1,p.getUniqueId().toString());ins.setInt(2,free);ins.setString(3,id);ins.executeUpdate();}
            }
        } catch(SQLException ex){getLogger().warning("Pin save failed: "+ex.getMessage());}
    }

    private void purchase(Player p,String id,int amount) {
        if(!itemIds().contains(id)){tell(p,"not-found");return;}
        long now=System.currentTimeMillis(), cooldown=getConfig().getLong("purchase.cooldown-milliseconds",350);
        if(!p.hasPermission("manilaquickbuy.bypass") && now-lastPurchase.getOrDefault(p.getUniqueId(),0L)<cooldown)return;
        ItemStack template=getItem(id); if(template.getType()==Material.BARRIER){tell(p,"not-found");return;}
        amount=Math.max(1,Math.min(64,amount)); double unit=price(id),total=unit*amount;
        if(unit<0 || !Double.isFinite(total)){tell(p,"not-found");return;}
        if(economy.getBalance(p)<total){p.sendMessage(color(msg("insufficient-funds").replace("%cost%",format(total)).replace("%balance%",format(economy.getBalance(p)))));return;}
        ItemStack delivery=template.clone(); delivery.setAmount(amount);
        if(p.getInventory().firstEmpty()==-1 && !p.getInventory().containsAtLeast(delivery,amount)){p.sendMessage(color("&cYour inventory is full."));return;}
        var response=economy.withdrawPlayer(p,total);
        if(!response.transactionSuccess()){p.sendMessage(color("&cPayment failed. No items were delivered."));return;}
        try {
            Map<Integer,ItemStack> overflow=p.getInventory().addItem(delivery);
            if(!overflow.isEmpty()) { economy.depositPlayer(p,total); p.sendMessage(color("&cDelivery failed; your payment was refunded.")); return; }
            lastPurchase.put(p.getUniqueId(),now);
            if(dynamic(id)) {
                double next=multipliers.getOrDefault(id,1.0)+getConfig().getDouble("pricing.dynamic.increase-per-purchase",2.0)/100.0;
                multipliers.put(id,Math.min(getConfig().getDouble("pricing.dynamic.maximum-multiplier",3.0),next));
                savePrices();
            }
            if(getConfig().getBoolean("purchase.log-transactions",true)) {
                try(PreparedStatement ps=database.prepareStatement("INSERT INTO transactions(uuid,player,item_id,amount,unit_price,total,created_at) VALUES(?,?,?,?,?,?,?)")) {
                    ps.setString(1,p.getUniqueId().toString());ps.setString(2,p.getName());ps.setString(3,id);ps.setInt(4,amount);ps.setDouble(5,unit);ps.setDouble(6,total);ps.setLong(7,now);ps.executeUpdate();
                }
            }
            p.sendMessage(color(msg("purchased").replace("%amount%",String.valueOf(amount)).replace("%item%",id).replace("%cost%",format(total))));
        } catch(SQLException ex) { getLogger().warning("Transaction logging failed: "+ex.getMessage()); }
    }

    @Override public boolean onCommand(CommandSender sender,Command command,String label,String[] args) {
        if(command.getName().equalsIgnoreCase("shop")) {
            if(sender instanceof Player p){openMenu(p);return true;} sender.sendMessage("Players only.");return true;
        }
        if(args.length==0){if(sender instanceof Player p)openMenu(p);else sender.sendMessage("Use /quickbuy reload");return true;}
        String sub=args[0].toLowerCase(Locale.ROOT);
        if(sub.equals("reload")){if(!sender.hasPermission("manilaquickbuy.admin")){sender.sendMessage(msg("no-permission"));return true;}reloadConfig();catalogue=YamlConfiguration.loadConfiguration(catalogueFile);sender.sendMessage(msg("reloaded"));return true;}
        if(!sender.hasPermission("manilaquickbuy.editor")){sender.sendMessage(msg("no-permission"));return true;}
        if(sub.equals("add") && sender instanceof Player p) {
            if(args.length<2){p.sendMessage(color("&cUsage: /quickbuy add <price> [category]"));return true;}
            ItemStack hand=p.getInventory().getItemInMainHand(); if(hand.getType()==Material.AIR){p.sendMessage(color("&cHold an item first."));return true;}
            double price;try{price=Double.parseDouble(args[1]);}catch(NumberFormatException ex){p.sendMessage(color("&cInvalid price."));return true;}
            if(!Double.isFinite(price)||price<0){p.sendMessage(color("&cPrice must be zero or greater."));return true;}
            String id=hand.getType().name().toLowerCase(Locale.ROOT);
            String path="items."+id;catalogue.set(path+".item",hand.clone());catalogue.set(path+".price",price);catalogue.set(path+".category",args.length>2?args[2]:"misc");catalogue.set(path+".dynamic",false);
            saveCatalogue();p.sendMessage(color(msg("added").replace("%item%",id)));return true;
        }
        if(sub.equals("remove")&&args.length>1){catalogue.set("items."+args[1],null);saveCatalogue();sender.sendMessage(color(msg("removed").replace("%item%",args[1])));return true;}
        if(sub.equals("price")&&args.length>2){try{double v=Double.parseDouble(args[2]);if(v<0||!Double.isFinite(v))throw new NumberFormatException();catalogue.set("items."+args[1]+".price",v);saveCatalogue();sender.sendMessage(color("&aPrice updated."));}catch(NumberFormatException ex){sender.sendMessage(color("&cInvalid price."));}return true;}
        if(sub.equals("dynamic")&&args.length>1){String path="items."+args[1]+".dynamic";catalogue.set(path,!catalogue.getBoolean(path));saveCatalogue();sender.sendMessage(color("&aDynamic pricing: "+catalogue.getBoolean(path)));return true;}
        if(sub.equals("history")&&args.length>1){showHistory(sender,args[1]);return true;}
        sender.sendMessage(color("&e/quickbuy | add <price> [category] | remove <id> | price <id> <amount> | dynamic <id> | reload | history <player>"));
        return true;
    }
    private void showHistory(CommandSender sender,String name) {
        try(PreparedStatement ps=database.prepareStatement("SELECT item_id,amount,total,created_at FROM transactions WHERE player=? ORDER BY id DESC LIMIT 10")) {
            ps.setString(1,name);try(ResultSet rs=ps.executeQuery()){sender.sendMessage(color("&bRecent QuickBuy purchases for "+name+":"));while(rs.next())sender.sendMessage(color("&7"+rs.getInt("amount")+"x "+rs.getString("item_id")+" &8- &a"+format(rs.getDouble("total"))+" &8("+new java.util.Date(rs.getLong("created_at"))+")"));}
        }catch(SQLException ex){sender.sendMessage(color("&cCould not load history."));}
    }
    private void saveCatalogue(){try{catalogue.save(catalogueFile);}catch(Exception ex){getLogger().severe("Could not save items.yml: "+ex.getMessage());}}
}
