package com.bladeaxe.connec;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.UUID;
import java.util.stream.Stream;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;

import java.util.Deque;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import net.kyori.adventure.text.serializer.legacy.LegacyComponentSerializer;
import com.destroystokyo.paper.profile.ProfileProperty;
import org.bukkit.entity.Player;
import org.bukkit.event.EventHandler;
import org.bukkit.event.Listener;
import org.bukkit.event.player.PlayerJoinEvent;
import org.bukkit.event.player.PlayerQuitEvent;
import org.bukkit.plugin.java.JavaPlugin;
import io.papermc.paper.world.WorldClocks;

import java.util.HashSet;
import org.bukkit.OfflinePlayer;

import java.util.Map;
import java.util.HashMap;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.OffsetDateTime;
import java.time.format.DateTimeFormatter;
import java.util.Base64;
import java.util.Objects;
import java.util.TreeMap;
import java.util.zip.GZIPOutputStream;
import com.google.gson.Gson;
import com.google.gson.reflect.TypeToken;

import java.util.Collection;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.PlayerInventory;
import org.bukkit.inventory.meta.ItemMeta;

import net.kyori.adventure.nbt.BinaryTag;
import net.kyori.adventure.nbt.BinaryTagIO;
import net.kyori.adventure.nbt.CompoundBinaryTag;

import com.google.gson.JsonArray;
import io.papermc.paper.registry.RegistryAccess;
import io.papermc.paper.registry.RegistryKey;
import org.bukkit.inventory.meta.ArmorMeta;
import org.bukkit.inventory.meta.trim.ArmorTrim;

import java.nio.file.StandardCopyOption;

public final class Connec extends JavaPlugin implements Listener {

    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    private final LegacyComponentSerializer legacy = LegacyComponentSerializer.builder()
            .character(LegacyComponentSerializer.SECTION_CHAR)
            .hexColors()
            .useUnusualXRepeatedCharacterHexFormat()
            .build();

    private String endpoint;
    private String secret;
    private String statsEndpoint;

    private static final Pattern UUID_PATTERN =
            Pattern.compile("[0-9a-fA-F]{8}(?:-[0-9a-fA-F]{4}){3}-[0-9a-fA-F]{12}");
    private final Deque<UUID> skinQueue = new ConcurrentLinkedDeque<>();
    private final Set<UUID> skinQueued = ConcurrentHashMap.newKeySet();

    private record PlayerCache(long statsMtime, long advMtime, String advHash, boolean whitelisted, String name, long first, long last, long lastLogin) {}

    private static final Pattern SKIN_URL_HASH =
            Pattern.compile("https?://textures\\.minecraft\\.net/texture/([0-9a-fA-F]{16,80})");
    private static final DateTimeFormatter ADV_TIME =
            DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss Z");

    private final Gson gson = new Gson();
    private final Map<String, PlayerCache> syncCache = new ConcurrentHashMap<>();
    private final Map<UUID, String> sentSkins = new ConcurrentHashMap<>();
    private volatile String lastStatusState = null;
    private Path cacheFile;
    private String skinsEndpoint;

    private String armourEndpoint;
    private final Map<UUID, String> sentArmour = new ConcurrentHashMap<>();

    private Duration afkAfter;
    private Set<UUID> lastAfk = Set.of();
    private final Map<UUID, Long> afkSince = new ConcurrentHashMap<>();

    private static final long AFK_CHECK_TICKS = 100L;
    private final Map<String, Long> afkTicks = new ConcurrentHashMap<>();
    private Path afkFile;

    // Offline players whose data must still go out: they left, or their last push failed.
    private final Set<UUID> pendingPlayers = ConcurrentHashMap.newKeySet();
    // The whitelist at the last stats push. Null before the first push.
    private Set<UUID> lastAllowed = null;
    private boolean lastEnforced;

    // Players whose first join date is wrong in the server data.
    private static final Set<String> FIRST_JOIN_FIX = Set.of(
            "329994b9-ed66-4b18-9ab8-83e1aad1caa4",
            "30da7c5c-1d06-4ac7-8668-632f7adff3bf",
            "43c43106-1ed9-48a3-85b7-3bb7f1cc90ce",
            "3a4d496d-f972-4a5a-a9a8-ca9ead805d4d");

