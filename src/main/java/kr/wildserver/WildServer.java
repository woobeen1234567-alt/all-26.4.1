package kr.wildserver;

import io.papermc.paper.event.player.AsyncChatEvent;
import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.Bukkit;
import org.bukkit.Chunk;
import org.bukkit.ChunkSnapshot;
import org.bukkit.GameMode;
import org.bukkit.Location;
import org.bukkit.Material;
import org.bukkit.World;
import org.bukkit.block.Block;
import org.bukkit.block.data.Ageable;
import org.bukkit.command.Command;
import org.bukkit.command.CommandExecutor;
import org.bukkit.command.CommandSender;
import org.bukkit.command.TabCompleter;
import org.bukkit.configuration.file.YamlConfiguration;
import org.bukkit.entity.Creeper;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.EventPriority;
import org.bukkit.event.Listener;
import org.bukkit.event.block.Action;
import org.bukkit.event.block.BlockBreakEvent;
import org.bukkit.event.block.BlockExplodeEvent;
import org.bukkit.event.block.BlockGrowEvent;
import org.bukkit.event.block.BlockPlaceEvent;
import org.bukkit.event.entity.EntityChangeBlockEvent;
import org.bukkit.event.entity.EntityExplodeEvent;
import org.bukkit.event.entity.EntityInteractEvent;
import org.bukkit.event.player.PlayerBucketEmptyEvent;
import org.bukkit.event.player.PlayerBucketFillEvent;
import org.bukkit.event.player.PlayerInteractEvent;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.event.world.ChunkLoadEvent;
import org.bukkit.event.world.ChunkUnloadEvent;
import org.bukkit.inventory.EquipmentSlot;
import org.bukkit.inventory.ItemStack;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 야생서버 올인원 플러그인
 * 1) 철 교환       : /교환
 * 2) 농작물        : 10초마다 1단계 성장, 농지 밟아도 안 망가짐, 수확하면 바로 다시 심기
 * 3) 땅(부동산)    : 막대기 우클릭 → "예"로 구매/판매, 산 땅은 주인만 건설, /땅팔기
 * 4) 안전          : 크리퍼가 터져도 블록 안 부서짐, 접속하면 저항 효과
 */
public class WildServer extends JavaPlugin implements Listener, CommandExecutor, TabCompleter {

    private static final String PREFIX = "§a[야생] §f";
    /** 한 변의 청크 수. 2 = 2x2 = 4청크 */
    private static final int PLOT_CHUNKS = 2;
    private static final List<String> TARGETS = List.of("다이아", "파편", "네더라이트");

    private static final List<String> DEFAULT_CROPS = List.of(
            "WHEAT", "CARROTS", "POTATOES", "BEETROOTS", "NETHER_WART",
            "MELON_STEM", "PUMPKIN_STEM", "SWEET_BERRY_BUSH", "COCOA",
            "TORCHFLOWER_CROP", "PITCHER_CROP");

    /** 작물 블록 → 다시 심을 때 쓰는 씨앗(아이템) */
    private static final Map<Material, Material> SEEDS = Map.of(
            Material.WHEAT, Material.WHEAT_SEEDS,
            Material.CARROTS, Material.CARROT,
            Material.POTATOES, Material.POTATO,
            Material.BEETROOTS, Material.BEETROOT_SEEDS,
            Material.NETHER_WART, Material.NETHER_WART);

    private record PlotKey(String world, int x, int z) {}
    private record Plot(UUID owner, String ownerName) {}
    private record Pending(PlotKey key, long expiresAt, boolean sell) {}
    private record Price(Material material, int amount, String label) {}
    private record ChunkKey(UUID world, int x, int z) {}

    private YamlConfiguration settings;
    private final Map<PlotKey, Plot> plots = new HashMap<>();
    private final Map<UUID, Pending> pending = new ConcurrentHashMap<>();
    private final Set<Material> cropTypes = EnumSet.noneOf(Material.class);
    /** 청크별로 추적 중인 농작물 위치 (청크 안 좌표를 int 하나로 압축) */
    private final Map<ChunkKey, Set<Integer>> crops = new HashMap<>();
    private boolean preventTrample;

