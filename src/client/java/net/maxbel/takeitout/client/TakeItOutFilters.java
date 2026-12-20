package net.maxbel.takeitout.client;

import net.minecraft.client.Minecraft;
import net.minecraft.client.player.LocalPlayer;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.network.chat.Component;
import net.minecraft.network.protocol.game.ServerboundSetCarriedItemPacket;
import net.minecraft.world.entity.player.Inventory;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;

import java.util.HashSet;
import java.util.Locale;
import java.util.Set;

/**
 * Client-side filters configured by the user:
 * <ul>
 *     <li>{@link TakeItOutConfigs#PROTECTED_HOTBAR_SLOTS}: hotbar slots a taken item must never be put into.</li>
 *     <li>{@link TakeItOutConfigs#IGNORED_HELD_ITEMS}: held items for which a right-click must not trigger a schematic pick.</li>
 * </ul>
 * The config strings are parsed lazily and cached by their raw value, so edits in the GUI and values
 * loaded from disk are both picked up without needing a change callback.
 */
public final class TakeItOutFilters {
    private static final int HOTBAR_SIZE = 9;

    private static String cachedSlotsRaw = null;
    private static boolean[] cachedProtectedSlots = new boolean[HOTBAR_SIZE];

    private static String cachedItemsRaw = null;
    private static Set<String> cachedIgnoredItems = Set.of();

    private TakeItOutFilters() {
    }

    // ---------------------------------------------------------------- protected hotbar slots

    /** @param slot zero-based hotbar slot (0-8) */
    public static boolean isProtectedHotbarSlot(int slot) {
        if (slot < 0 || slot >= HOTBAR_SIZE) {
            return false;
        }
        return getProtectedSlots()[slot];
    }

    private static boolean[] getProtectedSlots() {
        String raw = TakeItOutConfigs.PROTECTED_HOTBAR_SLOTS.getStringValue();
        if (raw == null) {
            raw = "";
        }
        if (!raw.equals(cachedSlotsRaw)) {
            boolean[] parsed = new boolean[HOTBAR_SIZE];
            for (String part : raw.split("[,;\\s]+")) {
                if (part.isBlank()) {
                    continue;
                }
                try {
                    int humanSlot = Integer.parseInt(part.trim());
                    if (humanSlot >= 1 && humanSlot <= HOTBAR_SIZE) {
                        parsed[humanSlot - 1] = true;
                    }
                } catch (NumberFormatException ignored) {
                }
            }
            cachedProtectedSlots = parsed;
            cachedSlotsRaw = raw;
        }
        return cachedProtectedSlots;
    }

    /**
     * Same as {@link #ensureSafeSelectedSlot(Minecraft, int)} for requests that don't take from a shulker box
     * in the player's inventory (world containers, UI).
     */
    public static boolean ensureUnprotectedSelectedSlot(Minecraft mc) {
        return ensureSafeSelectedSlot(mc, -1);
    }

    /**
     * Must be called right before a request is sent that makes the server put the taken item into the
     * main hand. Selects another hotbar slot if the selected one
     * <ul>
     *     <li>is protected (config {@link TakeItOutConfigs#PROTECTED_HOTBAR_SLOTS}), or</li>
     *     <li>holds the shulker box the item is taken from ({@code sourceShulkerSlot}); the server rejects
     *     taking from the box held in the main hand.</li>
     * </ul>
     * The new selection is sent to the server immediately, so it arrives before the request.
     *
     * @param sourceShulkerSlot inventory slot of the source shulker box, or -1 if there is none
     * @return {@code false} if no suitable hotbar slot exists; the caller must then not send the request.
     */
    public static boolean ensureSafeSelectedSlot(Minecraft mc, int sourceShulkerSlot) {
        if (mc == null || mc.player == null) {
            return true;
        }

        LocalPlayer player = mc.player;
        Inventory inventory = player.getInventory();
        int selected = inventory.getSelectedSlot();
        if (!isProtectedHotbarSlot(selected) && selected != sourceShulkerSlot) {
            return true;
        }

        int target = findAllowedHotbarSlot(inventory, sourceShulkerSlot);
        if (target == -1) {
            player.sendOverlayMessage(Component.translatable("takeitout.msg.no_free_hotbar_slot"));
            return false;
        }

        inventory.setSelectedSlot(target);
        if (mc.getConnection() != null) {
            // Sent immediately (instead of waiting for the next tick) so it arrives before the take request.
            mc.getConnection().send(new ServerboundSetCarriedItemPacket(target));
        }
        return true;
    }

    /** Preference: empty slot, then a slot holding a normal block, then any other unprotected slot. */
    private static int findAllowedHotbarSlot(Inventory inventory, int excludedSlot) {
        int blockSlot = -1;
        int anySlot = -1;

        for (int i = 0; i < HOTBAR_SIZE; i++) {
            if (i == excludedSlot || isProtectedHotbarSlot(i)) {
                continue;
            }

            ItemStack stack = inventory.getItem(i);
            if (stack.isEmpty()) {
                return i;
            }

            if (blockSlot == -1
                    && stack.getItem() instanceof BlockItem blockItem
                    && !(blockItem.getBlock() instanceof ShulkerBoxBlock)
                    && !(blockItem.getBlock() instanceof EnderChestBlock)) {
                blockSlot = i;
            }

            if (anySlot == -1 && !Util.isShulkerItem(stack)) {
                anySlot = i;
            }
        }

        return blockSlot != -1 ? blockSlot : anySlot;
    }

    // ---------------------------------------------------------------- ignored held items

    public static boolean isIgnoredHeldItem(ItemStack stack) {
        if (stack == null || stack.isEmpty()) {
            return false;
        }

        Set<String> ignored = getIgnoredItems();
        if (ignored.isEmpty()) {
            return false;
        }

        return ignored.contains(BuiltInRegistries.ITEM.getKey(stack.getItem()).toString());
    }

    private static Set<String> getIgnoredItems() {
        String raw = TakeItOutConfigs.IGNORED_HELD_ITEMS.getStringValue();
        if (raw == null) {
            raw = "";
        }
        if (!raw.equals(cachedItemsRaw)) {
            Set<String> parsed = new HashSet<>();
            for (String part : raw.split("[,;\\s]+")) {
                String id = part.trim().toLowerCase(Locale.ROOT);
                if (id.isEmpty()) {
                    continue;
                }
                parsed.add(id.contains(":") ? id : "minecraft:" + id);
            }
            cachedIgnoredItems = Set.copyOf(parsed);
            cachedItemsRaw = raw;
        }
        return cachedIgnoredItems;
    }
}
