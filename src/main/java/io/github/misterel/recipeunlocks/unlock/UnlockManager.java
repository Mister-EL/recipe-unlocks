package io.github.misterel.recipeunlocks.unlock;

import com.mojang.logging.LogUtils;
import io.github.misterel.recipeunlocks.config.ConfigLoader;
import io.github.misterel.recipeunlocks.config.ModConfig;
import io.github.misterel.recipeunlocks.gui.UnlocksMenu;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Supplier;
import java.util.function.ToIntFunction;
import net.minecraft.advancements.AdvancementHolder;
import net.minecraft.advancements.AdvancementRewards;
import net.minecraft.advancements.triggers.CriteriaTriggers;
import net.minecraft.core.registries.Registries;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.stats.Stat;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.neoforged.fml.loading.FMLPaths;
import net.neoforged.neoforge.common.util.FakePlayer;
import org.slf4j.Logger;

/** The mod's state and rules: which recipes are locked for whom, and how conditions unlock them. */
public final class UnlockManager {
    private static final Logger LOGGER = LogUtils.getLogger();

    private static volatile ModConfig config = ModConfig.DISABLED;
    private static UnlockIndex index;
    private static ModConfig indexedConfig;
    private static Object indexedRecipes;
    private static Object indexedAdvancements;
    /** Recipes a rule or an operator is giving right now; see {@link #withoutRuledRecipes}. */
    private static Set<ResourceKey<Recipe<?>>> allowedGrant = Set.of();

    private UnlockManager() {}

    public static ModConfig config() {
        return config;
    }

    public static void setConfig(ModConfig newConfig) {
        config = newConfig;
    }

    public static Path configFile() {
        return FMLPaths.CONFIGDIR.get().resolve(ConfigLoader.FILE_NAME);
    }

    /**
     * What reading the config file led to.
     *
     * @param applied  false when the file could not be read at all and was ignored
     * @param problems what to tell the admin; empty when everything is fine
     */
    public record LoadResult(boolean applied, List<String> problems) {}

    /**
     * Reads the config file. A file that cannot be read keeps the config that is in effect; on
     * server start that is the default one: everything locked, no rules.
     */
    public static LoadResult loadConfig(MinecraftServer server, boolean serverStart) {
        try {
            config = ConfigLoader.load(configFile());
        } catch (ConfigLoader.UnreadableException e) {
            LOGGER.error("[Recipe Unlocks] {}", e.getMessage());
            if (serverStart) {
                LOGGER.error("[Recipe Unlocks] the config file is ignored: all recipes are locked and no rules are active until it is fixed");
                config = ConfigLoader.DEFAULTS;
            }
            return new LoadResult(false, List.of(e.getMessage()));
        }
        List<String> problems = new ArrayList<>(config.problems());
        if (!serverStart) {
            // On server start the world is not loaded yet; the rules are checked when it is.
            problems.addAll(index(server).problems());
        }
        return new LoadResult(true, problems);
    }

    /** Forgets everything tied to a server that has stopped. */
    public static void clear() {
        config = ModConfig.DISABLED;
        index = null;
        indexedConfig = null;
        indexedRecipes = null;
        indexedAdvancements = null;
    }

    public static UnlockIndex index(MinecraftServer server) {
        ModConfig current = config;
        Object recipes = server.getRecipeManager();
        Object advancements = server.getAdvancements();
        if (index == null || indexedConfig != current || indexedRecipes != recipes || indexedAdvancements != advancements) {
            index = UnlockIndex.build(current, server);
            indexedConfig = current;
            indexedRecipes = recipes;
            indexedAdvancements = advancements;
            report(current, index);
            // Rules or recipes changed: somebody may already have fulfilled a new rule.
            for (ServerPlayer player : server.getPlayerList().getPlayers()) {
                evaluateAll(player);
            }
        }
        return index;
    }

    private static void report(ModConfig current, UnlockIndex built) {
        current.problems().forEach(problem -> LOGGER.warn("[Recipe Unlocks] {}", problem));
        built.problems().forEach(problem -> LOGGER.warn("[Recipe Unlocks] {}", problem));
        if (current.lockAll()) {
            LOGGER.info("[Recipe Unlocks] all recipes are locked; unlock rules: {}; recipes nothing can unlock: {} ({})",
                    built.entries().size(), built.recipesWithoutUnlock(), current.lockWithoutUnlock() ? "locked" : "left free");
        } else if (current.rulesActive()) {
            LOGGER.info("[Recipe Unlocks] only recipes with a rule are locked; unlock rules: {}", built.entries().size());
        } else {
            LOGGER.info("[Recipe Unlocks] nothing is locked: lock_all_recipes is off and no rules are active");
        }
    }

