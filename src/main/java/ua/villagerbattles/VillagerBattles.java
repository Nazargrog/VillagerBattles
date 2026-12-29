package ua.villagerbattles;

import com.cobblemon.mod.common.api.Priority;
import com.cobblemon.mod.common.api.events.CobblemonEvents;
import com.cobblemon.mod.common.battles.BattleRegistry;
import com.cobblemon.mod.common.entity.pokemon.PokemonEntity;
import com.cobblemon.mod.common.pokemon.Pokemon;
import com.gitlab.srcmc.rctapi.api.RCTApi;
import com.gitlab.srcmc.rctapi.api.battle.BattleFormat;
import com.gitlab.srcmc.rctapi.api.battle.BattleRules;
import com.gitlab.srcmc.rctapi.api.models.TrainerModel;
import com.gitlab.srcmc.rctapi.api.trainer.Trainer;
import com.gitlab.srcmc.rctapi.api.trainer.TrainerNPC;
import com.gitlab.srcmc.rctapi.api.trainer.TrainerPlayer;
import com.google.gson.Gson;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import kotlin.Unit;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.world.level.storage.LevelResource;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.horse.TraderLlama;
import net.minecraft.world.entity.npc.AbstractVillager;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerProfession;
import net.minecraft.world.entity.npc.VillagerType;
import net.minecraft.world.entity.npc.WanderingTrader;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.trading.MerchantOffer;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.*;

