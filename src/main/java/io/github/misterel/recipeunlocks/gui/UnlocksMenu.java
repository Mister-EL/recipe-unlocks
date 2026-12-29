package io.github.misterel.recipeunlocks.gui;

import io.github.misterel.recipeunlocks.command.UnlocksCommand;
import io.github.misterel.recipeunlocks.config.ModConfig;
import io.github.misterel.recipeunlocks.unlock.UnlockIndex;
import io.github.misterel.recipeunlocks.unlock.UnlockManager;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.SequencedSet;
import net.minecraft.ChatFormatting;
import net.minecraft.commands.Commands;
import net.minecraft.core.component.DataComponentType;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.chat.Component;
import net.minecraft.network.chat.MutableComponent;
import net.minecraft.network.protocol.game.ClientboundContainerSetSlotPacket;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.MenuProvider;
import net.minecraft.world.SimpleContainer;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import net.minecraft.world.inventory.InventoryMenu;
import net.minecraft.world.inventory.MenuType;
import net.minecraft.world.inventory.Slot;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.component.ItemLore;
import net.minecraft.world.item.component.ResolvableProfile;
import net.minecraft.world.item.component.TooltipDisplay;
import org.jspecify.annotations.Nullable;

/**
 * Server-side 9x6 chest panel for operators ({@code /unlocks} / {@code /unlocks gui}).
 *
 * <p>Uses only vanilla {@link MenuType#GENERIC_9x6} packets, so clients need no mod installed.
 * Screen 1 lists the active {@code [unlocks]} rules; clicking a rule opens Screen 2 with every
 * known player's progress for that rule, with LMB to grant and RMB to revoke.
 */
public final class UnlocksMenu extends AbstractContainerMenu {
    public static final int ROWS = 6;
    public static final int GUI_SIZE = ROWS * SLOTS_PER_ROW;
    public static final int CONTENT_SIZE = (ROWS - 1) * SLOTS_PER_ROW;

    public static final int SLOT_PREV = 45;
    public static final int SLOT_INFO = 46;
    public static final int SLOT_FILTER = 47;
    public static final int SLOT_BACK = 48;
    public static final int SLOT_CLOSE = 49;
    public static final int SLOT_RELOAD = 51;
    public static final int SLOT_NEXT = 53;

    private static final int EMPTY_INFO_SLOT = 22;
    private static final int LORE_WRAP_WIDTH = 52;
    private static final int TITLE_OUTPUT_MAX = 28;

    private static final TooltipDisplay HIDE_ALL_TOOLTIP = new TooltipDisplay(true, new LinkedHashSet<>());
    private static final TooltipDisplay CLEAN_ICON_TOOLTIP = cleanIconTooltip();

    /** Filter applied to the craft list on Screen 1. */
    public enum CraftFilter {
        ALL("Все"),
        UNLOCKED_BY_ANY("Есть открывшие"),
        UNLOCKED_BY_NONE("Никем не открыты");

        private final String label;

        CraftFilter(String label) {
            this.label = label;
        }

        public String label() {
            return this.label;
        }

        public CraftFilter next() {
            CraftFilter[] values = values();
            return values[(this.ordinal() + 1) % values.length];
        }
    }

    /** Navigation state kept across screen switches so Back returns to the same page and filter. */
    private static final class State {
        CraftFilter craftFilter = CraftFilter.ALL;
        int craftPage;
        @Nullable String selectedOutput;
        int playerPage;
        boolean onlineOnly;
    }

    private final SimpleContainer gui;
    private final ServerPlayer viewer;
    private final State state;
    private final List<UnlockIndex.Entry> visibleEntries = new ArrayList<>();
    private final List<UnlockManager.PlayerStatus> visiblePlayers = new ArrayList<>();
    private int totalPages = 1;