    // =====================================================================
    // 시작 / 설정
    // =====================================================================
    @Override
    public void onEnable() {
        loadSettings();
        migrateOldPlots();
        loadPlots();

        for (String n : DEFAULT_CROPS) {
            Material m = Material.matchMaterial(n);
            if (m != null) cropTypes.add(m);
        }
        preventTrample = settings.getBoolean("crops.prevent-trample", true);

        Bukkit.getPluginManager().registerEvents(this, this);
        getCommand("교환").setExecutor(this);
        getCommand("교환").setTabCompleter(this);
        getCommand("땅팔기").setExecutor(this);

        startCropGrowth();
        getLogger().info("WildServer 켜짐: 철 교환 / 농작물 / 땅 / 안전 기능 (땅 " + plots.size() + "개)");
    }

    private void loadSettings() {
        getDataFolder().mkdirs();
        File f = new File(getDataFolder(), "settings.yml");
        settings = YamlConfiguration.loadConfiguration(f);
        settings.addDefault("exchange.iron-per-diamond", 3);
        settings.addDefault("exchange.iron-per-scrap", 30);
        settings.addDefault("exchange.iron-per-netherite", 90);
        settings.addDefault("crops.growth-seconds", 10);
        settings.addDefault("crops.prevent-trample", true);
        settings.addDefault("crops.auto-replant", true);
        settings.addDefault("land.price.iron", 30);
        settings.addDefault("land.price.emerald", 3);
        settings.addDefault("land.price.diamond", 10);
        settings.addDefault("land.refund-iron", 15);
        settings.addDefault("land.confirm-seconds", 30);
        settings.addDefault("land.build-on-unowned", true);
        settings.addDefault("safe.creeper-no-block-damage", true);
        settings.addDefault("safe.join-resistance.enabled", true);
        settings.addDefault("safe.join-resistance.seconds", 5);
        settings.addDefault("safe.join-resistance.level", 5);
        settings.addDefault("safe.join-resistance.first-join-only", false);
        settings.options().copyDefaults(true);
        try {
            settings.save(f);
        } catch (IOException ex) {
            getLogger().warning("settings.yml 저장 실패: " + ex.getMessage());
        }
    }

    /** 예전 LandClaim 플러그인에서 산 땅 목록이 있으면 그대로 가져옴 */
    private void migrateOldPlots() {
        File mine = new File(getDataFolder(), "plots.yml");
        File old = new File(getDataFolder().getParentFile(), "LandClaim/plots.yml");
        if (!mine.exists() && old.exists()) {
            try {
                Files.copy(old.toPath(), mine.toPath());
                getLogger().info("예전 LandClaim의 땅 목록을 가져왔어요.");
            } catch (IOException ex) {
                getLogger().warning("예전 땅 목록 가져오기 실패: " + ex.getMessage());
            }
        }
    }

    // =====================================================================
    // 명령어: /교환, /땅팔기
    // =====================================================================
    @Override
    public boolean onCommand(CommandSender sender, Command cmd, String label, String[] args) {
        if (!(sender instanceof Player p)) {
            sender.sendMessage("플레이어만 사용할 수 있어요.");
            return true;
        }
        if (cmd.getName().equals("땅팔기")) {
            Location loc = p.getLocation();
            PlotKey key = keyAt(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockZ());
            Plot owned = plots.get(key);
            if (owned == null) {
                p.sendMessage(PREFIX + "§c여기는 주인이 없는 땅이에요.");
            } else if (!owned.owner().equals(p.getUniqueId())) {
                p.sendMessage(PREFIX + "§c내 땅이 아니에요. (주인: " + owned.ownerName() + ")");
            } else {
                promptSell(p, key);
            }
            return true;
        }
        exchange(p, args);
        return true;
    }

