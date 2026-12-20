package net.maxbel.takeitout.client;

import fi.dy.masa.malilib.config.IConfigBase;
import fi.dy.masa.malilib.config.options.ConfigBoolean;
import fi.dy.masa.malilib.config.options.ConfigColor;
import fi.dy.masa.malilib.config.options.ConfigString;

import java.util.ArrayList;
import java.util.List;

public final class TakeItOutConfigs {
    public static final ConfigColor CONTAINER_SOURCE_OUTLINE_COLOR = new ConfigColor(
            "containerSourceOutlineColor",
            "#FF22C55E"
    );

    public static final ConfigBoolean BOX_SELECT_CREATES_NEW_GROUP = new ConfigBoolean(
            "boxSelectCreatesNewGroup",
            false
    );

    public static final ConfigBoolean RETURN_TO_CONTAINER_WHEN_FULL = new ConfigBoolean(
            "returnToContainerWhenFull",
            false
    );

    public static final ConfigBoolean REFILL_FIREWORKS = new ConfigBoolean(
            "refillFireworks",
            true
    );

    public static final ConfigBoolean EASY_PLACE_REQUIRES_AUTO_TAKE_OUT = new ConfigBoolean(
            "easyPlaceRequiresAutoTakeOut",
            false
    );

    public static final ConfigString PROTECTED_HOTBAR_SLOTS = new ConfigString(
            "protectedHotbarSlots",
            ""
    );

    public static final ConfigString IGNORED_HELD_ITEMS = new ConfigString(
            "ignoredHeldItems",
            ""
    );

    // Everything in this list is what TakeItOutConfigHandler reads and writes, so a config that is not
    // here silently loses its value on restart.
    public static final List<IConfigBase> GENERIC_LIST = List.of(
            CONTAINER_SOURCE_OUTLINE_COLOR,
            BOX_SELECT_CREATES_NEW_GROUP,
            RETURN_TO_CONTAINER_WHEN_FULL,
            REFILL_FIREWORKS,
            EASY_PLACE_REQUIRES_AUTO_TAKE_OUT,
            PROTECTED_HOTBAR_SLOTS,
            IGNORED_HELD_ITEMS
    );

    public static final List<IConfigBase> SETTINGS_LIST;

    static {
        CONTAINER_SOURCE_OUTLINE_COLOR.setPrettyName("Container Source Outline Color");
        CONTAINER_SOURCE_OUTLINE_COLOR.setTranslatedName("Container Source Outline Color");
        CONTAINER_SOURCE_OUTLINE_COLOR.setComment("Color of the outline rendered around linked world containers.");

        BOX_SELECT_CREATES_NEW_GROUP.setPrettyName("Box Select Creates New Group");
        BOX_SELECT_CREATES_NEW_GROUP.setTranslatedName("Box Select Creates New Group");
        BOX_SELECT_CREATES_NEW_GROUP.setComment("When enabled, box-selecting a region creates a new group instead of adding to the current one.");

        RETURN_TO_CONTAINER_WHEN_FULL.setPrettyName("Return To Container When Full");
        RETURN_TO_CONTAINER_WHEN_FULL.setTranslatedName("Return To Container When Full");
        RETURN_TO_CONTAINER_WHEN_FULL.setComment("When the inventory is full, send the oldest previously taken material back to the container it came from to free a slot. Requires a server running the same TakeItOut version.");

        REFILL_FIREWORKS.setPrettyName("Refill Fireworks");
        REFILL_FIREWORKS.setTranslatedName("Refill Fireworks");
        REFILL_FIREWORKS.setComment("When the last firework rocket in a hand is used, refill that hand from the inventory, a shulker box or a linked container. Works for the off hand too. Requires Auto Take Out.");

        EASY_PLACE_REQUIRES_AUTO_TAKE_OUT.setPrettyName("Easy Place Requires Auto Take Out");
        EASY_PLACE_REQUIRES_AUTO_TAKE_OUT.setTranslatedName("Easy Place Requires Auto Take Out");
        EASY_PLACE_REQUIRES_AUTO_TAKE_OUT.setComment("When enabled, Litematica Easy Place and schematic pick-block only pull items from shulkers and linked containers while Auto Take Out is ON.");

        PROTECTED_HOTBAR_SLOTS.setPrettyName("Protected Hotbar Slots");
        PROTECTED_HOTBAR_SLOTS.setTranslatedName("Protected Hotbar Slots");
        PROTECTED_HOTBAR_SLOTS.setComment("Comma-separated hotbar slots (1-9), e.g. \"1,3,9\". A taken item never replaces the item in a protected slot: if a protected slot is selected, TakeItOut switches to another hotbar slot first. Empty = all slots allowed. Firework and Tweakeroo restocking of the same item are not affected. Note: when the inventory is full, a block lying in a protected slot may still be stashed into a shulker box (hotbar blocks are stashed last).");

        IGNORED_HELD_ITEMS.setPrettyName("Ignored Held Items");
        IGNORED_HELD_ITEMS.setTranslatedName("Ignored Held Items");
        IGNORED_HELD_ITEMS.setComment("Comma-separated item IDs. While one of these is in the main hand, a right-click in a schematic (Auto Take Out without Easy Place) does not swap in the schematic block, so the item is used normally. Example: \"minecraft:minecart,minecraft:hopper_minecart\". The \"minecraft:\" prefix may be omitted.");

        List<IConfigBase> settings = new ArrayList<>();
        settings.addAll(GENERIC_LIST);
        settings.addAll(TakeItOutHotkeys.HOTKEY_LIST);
        SETTINGS_LIST = List.copyOf(settings);
    }

    private TakeItOutConfigs() {
    }

    public static boolean isEasyPlaceTakeOutEnabled() {
        return TakeitoutClient.AUTOTAKEOUT || !EASY_PLACE_REQUIRES_AUTO_TAKE_OUT.getBooleanValue();
    }

    public static void initCallbacks() {
        CONTAINER_SOURCE_OUTLINE_COLOR.setValueChangeCallback(config ->
                TakeitoutClient.setContainerSourceOutlineColor(config.getIntegerValue())
        );
    }
}