    private UnlocksMenu(int containerId, Inventory playerInventory, ServerPlayer viewer, State state) {
        super(MenuType.GENERIC_9x6, containerId);
        this.gui = new SimpleContainer(GUI_SIZE);
        this.viewer = viewer;
        this.state = state;

        for (int row = 0; row < ROWS; row++) {
            for (int col = 0; col < SLOTS_PER_ROW; col++) {
                this.addSlot(new DisplaySlot(this.gui, col + row * SLOTS_PER_ROW, 8 + col * 18, 18 + row * 18));
            }
        }
        this.addStandardInventorySlots(playerInventory, 8, 139);
        this.refresh();
    }

    public static boolean isOperator(Player player) {
        return player instanceof ServerPlayer serverPlayer && Commands.LEVEL_GAMEMASTERS.check(serverPlayer.permissions());
    }

    /** Opens the operator panel at page 1 of the craft list. */
    public static boolean open(ServerPlayer player) {
        if (!isOperator(player)) {
            return false;
        }
        return open(player, new State());
    }

    private static boolean open(ServerPlayer player, State state) {
        Component title = state.selectedOutput == null
                ? Component.literal("Recipe Unlocks")
                : Component.literal("Recipe Unlocks: " + truncate(state.selectedOutput, TITLE_OUTPUT_MAX));
        return player.openMenu(new ScreenProvider(title, state)).isPresent();
    }

    private record ScreenProvider(Component title, State state) implements MenuProvider {
        @Override
        public Component getDisplayName() {
            return this.title;
        }

        @Override
        public boolean shouldTriggerClientSideContainerClosingOnOpen() {
            return false;
        }

        @Override
        public AbstractContainerMenu createMenu(int containerId, Inventory playerInventory, Player player) {
            return new UnlocksMenu(containerId, playerInventory, (ServerPlayer) player, this.state);
        }
    }

    /** Repopulates every GUI slot from the current server state and navigation state. */
    public void refresh() {
        for (int i = 0; i < GUI_SIZE; i++) {
            this.gui.setItem(i, ItemStack.EMPTY);
        }
        this.visibleEntries.clear();
        this.visiblePlayers.clear();

        if (this.state.selectedOutput == null) {
            this.renderCraftsScreen();
        } else {
            UnlockIndex.Entry selected = this.findSelectedEntry();
            if (selected == null) {
                this.state.selectedOutput = null;
                this.renderCraftsScreen();
            } else {
                this.renderPlayersScreen(selected);
            }
        }
    }

    private void renderCraftsScreen() {
        MinecraftServer server = this.viewer.level().getServer();
        UnlockIndex index = UnlockManager.index(server);
        List<UnlockIndex.Entry> allEntries = index.entries();
        List<UnlockIndex.Entry> filtered = new ArrayList<>();
        List<UnlockManager.EntrySummary> summaries = new ArrayList<>();
        for (UnlockIndex.Entry entry : allEntries) {
            UnlockManager.EntrySummary summary = UnlockManager.entrySummary(server, entry);
            boolean keep = switch (this.state.craftFilter) {
                case ALL -> true;
                case UNLOCKED_BY_ANY -> summary.unlocked() > 0;
                case UNLOCKED_BY_NONE -> summary.unlocked() == 0;
            };
            if (keep) {
                filtered.add(entry);
                summaries.add(summary);
            }
        }

        this.totalPages = Math.max(1, (filtered.size() + CONTENT_SIZE - 1) / CONTENT_SIZE);
        this.state.craftPage = Math.clamp(this.state.craftPage, 0, this.totalPages - 1);

        if (filtered.isEmpty()) {
            ModConfig config = UnlockManager.config();
            String reason = !config.templates() && !config.rules().isEmpty()
                    ? "Правила выключены (template_unlocks = false)"
                    : allEntries.isEmpty() ? "Действующих правил нет" : "По фильтру правил нет";
            this.gui.setItem(EMPTY_INFO_SLOT, namedIcon(new ItemStack(Items.PAPER),
                    text(reason, ChatFormatting.YELLOW), List.of()));
        } else {
            int start = this.state.craftPage * CONTENT_SIZE;
            int end = Math.min(start + CONTENT_SIZE, filtered.size());
            for (int i = start; i < end; i++) {
                UnlockIndex.Entry entry = filtered.get(i);
                UnlockManager.EntrySummary summary = summaries.get(i);
                this.visibleEntries.add(entry);
                this.gui.setItem(i - start, buildCraftIcon(entry, summary, true));
            }
        }

        this.fillBottomBar(this.state.craftPage);
        this.gui.setItem(SLOT_FILTER, namedIcon(new ItemStack(Items.HOPPER),
                text("Фильтр: " + this.state.craftFilter.label(), ChatFormatting.AQUA),
                List.of(text("ЛКМ — переключить", ChatFormatting.DARK_GRAY))));
        this.gui.setItem(SLOT_CLOSE, closeButton());
        this.gui.setItem(SLOT_RELOAD, reloadButton(allEntries.size()));
    }