    @Override
    public List<String> onTabComplete(CommandSender s, Command c, String l, String[] args) {
        List<String> out = new ArrayList<>();
        if (args.length == 1) {
            out.addAll(TARGETS);
            out.add("철");
        } else if (args.length == 2 && args[0].equals("철")) {
            out.addAll(TARGETS);
        } else if ((args.length == 2 && TARGETS.contains(args[0])) || (args.length == 3 && args[0].equals("철"))) {
            out.addAll(List.of("1", "10", "전체"));
        }
        String last = args[args.length - 1];
        out.removeIf(x -> !x.startsWith(last));
        return out;
    }

    // =====================================================================
    // 1) 철 교환
    // =====================================================================
    private Material materialOf(String name) {
        return switch (name) {
            case "다이아" -> Material.DIAMOND;
            case "파편" -> Material.NETHERITE_SCRAP;
            case "네더라이트" -> Material.NETHERITE_INGOT;
            default -> null;
        };
    }

    private int ironCostOf(String name) {
        return switch (name) {
            case "다이아" -> settings.getInt("exchange.iron-per-diamond", 3);
            case "파편" -> settings.getInt("exchange.iron-per-scrap", 30);
            case "네더라이트" -> settings.getInt("exchange.iron-per-netherite", 90);
            default -> 0;
        };
    }

    private void exchange(Player p, String[] args) {
        if (args.length == 0) {
            sendExchangeHelp(p);
            return;
        }
        boolean reverse = args[0].equals("철");
        int idx = reverse ? 1 : 0;
        if (args.length <= idx || !TARGETS.contains(args[idx])) {
            sendExchangeHelp(p);
            return;
        }

        String target = args[idx];
        Material mat = materialOf(target);
        int cost = ironCostOf(target);
        String amountArg = args.length > idx + 1 ? args[idx + 1] : "1";

        if (reverse) {
            int have = count(p, mat);
            int amount = parseAmount(amountArg, have);
            if (amount <= 0) { p.sendMessage(PREFIX + "§c개수가 올바르지 않아요."); return; }
            if (have < amount) { p.sendMessage(PREFIX + "§c" + target + "이(가) 부족해요. (보유 " + have + "개)"); return; }
            take(p, mat, amount);
            give(p, Material.IRON_INGOT, amount * cost);
            p.sendMessage(PREFIX + target + " §e" + amount + "개§f → 철 §e" + (amount * cost) + "개§f 교환 완료!");
        } else {
            int ironHave = count(p, Material.IRON_INGOT);
            int amount = parseAmount(amountArg, ironHave / cost);
            if (amount <= 0) { p.sendMessage(PREFIX + "§c개수가 올바르지 않거나 철이 부족해요. (필요: 개당 철 " + cost + "개)"); return; }
            int need = amount * cost;
            if (ironHave < need) { p.sendMessage(PREFIX + "§c철이 부족해요. (필요 " + need + "개 / 보유 " + ironHave + "개)"); return; }
            take(p, Material.IRON_INGOT, need);
            give(p, mat, amount);
            p.sendMessage(PREFIX + "철 §e" + need + "개§f → " + target + " §e" + amount + "개§f 교환 완료!");
        }
    }

    private void sendExchangeHelp(Player p) {
        p.sendMessage(PREFIX + "철 교환 사용법");
        p.sendMessage("§7/교환 <다이아|파편|네더라이트> [개수|전체] §f- 철로 교환");
        p.sendMessage("§7/교환 철 <다이아|파편|네더라이트> [개수|전체] §f- 철로 되돌리기");
        p.sendMessage("§8비율: 철 " + ironCostOf("다이아") + "개=다이아 1, 철 " + ironCostOf("파편")
                + "개=파편 1, 철 " + ironCostOf("네더라이트") + "개=네더라이트 1");
    }

    private int parseAmount(String s, int max) {
        if (s.equals("전체") || s.equalsIgnoreCase("all")) return max;
        try { return Integer.parseInt(s); } catch (NumberFormatException e) { return -1; }
    }

