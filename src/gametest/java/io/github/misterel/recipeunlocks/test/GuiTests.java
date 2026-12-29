package io.github.misterel.recipeunlocks.test;

import static io.github.misterel.recipeunlocks.test.Sim.check;

import io.github.misterel.recipeunlocks.gui.UnlocksMenu;
import io.github.misterel.recipeunlocks.unlock.ProgressData;
import io.github.misterel.recipeunlocks.unlock.UnlockManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.UUID;
import java.util.stream.Collectors;
import net.minecraft.core.BlockPos;
import net.minecraft.core.component.DataComponents;
import net.minecraft.gametest.framework.GameTestHelper;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtOps;
import net.minecraft.nbt.StringTag;
import net.minecraft.nbt.Tag;
import net.minecraft.network.chat.Component;
import net.minecraft.resources.Identifier;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.InteractionHand;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.level.GameType;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.phys.AABB;

/** Server-side 9x6 operator GUI: access, pagination, filters, online/offline actions, reload and slot protection. */
final class GuiTests {
    private static final BlockPos CELL = new BlockPos(1, 1, 0);

    private GuiTests() {}

    static void guiAccessAndLayout(GameTestHelper helper) {
        Sim.run(helper, () -> {
            Sim.config("""
                    lock_all_recipes = true
                    template_unlocks = true
                    [unlocks]
                    spyglass = break stone 2
                    tinted_glass = jump cobblestone 3
                    "#minecraft:wool_carpets" = break #minecraft:logs 1
                    white_wool_from_string = hit zombie 2
                    """);

            ServerPlayer regular = Sim.join(helper, GameType.SURVIVAL);
            Sim.command(regular, "unlocks");
            check(helper, regular.containerMenu == regular.inventoryMenu, "regular player cannot open /unlocks");
            Sim.command(regular, "unlocks gui");
            check(helper, regular.containerMenu == regular.inventoryMenu, "regular player cannot open /unlocks gui");
            check(helper, !UnlocksMenu.open(regular), "UnlocksMenu.open refuses a non-operator");

            ServerPlayer op = Sim.join(helper, GameType.SURVIVAL);
            Sim.op(op);
            UnlockManager.give(op, "tinted_glass");

            Sim.command(op, "unlocks");
            check(helper, op.containerMenu instanceof UnlocksMenu, "operator opens panel with /unlocks");
            check(helper, op.containerMenu.getType() == MenuType.GENERIC_9x6, "uses vanilla 9x6 chest menu");

            ItemStack spyglassIcon = op.containerMenu.getSlot(0).getItem();
            ItemStack tintedIcon = op.containerMenu.getSlot(1).getItem();
            ItemStack carpetsIcon = op.containerMenu.getSlot(2).getItem();
            ItemStack woolRecipeIcon = op.containerMenu.getSlot(3).getItem();
            check(helper, spyglassIcon.is(Items.SPYGLASS), "item rule shows item icon: " + spyglassIcon);
            check(helper, nameOf(spyglassIcon).equals("spyglass"), "rule output as item name: " + nameOf(spyglassIcon));
            check(helper, loreText(spyglassIcon).contains("break minecraft:stone 2"), "technical condition in lore: " + loreText(spyglassIcon));
            check(helper, tintedIcon.is(Items.TINTED_GLASS) && Boolean.TRUE.equals(tintedIcon.get(DataComponents.ENCHANTMENT_GLINT_OVERRIDE)),
                    "unlocked rule has glint");
            check(helper, !carpetsIcon.isEmpty() && !carpetsIcon.is(Items.KNOWLEDGE_BOOK), "tag rule resolves a tag item icon: " + carpetsIcon);
            check(helper, woolRecipeIcon.is(Items.WOOL.white()), "recipe id rule resolves result icon: " + woolRecipeIcon);

            // Cycle filter: ALL -> UNLOCKED_BY_ANY -> UNLOCKED_BY_NONE -> ALL
            Sim.clickSlot(op, UnlocksMenu.SLOT_FILTER);
            check(helper, nameOf(op.containerMenu.getSlot(UnlocksMenu.SLOT_FILTER).getItem()).contains("Есть открывшие"),
                    "filter switched to UNLOCKED_BY_ANY");
            check(helper, op.containerMenu.getSlot(0).getItem().is(Items.TINTED_GLASS) && op.containerMenu.getSlot(1).getItem().isEmpty(),
                    "only tinted_glass is shown under UNLOCKED_BY_ANY");

            Sim.clickSlot(op, UnlocksMenu.SLOT_FILTER);
            check(helper, nameOf(op.containerMenu.getSlot(UnlocksMenu.SLOT_FILTER).getItem()).contains("Никем не открыты"),
                    "filter switched to UNLOCKED_BY_NONE");
            check(helper, op.containerMenu.getSlot(0).getItem().is(Items.SPYGLASS) && !op.containerMenu.getSlot(2).getItem().isEmpty()
                    && op.containerMenu.getSlot(3).getItem().isEmpty(), "three unlocked-by-none rules remain");

            Sim.clickSlot(op, UnlocksMenu.SLOT_FILTER);
            check(helper, !op.containerMenu.getSlot(3).getItem().isEmpty(), "back to ALL shows all four rules");

            // Close button and /unlocks gui alias
            Sim.clickSlot(op, UnlocksMenu.SLOT_CLOSE);
            check(helper, op.containerMenu == op.inventoryMenu, "close button closes the panel");
            Sim.command(op, "unlocks gui");
            check(helper, op.containerMenu instanceof UnlocksMenu, "/unlocks gui opens the panel too");
        });
    }