    /** Whether the mod restricts this recipe at all, for anybody. */
    public static boolean isLockable(MinecraftServer server, RecipeHolder<?> recipe) {
        ModConfig current = config;
        if (!current.active() || recipe.value().isSpecial()) {
            return false;
        }
        UnlockIndex rules = index(server);
        if (rules.ruled(recipe.id())) {
            return true;
        }
        return current.lockAll() && (current.lockWithoutUnlock() || rules.unlockedByAdvancements(recipe.id()));
    }

    /** Whether this player may not craft with this recipe yet. */
    public static boolean isLocked(ServerPlayer player, RecipeHolder<?> recipe) {
        if (!config.active() || player instanceof FakePlayer || player.isCreative()) {
            return false;
        }
        return !player.getRecipeBook().contains(recipe.id()) && isLockable(player.level().getServer(), recipe);
    }

    /**
     * Called for every recipe grant. A recipe with a rule is only let through when the rule itself
     * or an operator gives it; what is held back is remembered for {@link #releaseWithheld}.
     */
    public static Collection<RecipeHolder<?>> withoutRuledRecipes(ServerPlayer player, Collection<RecipeHolder<?>> recipes) {
        if (!config.rulesActive() || player instanceof FakePlayer) {
            return recipes;
        }
        MinecraftServer server = player.level().getServer();
        UnlockIndex current = index(server);
        List<RecipeHolder<?>> allowed = new ArrayList<>(recipes.size());
        for (RecipeHolder<?> recipe : recipes) {
            if (!current.ruled(recipe.id()) || allowedGrant.contains(recipe.id()) || player.getRecipeBook().contains(recipe.id())) {
                allowed.add(recipe);
            } else {
                ProgressData data = ProgressData.get(server);
                if (data.of(player.getUUID()).withheld.add(recipe.id().identifier())) {
                    data.setDirty();
                }
            }
        }
        return allowed.size() == recipes.size() ? recipes : allowed;
    }

    /**
     * Gives recipes past their rules: used when a rule is fulfilled and when an operator decides.
     * Only these recipes pass; whatever else the game gives on the way is still held back.
     */
    public static <T> T grantPastRules(Collection<RecipeHolder<?>> recipes, Supplier<T> grant) {
        Set<ResourceKey<Recipe<?>>> before = allowedGrant;
        Set<ResourceKey<Recipe<?>>> allowed = new HashSet<>(before);
        recipes.forEach(recipe -> allowed.add(recipe.id()));
        allowedGrant = allowed;
        try {
            return grant.get();
        } finally {
            allowedGrant = before;
        }
    }