    private void renderPlayersScreen(UnlockIndex.Entry entry) {
        MinecraftServer server = this.viewer.level().getServer();
        List<UnlockManager.PlayerStatus> statuses = UnlockManager.playerStatuses(server, entry, this.state.onlineOnly);
        UnlockManager.EntrySummary summary = UnlockManager.entrySummary(server, entry);

        this.totalPages = Math.max(1, (statuses.size() + CONTENT_SIZE - 1) / CONTENT_SIZE);
        this.state.playerPage = Math.clamp(this.state.playerPage, 0, this.totalPages - 1);

        if (statuses.isEmpty()) {
            this.gui.setItem(EMPTY_INFO_SLOT, namedIcon(new ItemStack(Items.PAPER),
                    text("Игроков нет", ChatFormatting.YELLOW), List.of()));
        } else {
            int start = this.state.playerPage * CONTENT_SIZE;
            int end = Math.min(start + CONTENT_SIZE, statuses.size());
            for (int i = start; i < end; i++) {
                UnlockManager.PlayerStatus status = statuses.get(i);
                this.visiblePlayers.add(status);
                this.gui.setItem(i - start, buildPlayerHead(server, status));
            }
        }

        this.fillBottomBar(this.state.playerPage);
        this.gui.setItem(SLOT_INFO, buildCraftIcon(entry, summary, false));
        this.gui.setItem(SLOT_FILTER, namedIcon(new ItemStack(Items.HOPPER),
                text(this.state.onlineOnly ? "Игроки: Только онлайн" : "Игроки: Все", ChatFormatting.AQUA),
                List.of(text("ЛКМ — переключить", ChatFormatting.DARK_GRAY))));
        this.gui.setItem(SLOT_BACK, namedIcon(new ItemStack(Items.ARROW),
                text("Назад к крафтам", ChatFormatting.YELLOW),
                List.of(text("Вернуться к списку", ChatFormatting.DARK_GRAY))));
        this.gui.setItem(SLOT_CLOSE, closeButton());
        this.gui.setItem(SLOT_RELOAD, reloadButton(UnlockManager.index(server).entries().size()));
    }

    private void fillBottomBar(int currentPage) {
        ItemStack pane = fillerPane();
        for (int slot = CONTENT_SIZE; slot < GUI_SIZE; slot++) {
            this.gui.setItem(slot, pane.copy());
        }
        if (currentPage > 0) {
            this.gui.setItem(SLOT_PREV, namedIcon(new ItemStack(Items.ARROW),
                    text("« Стр. " + currentPage + "/" + this.totalPages, ChatFormatting.WHITE),
                    List.of(text("Текущая: " + (currentPage + 1) + "/" + this.totalPages, ChatFormatting.DARK_GRAY))));
        }
        if (currentPage + 1 < this.totalPages) {
            this.gui.setItem(SLOT_NEXT, namedIcon(new ItemStack(Items.ARROW),
                    text("Стр. " + (currentPage + 2) + "/" + this.totalPages + " »", ChatFormatting.WHITE),
                    List.of(text("Текущая: " + (currentPage + 1) + "/" + this.totalPages, ChatFormatting.DARK_GRAY))));
        }
    }

