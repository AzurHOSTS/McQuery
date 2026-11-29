package com.azurhosts.mcquery.query;

import com.azurhosts.mcquery.Bootstrap;
import com.azurhosts.mcquery.logs.LogsManager;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import net.kyori.adventure.text.Component;
import net.kyori.adventure.text.serializer.plain.PlainTextComponentSerializer;
import org.bukkit.*;
import org.bukkit.attribute.Attribute;
import org.bukkit.inventory.meta.Damageable;
import org.bukkit.entity.Player;
import org.bukkit.inventory.ItemStack;
import org.bukkit.inventory.meta.ItemMeta;
import org.bukkit.plugin.Plugin;
import org.bukkit.potion.PotionEffect;
import org.bukkit.potion.PotionEffectType;
import org.bukkit.scoreboard.Team;

import javax.annotation.Nullable;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.DatagramPacket;
import java.net.DatagramSocket;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Function;
import java.util.function.Predicate;
import java.util.zip.GZIPOutputStream;

/**
 * MCQuery - Classe de gestion des instruction et packets de la query
 * Mainteneur : RedSavant, OxiWan (contact@azurhosts.com)
 * Auteur(s)   : RedSavant (rscomeback@outlook.fr)
 * Distribué sous GNU General Public License v3.0
 * Voir LICENSE, CONTRIBUTING.md pour plus de détails.
 * NOTICE (GPL v3 Section 7b) : L'attribution au mainteneur doit être conservée dans toute redistribution.
 *
 **/

public class UDPServer implements Runnable {

    private static final int MAX_SLOT_INDEX = 40;
    private static final int MAX_AMPLIFIER = 255;
    private static final double MAX_COORDINATE = 30_000_000;

    private final DatagramSocket socket;
    private volatile boolean running = true;

    public UDPServer(int port) throws Exception {
        this.socket = new DatagramSocket(port);
        this.socket.setReceiveBufferSize(1024 * 1024);
        this.socket.setSendBufferSize(1024 * 1024);
        LogsManager.Logger.info("[McQuery] Socket UDP créé sur port " + port
                + " | recvBuf=" + this.socket.getReceiveBufferSize()
                + " sendBuf=" + this.socket.getSendBufferSize());
    }

    @Override
    public void run() {
        byte[] buf = new byte[65535];
        while (running) {
            try {
                DatagramPacket packet = new DatagramPacket(buf, buf.length);
                socket.receive(packet);

                final byte[] data = Arrays.copyOf(packet.getData(), packet.getLength());
                final InetAddress address = packet.getAddress();
                final int clientPort = packet.getPort();

                new Thread(() -> {
                    try {
                        String received = new String(data, StandardCharsets.UTF_8).trim();

                        JsonObject payload;
                        try {
                            payload = JsonParser.parseString(received).getAsJsonObject();
                        } catch (Exception e) {
                            payload = new JsonObject();
                            payload.addProperty("instruction", received);
                        }

                        String instruction = payload.get("instruction").getAsString();

                        if (Bootstrap.debugEnabled()) {
                            LogsManager.Logger.info("[McQuery] Paquet reçu de " + address + ":" + clientPort + " → " + received);
                            LogsManager.Logger.info("[McQuery] Instruction: " + instruction);
                        }

                        String response = handleInstruction(instruction, payload);

                        byte[] responseBytes = compress(response);

                        if (Bootstrap.debugEnabled()) {
                            LogsManager.Logger.info("[McQuery] Réponse prête, taille brute=" + response.getBytes(StandardCharsets.UTF_8).length + " bytes → compressé=" + responseBytes.length + " bytes");
                        }

                        DatagramPacket reply = new DatagramPacket(
                                responseBytes, responseBytes.length,
                                address, clientPort
                        );
                        socket.send(reply);

                        if (Bootstrap.debugEnabled()) {
                            LogsManager.Logger.info("[McQuery] Réponse envoyée à " + address + ":" + clientPort);
                        }

                    } catch (Exception e) {
                        LogsManager.Logger.error("[McQuery] Erreur dans thread handler: " + e.getMessage());
                        e.printStackTrace();
                    }
                }).start();

            } catch (Exception e) {
                if (running) {
                    LogsManager.Logger.error("[McQuery] Erreur receive: " + e.getMessage());
                    e.printStackTrace();
                }
            }
        }
    }

    private byte[] compress(String data) throws Exception {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        try (GZIPOutputStream gzip = new GZIPOutputStream(bos)) {
            gzip.write(data.getBytes(StandardCharsets.UTF_8));
        }
        return bos.toByteArray();
    }

    private void runOnMainThread(Runnable task) {
        if (LogsManager.isFolia()) {
            Bukkit.getGlobalRegionScheduler().run(Bootstrap.getInstance(), t -> task.run());
        } else {
            Bukkit.getScheduler().runTask(Bootstrap.getInstance(), task);
        }
    }

