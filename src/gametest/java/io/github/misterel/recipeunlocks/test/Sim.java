package io.github.misterel.recipeunlocks.test;

import com.mojang.authlib.GameProfile;
import io.github.misterel.recipeunlocks.config.ConfigLoader;
import io.github.misterel.recipeunlocks.mixin.ServerRecipeBookAccessor;
import io.github.misterel.recipeunlocks.unlock.UnlockManager;
import io.netty.channel.embedded.EmbeddedChannel;
import it.unimi.dsi.fastutil.ints.Int2ObjectMaps;
import java.util.ArrayList;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import net.minecraft.core.BlockPos;
import net.minecraft.core.registries.Registries;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.network.Connection;
import net.minecraft.network.HashedStack;
import net.minecraft.network.protocol.PacketFlow;
import net.minecraft.network.protocol.game.ClientboundBundlePacket;
import net.minecraft.network.protocol.game.ClientboundRecipeBookAddPacket;
import net.minecraft.network.protocol.game.ServerboundContainerClickPacket;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.network.CommonListenerCookie;
import net.minecraft.server.permissions.LevelBasedPermissionSet;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Block;

/** Helpers that drive a real server the way a connected player would. */
final class Sim {
    private static final AtomicInteger PLAYER_NUMBER = new AtomicInteger();
    private static final Map<ServerPlayer, EmbeddedChannel> CHANNELS = new IdentityHashMap<>();
    private static final List<ServerPlayer> JOINED = new ArrayList<>();

    private Sim() {}

    /** Runs a single-tick test and always logs its players out again. */
    static void run(GameTestHelper helper, Runnable body) {
        try {
            body.run();
        } finally {
            leaveAll();
        }
        helper.succeed();
    }

    static void config(String toml) {
        UnlockManager.setConfig(ConfigLoader.parse(toml));
    }

    static void check(GameTestHelper helper, boolean condition, String message) {
        if (!condition) {
            helper.fail(message);
        }
    }

    /** A real server-side player with a loopback connection, standing at the test's origin. */
    static ServerPlayer join(GameTestHelper helper, GameType mode) {
        return join(helper, mode, UUID.randomUUID(), "ru_test_" + PLAYER_NUMBER.incrementAndGet());
    }

    /** Joins a player with a chosen UUID and name, loading saved playerdata when the same UUID returns. */
    static ServerPlayer join(GameTestHelper helper, GameType mode, UUID uuid, String name) {
        ServerLevel level = helper.getLevel();
        GameProfile profile = new GameProfile(uuid, name);
        CommonListenerCookie cookie = CommonListenerCookie.createInitial(profile, false);
        ServerPlayer player = new ServerPlayer(level.getServer(), level, profile, cookie.clientInformation());
        Connection connection = new Connection(PacketFlow.SERVERBOUND);
        EmbeddedChannel channel = new EmbeddedChannel(connection);
        level.getServer().getPlayerList().placeNewPlayer(connection, player, cookie);
        player.setGameMode(mode);
        BlockPos origin = helper.absolutePos(new BlockPos(0, 1, 0));
        player.snapTo(origin.getX() + 0.5, origin.getY(), origin.getZ() + 0.5);
        CHANNELS.put(player, channel);
        JOINED.add(player);
        return player;
    }

    static void op(ServerPlayer player) {
        player.level().getServer().getPlayerList().op(player.nameAndId(), Optional.of(LevelBasedPermissionSet.GAMEMASTER), Optional.empty());
    }

    static void deop(ServerPlayer player) {
        player.level().getServer().getPlayerList().deop(player.nameAndId());
    }

    static void leave(ServerPlayer player) {
        JOINED.remove(player);
        CHANNELS.remove(player);
        var list = player.level().getServer().getPlayerList();
        if (list.isOp(player.nameAndId())) {
            list.deop(player.nameAndId());
        }
        list.remove(player);
    }

    static void leaveAll() {
        new ArrayList<>(JOINED).forEach(Sim::leave);
    }