    private static ItemStack buildCraftIcon(UnlockIndex.Entry entry, UnlockManager.EntrySummary summary, boolean clickableHint) {
        ItemStack stack = entry.iconStack();
        stack.set(DataComponents.TOOLTIP_DISPLAY, CLEAN_ICON_TOOLTIP);
        if (summary.unlocked() > 0) {
            stack.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        List<Component> lore = new ArrayList<>();
        for (String line : wrap(entry.expr().describe(null), LORE_WRAP_WIDTH)) {
            lore.add(text(line, ChatFormatting.GRAY));
        }
        ChatFormatting countColor = summary.unlocked() > 0 ? ChatFormatting.GREEN : ChatFormatting.YELLOW;
        lore.add(text("Открыли: " + summary.unlocked() + "/" + summary.total(), countColor));
        if (clickableHint) {
            lore.add(text("ЛКМ — прогресс игроков", ChatFormatting.DARK_GRAY));
        }
        stack.set(DataComponents.CUSTOM_NAME, text(entry.output(), ChatFormatting.GOLD));
        stack.set(DataComponents.LORE, new ItemLore(lore));
        return stack;
    }

    private static ItemStack buildPlayerHead(MinecraftServer server, UnlockManager.PlayerStatus status) {
        ItemStack head = new ItemStack(Items.PLAYER_HEAD);
        ServerPlayer online = server.getPlayerList().getPlayer(status.id());
        ResolvableProfile profile = online != null
                ? ResolvableProfile.createResolved(online.getGameProfile())
                : isValidProfileName(status.name())
                        ? ResolvableProfile.createUnresolved(status.name())
                        : ResolvableProfile.createUnresolved(status.id());
        head.set(DataComponents.PROFILE, profile);
        if (status.unlocked()) {
            head.set(DataComponents.ENCHANTMENT_GLINT_OVERRIDE, Boolean.TRUE);
        }
        ChatFormatting nameColor = status.unlocked() ? ChatFormatting.GREEN : status.online() ? ChatFormatting.WHITE : ChatFormatting.GRAY;
        MutableComponent title = text(status.name(), nameColor)
                .append(text(status.online() ? " [онлайн]" : " [офлайн]",
                        status.online() ? ChatFormatting.DARK_GREEN : ChatFormatting.DARK_GRAY));
        List<Component> lore = new ArrayList<>();
        if (status.unlocked()) {
            lore.add(text("Статус: открыт", ChatFormatting.GREEN));
        } else {
            lore.add(text("Статус: закрыт", ChatFormatting.RED));
            for (String line : wrap(status.progress(), LORE_WRAP_WIDTH)) {
                lore.add(text(line, ChatFormatting.GRAY));
            }
        }
        lore.add(text("ЛКМ — выдать | ПКМ — забрать", ChatFormatting.DARK_GRAY));
        head.set(DataComponents.CUSTOM_NAME, title);
        head.set(DataComponents.LORE, new ItemLore(lore));
        return head;
    }

    private static ItemStack closeButton() {
        return namedIcon(new ItemStack(Items.BARRIER), text("Закрыть", ChatFormatting.RED), List.of());
    }

    private static ItemStack reloadButton(int rulesCount) {
        return namedIcon(new ItemStack(Items.REPEATER),
                text("Reload конфига", ChatFormatting.GREEN),
                List.of(text("/unlocks reload", ChatFormatting.GRAY),
                        text("Правил: " + rulesCount, ChatFormatting.DARK_GRAY)));
    }

    private static ItemStack fillerPane() {
        ItemStack pane = new ItemStack(Items.STAINED_GLASS_PANE.gray());
        pane.set(DataComponents.TOOLTIP_DISPLAY, HIDE_ALL_TOOLTIP);
        return pane;
    }

    private static ItemStack namedIcon(ItemStack stack, Component name, List<Component> lore) {
        stack.set(DataComponents.TOOLTIP_DISPLAY, CLEAN_ICON_TOOLTIP);
        stack.set(DataComponents.CUSTOM_NAME, name);
        if (!lore.isEmpty()) {
            stack.set(DataComponents.LORE, new ItemLore(lore));
        }
        return stack;
    }

    private static MutableComponent text(String value, ChatFormatting color) {
        return Component.literal(value).withStyle(style -> style.withColor(color).withItalic(false));
    }

    private static TooltipDisplay cleanIconTooltip() {
        SequencedSet<DataComponentType<?>> hidden = new LinkedHashSet<>();
        hidden.add(DataComponents.ATTRIBUTE_MODIFIERS);
        hidden.add(DataComponents.ENCHANTMENTS);
        hidden.add(DataComponents.STORED_ENCHANTMENTS);
        hidden.add(DataComponents.POTION_CONTENTS);
        hidden.add(DataComponents.TRIM);
        hidden.add(DataComponents.INSTRUMENT);
        hidden.add(DataComponents.BANNER_PATTERNS);
        hidden.add(DataComponents.PROVIDES_BANNER_PATTERNS);
        hidden.add(DataComponents.PROVIDES_TRIM_MATERIAL);
        return new TooltipDisplay(false, hidden);
    }

    private static List<String> wrap(String text, int maxWidth) {
        if (text.length() <= maxWidth) {
            return List.of(text);
        }
        List<String> lines = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (String word : text.split(" ")) {
            if (!current.isEmpty() && current.length() + 1 + word.length() > maxWidth) {
                lines.add(current.toString());
                current.setLength(0);
            }
            if (!current.isEmpty()) {
                current.append(' ');
            }
            current.append(word);
        }
        if (!current.isEmpty()) {
            lines.add(current.toString());
        }
        return lines;
    }

    private static boolean isValidProfileName(String name) {
        if (name.isEmpty() || name.length() > 16) {
            return false;
        }
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            boolean ok = c >= 'a' && c <= 'z' || c >= 'A' && c <= 'Z' || c >= '0' && c <= '9' || c == '_';
            if (!ok) {
                return false;
            }
        }
        return true;
    }

