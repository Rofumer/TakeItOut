package net.maxbel.takeitout.client;

import fi.dy.masa.malilib.config.IConfigBase;
import fi.dy.masa.malilib.config.options.ConfigBoolean;
import fi.dy.masa.malilib.config.options.ConfigColor;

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
            true
    );

    // Everything in this list is what TakeItOutConfigHandler reads and writes, so a config that is not
    // here silently loses its value on restart.
    public static final List<IConfigBase> GENERIC_LIST = List.of(
            CONTAINER_SOURCE_OUTLINE_COLOR,
            BOX_SELECT_CREATES_NEW_GROUP,
            RETURN_TO_CONTAINER_WHEN_FULL,
            REFILL_FIREWORKS,
            EASY_PLACE_REQUIRES_AUTO_TAKE_OUT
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
        EASY_PLACE_REQUIRES_AUTO_TAKE_OUT.setComment("When enabled, Litematica Easy Place and schematic pick-block only pull items from shulkers and linked containers while Auto Take Out is ON. Disable to restore the pre-1.2.1 behavior.");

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