    // =====================================================================
    // 2) 농작물: 빨리 자라기 / 밟기 방지 / 자동 재심기
    // =====================================================================
    private static int pack(int lx, int y, int lz) {
        return (lx << 16) | (lz << 12) | (y + 2048);
    }

    private void startCropGrowth() {
        for (World w : Bukkit.getWorlds()) {
            for (Chunk c : w.getLoadedChunks()) scanChunk(c);
        }
        long period = Math.max(1, settings.getInt("crops.growth-seconds", 10)) * 20L;
        Bukkit.getScheduler().runTaskTimer(this, this::growAll, period, period);
    }

    private void growAll() {
        for (Map.Entry<ChunkKey, Set<Integer>> entry : crops.entrySet()) {
            ChunkKey key = entry.getKey();
            World w = Bukkit.getWorld(key.world());
            if (w == null) continue;

            Iterator<Integer> it = entry.getValue().iterator();
            while (it.hasNext()) {
                int p = it.next();
                int x = (key.x() << 4) + ((p >> 16) & 15);
                int z = (key.z() << 4) + ((p >> 12) & 15);
                int y = (p & 0xFFF) - 2048;

                Block b = w.getBlockAt(x, y, z);
                if (!cropTypes.contains(b.getType())) {
                    it.remove(); // 사라진 농작물은 목록에서 제거
                    continue;
                }
                if (b.getBlockData() instanceof Ageable a && a.getAge() < a.getMaximumAge()) {
                    a.setAge(a.getAge() + 1);
                    b.setBlockData(a, false);
                }
            }
        }
    }

    private void scanChunk(Chunk chunk) {
        World w = chunk.getWorld();
        ChunkKey key = new ChunkKey(w.getUID(), chunk.getX(), chunk.getZ());
        ChunkSnapshot snap = chunk.getChunkSnapshot();
        int minY = w.getMinHeight();

        Bukkit.getScheduler().runTaskAsynchronously(this, () -> {
            Set<Integer> found = new HashSet<>();
            for (int x = 0; x < 16; x++) {
                for (int z = 0; z < 16; z++) {
                    int top = snap.getHighestBlockYAt(x, z);
                    for (int y = minY; y <= top; y++) {
                        if (cropTypes.contains(snap.getBlockType(x, y, z))) {
                            found.add(pack(x, y, z));
                        }
                    }
                }
            }
            if (found.isEmpty()) return;
            Bukkit.getScheduler().runTask(this, () -> {
                if (w.isChunkLoaded(key.x(), key.z())) {
                    crops.computeIfAbsent(key, k -> new HashSet<>()).addAll(found);
                }
            });
        });
    }

