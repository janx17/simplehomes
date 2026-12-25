package de.homes;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.reflect.TypeToken;
import com.mojang.brigadier.exceptions.CommandSyntaxException;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.command.v2.CommandRegistrationCallback;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.commands.CommandSourceStack;
import net.minecraft.commands.Commands;
import net.minecraft.commands.arguments.StringArgument;
import net.minecraft.core.registries.Registries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.level.storage.LevelResource;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class HomesMod implements ModInitializer {
    record Home(String dimension, double x, double y, double z, float yaw, float pitch) {}

    static class Config {
        int maxHomes = 3;
        int cooldownSeconds = 30;
    }

    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private final Map<UUID, Long> lastTeleport = new HashMap<>();

    @Override
    public void onInitialize() {
        loadConfig(); // erzeugt die Config beim ersten Start

        // Kein requires(...), also darf jeder Spieler die Befehle benutzen
        CommandRegistrationCallback.EVENT.register((dispatcher, buildContext, selection) -> {
            dispatcher.register(Commands.literal("sethome")
                .executes(c -> setHome(c.getSource(), "home"))
                .then(Commands.argument("name", StringArgument.word())
                    .executes(c -> setHome(c.getSource(), StringArgument.getString(c, "name")))));

            dispatcher.register(Commands.literal("home")
                .executes(c -> teleport(c.getSource(), "home"))
                .then(Commands.argument("name", StringArgument.word())
                    .executes(c -> teleport(c.getSource(), StringArgument.getString(c, "name")))));

            dispatcher.register(Commands.literal("delhome")
                .then(Commands.argument("name", StringArgument.word())
                    .executes(c -> deleteHome(c.getSource(), StringArgument.getString(c, "name")))));

            dispatcher.register(Commands.literal("homes")
                .executes(c -> listHomes(c.getSource())));
        });
    }

    private int setHome(CommandSourceStack source, String name) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        name = name.toLowerCase(Locale.ROOT);
        Map<String, Home> homes = loadHomes(source.getServer(), player);
        int max = loadConfig().maxHomes;

        if (!homes.containsKey(name) && homes.size() >= max) {
            return reply(player, "§cDu hast schon die maximale Anzahl an Homes (" + max + ").");
        }
        homes.put(name, new Home(player.level().dimension().identifier().toString(),
            player.getX(), player.getY(), player.getZ(), player.getYRot(), player.getXRot()));
        if (!saveHomes(source.getServer(), player, homes)) {
            return reply(player, "§cHome konnte nicht gespeichert werden.");
        }
        return reply(player, "§aHome '" + name + "' gesetzt.");
    }

    private int teleport(CommandSourceStack source, String name) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        name = name.toLowerCase(Locale.ROOT);
        Home home = loadHomes(source.getServer(), player).get(name);
        if (home == null) {
            return reply(player, "§cHome '" + name + "' gibt es nicht. Siehe /homes");
        }

        long now = System.currentTimeMillis();
        Long last = lastTeleport.get(player.getUUID());
        if (last != null) {
            long remaining = last + loadConfig().cooldownSeconds * 1000L - now;
            if (remaining > 0) {
                return reply(player, "§cBitte warte noch " + (remaining + 999) / 1000 + " Sekunden.");
            }
        }

        ServerLevel level = source.getServer().getLevel(
            ResourceKey.create(Registries.DIMENSION, Identifier.parse(home.dimension())));
        if (level == null) {
            return reply(player, "§cDie Dimension dieses Homes existiert nicht mehr.");
        }
        player.teleportTo(level, home.x(), home.y(), home.z(), Set.of(), home.yaw(), home.pitch(), true);
        lastTeleport.put(player.getUUID(), now);
        return reply(player, "§aZu '" + name + "' teleportiert.");
    }

    private int deleteHome(CommandSourceStack source, String name) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        name = name.toLowerCase(Locale.ROOT);
        Map<String, Home> homes = loadHomes(source.getServer(), player);
        if (homes.remove(name) == null) {
            return reply(player, "§cHome '" + name + "' gibt es nicht.");
        }
        if (!saveHomes(source.getServer(), player, homes)) {
            return reply(player, "§cHome konnte nicht gelöscht werden.");
        }
        return reply(player, "§aHome '" + name + "' gelöscht.");
    }

    private int listHomes(CommandSourceStack source) throws CommandSyntaxException {
        ServerPlayer player = source.getPlayerOrException();
        Map<String, Home> homes = loadHomes(source.getServer(), player);
        String list = homes.isEmpty() ? "keine" : String.join(", ", homes.keySet());
        return reply(player, "§eDeine Homes (" + homes.size() + "/" + loadConfig().maxHomes + "): " + list);
    }

    private static int reply(ServerPlayer player, String text) {
        player.sendSystemMessage(Component.literal(text));
        return 1;
    }

    // Wird bei jedem Befehl neu gelesen: Änderungen gelten sofort
    private Config loadConfig() {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("simplehomes.json");
        try {
            if (Files.exists(file)) {
                Config config = GSON.fromJson(Files.readString(file), Config.class);
                if (config != null) return config;
            } else {
                Files.writeString(file, GSON.toJson(new Config()));
            }
        } catch (IOException | RuntimeException e) {
            System.err.println("[SimpleHomes] Config fehlerhaft, nutze Standardwerte: " + e);
        }
        return new Config();
    }

    // Eine Datei pro Spieler im Weltordner
    private Path homeFile(MinecraftServer server, ServerPlayer player) {
        return server.getWorldPath(LevelResource.ROOT).resolve("simplehomes").resolve(player.getUUID() + ".json");
    }

    private Map<String, Home> loadHomes(MinecraftServer server, ServerPlayer player) {
        Path file = homeFile(server, player);
        if (!Files.exists(file)) return new TreeMap<>();
        try {
            return GSON.fromJson(Files.readString(file), new TypeToken<TreeMap<String, Home>>() {}.getType());
        } catch (IOException e) {
            // Abbrechen, damit vorhandene Homes nicht überschrieben werden
            throw new java.io.UncheckedIOException(e);
        }
    }

    private boolean saveHomes(MinecraftServer server, ServerPlayer player, Map<String, Home> homes) {
        Path file = homeFile(server, player);
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, GSON.toJson(homes));
            return true;
        } catch (IOException e) {
            System.err.println("[SimpleHomes] Speichern fehlgeschlagen: " + e);
            return false;
        }
    }
}