    /** Hands over recipes that were held back for a rule which no longer exists. */
    private static void releaseWithheld(ServerPlayer player, UnlockIndex current, ProgressData.PlayerProgress progress, ProgressData data) {
        if (progress.withheld.isEmpty()) {
            return;
        }
        List<RecipeHolder<?>> release = new ArrayList<>();
        for (Identifier id : List.copyOf(progress.withheld)) {
            ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, id);
            if (player.getRecipeBook().contains(key)) {
                progress.withheld.remove(id);
            } else if (!current.ruled(key)) {
                progress.withheld.remove(id);
                player.level().getServer().getRecipeManager().byKey(key).ifPresent(release::add);
            }
        }
        if (!release.isEmpty()) {
            player.awardRecipes(release);
        }
        data.setDirty();
    }

    private static boolean tracks(ServerPlayer player) {
        return config.rulesActive() && !(player instanceof FakePlayer) && !player.isCreative() && !player.isSpectator();
    }

    /** A player did {@code trigger} on {@code value} (a block, an item, an entity type...). */
    public static void count(ServerPlayer player, Trigger trigger, Object value, int amount) {
        if (tracks(player)) {
            add(player, index(player.level().getServer()).counters(trigger), value, amount, false);
        }
    }

    /** The game raised one of the player's statistics. */
    public static void countStat(ServerPlayer player, Stat<?> stat, int amount) {
        if (tracks(player)) {
            add(player, index(player.level().getServer()).counters(stat.getType()), stat.getValue(), amount, false);
        }
    }

    /** Whether this player's position has to be looked at for the place templates. */
    public static boolean watchesPlaces(ServerPlayer player) {
        return tracks(player) && index(player.level().getServer()).watchesPlaces();
    }

    /**
     * A player is in a place they were not in a moment ago.
     *
     * @param firstVisitOnly count only if this place has never been counted for the player
     */
    public static void countPlace(ServerPlayer player, PlaceTracker.Place place, boolean firstVisitOnly) {
        if (tracks(player)) {
            add(player, index(player.level().getServer()).counters(place.trigger()), place.value(), 1, firstVisitOnly);
        }
    }

    private static void add(ServerPlayer player, List<UnlockIndex.Counter> counters, Object value, int amount, boolean onlyFromZero) {
        if (counters.isEmpty() || amount <= 0) {
            return;
        }
        ProgressData data = null;
        ProgressData.PlayerProgress progress = null;
        for (UnlockIndex.Counter counter : counters) {
            if (!counter.matches(value)) {
                continue;
            }
            if (progress == null) {
                data = ProgressData.get(player.level().getServer());
                progress = data.of(player.getUUID());
            }
            int before = progress.counters.getInt(counter.key());
            if (before >= counter.cap() || onlyFromZero && before > 0) {
                continue;
            }
            progress.counters.put(counter.key(), (int) Math.min((long) before + amount, counter.cap()));
            data.setDirty();
            for (UnlockIndex.Entry entry : counter.entries()) {
                tryUnlock(player, entry, progress, data);
            }
        }
    }

    /** Brings the player's recipes in line with the rules: used on login and after the rules change. */
    public static void evaluateAll(ServerPlayer player) {
        if (player instanceof FakePlayer) {
            return;
        }
        MinecraftServer server = player.level().getServer();
        UnlockIndex current = index(server);
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.peek(player.getUUID());
        if (progress != null) {
            applyPending(player, progress, data);
            releaseWithheld(player, current, progress, data);
            for (UnlockIndex.Entry entry : current.entries()) {
                tryUnlock(player, entry, progress, data);
            }
        }
        syncSnapshot(player);
        // New rules may already be done: their recipes were in the book before.
        checkAchievements(player);
    }

    /** Applies operator grants and revocations queued while this player was offline. */
    private static void applyPending(ServerPlayer player, ProgressData.PlayerProgress progress, ProgressData data) {
        MinecraftServer server = player.level().getServer();
        boolean changed = false;
        if (!progress.pendingTake.isEmpty()) {
            List<RecipeHolder<?>> known = new ArrayList<>();
            for (Identifier id : List.copyOf(progress.pendingTake)) {
                progress.awarded.remove(id);
                ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, id);
                if (player.getRecipeBook().contains(key)) {
                    server.getRecipeManager().byKey(key).ifPresent(known::add);
                }
            }
            progress.pendingTake.clear();
            changed = true;
            revoke(player, known, progress, true);
        }
        if (!progress.pendingGive.isEmpty()) {
            List<RecipeHolder<?>> missing = new ArrayList<>();
            for (Identifier id : List.copyOf(progress.pendingGive)) {
                ResourceKey<Recipe<?>> key = ResourceKey.create(Registries.RECIPE, id);
                if (!player.getRecipeBook().contains(key)) {
                    server.getRecipeManager().byKey(key).ifPresent(missing::add);
                }
            }
            progress.pendingGive.clear();
            changed = true;
            if (!missing.isEmpty()) {
                grantPastRules(missing, () -> player.awardRecipes(missing));
            }
        }
        if (changed) {
            data.setDirty();
        }
    }

    /** Saves the player's current name and known ruled recipes so the panel can display them when offline. */
    public static void syncSnapshot(ServerPlayer player) {
        if (player instanceof FakePlayer) {
            return;
        }
        MinecraftServer server = player.level().getServer();
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.of(player.getUUID());
        boolean dirty = false;

        String name = player.getGameProfile().name();
        if (!name.equals(progress.name)) {
            progress.name = name;
            dirty = true;
        }
        if (!progress.snapshotSynced) {
            progress.snapshotSynced = true;
            dirty = true;
        }
        Set<Identifier> known = new LinkedHashSet<>();
        for (UnlockIndex.Entry entry : index(server).entries()) {
            for (RecipeHolder<?> recipe : entry.recipes()) {
                if (player.getRecipeBook().contains(recipe.id())) {
                    known.add(recipe.id().identifier());
                }
            }
        }
        if (!known.equals(progress.knownRuled)) {
            progress.knownRuled.clear();
            progress.knownRuled.addAll(known);
            dirty = true;
        }
        if (dirty) {
            data.setDirty();
        }
    }

    private static void tryUnlock(ServerPlayer player, UnlockIndex.Entry entry, ProgressData.PlayerProgress progress, ProgressData data) {
        List<RecipeHolder<?>> missing = new ArrayList<>();
        for (RecipeHolder<?> recipe : entry.recipes()) {
            if (!player.getRecipeBook().contains(recipe.id())) {
                missing.add(recipe);
            }
        }
        if (missing.isEmpty() || !entry.expr().test(counterOf(progress))) {
            return;
        }
        grantPastRules(missing, () -> player.awardRecipes(missing));
        for (RecipeHolder<?> recipe : missing) {
            progress.awarded.add(recipe.id().identifier());
            progress.withheld.remove(recipe.id().identifier());
        }
        data.setDirty();
        LOGGER.info("[Recipe Unlocks] {} unlocked '{}' ({} recipes)", player.getGameProfile().name(), entry.output(), missing.size());
    }

    private static ToIntFunction<Condition> counterOf(ProgressData.PlayerProgress progress) {
        return condition -> progress.counters.getInt(condition.counterKey());
    }

    /**
     * Clears the player's counters and takes back the recipes the rules gave.
     *
     * @return how many recipes were taken back
     */
    public static int reset(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.peek(player.getUUID());
        if (progress == null) {
            return 0;
        }
        List<RecipeHolder<?>> revoke = new ArrayList<>();
        for (Identifier id : progress.awarded) {
            server.getRecipeManager().byKey(ResourceKey.create(Registries.RECIPE, id)).ifPresent(revoke::add);
        }
        progress.counters.clear();
        progress.awarded.clear();
        progress.pendingGive.clear();
        progress.pendingTake.clear();
        data.setDirty();
        int revoked = revoke(player, revoke, progress, false);
        syncSnapshot(player);
        return revoked;
    }

    /** What a give or take command did. */
    public record CommandResult(int recipes, List<String> problems) {}

    /**
     * An operator opens recipes for a player, rule or no rule.
     *
     * @param what an item id (all its recipes), an item #tag, a recipe id, or * for every recipe
     */
    public static CommandResult give(ServerPlayer player, String what) {
        List<String> problems = new ArrayList<>();
        List<RecipeHolder<?>> missing = new ArrayList<>();
        for (RecipeHolder<?> recipe : recipesNamed(player.level().getServer(), what, problems)) {
            if (!player.getRecipeBook().contains(recipe.id())) {
                missing.add(recipe);
            }
        }
        if (!missing.isEmpty()) {
            grantPastRules(missing, () -> player.awardRecipes(missing));
        }
        syncSnapshot(player);
        return new CommandResult(missing.size(), problems);
    }

    /**
     * An operator closes recipes for a player and makes them start over: the counters of the rules
     * for these recipes are cleared, and so are the vanilla recipe advancements, so that the recipe
     * neither comes back on its own nor stays lost for ever.
     *
     * @param what an item id (all its recipes), an item #tag, a recipe id, or * for every recipe
     */
    public static CommandResult take(ServerPlayer player, String what) {
        MinecraftServer server = player.level().getServer();
        List<String> problems = new ArrayList<>();
        List<RecipeHolder<?>> named = recipesNamed(server, what, problems);
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.of(player.getUUID());

        Set<ResourceKey<Recipe<?>>> keys = new HashSet<>();
        named.forEach(recipe -> keys.add(recipe.id()));
        for (UnlockIndex.Entry entry : index(server).entries()) {
            if (entry.recipes().stream().anyMatch(recipe -> keys.contains(recipe.id()))) {
                entry.expr().forEachCondition(condition -> progress.counters.removeInt(condition.counterKey()));
            }
        }
        List<RecipeHolder<?>> known = new ArrayList<>();
        for (RecipeHolder<?> recipe : named) {
            progress.awarded.remove(recipe.id().identifier());
            if (player.getRecipeBook().contains(recipe.id())) {
                known.add(recipe);
            }
        }
        data.setDirty();
        int revoked = revoke(player, known, progress, true);
        syncSnapshot(player);
        return new CommandResult(revoked, problems);
    }

    private static List<RecipeHolder<?>> recipesNamed(MinecraftServer server, String what, List<String> problems) {
        if (!what.strip().equals("*")) {
            return index(server).recipesFor(what.strip(), problems);
        }
        List<RecipeHolder<?>> all = new ArrayList<>();
        for (RecipeHolder<?> recipe : server.getRecipeManager().getRecipes()) {
            if (!recipe.value().isSpecial()) {
                all.add(recipe);
            }
        }
        return all;
    }

    /**
     * Removes recipes from the player's recipe book and undoes what unlocking them did to the
     * vanilla advancements that reward them.
     *
     * @param startOver also undo the advancement's own criteria (such as "has planks"), so that the
     *                  game can give the recipe again; without it only the "has the recipe" tick
     *                  that every unlock leaves behind is undone
     * @return how many recipes were removed
     */
    private static int revoke(ServerPlayer player, List<RecipeHolder<?>> recipes, ProgressData.PlayerProgress progress, boolean startOver) {
        if (recipes.isEmpty()) {
            return 0;
        }
        MinecraftServer server = player.level().getServer();
        Set<ResourceKey<Recipe<?>>> keys = new HashSet<>();
        recipes.forEach(recipe -> keys.add(recipe.id()));
        player.resetRecipes(recipes);
        for (AdvancementHolder advancement : server.getAdvancements().getAllAdvancements()) {
            List<ResourceKey<Recipe<?>>> rewards = advancement.value().rewards().recipes();
            if (rewards.stream().noneMatch(keys::contains)) {
                continue;
            }
            // An advancement nobody sees and that rewards nothing else exists only to hand out its recipes.
            AdvancementRewards all = advancement.value().rewards();
            boolean recipeOnly = advancement.value().display().isEmpty()
                    && all.experience() == 0 && all.loot().isEmpty() && all.function().isEmpty();
            advancement.value().criteria().forEach((name, criterion) -> {
                if (criterion.trigger() == CriteriaTriggers.RECIPE_UNLOCKED || startOver && recipeOnly) {
                    player.getAdvancements().revoke(advancement, name);
                }
            });
            // Still complete: the game itself would have given the recipe. Remember that for the day the rule is removed.
            if (player.getAdvancements().getOrStartProgress(advancement).isDone()) {
                UnlockIndex current = index(server);
                rewards.stream().filter(keys::contains).filter(current::ruled).forEach(key -> progress.withheld.add(key.identifier()));
            }
        }
        ProgressData.get(server).setDirty();
        // A result that is already on screen would otherwise be taken and bring the recipe back.
        if (player.connection != null && !(player.containerMenu instanceof UnlocksMenu)) {
            player.closeContainer();
        }
        player.inventoryMenu.slotsChanged(player.inventoryMenu.getCraftSlots());
        return recipes.size();
    }

    /** A hidden advancement of this mod and how many rules a player needs to have done for it. */
    private record Achievement(Identifier id, int rules) {}

    /** In the order they are earned, so that they are also announced in that order. */
    private static final List<Achievement> ACHIEVEMENTS = List.of(
            new Achievement(Identifier.fromNamespaceAndPath("recipe_unlocks", "first_recipe"), 1),
            new Achievement(Identifier.fromNamespaceAndPath("recipe_unlocks", "ten_recipes"), 10),
            new Achievement(Identifier.fromNamespaceAndPath("recipe_unlocks", "hundred_recipes"), 100));

    /**
     * How many rules of the config the player has done: all the rule's recipes are in their recipe
     * book, however they got there. One rule counts once, whatever number of recipes it opens.
     */
    public static int rulesDone(ServerPlayer player) {
        int done = 0;
        for (UnlockIndex.Entry entry : index(player.level().getServer()).entries()) {
            if (entry.recipes().stream().allMatch(recipe -> player.getRecipeBook().contains(recipe.id()))) {
                done++;
            }
        }
        return done;
    }

    /** Gives the advancements the player has earned by the number of rules they have done. */
    public static void checkAchievements(ServerPlayer player) {
        ModConfig current = config;
        // A player who is still logging in has no connection yet; the login event checks again.
        if (!current.rulesActive() || !current.achievements() || player instanceof FakePlayer || player.connection == null) {
            return;
        }
        int done = rulesDone(player);
        if (done == 0) {
            return;
        }
        MinecraftServer server = player.level().getServer();
        for (Achievement achievement : ACHIEVEMENTS) {
            AdvancementHolder advancement = done >= achievement.rules ? server.getAdvancements().get(achievement.id) : null;
            if (advancement != null) {
                List<String> remaining = new ArrayList<>();
                player.getAdvancements().getOrStartProgress(advancement).getRemainingCriteria().forEach(remaining::add);
                remaining.forEach(criterion -> player.getAdvancements().award(advancement, criterion));
            }
        }
    }

    /** One player's state for a single rule, shown on the operator panel's player screen. */
    public record PlayerStatus(UUID id, String name, boolean online, boolean unlocked, String progress) {}

    /** How many tracked players have unlocked a rule out of all known players. */
    public record EntrySummary(int unlocked, int total) {}

    public static boolean isUnlocked(ServerPlayer player, UnlockIndex.Entry entry) {
        return entry.recipes().stream().allMatch(recipe -> player.getRecipeBook().contains(recipe.id()));
    }

    private static boolean isUnlockedOffline(ProgressData.PlayerProgress progress, UnlockIndex.Entry entry) {
        for (RecipeHolder<?> recipe : entry.recipes()) {
            Identifier id = recipe.id().identifier();
            if (progress.pendingGive.contains(id)) {
                continue;
            }
            if (progress.pendingTake.contains(id)) {
                return false;
            }
            boolean known = progress.knownRuled.contains(id) || !progress.snapshotSynced && progress.awarded.contains(id);
            if (!known) {
                return false;
            }
        }
        return true;
    }

    /** Counts how many known players (online and offline) have unlocked {@code entry}. */
    public static EntrySummary entrySummary(MinecraftServer server, UnlockIndex.Entry entry) {
        Set<UUID> seen = new HashSet<>();
        int unlocked = 0;
        int total = 0;
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof FakePlayer) {
                continue;
            }
            seen.add(player.getUUID());
            total++;
            if (isUnlocked(player, entry)) {
                unlocked++;
            }
        }
        for (Map.Entry<UUID, ProgressData.PlayerProgress> stored : ProgressData.get(server).allPlayers().entrySet()) {
            if (seen.add(stored.getKey())) {
                total++;
                if (isUnlockedOffline(stored.getValue(), entry)) {
                    unlocked++;
                }
            }
        }
        return new EntrySummary(unlocked, total);
    }

    /** All players' statuses for {@code entry}: online players first, then offline, sorted by name. */
    public static List<PlayerStatus> playerStatuses(MinecraftServer server, UnlockIndex.Entry entry, boolean onlineOnly) {
        ProgressData data = ProgressData.get(server);
        Set<UUID> seen = new HashSet<>();
        List<PlayerStatus> result = new ArrayList<>();
        for (ServerPlayer player : server.getPlayerList().getPlayers()) {
            if (player instanceof FakePlayer) {
                continue;
            }
            seen.add(player.getUUID());
            ProgressData.PlayerProgress stored = data.peek(player.getUUID());
            ProgressData.PlayerProgress progress = stored != null ? stored : new ProgressData.PlayerProgress();
            boolean unlocked = isUnlocked(player, entry);
            String desc = unlocked ? "открыт" : entry.expr().describe(counterOf(progress));
            result.add(new PlayerStatus(player.getUUID(), player.getGameProfile().name(), true, unlocked, desc));
        }
        if (!onlineOnly) {
            for (Map.Entry<UUID, ProgressData.PlayerProgress> stored : data.allPlayers().entrySet()) {
                UUID id = stored.getKey();
                if (!seen.add(id)) {
                    continue;
                }
                ProgressData.PlayerProgress progress = stored.getValue();
                boolean unlocked = isUnlockedOffline(progress, entry);
                String name = progress.name.isEmpty() ? id.toString().substring(0, 8) : progress.name;
                String desc = unlocked ? "открыт" : entry.expr().describe(counterOf(progress));
                result.add(new PlayerStatus(id, name, false, unlocked, desc));
            }
        }
        result.sort(Comparator.comparing(PlayerStatus::online).reversed()
                .thenComparing(PlayerStatus::name, String.CASE_INSENSITIVE_ORDER)
                .thenComparing(PlayerStatus::id));
        return result;
    }

    /** Grants a rule's recipes to an online or offline player (used by the operator panel). */
    public static int giveEntry(MinecraftServer server, UUID playerId, UnlockIndex.Entry entry) {
        ServerPlayer online = server.getPlayerList().getPlayer(playerId);
        if (online != null) {
            List<RecipeHolder<?>> missing = new ArrayList<>();
            for (RecipeHolder<?> recipe : entry.recipes()) {
                if (!online.getRecipeBook().contains(recipe.id())) {
                    missing.add(recipe);
                }
            }
            if (!missing.isEmpty()) {
                grantPastRules(missing, () -> online.awardRecipes(missing));
            }
            syncSnapshot(online);
            return missing.size();
        }
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.of(playerId);
        int changed = 0;
        for (RecipeHolder<?> recipe : entry.recipes()) {
            Identifier id = recipe.id().identifier();
            boolean wasKnown = !progress.pendingTake.contains(id)
                    && (progress.pendingGive.contains(id) || progress.knownRuled.contains(id) || !progress.snapshotSynced && progress.awarded.contains(id));
            progress.pendingTake.remove(id);
            progress.pendingGive.add(id);
            progress.knownRuled.add(id);
            if (!wasKnown) {
                changed++;
            }
        }
        data.setDirty();
        return changed;
    }

    /** Revokes a rule's recipes and clears its rule counters for an online or offline player. */
    public static int takeEntry(MinecraftServer server, UUID playerId, UnlockIndex.Entry entry) {
        ServerPlayer online = server.getPlayerList().getPlayer(playerId);
        ProgressData data = ProgressData.get(server);
        ProgressData.PlayerProgress progress = data.of(playerId);

        Set<ResourceKey<Recipe<?>>> keys = new HashSet<>();
        entry.recipes().forEach(recipe -> keys.add(recipe.id()));
        for (UnlockIndex.Entry other : index(server).entries()) {
            if (other.recipes().stream().anyMatch(recipe -> keys.contains(recipe.id()))) {
                other.expr().forEachCondition(condition -> progress.counters.removeInt(condition.counterKey()));
            }
        }
        if (online != null) {
            List<RecipeHolder<?>> known = new ArrayList<>();
            for (RecipeHolder<?> recipe : entry.recipes()) {
                Identifier id = recipe.id().identifier();
                progress.awarded.remove(id);
                progress.pendingGive.remove(id);
                progress.pendingTake.remove(id);
                if (online.getRecipeBook().contains(recipe.id())) {
                    known.add(recipe);
                }
            }
            data.setDirty();
            int revoked = revoke(online, known, progress, true);
            syncSnapshot(online);
            return revoked;
        }
        int revoked = 0;
        for (RecipeHolder<?> recipe : entry.recipes()) {
            Identifier id = recipe.id().identifier();
            boolean wasKnown = !progress.pendingTake.contains(id)
                    && (progress.pendingGive.contains(id) || progress.knownRuled.contains(id) || !progress.snapshotSynced && progress.awarded.contains(id));
            progress.awarded.remove(id);
            progress.pendingGive.remove(id);
            progress.knownRuled.remove(id);
            progress.pendingTake.add(id);
            if (wasKnown) {
                revoked++;
            }
        }
        data.setDirty();
        return revoked;
    }

    /** One line per rule: unlocked, or the rule with the player's numbers filled in. */
    public static List<String> describeProgress(ServerPlayer player) {
        MinecraftServer server = player.level().getServer();
        ProgressData.PlayerProgress stored = ProgressData.get(server).peek(player.getUUID());
        ProgressData.PlayerProgress progress = stored != null ? stored : new ProgressData.PlayerProgress();
        List<String> lines = new ArrayList<>();
        for (UnlockIndex.Entry entry : index(server).entries()) {
            boolean unlocked = isUnlocked(player, entry);
            lines.add(entry.output() + ": " + (unlocked ? "открыт" : entry.expr().describe(counterOf(progress))));
        }
        return lines;
    }
}