    private static String truncate(String value, int maxLength) {
        return value.length() <= maxLength ? value : value.substring(0, maxLength - 1) + "…";
    }

    private UnlockIndex.@Nullable Entry findSelectedEntry() {
        if (this.state.selectedOutput == null) {
            return null;
        }
        for (UnlockIndex.Entry entry : UnlockManager.index(this.viewer.level().getServer()).entries()) {
            if (entry.output().equals(this.state.selectedOutput)) {
                return entry;
            }
        }
        return null;
    }

    public boolean isShowingPlayers() {
        return this.state.selectedOutput != null;
    }

    public int currentPage() {
        return this.state.selectedOutput == null ? this.state.craftPage : this.state.playerPage;
    }

    @Override
    public void clicked(int slotId, int button, ContainerInput input, Player player) {
        // Never delegate to super.clicked: no item may ever be picked up, swapped, dropped or dragged.
        if (input == ContainerInput.SWAP && button == Inventory.SLOT_OFFHAND && player instanceof ServerPlayer sp && sp.connection != null) {
            sp.connection.send(new ClientboundContainerSetSlotPacket(
                    InventoryMenu.CONTAINER_ID,
                    sp.inventoryMenu.incrementStateId(),
                    InventoryMenu.SHIELD_SLOT,
                    sp.getOffhandItem().copy()));
        }
        if (!isOperator(player) || slotId < 0 || slotId >= GUI_SIZE || input != ContainerInput.PICKUP) {
            return;
        }
        if (button != 0 && button != 1) {
            return;
        }

        if (this.state.selectedOutput == null) {
            this.handleCraftsClick(slotId, button);
        } else {
            this.handlePlayersClick(slotId, button);
        }
    }