public class VillagerBattles implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("villagerbattles");
    private static final String TRAINER_TAG = "vbm.tr3=";   // який тренер RCT дістався селянину
    private static final String PET_TAG = "vbm.pet";
    private static final String FROZEN_TAG = "vb.frozen";
    private static final String IS_TRAINER_TAG = "vbm.trainer";
    private static final String CIVILIAN_TAG = "vbm.civilian";

    private static final String REST_TAG = "vbm.rest=";     // до якого ігрового часу переможений селянин чи крамар відпочиває

    // ---- налаштування: можна міняти ці числа ----
    private static final double TRAINER_CHANCE = 0.30;   // шанс, що дорослий селянин стане тренером
    private static final int MAX_TRAINERS_NEARBY = 4;    // не більше тренерів у радіусі 48 блоків
    private static final int PET_VISIBLE_MIN = 30, PET_VISIBLE_MAX = 90;   // секунди поруч
    private static final int PET_HIDDEN_MIN = 60, PET_HIDDEN_MAX = 180;    // секунди без покемона
    private static final long REST_TICKS = 24000;        // відпочинок після поразки: 1 доба Minecraft (20 хв)
    private static final int MAX_PET_HEIGHT = 15;        // найбільший зріст супутника, у дециметрах (15 = 1,5 м)
    private static final int BASE_MAX_LEVEL = 30;       // стеля рівнів без професії
    private static final int[] PROFESSION_BONUS = {5, 10, 15, 20, 25};   // +5 за кожен рівень професії 1-4 (майстер нижче)
    private static final int MASTER_MIN_LEVEL = 50, MASTER_MAX_LEVEL = 60;   // команда майстра
    private static final int SPECIAL_EVOLUTION_LEVEL = 35;   // з цього рівня еволюції за каменем, обміном чи дружбою
    private static final int TRADER_MIN_LEVEL = 30, TRADER_MAX_LEVEL = 50;   // команда крамаря
    // нагороди за рівнями 1-10, 11-20, 21-30, 31-40, 41-50, 51-60: {найменше, найбільше}
    private static final int[][] BREAD_REWARD   = {{1, 2}, {2, 3}, {3, 4}, {4, 5}, {8, 10}, {10, 14}};
    private static final int[][] EMERALD_REWARD = {{0, 1}, {1, 2}, {1, 3}, {2, 4}, {6, 9}, {9, 14}};
    private static final int[][] BALL_REWARD    = {{0, 0}, {1, 2}, {1, 3}, {2, 4}, {3, 4}, {4, 6}};   // покеболи з 11 рівня
    private static final double HIGH_BALL_CHANCE = 0.70;   // шанс покеболів з 41 рівня
    // тільки для рівнів 41-50 та 51-60
    private static final int[][] IRON_REWARD    = {{4, 7}, {6, 10}};
    private static final double[] DIAMOND_CHANCE = {0.30, 0.50};   // шанс на алмази
    private static final int[][] DIAMOND_REWARD = {{1, 1}, {1, 2}};
    private static final String[][] RARE_BALLS  = {
            {"great_ball", "quick_ball", "dusk_ball", "net_ball"},
            {"ultra_ball", "quick_ball", "dusk_ball", "timer_ball", "luxury_ball"}};
    private static final double BALL_CHANCE = 0.40;   // шанс, що випадуть покеболи
    private static final RCTApi RCT = RCTApi.initInstance("villagerbattles");
    private static final Gson GSON = RCT.gsonBuilder().create();

    private record Template(JsonObject json, String companion, int level, boolean hasCamerupt, List<Set<String>> types) {}
    private record Fight(Mob mob, UUID battleId, String trainerId, ServerPlayer player, Vec3 spot, long started,
                         Set<Pokemon> team, Set<Pokemon> down,
                         Set<UUID> placed) {}   // placed: покемони селянина, вже поставлені перед ним   // для боїв CobbleAction
    private record PetCycle(boolean visible, long until) {}
    private record Species(Set<String> types, int height, JsonArray evolutions) {}
    private record Built(String key, JsonObject json, String companion, int level) {}

    private final Map<String, Template> templates = new TreeMap<>();
    private final Map<UUID, Fight> fights = new HashMap<>();
    private final Map<UUID, Entity> pets = new HashMap<>();   // власник -> супутник
    private final Map<UUID, PetCycle> cycles = new HashMap<>();
    private final Map<UUID, Built> teams = new HashMap<>();   // готова команда кожного тренера
    private Map<String, Species> speciesData = new HashMap<>();
    private final Random random = new Random();
    private int ticks;

    @Override
    public void onInitialize() {
        // вимикаємо прогрес RCT: до завантаження конфігу і ще раз після (на випадок, якщо файл щойно створився)
        ServerLifecycleEvents.SERVER_STARTING.register(VillagerBattles::disableRctProgress);
        ServerLifecycleEvents.SERVER_STARTED.register(VillagerBattles::disableRctProgress);
        // гравцям, які вже мають прогрес, вмикаємо вільний режим
        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> server.execute(() ->
                server.getCommands().performPrefixedCommand(
                        server.createCommandSourceStack().withSuppressedOutput(),
                        "rctmod player set series freeroam " + handler.player.getScoreboardName())));

        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            fights.clear();
            pets.clear();
            cycles.clear();
            teams.clear();
            RCT.getTrainerRegistry().init(server);
            loadTemplates(server);
        });

        // гравець переміг: селянин або крамар іде відпочивати
        CobblemonEvents.BATTLE_VICTORY.subscribe(Priority.NORMAL, event -> {
            for (var actor : event.getWinners()) {
                for (UUID winner : actor.getPlayerUUIDs()) {
                    for (Fight fight : fights.values()) {
                        if (fight.player().getUUID().equals(winner)) win(fight);
                    }
                }
            }
            return Unit.INSTANCE;
        });

        // CobbleAction не оголошує переможця, тому запам'ятовуємо, хто з команди селянина вибув
        CobblemonEvents.POKEMON_FAINTED.subscribe(Priority.NORMAL, event -> {
            for (Fight fight : fights.values()) {
                if (fight.team().contains(event.getPokemon())) fight.down().add(event.getPokemon());
            }
            return Unit.INSTANCE;
        });

        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || hand != InteractionHand.MAIN_HAND
                    || !player.isShiftKeyDown() || !(entity instanceof Mob mob)
                    || !mob.getTags().contains(IS_TRAINER_TAG)) {
                return InteractionResult.PASS;
            }
            start(serverPlayer, mob);
            return InteractionResult.SUCCESS; // щоб не відкрилася торгівля
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            fights.values().removeIf(fight -> {
                boolean arena = inArena(fight.player());
                if (arena) collectTeam(fight);
                boolean wasArena = !fight.team().isEmpty();   // цей бій іде в CobbleAction
                boolean known = fight.battleId() != null && RCT.getBattleManager().getState(fight.battleId()) != null;
                // перші 5 секунд вважаємо, що бій триває, поки він запускається
                boolean starting = !wasArena && ticks - fight.started() < 100;
                boolean active = arena || starting || (!wasArena && (known || inBattle(fight.player())));
                boolean abandoned = !arena && (fight.player().hasDisconnected()
                        || fight.player().level() != fight.mob().level()
                        || fight.player().distanceToSqr(fight.mob()) > 64 * 64);
                if (active && !abandoned && fight.mob().isAlive()) {
                    hold(fight);
                    return false;
                }
                // перемога в CobbleAction: вибули всі покемони селянина
                if (wasArena && fight.down().containsAll(fight.team())) win(fight);
                if (known) {
                    try {
                        RCT.getBattleManager().end(fight.battleId(), true);
                    } catch (Exception e) {
                        LOG.warn("Не вдалося закрити бій {}", fight.battleId(), e);
                    }
                }
                LOG.info("Бій {} закінчено", fight.battleId());
                unfreeze(fight.mob());
                RCT.getTrainerRegistry().unregisterById(fight.trainerId());
                return true;
            });
            if (++ticks % 20 == 0) sweep(server);
            if (ticks % 10 == 0) walkPets(server);
        });

        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob mob && entity.getTags().contains(FROZEN_TAG)) unfreeze(mob);
        });
    }

    /** Виставляє в конфігах RCT значення, які вимикають стелю рівнів, серії та появу тренерів. */
    private static void disableRctProgress(MinecraftServer server) {
        Map<String, String> wanted = new LinkedHashMap<>();
        wanted.put("initialLevelCap", "100");
        wanted.put("allowOverLeveling", "true");
        wanted.put("initialSeries", "\"freeroam\"");
        wanted.put("freeroamRequiresCompletedSeries", "false");
        wanted.put("globalSpawnChance", "0.0");
        wanted.put("globalSpawnChanceMinimum", "0.0");
        wanted.put("maxTrainersPerPlayer", "0");
        wanted.put("maxTrainersTotal", "0");
        wanted.put("spawnTrainerAssociation", "false");
        wanted.put("forceBattleOnSight", "false");

        for (Path file : List.of(FabricLoader.getInstance().getConfigDir().resolve("rctmod-server.toml"),
                server.getWorldPath(LevelResource.ROOT).resolve("serverconfig/rctmod-server.toml"))) {
            if (!Files.exists(file)) continue;
            try {
                String old = Files.readString(file, StandardCharsets.UTF_8);
                String text = old;
                for (var entry : wanted.entrySet()) {
                    text = text.replaceAll("(?m)^([ \\t]*" + entry.getKey() + "[ \\t]*=[ \\t]*)[^\r\n]*",
                            "$1" + entry.getValue());
                }
                if (!text.equals(old)) {
                    Files.writeString(file, text, StandardCharsets.UTF_8);
                    LOG.info("Прогрес RCT вимкнено у {}", file);
                }
            } catch (IOException e) {
                LOG.warn("Не вдалося змінити {}", file, e);
            }
        }
    }

    /** Картка тренера без прогресу не потрібна: прибираємо її з інвентарів. */
    private static void removeTrainerCards(MinecraftServer server) {
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            var inventory = player.getInventory();
            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                ItemStack stack = inventory.getItem(slot);
                if (BuiltInRegistries.ITEM.getKey(stack.getItem()).toString().equals("rctmod:trainer_card")) {
                    inventory.setItem(slot, ItemStack.EMPTY);
                }
            }
        }
    }

    /** Читає всіх тренерів RCT (з мода та датапаків), які підходять для бою 1 на 1. */
    private void loadTemplates(MinecraftServer server) {
        templates.clear();
        speciesData = loadSpecies(server);
        server.getResourceManager().listResources("trainers",
                id -> id.getNamespace().equals("rctmod") && id.getPath().endsWith(".json")
        ).forEach((id, resource) -> {
            try (Reader reader = resource.openAsReader()) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                if (json.has("battleFormat") && !json.get("battleFormat").getAsString().endsWith("SINGLES")) return;
                String lead = null;
                String companion = null;
                int level = 0;
                boolean camerupt = false;
                List<Set<String>> types = new ArrayList<>();
                for (JsonElement element : json.getAsJsonArray("team")) {
                    JsonObject pokemon = element.getAsJsonObject();
                    String species = pokemon.get("species").getAsString().replace("cobblemon:", "");
                    if (lead == null) lead = species;
                    camerupt |= species.equals("camerupt");
                    Species data = speciesData.getOrDefault(normalize(species), new Species(Set.of(), 0, new JsonArray()));
                    if (companion == null && data.height() <= MAX_PET_HEIGHT) companion = species;
                    types.add(data.types());
                    level = Math.max(level, pokemon.has("level") ? pokemon.get("level").getAsInt() : 1);
                }
                if (lead != null) templates.put(id.getPath(), new Template(json, companion, level, camerupt, types));
            } catch (Exception e) {
                LOG.warn("Пропущено тренера {}", id, e);
            }
        });
        LOG.info("Завантажено тренерів RCT: {}", templates.size());
    }

    private static String normalize(String species) {
        return species.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** Типи та зріст усіх покемонів із даних Cobblemon. */
    private Map<String, Species> loadSpecies(MinecraftServer server) {
        Map<String, Species> result = new HashMap<>();
        server.getResourceManager().listResources("species",
                id -> id.getNamespace().equals("cobblemon") && id.getPath().endsWith(".json")
        ).forEach((id, resource) -> {
            try (Reader reader = resource.openAsReader()) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                Set<String> types = new HashSet<>();
                for (String key : new String[]{"primaryType", "secondaryType"}) {
                    if (json.has(key)) types.add(json.get(key).getAsString().toLowerCase(Locale.ROOT));
                }
                String file = id.getPath().substring(id.getPath().lastIndexOf('/') + 1).replace(".json", "");
                int height = json.has("height") ? json.get("height").getAsInt() : 0;
                result.put(normalize(file), new Species(types, height,
                        json.has("evolutions") ? json.getAsJsonArray("evolutions") : new JsonArray()));
            } catch (Exception e) {
                LOG.warn("Не вдалося прочитати {}", id, e);
            }
        });
        return result;
    }

    /** Які типи підходять селянину за його одягом (тип задається біомом народження). */
    private static Set<String> villagerTypes(Villager villager) {
        VillagerType type = villager.getVillagerData().getType();
        if (type == VillagerType.DESERT) return Set.of("ground", "rock", "fire");
        if (type == VillagerType.SAVANNA) return Set.of("fire", "ground", "normal");
        if (type == VillagerType.JUNGLE) return Set.of("grass", "bug", "poison");
        if (type == VillagerType.SWAMP) return Set.of("poison", "water", "ghost");
        if (type == VillagerType.SNOW) return Set.of("ice");
        if (type == VillagerType.TAIGA) return Set.of("normal", "dark", "fighting", "ice");
        return Set.of("normal", "flying", "grass"); // рівнинний одяг
    }

    /** Тренери, у яких щонайменше половина команди підходить. */
    private List<String> forBiome(Set<String> wanted, List<String> pool) {
        for (double needed : new double[]{0.5, 0.01}) {
            List<String> found = pool.stream().filter(id -> {
                List<Set<String>> team = templates.get(id).types();
                long matching = team.stream().filter(t -> !Collections.disjoint(t, wanted)).count();
                return matching >= needed * team.size();
            }).toList();
            if (!found.isEmpty()) return found;
        }
        return pool;
    }

    /** Команди, з яких можна вибирати цьому тренеру: бажано не вище BASE_MAX_LEVEL. */
    private List<String> candidates(Mob mob) {
        List<String> all = new ArrayList<>(templates.keySet());
        List<String> low = all.stream().filter(id -> templates.get(id).level() <= BASE_MAX_LEVEL).toList();
        if (mob instanceof WanderingTrader) {
            List<String> camerupt = low.stream().filter(id -> templates.get(id).hasCamerupt()).toList();
            if (camerupt.isEmpty()) camerupt = all.stream().filter(id -> templates.get(id).hasCamerupt()).toList();
            if (!camerupt.isEmpty()) return camerupt;
        }
        List<String> pool = low.isEmpty() ? all : low;
        return mob instanceof Villager villager ? forBiome(villagerTypes(villager), pool) : pool;
    }

    /** Раз на секунду: рівні над головами, супутники, лами крамаря. */
    private void sweep(MinecraftServer server) {
        removeTrainerCards(server);
        if (templates.isEmpty()) return;
        for (ServerLevel level : server.getAllLevels()) {
            List<Entity> entities = new ArrayList<>();
            level.getAllEntities().forEach(entities::add);
            for (Entity entity : entities) {
                if (entity.getTags().contains(PET_TAG) || entity.getTags().contains("vb.pet")) {
                    if (!pets.containsValue(entity)) entity.discard(); // старі супутники після перезапуску
                    continue;
                }
                boolean trader = entity instanceof WanderingTrader;
                if (!(trader || entity instanceof Villager villager && !villager.isBaby())
                        || entity.isInvisible() || entity.getTags().contains("rctapi:dummy")) {
                    continue;
                }
                Mob mob = (Mob) entity;
                if (trader) {
                    mob.addTag(IS_TRAINER_TAG);
                    removeLlamas(level, mob);
                } else if (!mob.getTags().contains(IS_TRAINER_TAG) && !mob.getTags().contains(CIVILIAN_TAG)) {
                    chooseRole(level, mob);
                }
                if (!mob.getTags().contains(IS_TRAINER_TAG)) {
                    unlabel(mob);
                    continue;
                }
                Built team = team(mob);
                label(mob, team.level());
                if (trader) {
                    follow(level, mob, "camerupt", team.level());
                } else if (!fights.containsKey(mob.getUUID()) && !resting(mob)
                        && team.companion() != null && petTime(mob)) {
                    follow(level, mob, team.companion(), team.level());
                } else {
                    removePet(mob);
                }
            }
        }
        pets.entrySet().removeIf(entry -> {
            Entity owner = null;
            for (ServerLevel level : server.getAllLevels()) {
                if (owner == null) owner = level.getEntity(entry.getKey());
            }
            if (owner != null && owner.isAlive()) return false;
            entry.getValue().discard();
            return true;
        });
        teams.keySet().removeIf(id -> {
            for (ServerLevel level : server.getAllLevels()) {
                if (level.getEntity(id) != null) return false;
            }
            return true;
        });
        cycles.keySet().removeIf(id -> {
            for (ServerLevel level : server.getAllLevels()) {
                if (level.getEntity(id) != null) return false;
            }
            return true;
        });
    }

    /** Вирішується один раз: для дорослих одразу, для дітей після того як виростуть. */
    private void chooseRole(ServerLevel level, Mob mob) {
        int trainers = level.getEntitiesOfClass(Villager.class, mob.getBoundingBox().inflate(48),
                villager -> villager.getTags().contains(IS_TRAINER_TAG)).size();
        boolean trainer = trainers < MAX_TRAINERS_NEARBY && random.nextDouble() < TRAINER_CHANCE;
        mob.addTag(trainer ? IS_TRAINER_TAG : CIVILIAN_TAG);
    }

    /** Прибирає підпис у звичайних селян, яким його дала попередня версія. */
    private void unlabel(Mob mob) {
        if (!mob.hasCustomName()) return;
        String name = mob.getCustomName().getString();
        if (!name.matches(".* · рів\\. \\d+$")) return;
        String base = name.replaceAll(" · рів\\. \\d+$", "");
        mob.setCustomName(base.equals("Селянин") || base.equals("Житель") ? null : Component.literal(base));
        mob.setCustomNameVisible(false);
    }

    /** Покемон то є поруч, то його немає. */
    private boolean petTime(Mob owner) {
        long now = ticks;
        PetCycle cycle = cycles.get(owner.getUUID());
        if (cycle == null || now >= cycle.until()) {
            boolean visible = cycle == null ? random.nextInt(3) == 0 : !cycle.visible();
            int min = visible ? PET_VISIBLE_MIN : PET_HIDDEN_MIN;
            int max = visible ? PET_VISIBLE_MAX : PET_HIDDEN_MAX;
            cycle = new PetCycle(visible, now + 20L * (min + random.nextInt(max - min + 1)));
            cycles.put(owner.getUUID(), cycle);
        }
        return cycle.visible();
    }

    /** Кожен тік бою: селянин стоїть на місці й дивиться то на свого покемона, то на покемона гравця. */
    private void hold(Fight fight) {
        Mob mob = fight.mob();
        if (mob.isSleeping()) mob.stopSleeping();
        mob.setNoAi(true);
        mob.getNavigation().stop();
        mob.setDeltaMovement(Vec3.ZERO);
        mob.teleportTo(fight.spot().x, fight.spot().y, fight.spot().z);

        PokemonEntity own = null, enemy = null;
        for (PokemonEntity entity : mob.level().getEntitiesOfClass(PokemonEntity.class,
                mob.getBoundingBox().inflate(24), e -> e.isAlive() && !e.getTags().contains(PET_TAG))) {
            UUID owner = entity.getPokemon().getOwnerUUID();
            if (fight.player().getUUID().equals(owner)) {
                if (entity.getBattleId() != null || !fight.team().isEmpty()) enemy = closer(mob, enemy, entity);
            } else if (fight.team().contains(entity.getPokemon())
                    || owner == null && entity.getBattleId() != null) {
                own = closer(mob, own, entity);
            }
        }
        if (own != null && !fight.placed().contains(own.getUUID())) {
            fight.placed().add(own.getUUID());
            placeInFront(fight, own);
        }

        // кожні 2 секунди переводить погляд
        boolean atOwn = (ticks - fight.started()) / 40 % 2 == 0;
        Entity target = atOwn ? own : enemy;
        if (target == null) target = atOwn ? enemy : own;
        if (target == null) target = fight.player();
        mob.lookAt(EntityAnchorArgument.Anchor.EYES, target.getEyePosition());
        mob.setYBodyRot(mob.getYRot());
    }

    private static PokemonEntity closer(Mob mob, PokemonEntity current, PokemonEntity other) {
        return current == null || other.distanceToSqr(mob) < current.distanceToSqr(mob) ? other : current;
    }

    /** Ставить покемона між селянином і гравцем; якщо там стіна, лишає де був. */
    private static void placeInFront(Fight fight, PokemonEntity pokemon) {
        Vec3 way = fight.player().position().subtract(fight.spot()).multiply(1, 0, 1);
        double distance = Math.min(2.5, way.length() / 2);
        Vec3 target = fight.spot().add(way.normalize().scale(distance));
        AABB moved = pokemon.getBoundingBox().move(target.subtract(pokemon.position()));
        if (pokemon.level().noCollision(pokemon, moved)) pokemon.teleportTo(target.x, target.y, target.z);
    }

    private Template template(Mob mob) {
        String current = null;
        for (String tag : mob.getTags()) {
            if (tag.startsWith(TRAINER_TAG)) current = tag.substring(TRAINER_TAG.length());
        }
        Template found = current == null ? null : templates.get(current);
        if (found != null && found.level() <= BASE_MAX_LEVEL) return found;
        List<String> ids = candidates(mob);
        if (found != null && ids.contains(current)) return found;
        mob.getTags().removeIf(tag -> tag.startsWith(TRAINER_TAG));
        String id = ids.get(random.nextInt(ids.size()));
        mob.addTag(TRAINER_TAG + id);
        return templates.get(id);
    }

    private static boolean hasProfession(Villager villager) {
        VillagerProfession profession = villager.getVillagerData().getProfession();
        return profession != VillagerProfession.NONE && profession != VillagerProfession.NITWIT;
    }

    /** Команда тренера з урахуванням стелі, професії, еволюцій і нових покемонів. */
    private Built team(Mob mob) {
        Template template = template(mob);
        int rank = mob instanceof Villager villager && hasProfession(villager)
                ? Math.max(1, Math.min(5, villager.getVillagerData().getLevel())) : 0;
        String key = System.identityHashCode(template) + ":" + rank;
        Built old = teams.get(mob.getUUID());
        if (old != null && old.key().equals(key)) return old;

        int bonus = rank == 0 ? 0 : PROFESSION_BONUS[rank - 1];
        // випадковість прив'язана до селянина, тому команда не змінюється від разу до разу
        Random own = new Random(mob.getUUID().getLeastSignificantBits());
        JsonObject json = template.json().deepCopy();
        JsonArray members = json.getAsJsonArray("team");
        Set<String> names = new HashSet<>();
        for (JsonElement element : members) names.add(speciesName(element.getAsJsonObject()));

        // нові покемони: один з 3 рівня професії, ще один з 5
        int extra = rank >= 5 ? 2 : rank >= 3 ? 1 : 0;
        if (extra > 0 && mob instanceof Villager villager) {
            Set<String> wanted = villagerTypes(villager);
            List<String> ids = candidates(mob);
            for (int attempt = 0; attempt < 50 && extra > 0 && members.size() < 6; attempt++) {
                JsonArray donor = templates.get(ids.get(own.nextInt(ids.size()))).json().getAsJsonArray("team");
                JsonObject pokemon = donor.get(own.nextInt(donor.size())).getAsJsonObject();
                Species data = speciesData.get(normalize(speciesName(pokemon)));
                if (data == null || Collections.disjoint(data.types(), wanted)) continue;
                if (!names.add(speciesName(pokemon))) continue;
                members.add(pokemon.deepCopy());
                extra--;
            }
        }

        String companion = null;
        int top = 1;
        for (JsonElement element : members) {
            JsonObject pokemon = element.getAsJsonObject();
            int level = pokemon.has("level") ? pokemon.get("level").getAsInt() : 1;
            level = Math.min(level, BASE_MAX_LEVEL);
            // усі покемони крамаря 30-50 рівня
            if (mob instanceof WanderingTrader) level = TRADER_MIN_LEVEL + level * (TRADER_MAX_LEVEL - TRADER_MIN_LEVEL) / BASE_MAX_LEVEL;
            // у майстра всі покемони 50-60 рівня: що сильніший був покемон, то вищий рівень
            else if (rank == 5) level = MASTER_MIN_LEVEL + level * (MASTER_MAX_LEVEL - MASTER_MIN_LEVEL) / BASE_MAX_LEVEL;
            else level += bonus;
            pokemon.addProperty("level", level);
            if (rank > 0) evolve(pokemon, level, own);
            top = Math.max(top, level);
            Species data = speciesData.get(normalize(speciesName(pokemon)));
            if (companion == null && (data == null || data.height() <= MAX_PET_HEIGHT)) {
                companion = speciesName(pokemon);
            }
        }

        Built built = new Built(key, json, companion, top);
        teams.put(mob.getUUID(), built);
        if (old != null && !(mob instanceof WanderingTrader)) removePet(mob); // щоб з'явився вже новий супутник
        return built;
    }

    private static String speciesName(JsonObject pokemon) {
        return pokemon.get("species").getAsString().replace("cobblemon:", "");
    }

    /** Еволюціонує покемона, доки дозволяє рівень. */
    private void evolve(JsonObject pokemon, int level, Random own) {
        for (int stage = 0; stage < 2; stage++) {
            Species data = speciesData.get(normalize(speciesName(pokemon)));
            if (data == null) return;
            List<String> options = new ArrayList<>();
            for (JsonElement element : data.evolutions()) {
                JsonObject evolution = element.getAsJsonObject();
                if (!evolution.has("result")) continue;
                int needed = SPECIAL_EVOLUTION_LEVEL;
                if (evolution.has("requirements")) {
                    for (JsonElement requirement : evolution.getAsJsonArray("requirements")) {
                        JsonObject rule = requirement.getAsJsonObject();
                        if (rule.has("minLevel")) needed = rule.get("minLevel").getAsInt();
                    }
                }
                String result = evolution.get("result").getAsString().split(" ")[0].replace("cobblemon:", "");
                if (level >= needed && speciesData.containsKey(normalize(result))) options.add(result);
            }
            if (options.isEmpty()) return;
            pokemon.addProperty("species", options.get(own.nextInt(options.size())));
            pokemon.remove("ability");   // у нової форми свої здібності
            pokemon.remove("nickname");
        }
    }

    private void label(Mob mob, int level) {
        String base = mob.hasCustomName() ? mob.getCustomName().getString()
                : mob instanceof WanderingTrader ? "Мандрівний крамар" : "Селянин";
        base = base.replaceAll(" · рів\\. \\d+$", "");
        if (base.equals("Житель")) base = "Селянин"; // підпис із попередньої версії
        String name = base + " · рів. " + level;
        if (!mob.hasCustomName() || !mob.getCustomName().getString().equals(name)) {
            mob.setCustomName(Component.literal(name));
            mob.setCustomNameVisible(true);
        }
    }

    private void removeLlamas(ServerLevel level, Mob trader) {
        for (TraderLlama llama : level.getEntitiesOfClass(TraderLlama.class, trader.getBoundingBox().inflate(12))) {
            llama.dropLeash(true, false);
            llama.discard();
        }
    }

    private void follow(ServerLevel level, Mob owner, String species, int petLevel) {
        Entity pet = pets.get(owner.getUUID());
        if (pet == null || !pet.isAlive() || pet.level() != level) {
            if (pet != null) pet.discard();
            pet = spawnPet(level, owner, species, petLevel);
            if (pet != null) pets.put(owner.getUUID(), pet);
        }
    }

    private void removePet(Mob owner) {
        Entity pet = pets.remove(owner.getUUID());
        if (pet != null) pet.discard();
    }

    /** Двічі на секунду: супутник іде за власником, а якщо сильно відстав, переноситься до нього. */
    private void walkPets(MinecraftServer server) {
        pets.forEach((ownerId, pet) -> {
            for (ServerLevel level : server.getAllLevels()) {
                Entity owner = level.getEntity(ownerId);
                if (owner == null || pet.level() != level) continue;
                double distance = pet.distanceToSqr(owner);
                if (distance > 12 * 12) {
                    pet.teleportTo(owner.getX(), owner.getY(), owner.getZ());
                } else if (pet instanceof Mob mob) {
                    if (distance > 2.5 * 2.5) mob.getNavigation().moveTo(owner, 0.9);
                    else mob.getNavigation().stop();
                }
            }
        });
    }

    /** Перемога гравця: нагорода й відпочинок. Поки селянин відпочиває, вдруге нагорода не видається. */
    private void win(Fight fight) {
        Mob mob = fight.mob();
        if (resting(mob)) return;
        rest(mob);
        ServerPlayer player = fight.player();
        giveLevelReward(player, team(mob).level());
        give(player, tradeReward(mob));   // бонус за професію (і крамарю)
    }

    private static void give(ServerPlayer player, ItemStack stack) {
        if (stack.isEmpty()) return;
        player.sendSystemMessage(Component.literal("Нагорода за перемогу: ")
                .append(stack.getHoverName()).append(" ×" + stack.getCount()));
        if (!player.getInventory().add(stack)) player.drop(stack, false); // інвентар повний
    }

    /** Базова нагорода: хліб, смарагди та інколи покеболи; з 41 рівня ще залізо й шанс на алмаз. */
    private void giveLevelReward(ServerPlayer player, int level) {
        int tier = Math.max(0, Math.min((level - 1) / 10, BREAD_REWARD.length - 1));
        give(player, new ItemStack(Items.BREAD, roll(BREAD_REWARD[tier])));
        give(player, new ItemStack(Items.EMERALD, roll(EMERALD_REWARD[tier])));   // 0 смарагдів give пропустить
        int high = tier - 4;   // 0: рів. 41-50, 1: 51-60, менше 0: нижчі рівні
        if (high >= 0) {
            give(player, new ItemStack(Items.IRON_INGOT, roll(IRON_REWARD[high])));
            if (random.nextDouble() < DIAMOND_CHANCE[high]) give(player, new ItemStack(Items.DIAMOND, roll(DIAMOND_REWARD[high])));
        }
        if (tier > 0 && random.nextDouble() < (high < 0 ? BALL_CHANCE : HIGH_BALL_CHANCE)) {
            String ball = high < 0 ? "poke_ball" : RARE_BALLS[high][random.nextInt(RARE_BALLS[high].length)];
            give(player, new ItemStack(BuiltInRegistries.ITEM.get(ResourceLocation.parse("cobblemon:" + ball)),
                    roll(BALL_REWARD[tier])));
        }
    }

    /** Випадкове число від range[0] до range[1] включно. */
    private int roll(int[] range) {
        return range[0] + random.nextInt(range[1] - range[0] + 1);
    }

    /** З професією (і крамар): безкоштовно товар із найдорожчої угоди. Без професії: нічого. */
    private ItemStack tradeReward(Mob mob) {
        if (mob instanceof Villager villager) {
            if (!hasProfession(villager)) return ItemStack.EMPTY;
        }
        if (!(mob instanceof AbstractVillager merchant)) return ItemStack.EMPTY;
        List<MerchantOffer> best = new ArrayList<>();
        int bestPrice = -1;
        for (MerchantOffer offer : merchant.getOffers()) {
            int price = emeralds(offer.getBaseCostA()) + emeralds(offer.getCostB());
            if (price > bestPrice) {
                best.clear();
                bestPrice = price;
            }
            if (price == bestPrice) best.add(offer);
        }
        if (best.isEmpty()) return ItemStack.EMPTY;
        return best.get(random.nextInt(best.size())).getResult().copy();
    }

    private static int emeralds(ItemStack stack) {
        return stack.is(Items.EMERALD) ? stack.getCount() : 0;
    }

    private static void rest(Mob mob) {
        mob.getTags().removeIf(tag -> tag.startsWith(REST_TAG));
        mob.addTag(REST_TAG + (mob.level().getGameTime() + REST_TICKS));
    }

    /** Скільки тіків відпочинку лишилося (0, якщо вже можна битися). */
    private static long restLeft(Mob mob) {
        for (String tag : mob.getTags()) {
            if (tag.startsWith(REST_TAG)) {
                long left = Long.parseLong(tag.substring(REST_TAG.length())) - mob.level().getGameTime();
                return Math.max(0, left);
            }
        }
        return 0;
    }

    private static boolean resting(Mob mob) {
        return restLeft(mob) > 0;
    }

    private Entity spawnPet(ServerLevel level, Mob owner, String species, int petLevel) {
        AABB area = owner.getBoundingBox().inflate(3);
        Set<UUID> before = new HashSet<>();
        level.getEntities((Entity) null, area, e -> true).forEach(e -> before.add(e.getUUID()));

        String command = String.format(Locale.ROOT, "pokespawnat %.2f %.2f %.2f %s level=%d uncatchable=true",
                owner.getX(), owner.getY(), owner.getZ(), species, petLevel);
        MinecraftServer server = level.getServer();
        server.getCommands().performPrefixedCommand(
                server.createCommandSourceStack().withLevel(level).withSuppressedOutput(), command);

        for (Entity entity : level.getEntities((Entity) null, area, e -> !before.contains(e.getUUID()))) {
            if (BuiltInRegistries.ENTITY_TYPE.getKey(entity.getType()).toString().equals("cobblemon:pokemon")) {
                entity.addTag(PET_TAG);
                entity.setInvulnerable(true);
                if (entity instanceof Mob mob) mob.setPersistenceRequired();
                return entity;
            }
        }
        return null;
    }

    private void start(ServerPlayer player, Mob mob) {
        if (fights.containsKey(mob.getUUID())) {
            player.sendSystemMessage(Component.literal("Він уже б'ється."));
            return;
        }
        if (resting(mob)) {
            long seconds = (restLeft(mob) + 19) / 20;
            player.sendSystemMessage(Component.literal(String.format(
                    "Він ще відпочиває після поразки: %d:%02d", seconds / 60, seconds % 60)));
            return;
        }
        if (inBattle(player)) {
            player.sendSystemMessage(Component.literal("Ви вже берете участь у бою."));
            return;
        }
        Built team = team(mob);
        String id = "vb_" + mob.getUUID();
        var registry = RCT.getTrainerRegistry();
        registry.unregisterById(id);

        try {
            JsonObject json = team.json().deepCopy();
            json.addProperty("name", mob.getName().getString());
            TrainerNPC npc = registry.registerNPC(id, GSON.fromJson(json, TrainerModel.class));
            npc.setEntity(mob);

            List<Trainer> side1 = List.of(new TrainerPlayer(player));
            List<Trainer> side2 = List.of(npc);
            UUID battleId = RCT.getBattleManager().startBattle(
                    side1, side2, BattleFormat.GEN_9_SINGLES, new BattleRules.Builder().build());

            // CobbleAction скасовує звичайний бій і запускає свій, тому номера бою може не бути
            if (battleId == null && !inBattle(player) && arenaClass() == null) {
                registry.unregisterById(id);
                return;
            }
            mob.addTag(FROZEN_TAG);
            mob.setNoAi(true);
            fights.put(mob.getUUID(), new Fight(mob, battleId, id, player, mob.position(), ticks,
                    new HashSet<>(), new HashSet<>(), new HashSet<>()));
            LOG.info("Бій {} почався", battleId);

            // супутник селянина зникає на час бою; камерупт крамаря лишається
            if (!(mob instanceof WanderingTrader)) removePet(mob);
        } catch (Exception e) {
            registry.unregisterById(id);
            LOG.error("Не вдалося почати бій", e);
            player.sendSystemMessage(Component.literal("Не вдалося почати бій, деталі в logs/latest.log"));
        }
    }

    private static boolean inBattle(ServerPlayer player) {
        return inArena(player) || BattleRegistry.INSTANCE.getBattleByParticipatingPlayer(player) != null;
    }

    // ---- CobbleAction (необов'язковий мод, тому звертаємося до нього через reflection) ----

    private static Class<?> arenaClass() {
        try {
            return Class.forName("dev.cobbleaction.server.ArenaManager");
        } catch (ClassNotFoundException e) {
            return null;
        }
    }

    private static boolean inArena(ServerPlayer player) {
        Class<?> arena = arenaClass();
        if (arena == null) return false;
        try {
            return (boolean) arena.getMethod("isInArena", UUID.class).invoke(null, player.getUUID());
        } catch (ReflectiveOperationException e) {
            LOG.warn("Не вдалося перевірити бій CobbleAction", e);
            return false;
        }
    }

    /** Запам'ятовує покемонів селянина: того, що на арені, і тих, що чекають своєї черги. */
    private static void collectTeam(Fight fight) {
        try {
            Object session = arenaClass().getMethod("get", UUID.class).invoke(null, fight.player().getUUID());
            if (session == null) return;
            addPokemon(fight, field(session, "foe"));
            if (field(session, "foes") instanceof Collection<?> foes) foes.forEach(foe -> addPokemon(fight, foe));
            if (field(session, "foeReserve") instanceof Collection<?> reserve) {
                reserve.forEach(pokemon -> addPokemon(fight, pokemon));
            }
        } catch (ReflectiveOperationException e) {
            LOG.warn("Не вдалося прочитати команду з CobbleAction", e);
        }
    }

    private static void addPokemon(Fight fight, Object value) {
        if (value == null) return;
        if (value instanceof Pokemon pokemon) {
            fight.team().add(pokemon);
            return;
        }
        try {
            if (field(value, "pokemon") instanceof Pokemon pokemon) fight.team().add(pokemon);
        } catch (ReflectiveOperationException e) {
            LOG.warn("Не вдалося прочитати покемона з CobbleAction", e);
        }
    }

    private static Object field(Object owner, String name) throws ReflectiveOperationException {
        var field = owner.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(owner);
    }

    private static void unfreeze(Mob mob) {
        mob.setNoAi(false);
        mob.removeTag(FROZEN_TAG);
    }
}
