package net.maxbel.takeitout.client;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.config.Hotkeys;
import fi.dy.masa.litematica.materials.MaterialCache;
import fi.dy.masa.malilib.util.InventoryUtils;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.state.BlockState;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * Manages the client-side wait state for Litematica Easy Place when TakeItOut
 * requests a missing build item asynchronously from a shulker box or linked world container.
 */
public final class EasyPlaceWaitState {
    private static final Logger LOGGER = LoggerFactory.getLogger("TakeItOut");

    private static int waitTicks = 0;
    private static boolean waitingForItem = false;
    private static BlockState waitingState = null;
    private static int retryCount = 0;
    private static int expectedWaitTicks = 40;
    private static long requestTsMs = 0L;
    private static BlockPos lastEasyPlacePos = null;
    private static BlockState lastEasyPlaceTargetState = null;
    private static boolean autoPlaceRetryInProgress = false;
    private static boolean autoPlaceRetriedForCurrentWait = false;

    private EasyPlaceWaitState() {
    }

    public static boolean isWaiting() {
        return waitingForItem;
    }

    public static BlockState getWaitingState() {
        return waitingState;
    }

    public static int getWaitTicks() {
        return waitTicks;
    }

    public static int getRetryCount() {
        return retryCount;
    }

    public static void setRetryCount(int count) {
        retryCount = count;
    }

    public static int getExpectedWaitTicks() {
        return expectedWaitTicks;
    }

    public static long getRequestTsMs() {
        return requestTsMs;
    }

    public static BlockPos getLastEasyPlacePos() {
        return lastEasyPlacePos;
    }

    public static BlockState getLastEasyPlaceTargetState() {
        return lastEasyPlaceTargetState;
    }

    public static void setLastEasyPlaceTarget(BlockPos pos, BlockState targetState) {
        lastEasyPlacePos = pos != null ? pos.immutable() : null;
        lastEasyPlaceTargetState = targetState;
    }

    public static void clearLastEasyPlaceTarget() {
        lastEasyPlacePos = null;
        lastEasyPlaceTargetState = null;
    }

    public static boolean isAutoPlaceRetryInProgress() {
        return autoPlaceRetryInProgress;
    }

    public static void setAutoPlaceRetryInProgress(boolean inProgress) {
        autoPlaceRetryInProgress = inProgress;
    }

    public static boolean hasAutoPlaceRetriedForCurrentWait() {
        return autoPlaceRetriedForCurrentWait;
    }

    public static void setAutoPlaceRetriedForCurrentWait(boolean retried) {
        autoPlaceRetriedForCurrentWait = retried;
    }

    /**
     * Determines whether Easy Place should enter the waiting state and suppress the current placement.
     * Wait state must only be entered if the item is still missing from the player's hand AND an
     * asynchronous item fetch (from a shulker box or linked container) is actually pending.
     */
    public static boolean shouldStartWait(boolean hasItemInHand, boolean asyncRequestPending) {
        return !hasItemInHand && asyncRequestPending;
    }

    public static void startWait(BlockState state, int expectedTicks, long nowMs) {
        waitingForItem = true;
        waitingState = state;
        waitTicks = 0;
        retryCount = 0;
        expectedWaitTicks = Math.max(20, Math.min(expectedTicks, 200));
        requestTsMs = nowMs;
        autoPlaceRetriedForCurrentWait = false;
        LOGGER.debug("[RMB_FLOW] waiting started: state={}, expectedWaitTicks={}", state, expectedWaitTicks);
    }

    public static int incrementWaitTicks() {
        return ++waitTicks;
    }

    public static long getWallClockTimeoutMs() {
        return expectedWaitTicks * 50L * 3L;
    }

    public static int getHardTimeoutTicks() {
        return expectedWaitTicks + Math.max(10, expectedWaitTicks / 2);
    }