    private void handleCraftsClick(int slotId, int button) {
        if (button != 0) {
            return;
        }
        if (slotId < CONTENT_SIZE) {
            if (slotId < this.visibleEntries.size()) {
                String output = this.visibleEntries.get(slotId).output();
                boolean stillExists = UnlockManager.index(this.viewer.level().getServer()).entries().stream()
                        .anyMatch(e -> e.output().equals(output));
                if (stillExists) {
                    this.state.selectedOutput = output;
                    this.state.playerPage = 0;
                    open(this.viewer, this.state);
                } else {
                    this.refresh();
                }
            }
            return;
        }
        switch (slotId) {
            case SLOT_PREV -> {
                if (this.state.craftPage > 0) {
                    this.state.craftPage--;
                    this.refresh();
                }
            }
            case SLOT_NEXT -> {
                if (this.state.craftPage + 1 < this.totalPages) {
                    this.state.craftPage++;
                    this.refresh();
                }
            }
            case SLOT_FILTER -> {
                this.state.craftFilter = this.state.craftFilter.next();
                this.state.craftPage = 0;
                this.refresh();
            }
            case SLOT_CLOSE -> this.viewer.closeContainer();
            case SLOT_RELOAD -> this.reloadConfig();
            default -> {}
        }
    }

    private void handlePlayersClick(int slotId, int button) {
        if (slotId < CONTENT_SIZE) {
            UnlockIndex.Entry entry = this.findSelectedEntry();
            if (entry == null) {
                this.state.selectedOutput = null;
                open(this.viewer, this.state);
                return;
            }
            if (slotId < this.visiblePlayers.size()) {
                UnlockManager.PlayerStatus target = this.visiblePlayers.get(slotId);
                MinecraftServer server = this.viewer.level().getServer();
                if (button == 0) {
                    UnlockManager.giveEntry(server, target.id(), entry);
                } else {
                    UnlockManager.takeEntry(server, target.id(), entry);
                }
                this.refresh();
            }
            return;
        }
        if (button != 0) {
            return;
        }
        switch (slotId) {
            case SLOT_PREV -> {
                if (this.state.playerPage > 0) {
                    this.state.playerPage--;
                    this.refresh();
                }
            }
            case SLOT_NEXT -> {
                if (this.state.playerPage + 1 < this.totalPages) {
                    this.state.playerPage++;
                    this.refresh();
                }
            }
            case SLOT_FILTER -> {
                this.state.onlineOnly = !this.state.onlineOnly;
                this.state.playerPage = 0;
                this.refresh();
            }
            case SLOT_BACK -> {
                this.state.selectedOutput = null;
                open(this.viewer, this.state);
            }
            case SLOT_CLOSE -> this.viewer.closeContainer();
            case SLOT_RELOAD -> this.reloadConfig();
            default -> {}
        }
    }

    private void reloadConfig() {
        MinecraftServer server = this.viewer.level().getServer();
        UnlockManager.LoadResult result = UnlockManager.loadConfig(server, false);
        UnlocksCommand.reportReload(this.viewer.createCommandSourceStack(), result);
        if (this.state.selectedOutput != null && this.findSelectedEntry() == null) {
            this.state.selectedOutput = null;
            open(this.viewer, this.state);
        } else {
            this.refresh();
        }
    }

    @Override
    public ItemStack quickMoveStack(Player player, int index) {
        return ItemStack.EMPTY;
    }

    @Override
    public boolean canTakeItemForPickAll(ItemStack stack, Slot slot) {
        return false;
    }

    @Override
    public boolean canDragTo(Slot slot) {
        return false;
    }

    @Override
    public boolean stillValid(Player player) {
        return isOperator(player);
    }

    /** A GUI display slot that rejects all placement, extraction and modification. */
    private static final class DisplaySlot extends Slot {
        DisplaySlot(Container container, int slot, int x, int y) {
            super(container, slot, x, y);
        }

        @Override
        public boolean mayPlace(ItemStack stack) {
            return false;
        }

        @Override
        public boolean mayPickup(Player player) {
            return false;
        }

        @Override
        public boolean allowModification(Player player) {
            return false;
        }

        @Override
        public Optional<ItemStack> tryRemove(int count, int decrement, Player player) {
            return Optional.empty();
        }

        @Override
        public ItemStack safeTake(int count, int decrement, Player player) {
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack safeInsert(ItemStack stack, int increment) {
            return stack;
        }
    }
}