    @Override
    public void onEnable() {
        saveDefaultConfig();
        cacheFile = getDataFolder().toPath().resolve("sync-cache.json");
        loadSyncCache();
        endpoint = getConfig().getString("endpoint", "");
        secret = getConfig().getString("secret", "");
        long ticks = getConfig().getLong("heartbeat-seconds", 60) * 20L;

        getServer().getPluginManager().registerEvents(this, this);
        getServer().getScheduler().runTaskTimer(this, () -> push(false), 20L, ticks);

        statsEndpoint = getConfig().getString("stats-endpoint", "");
        long onlineSeconds = Math.max(20L, getConfig().getLong("online-stats-seconds", 60));
        getServer().getScheduler().runTaskTimer(this, this::refreshStats, 200L, onlineSeconds * 20L);

        skinsEndpoint = getConfig().getString("skins-endpoint", "");
        // One lookup every 2 seconds, so Mojang does not refuse the requests.
        getServer().getScheduler().runTaskTimer(this, this::processSkinQueue, 100L, 40L);

        armourEndpoint = getConfig().getString("armour-endpoint", "");
        getServer().getScheduler().runTaskTimer(
                this, () -> pushArmour(getServer().getOnlinePlayers()), 60L, ticks);

        getServer().getScheduler().runTaskLater(this, this::backfillArmour, 200L);

        afkAfter = Duration.ofMinutes(Math.max(1L, getConfig().getLong("afk-minutes", 5)));
        // Looks for a change every 5 seconds.
        getServer().getScheduler().runTaskTimer(this, this::checkAfk, 100L, AFK_CHECK_TICKS);

        afkFile = getDataFolder().toPath().resolve("afk-time.json");
        loadAfkTime();
    }

    @Override
    public void onDisable() {
        saveSyncCache();
        saveAfkTime();
        send(endpoint, "{\"online\":false}", true);
    }

    @EventHandler
    public void onJoin(PlayerJoinEvent event) {
        schedulePush(true);
    }

    @EventHandler
    public void onQuit(PlayerQuitEvent event) {
        pushArmour(List.of(event.getPlayer()));
        pendingPlayers.add(event.getPlayer().getUniqueId());
        schedulePush(false);
    }

    // Wait one tick. Then the player list is correct for a leaving player.
    private void schedulePush(boolean includeSkins) {
        getServer().getScheduler().runTask(this, () -> push(includeSkins));
    }

    private boolean isAfk(Player player) {
        return player.getIdleDuration().compareTo(afkAfter) >= 0;
    }

    // The time of the last action. It stays the same while the player is AFK.
    private long afkSince(Player player) {
        if (!isAfk(player)) {
            afkSince.remove(player.getUniqueId());
            return 0L;
        }
        return afkSince.computeIfAbsent(player.getUniqueId(),
                id -> System.currentTimeMillis() - player.getIdleDuration().toMillis());
    }

    // Sends the status only when a player becomes AFK or comes back.
    private void checkAfk() {
        Set<UUID> now = new HashSet<>();
        for (Player player : getServer().getOnlinePlayers()) {
            if (!isAfk(player)) continue;
            UUID uuid = player.getUniqueId();
            now.add(uuid);
            // The first time, count the whole idle period. After that, count 5 seconds.
            long ticks = lastAfk.contains(uuid)
                    ? AFK_CHECK_TICKS
                    : player.getIdleDuration().toMillis() / 50L;
            afkTicks.merge(uuid.toString(), ticks, Long::sum);
        }
        if (!now.equals(lastAfk)) {
            lastAfk = now;
            push(false);
        }
    }

    private void loadAfkTime() {
        if (!Files.isRegularFile(afkFile)) return;
        try {
            Map<String, Long> loaded = gson.fromJson(
                    Files.readString(afkFile),
                    new TypeToken<Map<String, Long>>() {}.getType());
            if (loaded != null) afkTicks.putAll(loaded);
        } catch (Exception ex) {
            getLogger().warning("Could not load AFK time: " + ex.getMessage());
        }
    }