    public static boolean isWallClockTimedOut(long nowMs) {
        return waitingForItem && requestTsMs > 0L && (nowMs - requestTsMs) > getWallClockTimeoutMs();
    }

    public static boolean isTickTimedOut() {
        return waitingForItem && waitTicks >= getHardTimeoutTicks();
    }

    public static void reset(String reason) {
        // The requested item arrived: clear the in-flight marker right away. Otherwise, when the item is
        // placed in the same tick it arrives, END_CLIENT_TICK never sees it in the inventory, awaitingStack
        // stays set for up to 70 ticks and every new request for the same item is skipped as a duplicate.
        if ("item_ready_on_intercept".equals(reason)
                || "item_arrived_in_hand".equals(reason)
                || "item_arrived_while_idle".equals(reason)) {
            TakeitoutClient.awaitingStack = ItemStack.EMPTY;
        }
        if (waitingForItem || waitingState != null) {
            long elapsedMs = requestTsMs > 0L ? Math.max(0L, System.currentTimeMillis() - requestTsMs) : 0L;
            LOGGER.debug(
                    "[RMB_FLOW] EasyPlace wait state reset: reason={}, waitingState={}, waitedTicks={}, retries={}, elapsedMs={}",
                    reason,
                    waitingState,
                    waitTicks,
                    retryCount,
                    elapsedMs
            );
        }
        waitingForItem = false;
        waitingState = null;
        waitTicks = 0;
        retryCount = 0;
        requestTsMs = 0L;
        autoPlaceRetriedForCurrentWait = false;
    }

    /**
     * Called every client tick from {@link TakeitoutClient} so that pending wait state is
     * cleaned up promptly even when {@code WorldUtils.easyPlaceOnUseTick} is not firing
     * (e.g. when Easy Place is disabled, Auto Take Out is turned off, or the use key is released).
     */
    public static void tickClient(Minecraft client, boolean litematicaLoaded) {
        if (!waitingForItem && waitingState == null) {
            return;
        }

        if (!litematicaLoaded) {
            reset("litematica_not_loaded");
            return;
        }

        if (client == null || client.player == null || client.level == null) {
            reset("client_or_world_null");
            clearLastEasyPlaceTarget();
            return;
        }

        if (!TakeItOutConfigs.isEasyPlaceTakeOutEnabled()) {
            reset("autotakeout_disabled");
            return;
        }

        if (!Configs.Generic.EASY_PLACE_MODE.getBooleanValue()) {
            reset("easy_place_disabled");
            return;
        }

        if (waitingState == null) {
            reset("waiting_state_null");
            return;
        }

        long nowMs = System.currentTimeMillis();
        if (isWallClockTimedOut(nowMs)) {
            reset("wall_clock_timeout");
            return;
        }

        ItemStack required = MaterialCache.getInstance().getRequiredBuildItemForState(waitingState);
        if (required.isEmpty()) {
            reset("empty_required_item");
            return;
        }

        if (WorldContainerSources.consumeFailedResponse(required.copyWithCount(1))) {
            reset("world_container_request_failed");
            return;
        }

        int inventorySlot = InventoryUtils.findSlotWithItem(client.player.containerMenu, required, true);
        ItemStack inHand = client.player.getMainHandItem();
        if (!inHand.is(required.getItem()) && inventorySlot != -1) {
            InventoryUtils.swapItemToMainHand(required, client);
            inHand = client.player.getMainHandItem();
        }

        boolean activationHeld = Hotkeys.EASY_PLACE_ACTIVATION.getKeybind().isKeybindHeld();
        if (inHand.is(required.getItem()) && !activationHeld) {
            reset("item_arrived_while_idle");
            return;
        }

        boolean asyncPending = !TakeitoutClient.awaitingStack.isEmpty()
                && TakeitoutClient.awaitingStack.is(required.getItem());
        if (!asyncPending && inventorySlot == -1 && !activationHeld) {
            reset("no_async_request_and_key_released");
        }
    }
}