    private void runOnEntityThread(Player player, Runnable task, Runnable retired) {
        if (!LogsManager.isFolia()) {
            task.run();
        } else if (player.getScheduler().run(Bootstrap.getInstance(), t -> task.run(), retired) == null) {
            retired.run();
        }
    }

    private String queryPlayer(String instruction, JsonObject payload, Function<Player, JsonObject> reader) {
        if (!payload.has("uuid")) return "{\"error\":\"missing_uuid\"}";

        UUID uuid;
        try {
            uuid = UUID.fromString(payload.get("uuid").getAsString());
        } catch (Exception e) {
            return "{\"error\":\"invalid_parameters\"}";
        }

        CompletableFuture<JsonObject> future = new CompletableFuture<>();
        JsonObject notFound = new JsonObject();
        notFound.addProperty("error", "player_not_found");

        runOnMainThread(() -> {
            try {
                Player p = Bukkit.getPlayer(uuid);
                if (p == null) {
                    future.complete(notFound);
                    return;
                }

                runOnEntityThread(p, () -> {
                    try {
                        future.complete(reader.apply(p));
                    } catch (Exception e) {
                        LogsManager.Logger.error("[McQuery] " + instruction + " — exception: " + e.getMessage());
                        e.printStackTrace();
                        future.completeExceptionally(e);
                    }
                }, () -> future.complete(notFound));
            } catch (Exception e) {
                LogsManager.Logger.error("[McQuery] " + instruction + " — exception: " + e.getMessage());
                e.printStackTrace();
                future.completeExceptionally(e);
            }
        });

        try {
            return new Gson().toJson(future.get(5, TimeUnit.SECONDS));
        } catch (Exception e) {
            LogsManager.Logger.error("[McQuery] " + instruction + " — timeout: " + e.getMessage());
            return "{\"error\":\"timeout\"}";
        }
    }