    // Writes a temporary file first. A crash cannot leave half a file.
    // The server stop and the stats task can call this at the same time.
    private synchronized void saveAfkTime() {
        if (afkFile == null) return;
        try {
            Files.createDirectories(afkFile.getParent());
            Path temp = afkFile.resolveSibling("afk-time.tmp");
            Files.writeString(temp, gson.toJson(afkTicks));
            Files.move(temp, afkFile, StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException ex) {
            getLogger().warning("Could not save AFK time: " + ex.getMessage());
        }
    }

    private void push(boolean includeSkins) {
        List<String> players = getServer().getOnlinePlayers().stream()
                .map(p -> "{\"name\":" + quote(p.getName())
                        + ",\"uuid\":" + quote(p.getUniqueId().toString())
                        + ",\"afk\":" + isAfk(p)
                        + ",\"afkSince\":" + afkSince(p) + "}")
                .toList();
        String motd = legacy.serialize(getServer().motd());
        long days = getServer().getWorlds().getFirst().getFullTime(WorldClocks.OVERWORLD) / 24000L;
        String version = getServer().getMinecraftVersion();
        int max = getServer().getMaxPlayers();
        String playersJson = "[" + String.join(",", players) + "]";

        StringBuilder skins = new StringBuilder();
        Map<UUID, String> skinBatch = new HashMap<>();
        if (includeSkins) {
            for (Player player : getServer().getOnlinePlayers()) {
                for (ProfileProperty property : player.getPlayerProfile().getProperties()) {
                    if (!property.getName().equals("textures")) continue;
                    String hash = extractSkinHash(property.getValue());
                    if (hash != null && !hash.equals(sentSkins.get(player.getUniqueId()))) {
                        if (!skins.isEmpty()) skins.append(',');
                        skins.append(quote(player.getUniqueId().toString()))
                                .append(':')
                                .append(quote(hash));
                        skinBatch.put(player.getUniqueId(), hash);
                    }
                }
            }
        }

        String statusState = motd + "\0" + version + "\0" + days + "\0" + max + "\0" + playersJson;
        if (statusState.equals(lastStatusState) && skinBatch.isEmpty()) {
            sendHeartbeat();
            return;
        }

        String json = "{"
                + "\"motd\":" + quote(motd) + ","
                + "\"version\":" + quote(version) + ","
                + "\"days\":" + days + ","
                + "\"max\":" + max + ","
                + "\"skins\":{" + skins + "},"
                + "\"players\":" + playersJson
                + "}";
        sendStatus(json, statusState, skinBatch);
    }

    private void pushArmour(Collection<? extends Player> players) {
        if (armourEndpoint == null || armourEndpoint.isBlank()) return;
        JsonObject changed = new JsonObject();
        Map<UUID, String> batch = new HashMap<>();
        for (Player player : players) {
            PlayerInventory inventory = player.getInventory();
            JsonObject armour = new JsonObject();
            addArmour(armour, "head", inventory.getHelmet());
            addArmour(armour, "chest", inventory.getChestplate());
            addArmour(armour, "legs", inventory.getLeggings());
            addArmour(armour, "feet", inventory.getBoots());
            String text = armour.toString();
            if (!text.equals(sentArmour.get(player.getUniqueId()))) {
                changed.add(player.getUniqueId().toString(), armour);
                batch.put(player.getUniqueId(), text);
            }
        }
        postArmour(changed, batch);
    }

    private void postArmour(JsonObject changed, Map<UUID, String> batch) {
        if (batch.isEmpty() || armourEndpoint == null || armourEndpoint.isBlank()) return;
        JsonObject body = new JsonObject();
        body.add("armour", changed);
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(armourEndpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(res -> {
                        if (res.statusCode() / 100 == 2) {
                            sentArmour.putAll(batch);
                        } else {
                            getLogger().warning("Armour push failed: HTTP " + res.statusCode());
                        }
                    })
                    .exceptionally(ex -> {
                        getLogger().warning("Armour push failed: " + ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            getLogger().warning("Armour push failed: " + ex.getMessage());
        }
    }

    // Reads the player files away from the main thread.
    private void backfillArmour() {
        Path stats = findStatsDir();
        if (stats == null) return;
        Path dir = stats.resolveSibling("data");
        getServer().getScheduler().runTaskAsynchronously(this, () -> {
            Map<UUID, Map<String, byte[]>> found = new HashMap<>();
            try (Stream<Path> files = Files.list(dir)) {
                for (Path file : files.toList()) {
                    String name = file.getFileName().toString();
                    if (!name.endsWith(".dat")) continue;
                    try {
                        UUID uuid = UUID.fromString(name.substring(0, name.length() - 4));
                        found.put(uuid, readArmourFile(file));
                    } catch (IOException | RuntimeException ex) {
                        getLogger().warning("Skipped " + name + ": " + ex.getMessage());
                    }
                }
            } catch (IOException ex) {
                getLogger().warning("Could not read player data: " + ex.getMessage());
            }
            getServer().getScheduler().runTask(this, () -> sendOfflineArmour(found));
        });
    }

    private Map<String, byte[]> readArmourFile(Path file) throws IOException {
        CompoundBinaryTag root = BinaryTagIO.unlimitedReader().read(file, BinaryTagIO.Compression.GZIP);
        Map<String, CompoundBinaryTag> items = new HashMap<>();

        // Format of 1.21.5 and later.
        CompoundBinaryTag equipment = root.getCompound("equipment");
        for (String slot : List.of("head", "chest", "legs", "feet")) {
            CompoundBinaryTag item = equipment.getCompound(slot);
            if (!item.keySet().isEmpty()) items.put(slot, item);
        }
        // Older format.
        for (BinaryTag tag : root.getList("Inventory")) {
            if (!(tag instanceof CompoundBinaryTag item)) continue;
            String slot = switch (item.getByte("Slot")) {
                case 100 -> "feet";
                case 101 -> "legs";
                case 102 -> "chest";
                case 103 -> "head";
                default -> null;
            };
            if (slot != null) items.put(slot, item.remove("Slot"));
        }

        Map<String, byte[]> result = new HashMap<>();
        for (Map.Entry<String, CompoundBinaryTag> entry : items.entrySet()) {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            BinaryTagIO.writer().write(
                    entry.getValue().putInt("DataVersion", root.getInt("DataVersion")),
                    bytes, BinaryTagIO.Compression.GZIP);
            result.put(entry.getKey(), bytes.toByteArray());
        }
        return result;
    }

    // Runs on the main thread.
    private void sendOfflineArmour(Map<UUID, Map<String, byte[]>> found) {
        JsonObject changed = new JsonObject();
        Map<UUID, String> batch = new HashMap<>();
        for (Map.Entry<UUID, Map<String, byte[]>> player : found.entrySet()) {
            // The live push handles online players. Their file can be old.
            if (getServer().getPlayer(player.getKey()) != null) continue;
            JsonObject armour = new JsonObject();
            for (String slot : List.of("head", "chest", "legs", "feet")) {
                byte[] data = player.getValue().get(slot);
                if (data == null) continue;
                try {
                    addArmour(armour, slot, ItemStack.deserializeBytes(data));
                } catch (RuntimeException ex) {
                    getLogger().warning("Bad item for " + player.getKey() + ": " + ex.getMessage());
                }
            }
            changed.add(player.getKey().toString(), armour);
            batch.put(player.getKey(), armour.toString());
            if (batch.size() >= 50) {
                postArmour(changed, batch);
                changed = new JsonObject();
                batch = new HashMap<>();
            }
        }
        postArmour(changed, batch);
    }

    private void addArmour(JsonObject armour, String slot, ItemStack item) {
        if (item == null || item.isEmpty()) return;
        JsonObject entry = new JsonObject();
        entry.addProperty("id", item.getType().getKey().getKey());
        ItemMeta meta = item.getItemMeta();
        if (meta != null && meta.hasCustomName()) {
            entry.addProperty("name", PlainTextComponentSerializer.plainText().serialize(meta.customName()));
        }
        if (meta != null) {
            // An item can force the glint on or off. If not, enchantments decide.
            boolean glint = meta.hasEnchantmentGlintOverride()
                    ? meta.getEnchantmentGlintOverride()
                    : meta.hasEnchants();
            if (glint) entry.addProperty("glint", true);
        }
        if (meta != null && meta.hasEnchants()) {
            var registry = RegistryAccess.registryAccess().getRegistry(RegistryKey.ENCHANTMENT);
            // A sorted map keeps the same order, so equal armour gives equal text.
            TreeMap<String, Integer> sorted = new TreeMap<>();
            meta.getEnchants().forEach((enchant, level) -> {
                var key = registry.getKey(enchant);
                if (key != null) sorted.put(key.getKey(), level);
            });
            JsonArray enchants = new JsonArray();
            sorted.forEach((id, level) -> {
                JsonObject one = new JsonObject();
                one.addProperty("id", id);
                one.addProperty("level", level);
                enchants.add(one);
            });
            entry.add("enchants", enchants);
        }
        if (meta instanceof ArmorMeta armorMeta && armorMeta.hasTrim()) {
            ArmorTrim trim = armorMeta.getTrim();
            var pattern = RegistryAccess.registryAccess()
                    .getRegistry(RegistryKey.TRIM_PATTERN).getKey(trim.getPattern());
            var material = RegistryAccess.registryAccess()
                    .getRegistry(RegistryKey.TRIM_MATERIAL).getKey(trim.getMaterial());
            if (pattern != null && material != null) {
                JsonObject json = new JsonObject();
                json.addProperty("pattern", pattern.getKey());
                json.addProperty("material", material.getKey());
                entry.add("trim", json);
            }
        }
        armour.add(slot, entry);
    }

    private void sendHeartbeat() {
        if (endpoint == null || endpoint.isBlank()) return;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString("{\"heartbeat\":true}"))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(res -> {
                        if (res.statusCode() == 205) {
                            lastStatusState = null;
                            getServer().getScheduler().runTask(this, () -> push(false));
                        }
                    })
                    .exceptionally(ex -> {
                        getLogger().warning("Heartbeat failed: " + ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            getLogger().warning("Heartbeat failed: " + ex.getMessage());
        }
    }

    private void sendStatus(String json, String statusState, Map<UUID, String> skinBatch) {
        if (endpoint == null || endpoint.isBlank()) return;
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(endpoint))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();
            http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                    .thenAccept(res -> {
                        if (res.statusCode() / 100 == 2) {
                            lastStatusState = statusState;
                            sentSkins.putAll(skinBatch);
                        } else {
                            getLogger().warning("Status push failed: HTTP " + res.statusCode());
                        }
                    })
                    .exceptionally(ex -> {
                        getLogger().warning("Push failed: " + ex.getMessage());
                        return null;
                    });
        } catch (Exception ex) {
            getLogger().warning("Push failed: " + ex.getMessage());
        }
    }

    // Sends the online players and the offline players that have a change.
    // All players are compared one time only, at the start of the server.
    private void refreshStats() {
        Path dir = findStatsDir();
        if (dir == null) {
            getLogger().warning("Stats folder not found.");
            return;
        }
        // Read the whitelist on the main thread. The async task only reads this copy.
        Set<UUID> allowed = new HashSet<>();
        for (OfflinePlayer player : getServer().getWhitelistedPlayers()) {
            allowed.add(player.getUniqueId());
        }
        for (OfflinePlayer player : getServer().getOperators()) {
            allowed.add(player.getUniqueId());
        }
        boolean enforced = getServer().hasWhitelist();

        // The whitelist setting changes the state of every player, so it also needs all players.
        boolean everyone = lastAllowed == null || enforced != lastEnforced;
        Set<UUID> active = new HashSet<>(pendingPlayers);
        pendingPlayers.removeAll(active);
        if (!everyone) active.addAll(changedPlayers(lastAllowed, allowed));
        lastAllowed = allowed;
        lastEnforced = enforced;
        for (Player player : getServer().getOnlinePlayers()) {
            active.add(player.getUniqueId());
        }
        if (!everyone && active.isEmpty()) return;

        // Save the player files first. Then the files hold the newest values.
        getServer().savePlayers();
        getServer().getScheduler().runTaskLaterAsynchronously(
                this, () -> pushStats(dir, everyone ? null : active, allowed, enforced), 40L);
    }

    // The players that are in one of the two lists, but not in both.
    static Set<UUID> changedPlayers(Set<UUID> before, Set<UUID> after) {
        Set<UUID> changed = new HashSet<>(before);
        changed.removeAll(after);
        for (UUID uuid : after) {
            if (!before.contains(uuid)) changed.add(uuid);
        }
        return changed;
    }

    // Only these players go out again at the next push.
    private void retryLater(Map<String, PlayerCache> failed) {
        failed.keySet().forEach(id -> pendingPlayers.add(UUID.fromString(id)));
    }

    private Path findStatsDir() {
        Path world = getServer().getWorldContainer().toPath()
                .resolve(getServer().getWorlds().get(0).getName());
        for (Path candidate : List.of(
                world.resolve("players").resolve("stats"),
                world.resolve("stats"))) {
            if (Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return null;
    }

    // Returns the text of the advancement file.
    // Returns null when the file is missing or did not change since the last push.
    // Returns the finished advancements of one player as JSON text.
    // Returns null when the file is missing or did not change since the last good push.
    private String readAdvancements(
            Path advDir, String id, PlayerCache cached, long[] outMtime, String[] outHash) {
        Path file = advDir.resolve(id + ".json");
        try {
            if (!Files.isRegularFile(file)) {
                return null;
            }
            long modified = Files.getLastModifiedTime(file).toMillis();
            if (cached != null && cached.advMtime() == modified) {
                return null;
            }
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            TreeMap<String, Long> sorted = new TreeMap<>();
            for (Map.Entry<String, JsonElement> entry : root.entrySet()) {
                String rawId = entry.getKey();
                if (rawId.startsWith("minecraft:recipes/") || !entry.getValue().isJsonObject()) {
                    continue;
                }
                JsonObject value = entry.getValue().getAsJsonObject();
                if (!value.has("done") || !value.get("done").getAsBoolean()) {
                    continue;
                }
                long latest = 0;
                if (value.has("criteria") && value.get("criteria").isJsonObject()) {
                    for (Map.Entry<String, JsonElement> c : value.getAsJsonObject("criteria").entrySet()) {
                        if (c.getValue().isJsonPrimitive() && c.getValue().getAsJsonPrimitive().isString()) {
                            try {
                                long ms = OffsetDateTime.parse(c.getValue().getAsString(), ADV_TIME)
                                        .toInstant().toEpochMilli();
                                latest = Math.max(latest, ms);
                            } catch (Exception ignored) {}
                        }
                    }
                }
                String shortId = rawId.startsWith("minecraft:") ? rawId.substring(10) : rawId;
                sorted.put(shortId, latest);
            }
            JsonObject compact = new JsonObject();
            sorted.forEach(compact::addProperty);
            String json = compact.toString();
            String hash = sha256(json);
            outMtime[0] = modified;
            outHash[0] = hash;
            if (cached != null && hash.equals(cached.advHash())) {
                return null;
            }
            return json;
        } catch (IOException | RuntimeException ex) {
            getLogger().warning("Could not read advancements of " + id + ": " + ex.getMessage());
            return null;
        }
    }

    // Returns the earliest biome time of adventure/adventuring_time in ms.
    // This is the time of the first tick after the first join. Returns 0 when not found.
    private long firstFromAdvancement(Path advDir, String id) {
        Path file = advDir.resolve(id + ".json");
        try {
            if (!Files.isRegularFile(file)) {
                return 0L;
            }
            JsonObject root = JsonParser.parseString(Files.readString(file)).getAsJsonObject();
            JsonElement element = root.get("minecraft:adventure/adventuring_time");
            if (element == null || !element.isJsonObject()) {
                return 0L;
            }
            JsonObject value = element.getAsJsonObject();
            if (!value.has("criteria") || !value.get("criteria").isJsonObject()) {
                return 0L;
            }
            long earliest = 0L;
            for (Map.Entry<String, JsonElement> c : value.getAsJsonObject("criteria").entrySet()) {
                if (c.getValue().isJsonPrimitive() && c.getValue().getAsJsonPrimitive().isString()) {
                    try {
                        long ms = OffsetDateTime.parse(c.getValue().getAsString(), ADV_TIME)
                                .toInstant().toEpochMilli();
                        if (earliest == 0L || ms < earliest) {
                            earliest = ms;
                        }
                    } catch (Exception ignored) {}
                }
            }
            return earliest;
        } catch (IOException | RuntimeException ex) {
            getLogger().warning("Could not read first join time of " + id + ": " + ex.getMessage());
            return 0L;
        }
    }

    // The files of all players, or only the files of the given players.
    private List<Path> statsFiles(Path dir, Set<UUID> only) throws IOException {
        if (only != null) {
            return only.stream()
                    .map(uuid -> dir.resolve(uuid + ".json"))
                    .filter(Files::isRegularFile)
                    .toList();
        }
        try (Stream<Path> files = Files.list(dir)) {
            return files.toList();
        }
    }

    // "only" is null for all players. A player without a change is not sent.
    private void pushStats(Path dir, Set<UUID> only, Set<UUID> allowed, boolean enforced) {
        // A crash of the server loses the AFK time of one push interval at most.
        saveAfkTime();
        Path advDir = dir.resolveSibling("advancements");
        List<String> batch = new ArrayList<>();
        Map<String, PlayerCache> pending = new HashMap<>();
        long chars = 0;
        try {
            for (Path file : statsFiles(dir, only)) {
                String fileName = file.getFileName().toString();
                if (!fileName.endsWith(".json")) {
                    continue;
                }
                String id = fileName.substring(0, fileName.length() - 5);
                try {
                    UUID uuid = UUID.fromString(id);
                    PlayerCache cached = syncCache.get(id);
                    long statsMtime = Files.getLastModifiedTime(file).toMillis();
                    OfflinePlayer offline = getServer().getOfflinePlayer(uuid);
                    String name = offline.getName();
                    if (name == null) {
                        name = id.substring(0, 8);
                    }
                    boolean whitelisted = !enforced || allowed.contains(uuid);

                    long first = offline.getFirstPlayed();
                    if (FIRST_JOIN_FIX.contains(id)) {
                        long fixed = firstFromAdvancement(advDir, id);
                        if (fixed > 0) {
                            first = fixed;
                        }
                    }
                    long last = offline.getLastSeen();
                    long lastLogin = offline.getLastLogin();

                    long[] advMtime = { cached != null ? cached.advMtime() : -1L };
                    String[] advHash = { cached != null ? cached.advHash() : "" };
                    String advancements = readAdvancements(advDir, id, cached, advMtime, advHash);

                    boolean statsChanged = cached == null || cached.statsMtime() != statsMtime;
                    boolean nameChanged = cached == null || !Objects.equals(cached.name(), name);
                    boolean whitelistChanged = cached == null || cached.whitelisted() != whitelisted;
                    boolean timesChanged = cached == null
                            || cached.first() != first
                            || cached.last() != last
                            || cached.lastLogin() != lastLogin;

                    PlayerCache next = new PlayerCache(statsMtime, advMtime[0], advHash[0], whitelisted, name, first, last, lastLogin);

                    if (!statsChanged && !nameChanged && !whitelistChanged && !timesChanged && advancements == null) {
                        // Update advMtime in memory if only recipes/criteria touched the file.
                        if (cached != null && advMtime[0] != cached.advMtime()) {
                            syncCache.put(id, next);
                        }
                        continue;
                    }

                    StringBuilder entry = new StringBuilder("{\"uuid\":").append(quote(id));
                    if (statsChanged || nameChanged) {
                        entry.append(",\"name\":").append(quote(name));
                    }
                    if (statsChanged) {
                        String compactStats = JsonParser.parseString(Files.readString(file)).toString();
                        entry.append(",\"stats\":").append(compactStats);
                        entry.append(",\"afk\":").append(afkTicks.getOrDefault(id, 0L));
                    }
                    if (whitelistChanged) {
                        entry.append(",\"whitelisted\":").append(whitelisted);
                    }
                    if (advancements != null) {
                        entry.append(",\"advancements\":").append(advancements);
                    }
                    if (first > 0) {
                        entry.append(",\"first\":").append(first);
                    }
                    if (last > 0) {
                        entry.append(",\"last\":").append(last);
                    }
                    if (lastLogin > 0) {
                        entry.append(",\"lastJoined\":").append(lastLogin);
                    }
                    entry.append('}');

                    batch.add(entry.toString());
                    pending.put(id, next);
                    chars += entry.length();
                } catch (IllegalArgumentException | IOException ex) {
                    getLogger().warning("Skipped " + fileName + ": " + ex.getMessage());
                }
                if (batch.size() >= 20 || chars > 400_000) {
                    sendBatch(batch, pending);
                    chars = 0;
                }
            }
        } catch (IOException ex) {
            getLogger().warning("Could not read stats folder: " + ex.getMessage());
        }
        sendBatch(batch, pending);
    }

    private void sendBatch(List<String> batch, Map<String, PlayerCache> pending) {
        if (batch.isEmpty()) {
            return;
        }
        sendStats("{\"players\":[" + String.join(",", batch) + "]}", new HashMap<>(pending));
        batch.clear();
        pending.clear();
    }

    private void sendStats(String json, Map<String, PlayerCache> sent) {
        if (statsEndpoint == null || statsEndpoint.isBlank()) {
            return;
        }
        try {
            byte[] raw = json.getBytes(StandardCharsets.UTF_8);
            HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(statsEndpoint))
                    .timeout(Duration.ofSeconds(30))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json");
            if (raw.length > 256) {
                builder.header("Content-Encoding", "gzip")
                        .POST(HttpRequest.BodyPublishers.ofByteArray(gzip(raw)));
            } else {
                builder.POST(HttpRequest.BodyPublishers.ofByteArray(raw));
            }
            http.sendAsync(builder.build(), HttpResponse.BodyHandlers.ofString())
                    .thenAccept(res -> {
                        if (res.statusCode() / 100 == 2) {
                            syncCache.putAll(sent);
                            saveSyncCache();
                            queueMissingSkins(res.body());
                        } else {
                            getLogger().warning("Stats push failed: HTTP " + res.statusCode());
                            // Another try cannot help when the secret or the data is wrong.
                            if (res.statusCode() == 429 || res.statusCode() >= 500) retryLater(sent);
                        }
                    })
                    .exceptionally(ex -> {
                        getLogger().warning("Push failed: " + ex.getMessage());
                        retryLater(sent);
                        return null;
                    });
        } catch (Exception ex) {
            getLogger().warning("Push failed: " + ex.getMessage());
        }
    }

    private void queueMissingSkins(String body) {
        Matcher matcher = UUID_PATTERN.matcher(body);
        while (matcher.find()) {
            UUID uuid = UUID.fromString(matcher.group());
            // A player is queued once at a time.
            if (skinQueued.add(uuid)) {
                skinQueue.add(uuid);
            }
        }
    }

    private void processSkinQueue() {
        UUID uuid = skinQueue.poll();
        if (uuid == null) {
            return;
        }
        getServer().createProfile(uuid).update()
                .thenAccept(profile -> {
                    boolean found = false;
                    for (ProfileProperty property : profile.getProperties()) {
                        if (property.getName().equals("textures")) {
                            String hash = extractSkinHash(property.getValue());
                            if (hash != null) {
                                found = true;
                                sentSkins.put(uuid, hash);
                                send(skinsEndpoint,
                                        "{\"skins\":{" + quote(uuid.toString()) + ":" + quote(hash) + "}}",
                                        false);
                            }
                        }
                    }
                    // No skin came back. Allow a new try after the next stats push.
                    if (!found) {
                        skinQueued.remove(uuid);
                    }
                })
                .exceptionally(ex -> {
                    getLogger().warning("Skin lookup failed for " + uuid + ": " + ex.getMessage());
                    skinQueued.remove(uuid);
                    return null;
                });
    }

    private void send(String url, String json, boolean blocking) {
        if (url == null || url.isBlank()) {
            return;
        }
        try {
            HttpRequest request = HttpRequest.newBuilder(URI.create(url))
                    .timeout(Duration.ofSeconds(10))
                    .header("Authorization", "Bearer " + secret)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(json))
                    .build();

            if (blocking) {
                http.send(request, HttpResponse.BodyHandlers.discarding());
            } else {
                http.sendAsync(request, HttpResponse.BodyHandlers.discarding())
                        .exceptionally(ex -> {
                            getLogger().warning("Push failed: " + ex.getMessage());
                            return null;
                        });
            }
        } catch (Exception ex) {
            getLogger().warning("Push failed: " + ex.getMessage());
        }
    }

    private String quote(String s) {
        StringBuilder sb = new StringBuilder("\"");
        for (char c : s.toCharArray()) {
            switch (c) {
                case '"' -> sb.append("\\\"");
                case '\\' -> sb.append("\\\\");
                case '\n' -> sb.append("\\n");
                case '\r' -> sb.append("\\r");
                case '\t' -> sb.append("\\t");
                default -> {
                    if (c < 0x20) {
                        sb.append(String.format("\\u%04x", (int) c));
                    } else {
                        sb.append(c);
                    }
                }
            }
        }
        return sb.append('"').toString();
    }

    private String extractSkinHash(String base64) {
        try {
            String decoded = new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
            JsonObject root = JsonParser.parseString(decoded).getAsJsonObject();
            String url = root.getAsJsonObject("textures")
                    .getAsJsonObject("SKIN")
                    .get("url").getAsString();
            Matcher m = SKIN_URL_HASH.matcher(url);
            return m.find() ? m.group(1).toLowerCase() : null;
        } catch (Exception ex) {
            return null;
        }
    }

    private String sha256(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256")
                    .digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                hex.append(String.format("%02x", b));
            }
            return hex.toString();
        } catch (Exception ex) {
            return String.valueOf(text.hashCode());
        }
    }

    private byte[] gzip(byte[] data) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (GZIPOutputStream gz = new GZIPOutputStream(out)) {
            gz.write(data);
        }
        return out.toByteArray();
    }

    private synchronized void loadSyncCache() {
        if (cacheFile == null || !Files.isRegularFile(cacheFile)) return;
        try {
            Map<String, PlayerCache> loaded = gson.fromJson(
                    Files.readString(cacheFile),
                    new TypeToken<Map<String, PlayerCache>>() {}.getType());
            if (loaded != null) syncCache.putAll(loaded);
        } catch (Exception ex) {
            getLogger().warning("Could not load sync cache: " + ex.getMessage());
        }
    }

    private synchronized void saveSyncCache() {
        if (cacheFile == null) return;
        try {
            Files.createDirectories(cacheFile.getParent());
            Files.writeString(cacheFile, gson.toJson(syncCache));
        } catch (IOException ex) {
            getLogger().warning("Could not save sync cache: " + ex.getMessage());
        }
    }
}
