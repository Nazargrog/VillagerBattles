package ua.villagerbattles;

import com.cobblemon.mod.common.api.Priority;
import com.cobblemon.mod.common.api.events.CobblemonEvents;
import com.gitlab.srcmc.rctapi.api.RCTApi;
import com.gitlab.srcmc.rctapi.api.battle.BattleFormat;
import com.gitlab.srcmc.rctapi.api.battle.BattleRules;
import com.gitlab.srcmc.rctapi.api.models.TrainerModel;
import com.gitlab.srcmc.rctapi.api.trainer.Trainer;
import com.gitlab.srcmc.rctapi.api.trainer.TrainerNPC;
import com.gitlab.srcmc.rctapi.api.trainer.TrainerPlayer;
import com.google.gson.Gson;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import com.google.gson.JsonParser;
import kotlin.Unit;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
import net.minecraft.commands.arguments.EntityAnchorArgument;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.Mob;
import net.minecraft.world.entity.animal.horse.TraderLlama;
import net.minecraft.world.entity.npc.Villager;
import net.minecraft.world.entity.npc.VillagerType;
import net.minecraft.world.entity.npc.WanderingTrader;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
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
    private static final RCTApi RCT = RCTApi.initInstance("villagerbattles");
    private static final Gson GSON = RCT.gsonBuilder().create();

    private record Template(JsonObject json, String companion, int level, boolean hasCamerupt, List<Set<String>> types) {}
    private record Fight(Mob mob, UUID battleId, String trainerId, ServerPlayer player, Vec3 spot) {}
    private record PetCycle(boolean visible, long until) {}
    private record Species(Set<String> types, int height) {}

    private final Map<String, Template> templates = new TreeMap<>();
    private final Map<UUID, Fight> fights = new HashMap<>();
    private final Map<UUID, Entity> pets = new HashMap<>();   // власник -> супутник
    private final Map<UUID, PetCycle> cycles = new HashMap<>();
    private final Random random = new Random();
    private int ticks;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            fights.clear();
            pets.clear();
            cycles.clear();
            RCT.getTrainerRegistry().init(server);
            loadTemplates(server);
        });

        // гравець переміг: селянин або крамар іде відпочивати
        CobblemonEvents.BATTLE_VICTORY.subscribe(Priority.NORMAL, event -> {
            for (var actor : event.getWinners()) {
                for (UUID winner : actor.getPlayerUUIDs()) {
                    for (Fight fight : fights.values()) {
                        if (fight.player().getUUID().equals(winner)) rest(fight.mob());
                    }
                }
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
                boolean active = RCT.getBattleManager().getState(fight.battleId()) != null;
                boolean abandoned = fight.player().hasDisconnected() || fight.player().level() != fight.mob().level()
                        || fight.player().distanceToSqr(fight.mob()) > 64 * 64;
                if (active && !abandoned && fight.mob().isAlive()) {
                    hold(fight);
                    return false;
                }
                if (active) RCT.getBattleManager().end(fight.battleId(), true);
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

    /** Читає всіх тренерів RCT (з мода та датапаків), які підходять для бою 1 на 1. */
    private void loadTemplates(MinecraftServer server) {
        templates.clear();
        Map<String, Species> speciesData = loadSpecies(server);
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
                    Species data = speciesData.getOrDefault(normalize(species), new Species(Set.of(), 0));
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
                result.put(normalize(file), new Species(types, height));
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
    private List<String> forBiome(Set<String> wanted) {
        for (double needed : new double[]{0.5, 0.01}) {
            List<String> found = templates.keySet().stream().filter(id -> {
                List<Set<String>> team = templates.get(id).types();
                long matching = team.stream().filter(t -> !Collections.disjoint(t, wanted)).count();
                return matching >= needed * team.size();
            }).toList();
            if (!found.isEmpty()) return found;
        }
        return new ArrayList<>(templates.keySet());
    }

    /** Раз на секунду: рівні над головами, супутники, лами крамаря. */
    private void sweep(MinecraftServer server) {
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
                Template template = template(mob);
                label(mob, template);
                if (trader) {
                    follow(level, mob, "camerupt", template.level());
                } else if (!fights.containsKey(mob.getUUID()) && !resting(mob)
                        && template.companion() != null && petTime(mob)) {
                    follow(level, mob, template.companion(), template.level());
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

    /** Кожен тік бою: селянин стоїть на місці й дивиться на гравця. */
    private void hold(Fight fight) {
        Mob mob = fight.mob();
        if (mob.isSleeping()) mob.stopSleeping();
        mob.setNoAi(true);
        mob.getNavigation().stop();
        mob.setDeltaMovement(Vec3.ZERO);
        mob.teleportTo(fight.spot().x, fight.spot().y, fight.spot().z);
        mob.lookAt(EntityAnchorArgument.Anchor.EYES, fight.player().getEyePosition());
        mob.setYBodyRot(mob.getYRot());
    }

    private Template template(Mob mob) {
        for (String tag : mob.getTags()) {
            if (tag.startsWith(TRAINER_TAG)) {
                Template found = templates.get(tag.substring(TRAINER_TAG.length()));
                if (found != null) return found;
            }
        }
        mob.getTags().removeIf(tag -> tag.startsWith(TRAINER_TAG));
        List<String> ids = mob instanceof Villager villager
                ? forBiome(villagerTypes(villager))
                : new ArrayList<>(templates.keySet());
        if (mob instanceof WanderingTrader) {
            List<String> withCamerupt = templates.keySet().stream().filter(id -> templates.get(id).hasCamerupt()).toList();
            if (!withCamerupt.isEmpty()) ids = withCamerupt;
        }
        String id = ids.get(random.nextInt(ids.size()));
        mob.addTag(TRAINER_TAG + id);
        return templates.get(id);
    }

    private void label(Mob mob, Template template) {
        String base = mob.hasCustomName() ? mob.getCustomName().getString()
                : mob instanceof WanderingTrader ? "Мандрівний крамар" : "Селянин";
        base = base.replaceAll(" · рів\\. \\d+$", "");
        if (base.equals("Житель")) base = "Селянин"; // підпис із попередньої версії
        String name = base + " · рів. " + template.level();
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
        Template template = template(mob);
        String id = "vb_" + mob.getUUID();
        var registry = RCT.getTrainerRegistry();
        registry.unregisterById(id);

        try {
            JsonObject json = template.json().deepCopy();
            json.addProperty("name", mob.getName().getString());
            TrainerNPC npc = registry.registerNPC(id, GSON.fromJson(json, TrainerModel.class));
            npc.setEntity(mob);

            List<Trainer> side1 = List.of(new TrainerPlayer(player));
            List<Trainer> side2 = List.of(npc);
            UUID battleId = RCT.getBattleManager().startBattle(
                    side1, side2, BattleFormat.GEN_9_SINGLES, new BattleRules.Builder().build());

            if (battleId == null) {
                registry.unregisterById(id);
                return;
            }
            mob.addTag(FROZEN_TAG);
            mob.setNoAi(true);
            fights.put(mob.getUUID(), new Fight(mob, battleId, id, player, mob.position()));
            LOG.info("Бій {} почався", battleId);

            // супутник селянина зникає на час бою; камерупт крамаря лишається
            if (!(mob instanceof WanderingTrader)) removePet(mob);
        } catch (Exception e) {
            registry.unregisterById(id);
            LOG.error("Не вдалося почати бій", e);
            player.sendSystemMessage(Component.literal("Не вдалося почати бій, деталі в logs/latest.log"));
        }
    }

    private static void unfreeze(Mob mob) {
        mob.setNoAi(false);
        mob.removeTag(FROZEN_TAG);
    }
}
