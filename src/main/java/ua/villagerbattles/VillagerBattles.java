package ua.villagerbattles;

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
import net.fabricmc.api.ModInitializer;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerEntityEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerLifecycleEvents;
import net.fabricmc.fabric.api.event.lifecycle.v1.ServerTickEvents;
import net.fabricmc.fabric.api.event.player.UseEntityCallback;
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
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.Reader;
import java.util.*;

public class VillagerBattles implements ModInitializer {
    private static final Logger LOG = LoggerFactory.getLogger("villagerbattles");
    private static final String TRAINER_TAG = "vbm.tr3=";   // який тренер RCT дістався селянину
    private static final String PET_TAG = "vbm.pet";
    private static final String FROZEN_TAG = "vb.frozen";
    private static final RCTApi RCT = RCTApi.initInstance("villagerbattles");
    private static final Gson GSON = RCT.gsonBuilder().create();

    private record Template(JsonObject json, String lead, int level, boolean hasCamerupt, List<Set<String>> types) {}
    private record Fight(Mob mob, UUID battleId, String trainerId) {}

    private final Map<String, Template> templates = new TreeMap<>();
    private final Map<UUID, Fight> fights = new HashMap<>();
    private final Map<UUID, Entity> pets = new HashMap<>();   // власник -> супутник
    private final Random random = new Random();
    private int ticks;

    @Override
    public void onInitialize() {
        ServerLifecycleEvents.SERVER_STARTED.register(server -> {
            fights.clear();
            pets.clear();
            RCT.getTrainerRegistry().init(server);
            loadTemplates(server);
        });

        UseEntityCallback.EVENT.register((player, level, hand, entity, hit) -> {
            if (!(player instanceof ServerPlayer serverPlayer) || hand != InteractionHand.MAIN_HAND
                    || !player.isShiftKeyDown() || !(entity instanceof Mob mob) || !pets.containsKey(mob.getUUID())
                    && !fights.containsKey(mob.getUUID())) {
                return InteractionResult.PASS;
            }
            start(serverPlayer, mob);
            return InteractionResult.SUCCESS; // щоб не відкрилася торгівля
        });

        ServerTickEvents.END_SERVER_TICK.register(server -> {
            fights.values().removeIf(fight -> {
                if (RCT.getBattleManager().getState(fight.battleId()) != null) return false;
                unfreeze(fight.mob());
                RCT.getTrainerRegistry().unregisterById(fight.trainerId());
                return true;
            });
            if (++ticks % 20 == 0) sweep(server);
        });

        ServerEntityEvents.ENTITY_LOAD.register((entity, level) -> {
            if (entity instanceof Mob mob && entity.getTags().contains(FROZEN_TAG)) unfreeze(mob);
        });
    }

    /** Читає всіх тренерів RCT (з мода та датапаків), які підходять для бою 1 на 1. */
    private void loadTemplates(MinecraftServer server) {
        templates.clear();
        Map<String, Set<String>> speciesTypes = loadSpeciesTypes(server);
        server.getResourceManager().listResources("trainers",
                id -> id.getNamespace().equals("rctmod") && id.getPath().endsWith(".json")
        ).forEach((id, resource) -> {
            try (Reader reader = resource.openAsReader()) {
                JsonObject json = JsonParser.parseReader(reader).getAsJsonObject();
                if (json.has("battleFormat") && !json.get("battleFormat").getAsString().endsWith("SINGLES")) return;
                String lead = null;
                int level = 0;
                boolean camerupt = false;
                List<Set<String>> types = new ArrayList<>();
                for (JsonElement element : json.getAsJsonArray("team")) {
                    JsonObject pokemon = element.getAsJsonObject();
                    String species = pokemon.get("species").getAsString().replace("cobblemon:", "");
                    if (lead == null) lead = species;
                    camerupt |= species.equals("camerupt");
                    types.add(speciesTypes.getOrDefault(normalize(species), Set.of()));
                    level = Math.max(level, pokemon.has("level") ? pokemon.get("level").getAsInt() : 1);
                }
                if (lead != null) templates.put(id.getPath(), new Template(json, lead, level, camerupt, types));
            } catch (Exception e) {
                LOG.warn("Пропущено тренера {}", id, e);
            }
        });
        LOG.info("Завантажено тренерів RCT: {}", templates.size());
    }

    private static String normalize(String species) {
        return species.toLowerCase(Locale.ROOT).replaceAll("[^a-z0-9]", "");
    }

    /** Типи всіх покемонів із даних Cobblemon. */
    private Map<String, Set<String>> loadSpeciesTypes(MinecraftServer server) {
        Map<String, Set<String>> result = new HashMap<>();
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
                result.put(normalize(file), types);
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
                Template template = template(mob);
                label(mob, template);
                if (trader) removeLlamas(level, mob);
                follow(level, mob, trader ? "camerupt" : template.lead(), template.level());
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
        // супутник селянина схований, поки триває бій; камерупт крамаря лишається
        if (fights.containsKey(owner.getUUID()) && !(owner instanceof WanderingTrader)) return;
        Entity pet = pets.get(owner.getUUID());
        if (pet == null || !pet.isAlive() || pet.level() != level) {
            if (pet != null) pet.discard();
            pet = spawnPet(level, owner, species, petLevel);
            if (pet != null) pets.put(owner.getUUID(), pet);
        } else if (pet.distanceToSqr(owner) > 36) {
            pet.teleportTo(owner.getX(), owner.getY(), owner.getZ());
        }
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
            fights.put(mob.getUUID(), new Fight(mob, battleId, id));

            if (!(mob instanceof WanderingTrader)) {
                Entity pet = pets.remove(mob.getUUID());
                if (pet != null) pet.discard();
                // порожній запис не потрібен: після бою sweep() створить супутника знову
            }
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