    /** True if the server has told this player's client about newly unlocked recipes since the last call. */
    static boolean clientWasToldAboutNewRecipes(ServerPlayer player) {
        boolean told = false;
        for (Object message; (message = CHANNELS.get(player).readOutbound()) != null; ) {
            if (message instanceof ClientboundRecipeBookAddPacket add && !add.replace()) {
                told = true;
            } else if (message instanceof ClientboundBundlePacket bundle) {
                for (Object packet : bundle.subPackets()) {
                    told |= packet instanceof ClientboundRecipeBookAddPacket add && !add.replace();
                }
            }
        }
        return told;
    }

    static RecipeHolder<?> recipe(GameTestHelper helper, String id) {
        ResourceKey<net.minecraft.world.item.crafting.Recipe<?>> key = ResourceKey.create(Registries.RECIPE, Identifier.withDefaultNamespace(id));
        return helper.getLevel().getServer().getRecipeManager().byKey(key).orElseThrow(() -> new IllegalStateException("no recipe " + id));
    }

    static boolean knows(GameTestHelper helper, ServerPlayer player, String recipeId) {
        return player.getRecipeBook().contains(recipe(helper, recipeId).id());
    }

    static int knownRecipes(ServerPlayer player) {
        return ((ServerRecipeBookAccessor) player.getRecipeBook()).recipeUnlocks$known().size();
    }

    static void unlock(GameTestHelper helper, ServerPlayer player, String recipeId) {
        player.awardRecipes(List.of(recipe(helper, recipeId)));
    }

    /** Puts two planks into the player's own 2x2 grid and returns what the result slot shows. */
    static ItemStack sticksFromInventoryGrid(ServerPlayer player) {
        return inventoryGridResult(player, new ItemStack(Items.OAK_PLANKS), new ItemStack(Items.OAK_PLANKS));
    }

    /** Puts one item above another into the player's own 2x2 grid and returns what the result slot shows. */
    static ItemStack inventoryGridResult(ServerPlayer player, ItemStack top, ItemStack bottom) {
        InventoryMenu menu = player.inventoryMenu;
        menu.getSlot(1).set(top);
        menu.getSlot(3).set(bottom);
        ItemStack result = menu.getSlot(InventoryMenu.RESULT_SLOT).getItem().copy();
        menu.getSlot(1).set(ItemStack.EMPTY);
        menu.getSlot(3).set(ItemStack.EMPTY);
        return result;
    }

    /** Gives the player planks the way picking them up does; in the vanilla game this unlocks the stick recipe. */
    static void obtainPlanks(ServerPlayer player) {
        player.getInventory().add(new ItemStack(Items.OAK_PLANKS));
        player.inventoryMenu.broadcastChanges();
    }

    /** Runs a command as the server console. */
    static void console(GameTestHelper helper, String command) {
        var server = helper.getLevel().getServer();
        server.getCommands().performPrefixedCommand(server.createCommandSourceStack(), command);
    }

    /** Runs a command as {@code player} with that player's actual permissions. */
    static void command(ServerPlayer player, String command) {
        player.level().getServer().getCommands().performPrefixedCommand(player.createCommandSourceStack(), command);
    }

    /** Sends the same packet a client sends for a left click on a slot of the open menu. */
    static void clickSlot(ServerPlayer player, int slot) {
        clickSlot(player, slot, 0, ContainerInput.PICKUP);
    }

    /** Sends a container click packet with the chosen button and click type. */
    static void clickSlot(ServerPlayer player, int slot, int button, ContainerInput input) {
        AbstractContainerMenu menu = player.containerMenu;
        player.connection.handleContainerClick(new ServerboundContainerClickPacket(
                menu.containerId, menu.getStateId(), (short) slot, (byte) button, input, Int2ObjectMaps.emptyMap(), HashedStack.EMPTY));
    }

    /** Places {@code block} at the given cell of the test and lets the player break it, as mining does. */
    static void breakBlock(GameTestHelper helper, ServerPlayer player, Block block, BlockPos relative) {
        BlockPos pos = helper.absolutePos(relative);
        helper.getLevel().setBlock(pos, block.defaultBlockState(), Block.UPDATE_CLIENTS);
        player.gameMode.destroyBlock(pos);
    }

    /** One line of {@code /unlocks progress} for the rule that unlocks {@code output}. */
    static String progressLine(ServerPlayer player, String output) {
        return UnlockManager.describeProgress(player).stream()
                .filter(line -> line.startsWith(output + ": "))
                .findFirst()
                .orElseThrow(() -> new IllegalStateException("no rule for " + output));
    }
}