    static void guiPagination(GameTestHelper helper) {
        Sim.run(helper, () -> {
            List<String> items = UnlockManager.index(helper.getLevel().getServer()).craftableItems().stream()
                    .map(Identifier::toString).sorted().limit(50).toList();
            check(helper, items.size() == 50, "50 craftable items expected");
            StringBuilder toml = new StringBuilder("[unlocks]\n");
            items.forEach(item -> toml.append(item).append(" = stat jump 10\n"));
            Sim.config(toml.toString());

            ServerPlayer op = Sim.join(helper, GameType.SURVIVAL);
            Sim.op(op);
            Sim.command(op, "unlocks");
            check(helper, op.containerMenu instanceof UnlocksMenu, "panel opened");

            check(helper, !op.containerMenu.getSlot(44).getItem().isEmpty(), "page 1 fills all 45 content slots");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_PREV).getItem().is(Items.STAINED_GLASS_PANE.gray()),
                    "no previous-page arrow on page 1");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_NEXT).getItem().is(Items.ARROW),
                    "next-page arrow shown on page 1");
            check(helper, nameOf(op.containerMenu.getSlot(0).getItem()).equals(items.get(0)), "first item on page 1");

            Sim.clickSlot(op, UnlocksMenu.SLOT_NEXT);
            check(helper, ((UnlocksMenu) op.containerMenu).currentPage() == 1, "moved to page 2");
            check(helper, nameOf(op.containerMenu.getSlot(0).getItem()).equals(items.get(45)), "item 46 is first on page 2");
            check(helper, !op.containerMenu.getSlot(4).getItem().isEmpty() && op.containerMenu.getSlot(5).getItem().isEmpty(),
                    "page 2 has exactly 5 items");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_PREV).getItem().is(Items.ARROW), "prev arrow on page 2");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_NEXT).getItem().is(Items.STAINED_GLASS_PANE.gray()),
                    "no next arrow on last page");

            Sim.clickSlot(op, UnlocksMenu.SLOT_PREV);
            check(helper, ((UnlocksMenu) op.containerMenu).currentPage() == 0, "returned to page 1");
            check(helper, nameOf(op.containerMenu.getSlot(0).getItem()).equals(items.get(0)), "page 1 content restored");
        });
    }

    static void guiPlayersOfflineAndActions(GameTestHelper helper) {
        Sim.run(helper, () -> {
            Sim.config("""
                    lock_all_recipes = true
                    template_unlocks = true
                    [unlocks]
                    stick = break stone 2
                    """);

            UUID offlineId = UUID.randomUUID();
            String offlineName = "GuiOffline_A";
            ServerPlayer offline = Sim.join(helper, GameType.SURVIVAL, offlineId, offlineName);
            Sim.breakBlock(helper, offline, Blocks.STONE, CELL);
            check(helper, !Sim.knows(helper, offline, "stick"), "1 of 2 stone is not enough");
            Sim.leave(offline);

            ServerPlayer online = Sim.join(helper, GameType.SURVIVAL, UUID.randomUUID(), "GuiOnline_A");
            ServerPlayer op = Sim.join(helper, GameType.SURVIVAL, UUID.randomUUID(), "GuiAdmin_A");
            Sim.op(op);

            Sim.command(op, "unlocks");
            Sim.clickSlot(op, 0);
            check(helper, op.containerMenu instanceof UnlocksMenu menu && menu.isShowingPlayers(),
                    "clicking a craft opens the player progress screen");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_INFO).getItem().is(Items.STICK),
                    "bottom bar shows selected craft preview");

            // Online players appear before offline players; find online and offline slots (paginating if earlier tests left many entries).
            int onlineSlot = findPlayerSlot(op, "GuiOnline_A");
            check(helper, onlineSlot >= 0, "online player shown on players screen");
            ItemStack onlineHead = op.containerMenu.getSlot(onlineSlot).getItem();
            check(helper, onlineHead.is(Items.PLAYER_HEAD) && nameOf(onlineHead).contains("[онлайн]"), "online player head");
            check(helper, loreText(onlineHead).contains("break minecraft:stone 0/2"), "online progress lore: " + loreText(onlineHead));

            // LMB on online player -> give; RMB -> take
            Sim.clickSlot(op, onlineSlot, 0, ContainerInput.PICKUP);
            check(helper, Sim.knows(helper, online, "stick"), "LMB grants the craft to an online player");
            check(helper, loreText(op.containerMenu.getSlot(onlineSlot).getItem()).contains("открыт"),
                    "GUI refreshes immediately after LMB give");

            Sim.clickSlot(op, onlineSlot, 1, ContainerInput.PICKUP);
            check(helper, !Sim.knows(helper, online, "stick"), "RMB revokes the craft from an online player");
            check(helper, loreText(op.containerMenu.getSlot(onlineSlot).getItem()).contains("закрыт"),
                    "GUI refreshes immediately after RMB take");

            // Operator giving and taking from themselves must not close the panel.
            int opSlot = findPlayerSlot(op, "GuiAdmin_A");
            check(helper, opSlot >= 0, "operator is listed too");
            Sim.clickSlot(op, opSlot, 0, ContainerInput.PICKUP);
            check(helper, Sim.knows(helper, op, "stick") && op.containerMenu instanceof UnlocksMenu, "self LMB give keeps panel open");
            Sim.clickSlot(op, opSlot, 1, ContainerInput.PICKUP);
            check(helper, !Sim.knows(helper, op, "stick") && op.containerMenu instanceof UnlocksMenu, "self RMB take keeps panel open");

            // Online-only toggle hides offline players
            Sim.clickSlot(op, UnlocksMenu.SLOT_FILTER);
            check(helper, nameOf(op.containerMenu.getSlot(UnlocksMenu.SLOT_FILTER).getItem()).contains("Только онлайн"),
                    "switched to online-only");
            check(helper, findPlayerSlot(op, offlineName) < 0, "offline player hidden in online-only mode");
            Sim.clickSlot(op, UnlocksMenu.SLOT_FILTER);
            check(helper, nameOf(op.containerMenu.getSlot(UnlocksMenu.SLOT_FILTER).getItem()).contains("Все"),
                    "switched back to all players");

            // Offline player shows saved progress (1/2) and comes after online players
            int offlineSlot = findPlayerSlot(op, offlineName);
            check(helper, offlineSlot >= 0, "offline player shown in all-players mode");
            ItemStack offlineHead = op.containerMenu.getSlot(offlineSlot).getItem();
            check(helper, nameOf(offlineHead).contains("[офлайн]") && loreText(offlineHead).contains("break minecraft:stone 1/2"),
                    "offline player shows saved name and partial progress: " + nameOf(offlineHead) + " / " + loreText(offlineHead));

            // Offline LMB give -> GUI immediately shows unlocked -> NBT roundtrip preserves pendingGive -> login grants recipe
            Sim.clickSlot(op, offlineSlot, 0, ContainerInput.PICKUP);
            check(helper, loreText(op.containerMenu.getSlot(offlineSlot).getItem()).contains("открыт"),
                    "offline LMB give marks unlocked immediately");

            ProgressData data = ProgressData.get(helper.getLevel().getServer());
            Tag encoded = ProgressData.CODEC.encodeStart(NbtOps.INSTANCE, data).getOrThrow();
            ProgressData decoded = ProgressData.CODEC.parse(NbtOps.INSTANCE, encoded).getOrThrow();
            ProgressData.PlayerProgress savedOffline = decoded.peek(offlineId);
            check(helper, savedOffline != null && savedOffline.name.equals(offlineName) && !savedOffline.pendingGive.isEmpty(),
                    "offline name and pendingGive survive NBT serialization");

            // Legacy 1.2.0 progress.dat format (without name / snapshot_synced / known_ruled / pending_*) still loads cleanly.
            UUID legacyId = UUID.randomUUID();
            CompoundTag legacyPlayer = new CompoundTag();
            CompoundTag legacyCounters = new CompoundTag();
            legacyCounters.putInt("break minecraft:stone", 2);
            legacyPlayer.put("counters", legacyCounters);
            ListTag legacyAwarded = new ListTag();
            legacyAwarded.add(StringTag.valueOf("minecraft:stick"));
            legacyAwarded.add(StringTag.valueOf("minecraft:stick_from_bamboo_item"));
            legacyPlayer.put("awarded", legacyAwarded);
            CompoundTag legacyPlayers = new CompoundTag();
            legacyPlayers.put(legacyId.toString(), legacyPlayer);
            CompoundTag legacyRoot = new CompoundTag();
            legacyRoot.put("players", legacyPlayers);
            ProgressData legacyDecoded = ProgressData.CODEC.parse(NbtOps.INSTANCE, legacyRoot).getOrThrow();
            ProgressData.PlayerProgress legacyProgress = legacyDecoded.peek(legacyId);
            check(helper, legacyProgress != null && legacyProgress.name.isEmpty() && !legacyProgress.snapshotSynced
                    && legacyProgress.counters.getInt("break minecraft:stone") == 2 && legacyProgress.awarded.size() == 2,
                    "legacy 1.2.0 progress.dat decodes with defaults");

            ServerPlayer offlineReturned = Sim.join(helper, GameType.SURVIVAL, offlineId, offlineName);
            check(helper, Sim.knows(helper, offlineReturned, "stick"), "offline LMB give applies when player logs back in");
            Sim.leave(offlineReturned);

            // Offline RMB take -> GUI immediately shows locked & 0/2 -> login revokes recipe and stays locked
            offlineSlot = findPlayerSlot(op, offlineName);
            check(helper, offlineSlot >= 0, "offline player still listed after logout");
            Sim.clickSlot(op, offlineSlot, 1, ContainerInput.PICKUP);
            check(helper, loreText(op.containerMenu.getSlot(offlineSlot).getItem()).contains("break minecraft:stone 0/2"),
                    "offline RMB take clears progress immediately: " + loreText(op.containerMenu.getSlot(offlineSlot).getItem()));

            ServerPlayer offlineAfterTake = Sim.join(helper, GameType.SURVIVAL, offlineId, offlineName);
            check(helper, !Sim.knows(helper, offlineAfterTake, "stick"), "offline RMB take revokes recipe on next login");
            check(helper, Sim.progressLine(offlineAfterTake, "stick").equals("stick: break minecraft:stone 0/2"),
                    "counters stay cleared on login: " + Sim.progressLine(offlineAfterTake, "stick"));
            Sim.leave(offlineAfterTake);

            // Back button returns to crafts list
            Sim.clickSlot(op, UnlocksMenu.SLOT_BACK);
            check(helper, op.containerMenu instanceof UnlocksMenu back && !back.isShowingPlayers(), "back returns to craft list");
            helper.getLevel().removeBlock(helper.absolutePos(CELL), false);
        });
    }

    static void guiReloadButton(GameTestHelper helper) {
        Sim.run(helper, () -> {
            Path file = UnlockManager.configFile();
            boolean existed = Files.exists(file);
            byte[] backup = null;
            try {
                if (existed) {
                    backup = Files.readAllBytes(file);
                }
                Files.createDirectories(file.getParent());
                Files.writeString(file, """
                        lock_all_recipes = true
                        template_unlocks = true
                        [unlocks]
                        stick = break stone 2
                        """, StandardCharsets.UTF_8);
                UnlockManager.loadConfig(helper.getLevel().getServer(), false);

                ServerPlayer op = Sim.join(helper, GameType.SURVIVAL);
                Sim.op(op);
                Sim.command(op, "unlocks");
                check(helper, op.containerMenu.getSlot(0).getItem().is(Items.STICK) && op.containerMenu.getSlot(1).getItem().isEmpty(),
                        "initial config shows only stick");

                // Add torch to file on disk and press Reload in the panel
                Files.writeString(file, """
                        lock_all_recipes = true
                        template_unlocks = true
                        [unlocks]
                        stick = break stone 2
                        torch = jump cobblestone 3
                        """, StandardCharsets.UTF_8);
                Sim.clickSlot(op, UnlocksMenu.SLOT_RELOAD);
                check(helper, op.containerMenu instanceof UnlocksMenu, "panel stays open after reload");
                check(helper, op.containerMenu.getSlot(1).getItem().is(Items.TORCH), "reload updates crafts immediately");

                // Enter torch's player screen, remove torch from config, press Reload -> returns cleanly to crafts screen
                Sim.clickSlot(op, 1);
                check(helper, op.containerMenu instanceof UnlocksMenu m && m.isShowingPlayers(), "entered torch player screen");
                Files.writeString(file, """
                        lock_all_recipes = true
                        template_unlocks = true
                        [unlocks]
                        stick = break stone 2
                        """, StandardCharsets.UTF_8);
                Sim.clickSlot(op, UnlocksMenu.SLOT_RELOAD);
                check(helper, op.containerMenu instanceof UnlocksMenu m && !m.isShowingPlayers(),
                        "removing selected rule during reload returns to craft list");
                check(helper, op.containerMenu.getSlot(0).getItem().is(Items.STICK) && op.containerMenu.getSlot(1).getItem().isEmpty(),
                        "updated craft list shown after reload");
            } catch (IOException e) {
                helper.fail("config IO failed: " + e);
            } finally {
                try {
                    if (existed && backup != null) {
                        Files.write(file, backup);
                    } else {
                        Files.deleteIfExists(file);
                    }
                } catch (IOException ignored) {
                }
            }
        });
    }

    static void guiSlotProtection(GameTestHelper helper) {
        Sim.run(helper, () -> {
            Sim.config("""
                    lock_all_recipes = true
                    template_unlocks = true
                    [unlocks]
                    stick = break stone 2
                    """);

            ServerPlayer op = Sim.join(helper, GameType.SURVIVAL);
            Sim.op(op);
            op.getInventory().setItem(0, new ItemStack(Items.APPLE, 3));
            op.setItemInHand(InteractionHand.OFF_HAND, new ItemStack(Items.SHIELD));
            Sim.command(op, "unlocks");
            check(helper, op.containerMenu instanceof UnlocksMenu, "panel opened");

            // Try every click mode on GUI slots (craft icon, filler pane, reload button) and player hotbar slot (81).
            Sim.clickSlot(op, 0, 1, ContainerInput.PICKUP);
            Sim.clickSlot(op, 0, 0, ContainerInput.QUICK_MOVE);
            Sim.clickSlot(op, 81, 0, ContainerInput.QUICK_MOVE);
            Sim.clickSlot(op, 0, 0, ContainerInput.SWAP);
            Sim.clickSlot(op, 0, Inventory.SLOT_OFFHAND, ContainerInput.SWAP);
            Sim.clickSlot(op, 0, 0, ContainerInput.THROW);
            Sim.clickSlot(op, 0, 1, ContainerInput.THROW);
            Sim.clickSlot(op, 0, 2, ContainerInput.CLONE);
            Sim.clickSlot(op, 0, 0, ContainerInput.PICKUP_ALL);
            Sim.clickSlot(op, -999, 0, ContainerInput.QUICK_CRAFT);
            Sim.clickSlot(op, 0, 1, ContainerInput.QUICK_CRAFT);
            Sim.clickSlot(op, -999, 2, ContainerInput.QUICK_CRAFT);
            Sim.clickSlot(op, UnlocksMenu.SLOT_INFO, 0, ContainerInput.PICKUP);
            Sim.clickSlot(op, UnlocksMenu.SLOT_INFO, 0, ContainerInput.SWAP);

            check(helper, op.containerMenu instanceof UnlocksMenu, "menu stays open and unbroken");
            check(helper, op.containerMenu.getCarried().isEmpty(), "cursor stays empty after all click modes");
            check(helper, op.containerMenu.getSlot(0).getItem().is(Items.STICK), "GUI craft icon untouched");
            check(helper, op.containerMenu.getSlot(UnlocksMenu.SLOT_INFO).getItem().is(Items.STAINED_GLASS_PANE.gray()),
                    "GUI filler pane untouched");
            check(helper, op.getInventory().getItem(0).is(Items.APPLE) && op.getInventory().getItem(0).getCount() == 3,
                    "player hotbar item untouched");
            check(helper, op.getOffhandItem().is(Items.SHIELD), "player offhand item untouched");
            check(helper, !op.getInventory().hasAnyMatching(s -> s.is(Items.STICK) || s.is(Items.STAINED_GLASS_PANE.gray()) || s.is(Items.BARRIER)),
                    "no GUI display item leaked into player inventory");

            AABB area = op.getBoundingBox().inflate(5.0);
            List<ItemEntity> drops = helper.getLevel().getEntitiesOfClass(ItemEntity.class, area, e -> e.getItem().is(Items.STICK));
            check(helper, drops.isEmpty(), "THROW did not drop any GUI item");

            // Losing operator permission invalidates the menu immediately.
            Sim.deop(op);
            check(helper, !op.containerMenu.stillValid(op), "de-opped player fails stillValid");
        });
    }

    /** Finds a player head slot on the current players screen, paging forward from page 0 if needed. */
    private static int findPlayerSlot(ServerPlayer op, String playerName) {
        while (op.containerMenu.getSlot(UnlocksMenu.SLOT_PREV).getItem().is(Items.ARROW)) {
            Sim.clickSlot(op, UnlocksMenu.SLOT_PREV);
        }
        while (true) {
            for (int slot = 0; slot < UnlocksMenu.CONTENT_SIZE; slot++) {
                ItemStack stack = op.containerMenu.getSlot(slot).getItem();
                if (stack.is(Items.PLAYER_HEAD) && nameOf(stack).startsWith(playerName + " ")) {
                    return slot;
                }
            }
            if (!op.containerMenu.getSlot(UnlocksMenu.SLOT_NEXT).getItem().is(Items.ARROW)) {
                return -1;
            }
            Sim.clickSlot(op, UnlocksMenu.SLOT_NEXT);
        }
    }

    private static String nameOf(ItemStack stack) {
        Component custom = stack.get(DataComponents.CUSTOM_NAME);
        return custom == null ? "" : custom.getString();
    }

    private static String loreText(ItemStack stack) {
        ItemLore lore = stack.get(DataComponents.LORE);
        if (lore == null) {
            return "";
        }
        return lore.lines().stream().map(Component::getString).collect(Collectors.joining("\n"));
    }
}