    private void track(Block b) {
        if (!cropTypes.contains(b.getType())) return;
        ChunkKey key = new ChunkKey(b.getWorld().getUID(), b.getX() >> 4, b.getZ() >> 4);
        crops.computeIfAbsent(key, k -> new HashSet<>())
                .add(pack(b.getX() & 15, b.getY(), b.getZ() & 15));
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCropPlace(BlockPlaceEvent e) {
        track(e.getBlockPlaced());
    }

    @EventHandler(priority = EventPriority.MONITOR, ignoreCancelled = true)
    public void onCropGrow(BlockGrowEvent e) {
        track(e.getBlock());
    }

    @EventHandler
    public void onChunkLoad(ChunkLoadEvent e) {
        scanChunk(e.getChunk());
    }

    @EventHandler
    public void onChunkUnload(ChunkUnloadEvent e) {
        Chunk c = e.getChunk();
        crops.remove(new ChunkKey(c.getWorld().getUID(), c.getX(), c.getZ()));
    }

    // ----- 농지 밟아도 안 망가지게 -----
    @EventHandler(ignoreCancelled = true)
    public void onPlayerTrample(PlayerInteractEvent e) {
        if (preventTrample && e.getAction() == Action.PHYSICAL
                && e.getClickedBlock() != null
                && e.getClickedBlock().getType() == Material.FARMLAND) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onEntityTrample(EntityInteractEvent e) {
        if (preventTrample && e.getBlock().getType() == Material.FARMLAND) {
            e.setCancelled(true);
        }
    }

    @EventHandler(ignoreCancelled = true)
    public void onFarmlandChange(EntityChangeBlockEvent e) {
        if (preventTrample && e.getBlock().getType() == Material.FARMLAND
                && e.getTo() == Material.DIRT) {
            e.setCancelled(true);
        }
    }

    // ----- 자동 재심기: 다 자란 작물을 부수거나 우클릭하면 수확 + 바로 다시 심기 -----
    /** 작물을 부수는 순간 수확하고 바로 다시 심음 (보호 검사 뒤에 실행되도록 가장 늦게) */
    @EventHandler(priority = EventPriority.HIGHEST, ignoreCancelled = true)
    public void onCropBreak(BlockBreakEvent e) {
        if (!settings.getBoolean("crops.auto-replant", true)) return;
        Player p = e.getPlayer();
        if (p.getGameMode() == GameMode.CREATIVE) return;

        Block block = e.getBlock();
        Material seed = SEEDS.get(block.getType());
        if (seed == null) return;
        if (!(block.getBlockData() instanceof Ageable crop) || crop.getAge() < crop.getMaximumAge()) return;
        if (!canBuild(p, block)) return;

        e.setCancelled(true);
        harvest(p, block, crop, seed, p.getInventory().getItemInMainHand());
    }

    /** 다 자란 작물을 우클릭해도 수확하고 바로 다시 심음 */
    @EventHandler(ignoreCancelled = true)
    public void onCropRightClick(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK || e.getHand() != EquipmentSlot.HAND) return;
        if (!settings.getBoolean("crops.auto-replant", true)) return;

        Block block = e.getClickedBlock();
        if (block == null) return;
        Material seed = SEEDS.get(block.getType());
        if (seed == null) return;
        if (!(block.getBlockData() instanceof Ageable crop) || crop.getAge() < crop.getMaximumAge()) return;

        Player p = e.getPlayer();
        if (p.getInventory().getItemInMainHand().getType() == Material.STICK) return; // 땅 사기/팔기용
        if (!canBuild(p, block)) return;

        e.setCancelled(true);
        harvest(p, block, crop, seed, p.getInventory().getItemInMainHand());
        p.swingMainHand();
    }

    private void harvest(Player p, Block block, Ageable crop, Material seed, ItemStack tool) {
        Collection<ItemStack> drops = block.getDrops(tool, p);
        List<ItemStack> out = new ArrayList<>();
        boolean usedSeed = false;
        for (ItemStack it : drops) {
            ItemStack copy = it.clone();
            if (!usedSeed && copy.getType() == seed && copy.getAmount() > 0) {
                copy.setAmount(copy.getAmount() - 1); // 수확물에서 씨앗 하나를 다시 심음
                usedSeed = true;
            }
            if (copy.getAmount() > 0) out.add(copy);
        }
        // 수확물에 씨앗이 없으면 인벤토리에서 하나 사용 (그것도 없으면 그냥 다시 심음)
        if (!usedSeed && count(p, seed) > 0) take(p, seed, 1);

        Location dropLoc = block.getLocation().add(0.5, 0.3, 0.5);
        for (ItemStack it : out) {
            block.getWorld().dropItemNaturally(dropLoc, it);
        }

        crop.setAge(0);
        block.setBlockData(crop);
        track(block);
    }

    // =====================================================================
    // 3) 땅(부동산)
    // =====================================================================
    private void loadPlots() {
        File f = new File(getDataFolder(), "plots.yml");
        if (!f.exists()) return;
        YamlConfiguration y = YamlConfiguration.loadConfiguration(f);
        for (Map<?, ?> m : y.getMapList("plots")) {
            try {
                String world = String.valueOf(m.get("world"));
                int x = ((Number) m.get("x")).intValue();
                int z = ((Number) m.get("z")).intValue();
                UUID owner = UUID.fromString(String.valueOf(m.get("owner")));
                String name = String.valueOf(m.get("name"));
                plots.put(new PlotKey(world, x, z), new Plot(owner, name));
            } catch (Exception ex) {
                getLogger().warning("땅 데이터 하나를 읽지 못했어요: " + ex.getMessage());
            }
        }
    }

    private void savePlots() {
        YamlConfiguration y = new YamlConfiguration();
        List<Map<String, Object>> list = new ArrayList<>();
        for (Map.Entry<PlotKey, Plot> e : plots.entrySet()) {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("world", e.getKey().world());
            m.put("x", e.getKey().x());
            m.put("z", e.getKey().z());
            m.put("owner", e.getValue().owner().toString());
            m.put("name", e.getValue().ownerName());
            list.add(m);
        }
        y.set("plots", list);
        try {
            getDataFolder().mkdirs();
            y.save(new File(getDataFolder(), "plots.yml"));
        } catch (IOException ex) {
            getLogger().warning("plots.yml 저장 실패: " + ex.getMessage());
        }
    }

    private PlotKey keyAt(String world, int blockX, int blockZ) {
        return new PlotKey(world,
                Math.floorDiv(blockX >> 4, PLOT_CHUNKS),
                Math.floorDiv(blockZ >> 4, PLOT_CHUNKS));
    }

    private Plot plotAt(Block b) {
        return plots.get(keyAt(b.getWorld().getName(), b.getX(), b.getZ()));
    }

    private String rangeText(PlotKey k) {
        int size = PLOT_CHUNKS * 16;
        int minX = k.x() * size;
        int minZ = k.z() * size;
        return "X " + minX + "~" + (minX + size - 1) + ", Z " + minZ + "~" + (minZ + size - 1);
    }

    private List<Price> prices() {
        return List.of(
                new Price(Material.IRON_INGOT, settings.getInt("land.price.iron", 30), "철 주괴"),
                new Price(Material.EMERALD, settings.getInt("land.price.emerald", 3), "에메랄드"),
                new Price(Material.DIAMOND, settings.getInt("land.price.diamond", 10), "다이아"));
    }

    private String priceText() {
        List<String> parts = new ArrayList<>();
        for (Price p : prices()) parts.add(p.label() + " " + p.amount() + "개");
        return String.join(" / ", parts);
    }

    private void promptBuy(Player p, PlotKey key) {
        int sec = settings.getInt("land.confirm-seconds", 30);
        pending.put(p.getUniqueId(), new Pending(key, System.currentTimeMillis() + sec * 1000L, false));
        p.sendMessage(PREFIX + "§e그 땅을 사시겠습니까? §7(4청크 / " + rangeText(key) + ")");
        p.sendMessage("§f가격: §b" + priceText() + " §f중 하나");
        p.sendMessage("§a채팅창에 '예'라고 입력하면 구매돼요. §7('아니오'는 취소, " + sec + "초 안에)");
    }

    private void promptSell(Player p, PlotKey key) {
        int sec = settings.getInt("land.confirm-seconds", 30);
        int refund = settings.getInt("land.refund-iron", 15);
        pending.put(p.getUniqueId(), new Pending(key, System.currentTimeMillis() + sec * 1000L, true));
        p.sendMessage(PREFIX + "§e이 땅을 파시겠습니까? §7(4청크 / " + rangeText(key) + ")");
        p.sendMessage("§f환급: §b철 주괴 " + refund + "개");
        p.sendMessage("§c팔면 이 땅의 보호가 사라져요. §a채팅창에 '예'라고 입력하면 팔려요. §7('아니오'는 취소, "
                + sec + "초 안에)");
    }

    /** 막대기를 들고 우클릭: 주인 없는 땅은 구매, 내 땅은 판매 */
    @EventHandler
    public void onStick(PlayerInteractEvent e) {
        if (e.getAction() != Action.RIGHT_CLICK_BLOCK && e.getAction() != Action.RIGHT_CLICK_AIR) return;
        ItemStack item = e.getItem();
        if (item == null || item.getType() != Material.STICK) return;

        Player p = e.getPlayer();
        // 양손에 막대기가 있을 때 두 번 처리되지 않게
        if (e.getHand() == EquipmentSlot.OFF_HAND
                && p.getInventory().getItemInMainHand().getType() == Material.STICK) return;

        Location loc = p.getLocation();
        PlotKey key = keyAt(loc.getWorld().getName(), loc.getBlockX(), loc.getBlockZ());
        Plot owned = plots.get(key);
        if (owned == null) {
            promptBuy(p, key);
        } else if (owned.owner().equals(p.getUniqueId())) {
            promptSell(p, key);
        } else {
            p.sendMessage(PREFIX + "§c이미 " + owned.ownerName() + "님의 땅이에요.");
        }
    }

    @EventHandler
    public void onChat(AsyncChatEvent e) {
        Player p = e.getPlayer();
        if (!pending.containsKey(p.getUniqueId())) return;

        String msg = PlainTextComponentSerializer.plainText().serialize(e.message())
                .trim().replaceAll("[.!?~ ]+$", "");
        boolean yes = msg.equals("예") || msg.equals("네") || msg.equalsIgnoreCase("yes");
        boolean no = msg.equals("아니오") || msg.equals("아니요") || msg.equals("취소")
                || msg.equalsIgnoreCase("no");
        if (!yes && !no) return;

        e.setCancelled(true); // "예"가 채팅창에 보이지 않게
        Bukkit.getScheduler().runTask(this, () -> handleAnswer(p, yes));
    }

    private void handleAnswer(Player p, boolean yes) {
        Pending pd = pending.remove(p.getUniqueId());
        if (pd == null) return;

        if (!yes) {
            p.sendMessage(PREFIX + (pd.sell() ? "판매를 취소했어요." : "구매를 취소했어요."));
            return;
        }
        if (System.currentTimeMillis() > pd.expiresAt()) {
            p.sendMessage(PREFIX + "§c시간이 지났어요. 다시 해주세요.");
            return;
        }
        if (pd.sell()) sellPlot(p, pd.key()); else buyPlot(p, pd.key());
    }

    private void buyPlot(Player p, PlotKey key) {
        Plot already = plots.get(key);
        if (already != null) {
            p.sendMessage(PREFIX + "§c그 사이에 " + already.ownerName() + "님이 먼저 샀어요.");
            return;
        }
        for (Price pr : prices()) {
            if (count(p, pr.material()) >= pr.amount()) {
                take(p, pr.material(), pr.amount());
                plots.put(key, new Plot(p.getUniqueId(), p.getName()));
                savePlots();
                p.sendMessage(PREFIX + "§a땅을 샀어요! §7(" + rangeText(key) + ")");
                p.sendMessage("§f결제: " + pr.label() + " " + pr.amount() + "개");
                return;
            }
        }
        p.sendMessage(PREFIX + "§c재료가 부족해요. 필요: " + priceText() + " 중 하나");
    }

    private void sellPlot(Player p, PlotKey key) {
        Plot plot = plots.get(key);
        if (plot == null || !plot.owner().equals(p.getUniqueId())) {
            p.sendMessage(PREFIX + "§c이 땅은 이제 내 땅이 아니에요.");
            return;
        }
        plots.remove(key);
        savePlots();

        int refund = Math.max(0, settings.getInt("land.refund-iron", 15));
        if (refund > 0) give(p, Material.IRON_INGOT, refund);
        p.sendMessage(PREFIX + "§a땅을 팔았어요! §7(" + rangeText(key) + ")");
        p.sendMessage("§f환급: 철 주괴 " + refund + "개");
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent e) {
        pending.remove(e.getPlayer().getUniqueId());
    }

    // ----- 땅 보호 -----
    private boolean canBuild(Player p, Block b) {
        if (p.isPermissionSet("wildserver.bypass") && p.hasPermission("wildserver.bypass")) return true;
        Plot plot = plotAt(b);
        if (plot == null) return settings.getBoolean("land.build-on-unowned", true);
        return plot.owner().equals(p.getUniqueId());
    }

    private void deny(Player p, Block b) {
        Plot plot = plotAt(b);
        String msg = plot == null
                ? "§c주인이 없는 땅에서는 건설할 수 없어요. 막대기로 우클릭해서 땅을 사세요."
                : "§c이 땅은 " + plot.ownerName() + "님의 땅이에요.";
        p.sendActionBar(LegacyComponentSerializer.legacySection().deserialize(msg));
    }

    /** 취소하면 블록이 그대로 남고 아이템도 안 나옴 */
    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBreak(BlockBreakEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onPlace(BlockPlaceEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlockPlaced())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlockPlaced());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketEmpty(PlayerBucketEmptyEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    @EventHandler(priority = EventPriority.HIGH, ignoreCancelled = true)
    public void onBucketFill(PlayerBucketFillEvent e) {
        if (!canBuild(e.getPlayer(), e.getBlock())) {
            e.setCancelled(true);
            deny(e.getPlayer(), e.getBlock());
        }
    }

    // =====================================================================
    // 4) 안전: 크리퍼 / 폭발 / 접속 시 저항
    // =====================================================================
    /** 크리퍼가 터져도 블록이 안 부서지고, 산 땅은 어떤 폭발에도 안 부서짐 */
    @EventHandler(ignoreCancelled = true)
    public void onEntityExplode(EntityExplodeEvent e) {
        if (e.getEntity() instanceof Creeper && settings.getBoolean("safe.creeper-no-block-damage", true)) {
            e.blockList().clear();
            return;
        }
        e.blockList().removeIf(b -> plotAt(b) != null);
    }

    @EventHandler(ignoreCancelled = true)
    public void onBlockExplode(BlockExplodeEvent e) {
        e.blockList().removeIf(b -> plotAt(b) != null);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent e) {
        if (!settings.getBoolean("safe.join-resistance.enabled", true)) return;

        Player p = e.getPlayer();
        if (settings.getBoolean("safe.join-resistance.first-join-only", false) && p.hasPlayedBefore()) return;

        int seconds = Math.max(1, settings.getInt("safe.join-resistance.seconds", 5));
        int level = Math.max(1, settings.getInt("safe.join-resistance.level", 5));

        // 접속 처리가 끝난 다음 틱에 적용
        Bukkit.getScheduler().runTaskLater(this, () -> {
            if (p.isOnline()) {
                p.addPotionEffect(new PotionEffect(
                        PotionEffectType.RESISTANCE, seconds * 20, level - 1, false, true, true));
            }
        }, 1L);
    }

    // =====================================================================
    // 인벤토리 도구
    // =====================================================================
    private int count(Player p, Material m) {
        int c = 0;
        for (ItemStack it : p.getInventory().getStorageContents()) {
            if (it != null && it.getType() == m) c += it.getAmount();
        }
        return c;
    }

    private void take(Player p, Material m, int amount) {
        int left = amount;
        ItemStack[] contents = p.getInventory().getStorageContents();
        for (int i = 0; i < contents.length && left > 0; i++) {
            ItemStack it = contents[i];
            if (it == null || it.getType() != m) continue;
            int remove = Math.min(it.getAmount(), left);
            it.setAmount(it.getAmount() - remove);
            if (it.getAmount() <= 0) contents[i] = null;
            left -= remove;
        }
        p.getInventory().setStorageContents(contents);
    }

    /** 인벤토리가 가득 차면 발밑에 떨어뜨림 */
    private void give(Player p, Material m, int amount) {
        int left = amount;
        while (left > 0) {
            int stack = Math.min(left, m.getMaxStackSize());
            Map<Integer, ItemStack> over = p.getInventory().addItem(new ItemStack(m, stack));
            for (ItemStack rest : over.values()) {
                p.getWorld().dropItemNaturally(p.getLocation(), rest);
            }
            left -= stack;
        }
    }
}