    private String handleInstruction(String instruction, JsonObject payload) {
        switch (instruction) {

            /* Players */
            case "GET_PLAYERS" -> {
                CompletableFuture<JsonObject> future = new CompletableFuture<>();
                runOnMainThread(() -> {
                    try {
                        JsonObject root = new JsonObject();
                        root.addProperty("type", "GET_PLAYERS");
                        root.addProperty("timestamp", System.currentTimeMillis());
                        JsonArray players = new JsonArray();

                        for (Player p : Bukkit.getOnlinePlayers()) {
                            JsonObject player = new JsonObject();
                            player.addProperty("name", p.getName());
                            player.addProperty("display_name", PlainTextComponentSerializer.plainText().serialize(p.displayName()));
                            player.addProperty("uuid", p.getUniqueId().toString());
                            player.addProperty("ping", p.getPing());
                            player.addProperty("gamemode", p.getGameMode().name());
                            player.addProperty("is_op", p.isOp());
                            player.addProperty("is_dead", p.isDead());
                            player.addProperty("health", p.getHealth());
                            player.addProperty("food_level", p.getFoodLevel());

                            Location loc = p.getLocation();
                            JsonObject pos = new JsonObject();
                            pos.addProperty("world", loc.getWorld().getName());
                            pos.addProperty("x", loc.getX());
                            pos.addProperty("y", loc.getY());
                            pos.addProperty("z", loc.getZ());
                            pos.addProperty("yaw", loc.getYaw());
                            pos.addProperty("pitch", loc.getPitch());
                            player.add("pos", pos);

                            if (p.getScoreboard().getEntryTeam(p.getName()) != null) {
                                player.addProperty("team", p.getScoreboard().getEntryTeam(p.getName()).getName());
                            }

                            players.add(player);
                        }

                        root.add("players", players);
                        future.complete(root);
                    } catch (Exception e) {
                        LogsManager.Logger.error("[McQuery] GET_PLAYERS — exception: " + e.getMessage());
                        e.printStackTrace();
                        future.completeExceptionally(e);
                    }
                });

                try {
                    return new Gson().toJson(future.get(5, TimeUnit.SECONDS));
                } catch (Exception e) {
                    LogsManager.Logger.error("[McQuery] GET_PLAYERS — timeout: " + e.getMessage());
                    return "{\"error\":\"timeout\"}";
                }
            }

            /* Player */
            case "GET_PLAYER_DATA" -> {
                return queryPlayer(instruction, payload, this::serializePlayerData);
            }

            case "GET_PLAYER_STATS" -> {
                return queryPlayer(instruction, payload, this::serializePlayerStats);
            }

            /* Server Infos */
            case "GET_SERVER_INFO" -> {
                Runtime runtime = Runtime.getRuntime();
                JsonObject memory = new JsonObject();
                memory.addProperty("used_mb", (runtime.totalMemory() - runtime.freeMemory()) / 1048576L);
                memory.addProperty("free_mb", runtime.freeMemory() / 1048576L);
                memory.addProperty("total_mb", runtime.totalMemory() / 1048576L);
                memory.addProperty("max_mb", runtime.maxMemory() / 1048576L);

                CompletableFuture<JsonObject> infoFuture = new CompletableFuture<>();
                runOnMainThread(() -> {
                    try {
                        JsonArray worlds = new JsonArray();
                        for (World world : Bukkit.getWorlds()) {
                            JsonObject w = new JsonObject();
                            w.addProperty("id", Bootstrap.WORLD_INDEX.getOrDefault(world.getName(), -1));
                            w.addProperty("name", world.getName());
                            w.addProperty("uuid", world.getUID().toString());
                            w.addProperty("environment", world.getEnvironment().name());
                            w.addProperty("difficulty", world.getDifficulty().name());
                            w.addProperty("seed", world.getSeed());
                            w.addProperty("time", world.getTime());
                            w.addProperty("full_time", world.getFullTime());
                            w.addProperty("is_thundering", world.isThundering());
                            w.addProperty("has_storm", world.hasStorm());
                            w.addProperty("player_count", world.getPlayers().size());
                            w.addProperty("entity_count", world.getEntities().size());
                            w.addProperty("loaded_chunks", world.getLoadedChunks().length);
                            w.addProperty("auto_save", world.isAutoSave());
                            worlds.add(w);
                        }

                        JsonArray plugins = new JsonArray();
                        for (Plugin plugin : Bukkit.getPluginManager().getPlugins()) {
                            JsonObject pl = new JsonObject();
                            pl.addProperty("name", plugin.getName());
                            pl.addProperty("version", plugin.getDescription().getVersion());
                            pl.addProperty("enabled", plugin.isEnabled());
                            plugins.add(pl);
                        }

                        double[] tps = Bukkit.getTPS();
                        JsonObject tpsObj = new JsonObject();
                        tpsObj.addProperty("1m", Math.min(20.0, tps[0]));
                        tpsObj.addProperty("5m", Math.min(20.0, tps[1]));
                        tpsObj.addProperty("15m", Math.min(20.0, tps[2]));

                        JsonObject root = new JsonObject();
                        root.addProperty("type", "GET_SERVER_INFO");
                        root.addProperty("timestamp", System.currentTimeMillis());
                        root.addProperty("name", Bukkit.getServer().getName());
                        root.addProperty("version", Bukkit.getVersion());
                        root.addProperty("bukkit_version", Bukkit.getBukkitVersion());
                        root.addProperty("minecraft_version", Bukkit.getMinecraftVersion());
                        root.addProperty("motd", PlainTextComponentSerializer.plainText().serialize(Bukkit.motd()));
                        root.addProperty("online_mode", Bukkit.getOnlineMode());
                        root.addProperty("max_players", Bukkit.getMaxPlayers());
                        root.addProperty("player_count", Bukkit.getOnlinePlayers().size());
                        root.addProperty("whitelist_enabled", Bukkit.hasWhitelist());
                        root.addProperty("global_autosave", Bootstrap.checkAutoSave());
                        root.add("tps", tpsObj);
                        root.add("memory", memory);
                        root.add("worlds", worlds);
                        root.add("plugins", plugins);

                        infoFuture.complete(root);
                    } catch (Exception e) {
                        LogsManager.Logger.error("[McQuery] GET_SERVER_INFO — exception: " + e.getMessage());
                        e.printStackTrace();
                        infoFuture.completeExceptionally(e);
                    }
                });

                try {
                    return new Gson().toJson(infoFuture.get(3, TimeUnit.SECONDS));
                } catch (Exception e) {
                    LogsManager.Logger.error("[McQuery] GET_SERVER_INFO — timeout: " + e.getMessage());
                    return "{\"error\":\"timeout\"}";
                }
            }

            case "SET_WORLD_AUTOSAVE" -> {
                int worldId = payload.get("world_id").getAsInt();
                boolean enabled = payload.get("enabled").getAsBoolean();
                CompletableFuture<String> future = new CompletableFuture<>();
                runOnMainThread(() -> {
                    World world = Bootstrap.getWorldById(worldId);
                    if (world != null) {
                        world.setAutoSave(enabled);
                        future.complete("ok");
                    } else {
                        future.complete("world_not_found");
                    }
                });
                try {
                    String result = future.get(3, TimeUnit.SECONDS);
                    JsonObject res = new JsonObject();
                    res.addProperty("success", result.equals("ok"));
                    if (!result.equals("ok")) res.addProperty("error", result);
                    return new Gson().toJson(res);
                } catch (Exception e) {
                    return "{\"error\":\"timeout\"}";
                }
            }

            case "SET_INVENTORY_ITEM" -> {
                if (!payload.has("player") || !payload.has("slot_index")
                        || !payload.has("item") || !payload.has("amount")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                Integer slotIndex = readInt(payload, "slot_index");
                String materialName = readString(payload, "item");
                Integer amount = readInt(payload, "amount");
                Boolean overrideItem = readBoolean(payload, "override_item", false);
                if (playerName == null || slotIndex == null || materialName == null
                        || amount == null || overrideItem == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                Material material = Material.matchMaterial(materialName);
                if (material == null || !material.isItem() || material == Material.AIR) {
                    return "{\"error\":\"invalid_item\"}";
                }
                if (amount < 1 || amount > material.getMaxStackSize()) {
                    return "{\"error\":\"invalid_amount\"}";
                }

                String result = runOnPlayer(instruction, playerName, player -> {
                    if (slotIndex < 0 || slotIndex > MAX_SLOT_INDEX) return "invalid_slot";

                    ItemStack currentItem = player.getInventory().getItem(slotIndex);
                    if (currentItem != null && currentItem.getType() != Material.AIR && !overrideItem) {
                        return "slot_not_empty";
                    }

                    player.getInventory().setItem(slotIndex, new ItemStack(material, amount));
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("slot", slotIndex);
                response.addProperty("item", material.name());
                response.addProperty("amount", amount);
                response.addProperty("override_item", overrideItem);
                return actionResponse(result, response);
            }

            case "CLEAR_INVENTORY_SLOT" -> {
                if (!payload.has("player") || !payload.has("slot_index")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                Integer slotIndex = readInt(payload, "slot_index");
                if (playerName == null || slotIndex == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                String result = runOnPlayer(instruction, playerName, player -> {
                    if (slotIndex < 0 || slotIndex > MAX_SLOT_INDEX) return "invalid_slot";

                    player.getInventory().setItem(slotIndex, null);
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("slot", slotIndex);
                return actionResponse(result, response);
            }

            case "ADD_INVENTORY_ITEM" -> {
                if (!payload.has("player") || !payload.has("item") || !payload.has("amount")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                String materialName = readString(payload, "item");
                Integer amount = readInt(payload, "amount");
                if (playerName == null || materialName == null || amount == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                Material material = Material.matchMaterial(materialName);
                if (material == null || !material.isItem() || material == Material.AIR) {
                    return "{\"error\":\"invalid_item\"}";
                }
                if (amount < 1) {
                    return "{\"error\":\"invalid_amount\"}";
                }

                String result = runOnPlayer(instruction, playerName, player -> {
                    ItemStack item = new ItemStack(material, 1);
                    int availableSpace = 0;
                    for (ItemStack current : player.getInventory().getStorageContents()) {
                        if (current == null || current.getType() == Material.AIR) {
                            availableSpace += material.getMaxStackSize();
                        } else if (current.isSimilar(item)) {
                            availableSpace += Math.max(0, current.getMaxStackSize() - current.getAmount());
                        }
                        if (availableSpace >= amount) break;
                    }

                    if (availableSpace < amount) return "not_enough_space";

                    int remaining = amount;
                    while (remaining > 0) {
                        int stackAmount = Math.min(remaining, material.getMaxStackSize());
                        player.getInventory().addItem(new ItemStack(material, stackAmount));
                        remaining -= stackAmount;
                    }
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("item", material.name());
                response.addProperty("amount", amount);
                return actionResponse(result, response);
            }

            case "REMOVE_INVENTORY_ITEM" -> {
                if (!payload.has("player") || !payload.has("item") || !payload.has("amount")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                String materialName = readString(payload, "item");
                Integer amount = readInt(payload, "amount");
                Boolean includeCustom = readBoolean(payload, "include_custom_items", false);
                if (playerName == null || materialName == null || amount == null || includeCustom == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                Material material = Material.matchMaterial(materialName);
                if (material == null || !material.isItem() || material == Material.AIR) {
                    return "{\"error\":\"invalid_item\"}";
                }
                if (amount < 1) {
                    return "{\"error\":\"invalid_amount\"}";
                }

                String result = runOnPlayer(instruction, playerName, player -> {
                    ItemStack plainItem = new ItemStack(material, 1);
                    Predicate<ItemStack> matches = item -> item != null && item.getType() == material
                            && (includeCustom || item.isSimilar(plainItem));

                    ItemStack[] contents = player.getInventory().getStorageContents();
                    int availableAmount = Arrays.stream(contents)
                            .filter(matches)
                            .mapToInt(ItemStack::getAmount)
                            .sum();

                    if (availableAmount < amount) return "not_enough_items";

                    int remaining = amount;
                    for (int slot = 0; slot < contents.length && remaining > 0; slot++) {
                        ItemStack current = contents[slot];
                        if (!matches.test(current)) continue;

                        int removed = Math.min(remaining, current.getAmount());
                        int newAmount = current.getAmount() - removed;
                        if (newAmount == 0) {
                            player.getInventory().setItem(slot, null);
                        } else {
                            ItemStack updatedItem = current.clone();
                            updatedItem.setAmount(newAmount);
                            player.getInventory().setItem(slot, updatedItem);
                        }
                        remaining -= removed;
                    }
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("item", material.name());
                response.addProperty("amount", amount);
                response.addProperty("include_custom_items", includeCustom);
                return actionResponse(result, response);
            }

            case "CLEAR_INVENTORY" -> {
                if (!payload.has("player")) return "{\"error\":\"missing_parameters\"}";

                String playerName = readString(payload, "player");
                if (playerName == null) return "{\"error\":\"invalid_parameters\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    player.getInventory().clear();
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                return actionResponse(result, response);
            }

            /* Actions */
            case "SEND_MESSAGE" -> {
                if (!payload.has("player") || !payload.has("message")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                String message = readString(payload, "message");
                if (playerName == null || message == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }
                if (message.isBlank()) return "{\"error\":\"invalid_message\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    player.sendMessage(Component.text(message));
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("message", message);
                return actionResponse(result, response);
            }

            case "TELEPORT_PLAYER" -> {
                if (!payload.has("player") || !payload.has("x") || !payload.has("y") || !payload.has("z")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                Double x = readDouble(payload, "x");
                Double y = readDouble(payload, "y");
                Double z = readDouble(payload, "z");
                String worldName = readString(payload, "world");
                Double yaw = readDouble(payload, "yaw");
                Double pitch = readDouble(payload, "pitch");
                if (playerName == null || x == null || y == null || z == null
                        || (payload.has("world") && worldName == null)
                        || (payload.has("yaw") && yaw == null)
                        || (payload.has("pitch") && pitch == null)) {
                    return "{\"error\":\"invalid_parameters\"}";
                }
                if (Math.abs(x) > MAX_COORDINATE || Math.abs(y) > MAX_COORDINATE || Math.abs(z) > MAX_COORDINATE) {
                    return "{\"error\":\"invalid_location\"}";
                }

                String result = runOnPlayerAsync(instruction, playerName, player -> {
                    if (player.isDead()) return CompletableFuture.completedFuture("player_dead");

                    Location current = player.getLocation();
                    World world = worldName == null ? current.getWorld() : findWorld(worldName);
                    if (world == null) return CompletableFuture.completedFuture("world_not_found");

                    Location target = new Location(world, x, y, z,
                            yaw == null ? current.getYaw() : yaw.floatValue(),
                            pitch == null ? current.getPitch() : pitch.floatValue());
                    return player.teleportAsync(target)
                            .thenApply(success -> success ? "ok" : "teleport_failed");
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("x", x);
                response.addProperty("y", y);
                response.addProperty("z", z);
                if (worldName != null) response.addProperty("world", worldName);
                return actionResponse(result, response);
            }

            case "SET_GAMEMODE" -> {
                if (!payload.has("player") || !payload.has("gamemode")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                String gameModeName = readString(payload, "gamemode");
                if (playerName == null || gameModeName == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                GameMode gameMode = Arrays.stream(GameMode.values())
                        .filter(mode -> mode.name().equalsIgnoreCase(gameModeName))
                        .findFirst()
                        .orElse(null);
                if (gameMode == null) return "{\"error\":\"invalid_gamemode\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    player.setGameMode(gameMode);
                    return player.getGameMode() == gameMode ? "ok" : "gamemode_not_changed";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("gamemode", gameMode.name());
                return actionResponse(result, response);
            }

            case "KILL_PLAYER" -> {
                if (!payload.has("player")) return "{\"error\":\"missing_parameters\"}";

                String playerName = readString(payload, "player");
                if (playerName == null) return "{\"error\":\"invalid_parameters\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    if (player.isDead()) return "player_dead";

                    player.setHealth(0);
                    return player.isDead() ? "ok" : "kill_failed";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                return actionResponse(result, response);
            }

            /* Effects */
            case "ADD_EFFECT" -> {
                if (!payload.has("player") || !payload.has("effect") || !payload.has("duration_ticks")) {
                    return "{\"error\":\"missing_parameters\"}";
                }

                String playerName = readString(payload, "player");
                String effectName = readString(payload, "effect");
                Integer duration = readInt(payload, "duration_ticks");
                Integer amplifier = payload.has("amplifier") ? readInt(payload, "amplifier") : Integer.valueOf(0);
                Boolean particles = readBoolean(payload, "particles", true);
                if (playerName == null || effectName == null || duration == null
                        || amplifier == null || particles == null) {
                    return "{\"error\":\"invalid_parameters\"}";
                }

                NamespacedKey effectKey = NamespacedKey.fromString(effectName.toLowerCase(Locale.ROOT));
                PotionEffectType effectType = effectKey == null ? null : Registry.EFFECT.get(effectKey);
                if (effectType == null) return "{\"error\":\"invalid_effect\"}";
                if (duration < 1 && duration != PotionEffect.INFINITE_DURATION) {
                    return "{\"error\":\"invalid_duration\"}";
                }
                if (amplifier < 0 || amplifier > MAX_AMPLIFIER) return "{\"error\":\"invalid_amplifier\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    if (player.isDead()) return "player_dead";

                    PotionEffect effect = new PotionEffect(effectType, duration, amplifier, false, particles);
                    return player.addPotionEffect(effect) ? "ok" : "effect_not_applied";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                response.addProperty("effect", effectType.getKey().getKey());
                response.addProperty("duration_ticks", duration);
                response.addProperty("amplifier", amplifier);
                response.addProperty("particles", particles);
                return actionResponse(result, response);
            }

            case "CLEAR_EFFECTS" -> {
                if (!payload.has("player")) return "{\"error\":\"missing_parameters\"}";

                String playerName = readString(payload, "player");
                if (playerName == null) return "{\"error\":\"invalid_parameters\"}";

                String result = runOnPlayer(instruction, playerName, player -> {
                    player.clearActivePotionEffects();
                    return "ok";
                });

                JsonObject response = new JsonObject();
                response.addProperty("player", playerName);
                return actionResponse(result, response);
            }

            default -> {
                return "{\"error\":\"unknown_instruction\"}";
            }
        }
    }

    private String runOnPlayer(String instruction, String playerName, Function<Player, String> action) {
        return runOnPlayerAsync(instruction, playerName,
                player -> CompletableFuture.completedFuture(action.apply(player)));
    }

    private String runOnPlayerAsync(String instruction, String playerName,
                                    Function<Player, CompletableFuture<String>> action) {
        CompletableFuture<String> future = new CompletableFuture<>();
        AtomicBoolean claimed = new AtomicBoolean();

        runOnMainThread(() -> {
            Player player = Bukkit.getPlayerExact(playerName);
            if (player == null) {
                future.complete("player_not_found");
                return;
            }

            Runnable task = () -> {
                if (!claimed.compareAndSet(false, true)) return;
                try {
                    action.apply(player).whenComplete((result, error) -> {
                        if (error == null) {
                            future.complete(result);
                        } else {
                            LogsManager.Logger.error("[McQuery] " + instruction + " exception: " + error.getMessage());
                            future.complete("error");
                        }
                    });
                } catch (Exception e) {
                    LogsManager.Logger.error("[McQuery] " + instruction + " exception: " + e.getMessage());
                    future.complete("error");
                }
            };

            runOnEntityThread(player, task, () -> future.complete("player_not_found"));
        });

        try {
            try {
                return future.get(3, TimeUnit.SECONDS);
            } catch (TimeoutException e) {
                if (claimed.compareAndSet(false, true)) {
                    LogsManager.Logger.error("[McQuery] " + instruction + " timeout");
                    return "timeout";
                }
                return future.get(3, TimeUnit.SECONDS);
            }
        } catch (TimeoutException e) {
            LogsManager.Logger.error("[McQuery] " + instruction + " toujours en cours");
            return "in_progress";
        } catch (Exception e) {
            LogsManager.Logger.error("[McQuery] " + instruction + " erreur: " + e.getMessage());
            return "error";
        }
    }

    private String actionResponse(String result, JsonObject response) {
        if (result.equals("timeout")) return "{\"error\":\"timeout\"}";
        response.addProperty("success", result.equals("ok"));
        if (!result.equals("ok")) response.addProperty("error", result);
        return new Gson().toJson(response);
    }

    @Nullable
    private String readString(JsonObject payload, String key) {
        JsonElement element = payload.get(key);
        if (element == null || !element.isJsonPrimitive() || !element.getAsJsonPrimitive().isString()) return null;
        return element.getAsString();
    }

    @Nullable
    private Integer readInt(JsonObject payload, String key) {
        JsonElement element = payload.get(key);
        if (element == null || !element.isJsonPrimitive()) return null;
        try {
            return new BigDecimal(element.getAsString()).intValueExact();
        } catch (NumberFormatException | ArithmeticException e) {
            return null;
        }
    }

    @Nullable
    private Double readDouble(JsonObject payload, String key) {
        JsonElement element = payload.get(key);
        if (element == null || !element.isJsonPrimitive()) return null;
        try {
            double value = new BigDecimal(element.getAsString()).doubleValue();
            return Double.isFinite(value) ? value : null;
        } catch (NumberFormatException e) {
            return null;
        }
    }

    @Nullable
    private World findWorld(String name) {
        World world = Bukkit.getWorld(name);
        if (world != null) return world;
        NamespacedKey key = NamespacedKey.fromString(name);
        return key == null ? null : Bukkit.getWorld(key);
    }

    @Nullable
    private Boolean readBoolean(JsonObject payload, String key, boolean defaultValue) {
        if (!payload.has(key)) return defaultValue;
        JsonElement element = payload.get(key);
        if (!element.isJsonPrimitive()) return null;
        String value = element.getAsString();
        if (value.equalsIgnoreCase("true")) return true;
        if (value.equalsIgnoreCase("false")) return false;
        return null;
    }

    private JsonObject serializePlayerData(Player p) {
        JsonObject player = new JsonObject();
        player.addProperty("type", "GET_PLAYER_DATA");
        player.addProperty("timestamp", System.currentTimeMillis());
        player.addProperty("name", p.getName());
        player.addProperty("display_name", PlainTextComponentSerializer.plainText().serialize(p.displayName()));
        player.addProperty("uuid", p.getUniqueId().toString());
        player.addProperty("ip", p.getAddress() != null ? p.getAddress().getAddress().getHostAddress() : null);
        player.addProperty("ping", p.getPing());
        player.addProperty("locale", p.locale().toString());
        player.addProperty("client_brand", p.getClientBrandName());

        player.addProperty("gamemode", p.getGameMode().name());
        player.addProperty("is_op", p.isOp());
        player.addProperty("is_flying", p.isFlying());
        player.addProperty("allow_flight", p.getAllowFlight());
        player.addProperty("is_sneaking", p.isSneaking());
        player.addProperty("is_sprinting", p.isSprinting());
        player.addProperty("is_sleeping", p.isSleeping());
        player.addProperty("is_blocked", p.isSleepingIgnored());
        player.addProperty("is_dead", p.isDead());

        player.addProperty("health", p.getHealth());
        player.addProperty("max_health", p.getAttribute(Attribute.MAX_HEALTH).getValue());
        player.addProperty("absorption", p.getAbsorptionAmount());
        player.addProperty("food_level", p.getFoodLevel());
        player.addProperty("saturation", p.getSaturation());
        player.addProperty("exhaustion", p.getExhaustion());
        player.addProperty("air", p.getRemainingAir());
        player.addProperty("max_air", p.getMaximumAir());
        player.addProperty("fire_ticks", p.getFireTicks());
        player.addProperty("freeze_ticks", p.getFreezeTicks());
        player.addProperty("arrow_count", p.getArrowsInBody());
        player.addProperty("exp", p.getExp());
        player.addProperty("level", p.getLevel());
        player.addProperty("total_exp", p.getTotalExperience());

        Location loc = p.getLocation();
        JsonObject pos = new JsonObject();
        pos.addProperty("world", loc.getWorld().getName());
        pos.addProperty("world_key", loc.getWorld().getKey().toString());
        pos.addProperty("x", loc.getX());
        pos.addProperty("y", loc.getY());
        pos.addProperty("z", loc.getZ());
        pos.addProperty("yaw", loc.getYaw());
        pos.addProperty("pitch", loc.getPitch());
        pos.addProperty("biome", loc.getBlock().getBiome().getKey().toString());
        pos.addProperty("light_level", loc.getBlock().getLightLevel());
        player.add("pos", pos);

        JsonObject inventory = new JsonObject();
        inventory.add("mainhand", serializeItem(p.getInventory().getItemInMainHand()));
        inventory.add("offhand", serializeItem(p.getInventory().getItemInOffHand()));

        JsonObject armor = new JsonObject();
        armor.add("helmet", serializeItem(p.getInventory().getHelmet()));
        armor.add("chestplate", serializeItem(p.getInventory().getChestplate()));
        armor.add("leggings", serializeItem(p.getInventory().getLeggings()));
        armor.add("boots", serializeItem(p.getInventory().getBoots()));
        inventory.add("armor", armor);

        JsonArray contents = new JsonArray();
        for (int i = 0; i < 36; i++) {
            JsonObject slot = serializeItem(p.getInventory().getItem(i));
            slot.addProperty("slot", i);
            contents.add(slot);
        }
        inventory.add("contents", contents);
        inventory.addProperty("held_slot", p.getInventory().getHeldItemSlot());
        player.add("inventory", inventory);

        JsonArray enderchest = new JsonArray();
        for (int i = 0; i < p.getEnderChest().getSize(); i++) {
            JsonObject slot = serializeItem(p.getEnderChest().getItem(i));
            slot.addProperty("slot", i);
            enderchest.add(slot);
        }
        player.add("enderchest", enderchest);

        JsonArray effects = new JsonArray();
        for (PotionEffect effect : p.getActivePotionEffects()) {
            JsonObject e = new JsonObject();
            e.addProperty("type", effect.getType().getKey().getKey());
            e.addProperty("amplifier", effect.getAmplifier());
            e.addProperty("duration_ticks", effect.getDuration());
            e.addProperty("ambient", effect.isAmbient());
            e.addProperty("particles", effect.hasParticles());
            effects.add(e);
        }
        player.add("potion_effects", effects);

        JsonObject session = new JsonObject();
        session.addProperty("first_played", p.getFirstPlayed());
        session.addProperty("last_played", p.getLastLogin());
        session.addProperty("play_time_ticks", p.getStatistic(Statistic.PLAY_ONE_MINUTE));
        session.addProperty("deaths", p.getStatistic(Statistic.DEATHS));
        session.addProperty("player_kills", p.getStatistic(Statistic.PLAYER_KILLS));
        session.addProperty("mob_kills", p.getStatistic(Statistic.MOB_KILLS));
        session.addProperty("damage_dealt", p.getStatistic(Statistic.DAMAGE_DEALT));
        session.addProperty("damage_taken", p.getStatistic(Statistic.DAMAGE_TAKEN));
        session.addProperty("walked_cm", p.getStatistic(Statistic.WALK_ONE_CM));
        session.addProperty("sprinted_cm", p.getStatistic(Statistic.SPRINT_ONE_CM));
        session.addProperty("crouched_cm", p.getStatistic(Statistic.CROUCH_ONE_CM));
        session.addProperty("swum_cm", p.getStatistic(Statistic.SWIM_ONE_CM));
        session.addProperty("flown_cm", p.getStatistic(Statistic.FLY_ONE_CM));
        session.addProperty("elytra_cm", p.getStatistic(Statistic.AVIATE_ONE_CM));
        session.addProperty("ridden_cm", p.getStatistic(Statistic.HORSE_ONE_CM)
                + p.getStatistic(Statistic.PIG_ONE_CM)
                + p.getStatistic(Statistic.STRIDER_ONE_CM)
                + p.getStatistic(Statistic.HAPPY_GHAST_ONE_CM)
                + p.getStatistic(Statistic.NAUTILUS_ONE_CM)
                + p.getStatistic(Statistic.BOAT_ONE_CM)
                + p.getStatistic(Statistic.MINECART_ONE_CM));
        session.addProperty("jumps", p.getStatistic(Statistic.JUMP));
        session.addProperty("total_world_time_ticks", p.getStatistic(Statistic.TOTAL_WORLD_TIME));
        session.addProperty("time_since_rest_ticks", p.getStatistic(Statistic.TIME_SINCE_REST));
        session.addProperty("time_since_death_ticks", p.getStatistic(Statistic.TIME_SINCE_DEATH));
        player.add("stats", session);

        if (p.getScoreboard().getEntryTeam(p.getName()) != null) {
            player.addProperty("team", p.getScoreboard().getEntryTeam(p.getName()).getName());
        }

        return player;
    }

    private JsonObject serializePlayerStats(Player p) {
        JsonObject root = new JsonObject();
        root.addProperty("type", "GET_PLAYER_STATS");
        root.addProperty("timestamp", System.currentTimeMillis());
        root.addProperty("name", p.getName());
        root.addProperty("uuid", p.getUniqueId().toString());

        JsonObject dropped = new JsonObject();
        JsonObject used = new JsonObject();
        JsonObject pickedUp = new JsonObject();
        JsonObject mined = new JsonObject();

        for (Material material : Material.values()) {
            if (material.isLegacy() || material.isAir()) continue;

            if (material.isItem()) {
                addMaterialStatistic(dropped, p, Statistic.DROP, material);
                addMaterialStatistic(used, p, Statistic.USE_ITEM, material);
                addMaterialStatistic(pickedUp, p, Statistic.PICKUP, material);
            }
            if (material.isBlock()) {
                addMaterialStatistic(mined, p, Statistic.MINE_BLOCK, material);
            }
        }

        root.add("dropped", dropped);
        root.add("used", used);
        root.add("picked_up", pickedUp);
        root.add("mined", mined);
        return root;
    }

    private void addMaterialStatistic(JsonObject target, Player p, Statistic statistic, Material material) {
        int value = p.getStatistic(statistic, material);
        if (value > 0) target.addProperty(material.name(), value);
    }

    private JsonObject serializeItem(@Nullable ItemStack item) {
        JsonObject obj = new JsonObject();
        if (item == null || item.getType() == Material.AIR) {
            obj.addProperty("type", "AIR");
            return obj;
        }

        obj.addProperty("type", item.getType().name());
        obj.addProperty("amount", item.getAmount());

        if (item.hasItemMeta()) {
            ItemMeta meta = item.getItemMeta();
            if (meta.hasDisplayName()) {
                obj.addProperty("display_name",
                        PlainTextComponentSerializer.plainText().serialize(meta.displayName()));
            }
            if (meta.hasLore()) {
                JsonArray lore = new JsonArray();
                meta.lore().forEach(line ->
                        lore.add(PlainTextComponentSerializer.plainText().serialize(line)));
                obj.add("lore", lore);
            }
            obj.addProperty("custom_model_data", meta.hasCustomModelData() ? meta.getCustomModelData() : 0);
            obj.addProperty("unbreakable", meta.isUnbreakable());

            if (!item.getEnchantments().isEmpty()) {
                JsonObject enchants = new JsonObject();
                item.getEnchantments().forEach((ench, lvl) ->
                        enchants.addProperty(ench.getKey().getKey(), lvl));
                obj.add("enchantments", enchants);
            }

            if (meta instanceof Damageable damageable) {
                obj.addProperty("durability", damageable.getDamage());
                obj.addProperty("max_durability", item.getType().getMaxDurability());
            }
        }

        return obj;
    }

    public void stop() {
        running = false;
        socket.close();
    }
}
