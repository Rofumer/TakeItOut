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
     * Must be called right before a request is sent that makes the server put the taken item into the
     * main hand. If the selected hotbar slot is protected (config {@link TakeItOutConfigs#PROTECTED_HOTBAR_SLOTS}),
     * another hotbar slot is selected. The new selection is sent to the server immediately, so it arrives
     * before the request.
     *
     * @return {@code false} if every usable hotbar slot is protected; the caller must then not send the request.
     */
    public static boolean ensureUnprotectedSelectedSlot(Minecraft mc) {
        if (mc == null || mc.player == null) {
            return true;
        }

        LocalPlayer player = mc.player;
        Inventory inventory = player.getInventory();
        if (!isProtectedHotbarSlot(inventory.getSelectedSlot())) {
            return true;
        }

        int target = findAllowedHotbarSlot(inventory);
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
    private static int findAllowedHotbarSlot(Inventory inventory) {
        int blockSlot = -1;
        int anySlot = -1;

        for (int i = 0; i < HOTBAR_SIZE; i++) {
            if (isProtectedHotbarSlot(i)) {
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
