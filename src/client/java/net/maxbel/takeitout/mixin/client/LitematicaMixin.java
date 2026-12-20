package net.maxbel.takeitout.mixin.client;

import fi.dy.masa.litematica.config.Configs;
import fi.dy.masa.litematica.config.Hotkeys;
import fi.dy.masa.litematica.materials.MaterialCache;
import fi.dy.masa.litematica.util.EntityUtils;
import fi.dy.masa.litematica.util.RayTraceUtils;
import fi.dy.masa.litematica.util.WorldUtils;
import fi.dy.masa.litematica.world.SchematicWorldHandler;
import fi.dy.masa.litematica.world.WorldSchematic;
import fi.dy.masa.malilib.util.InventoryUtils;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.maxbel.takeitout.Takeitout;
import net.maxbel.takeitout.client.EasyPlaceWaitState;
import net.maxbel.takeitout.client.TakeItOutConfigs;
import net.maxbel.takeitout.client.TakeItOutFilters;
import net.maxbel.takeitout.client.TakeitoutClient;
import net.maxbel.takeitout.client.WorldContainerSources;
import net.minecraft.client.Minecraft;
import net.minecraft.core.BlockPos;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionResult;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.block.FenceBlock;
import net.minecraft.world.level.block.MushroomBlock;
import net.minecraft.world.level.block.RedstoneWireBlock;
import net.minecraft.world.level.block.SlabBlock;
import net.minecraft.world.level.block.WallBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.block.state.properties.Property;
import net.minecraft.world.level.block.state.properties.SlabType;
import net.minecraft.world.phys.BlockHitResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.ModifyArg;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

import java.util.Set;

import static fi.dy.masa.litematica.util.WorldUtils.getValidBlockRange;
import static net.maxbel.takeitout.client.ItemStackInventory.getInventoryFromShulker;
import static net.maxbel.takeitout.client.Util.getShulkerWithStack;
import static net.maxbel.takeitout.client.Util.getSlotWithStack;

@Mixin(value = WorldUtils.class, remap = false)
public class LitematicaMixin {

    @Unique
    private static final Logger LOGGER = LoggerFactory.getLogger("TakeItOut");
    @Unique
    private static final Set<String> PLACE_STATE_IGNORED_PROPERTIES = Set.of("lit", "powered", "open");
    @Unique
    private static final Set<String> FENCE_WALL_IGNORED_PROPERTIES = Set.of("north", "south", "east", "west", "up");
    @Unique
    private static final Set<String> MUSHROOM_BLOCK_IGNORED_PROPERTIES = Set.of("north", "south", "east", "west", "up", "down");
    @Unique
    private static final Set<String> REDSTONE_WIRE_IGNORED_PROPERTIES = Set.of("north", "south", "east", "west", "power");

    @Unique
    private static int computeExpectedWaitTicks(Minecraft mc) {
        int pingMs = 0;
        try {
            if (mc != null && mc.getConnection() != null && mc.player != null) {
                var entry = mc.getConnection().getPlayerInfo(mc.player.getUUID());
                if (entry != null) {
                    pingMs = entry.getLatency();
                }
            }
        } catch (Throwable ignored) {
        }

        if (pingMs <= 0) {
            pingMs = 180;
        }

        int ms = (int) Math.round(pingMs * 2.5 + 200);
        int ticks = (ms + 49) / 50;
        ticks = Math.max(20, Math.min(ticks, 200));
        return ticks;
    }

    @Unique
    private static int jitter(int baseTicks, int percent) {
        int spread = Math.max(1, baseTicks * percent / 100);
        return baseTicks + (int) (System.nanoTime() % (2L * spread + 1)) - spread;
    }

    @Unique
    private static String slotToHotbarHuman(int slot) {
        if (slot >= 0 && slot <= 8) {
            return (slot + 1) + "/9";
        }
        return "non-hotbar(" + slot + ")";
    }

    @Inject(method = "doEasyPlaceAction", at = @At("HEAD"), cancellable = true, remap = false)
    private static void interceptMissingItem(Minecraft mc, CallbackInfoReturnable<InteractionResult> cir) {
        if (mc == null || mc.player == null || mc.level == null) {
            EasyPlaceWaitState.reset("context_null");
            return;
        }

        if (!TakeItOutConfigs.isEasyPlaceTakeOutEnabled()) {
            EasyPlaceWaitState.reset("autotakeout_disabled");
            return;
        }

        if (!Configs.Generic.EASY_PLACE_MODE.getBooleanValue()) {
            EasyPlaceWaitState.reset("easy_place_disabled");
            return;
        }

        double range = getValidBlockRange(mc);
        RayTraceUtils.RayTraceWrapper traceWrapper;
        if (Configs.Generic.EASY_PLACE_FIRST.getBooleanValue()) {
            boolean targetFluids = Configs.InfoOverlays.INFO_OVERLAYS_TARGET_FLUIDS.getBooleanValue();
            traceWrapper = RayTraceUtils.getGenericTrace(mc.level, mc.player, range, true, targetFluids, false);
        } else {
            traceWrapper = RayTraceUtils.getFurthestSchematicWorldTraceBeforeVanilla(mc.level, mc.player, range);
        }

        if (traceWrapper == null || traceWrapper.getHitType() != RayTraceUtils.RayTraceWrapper.HitType.SCHEMATIC_BLOCK) {
            if (EasyPlaceWaitState.isWaiting() && !Hotkeys.EASY_PLACE_ACTIVATION.getKeybind().isKeybindHeld()) {
                EasyPlaceWaitState.reset("no_schematic_hit");
            }
            return;
        }

        BlockHitResult result = traceWrapper.getBlockHitResult();
        if (result == null) {
            return;
        }

        BlockPos pos = result.getBlockPos();
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (schematic == null) {
            EasyPlaceWaitState.reset("schematic_world_null");
            return;
        }

        BlockState state = schematic.getBlockState(pos);
        BlockState worldState = mc.level.getBlockState(pos);
        if (state.isAir() || state.equals(worldState) || !(worldState.canBeReplaced() || isDoubleSlabCompletion(worldState, state))) {
            return;
        }

        ItemStack required = MaterialCache.getInstance().getRequiredBuildItemForState(state, schematic, pos);
        if (required.isEmpty()) {
            return;
        }

        long nowMs = System.currentTimeMillis();
        if (EasyPlaceWaitState.isWallClockTimedOut(nowMs)) {
            LOGGER.debug(
                    "[RMB_FLOW] wall-clock timeout: no easyPlaceOnUseTick fired, resetting wait. waitingState={}, elapsedMs={}",
                    EasyPlaceWaitState.getWaitingState(),
                    nowMs - EasyPlaceWaitState.getRequestTsMs()
            );
            EasyPlaceWaitState.reset("wall_clock_timeout_in_intercept");
        }

        if (EasyPlaceWaitState.isWaiting()
                && EasyPlaceWaitState.getWaitingState() != null
                && !EasyPlaceWaitState.getWaitingState().equals(state)) {
            logVerbose(
                    "[RMB_FLOW] target changed while waiting: oldState={}, newState={}, oldPos={}, newPos={}. Resetting wait.",
                    EasyPlaceWaitState.getWaitingState(),
                    state,
                    EasyPlaceWaitState.getLastEasyPlacePos(),
                    pos
            );
            EasyPlaceWaitState.reset("target_changed");
        }

        // We verify success against the exact target selected at action start.
        EasyPlaceWaitState.setLastEasyPlaceTarget(pos, state);

        ItemStack inHand = mc.player.getMainHandItem();
        if (EasyPlaceWaitState.isWaiting()) {
            if (WorldContainerSources.consumeFailedResponse(required.copyWithCount(1))) {
                LOGGER.debug("[RMB_FLOW] item request failed before retry: required={}", required);
                EasyPlaceWaitState.reset("world_container_request_failed");
                return;
            }

            int inventorySlot = InventoryUtils.findSlotWithItem(mc.player.containerMenu, required, true);
            if (!inHand.is(required.getItem()) && inventorySlot != -1) {
                InventoryUtils.swapItemToMainHand(required, mc);
                inHand = mc.player.getMainHandItem();
            }

            if (inHand.is(required.getItem()) || EntityUtils.getUsedHandForItem(mc.player, required) != null) {
                EasyPlaceWaitState.reset("item_ready_on_intercept");
                return;
            }
        }

        if (!inHand.is(required.getItem()) && EntityUtils.getUsedHandForItem(mc.player, required) == null) {
            if (!EasyPlaceWaitState.isWaiting()) {
                LOGGER.debug(
                        "[RMB_FLOW] missing required item: hologramPos={}, hologramState={}, worldState={}, required={}, inHand={}, selectedHotbarSlot={}",
                        pos,
                        state,
                        worldState,
                        required,
                        inHand,
                        slotToHotbarHuman(mc.player.getInventory().getSelectedSlot())
                );
                logVerbose("[RMB_FLOW] requesting pick block for missing item");
                WorldUtils.doSchematicWorldPickBlock(true, mc);
                // Swap may be immediate (client-side inventory). Re-check before canceling.
                inHand = mc.player.getMainHandItem();
                if (inHand.is(required.getItem()) || EntityUtils.getUsedHandForItem(mc.player, required) != null) {
                    logVerbose("[RMB_FLOW] item swapped immediately, proceeding without cancel. selectedHotbarSlot={}", slotToHotbarHuman(mc.player.getInventory().getSelectedSlot()));
                    return;
                }

                boolean asyncPending = !TakeitoutClient.awaitingStack.isEmpty()
                        && TakeitoutClient.awaitingStack.is(required.getItem());
                if (!EasyPlaceWaitState.shouldStartWait(false, asyncPending)) {
                    LOGGER.debug(
                            "[RMB_FLOW] required item unavailable in inventory/shulkers/world containers, not entering wait state: required={}",
                            required
                    );
                    EasyPlaceWaitState.reset("item_unavailable");
                    return;
                }

                EasyPlaceWaitState.startWait(state, computeExpectedWaitTicks(mc), nowMs);
            }

            cir.setReturnValue(InteractionResult.FAIL);
            cir.cancel();
        }
    }

    @ModifyArg(
            method = "easyPlaceOnUseTick",
            at = @At(
                    value = "INVOKE",
                    target = "Lfi/dy/masa/litematica/util/WorldUtils;doEasyPlaceAction(Lnet/minecraft/client/Minecraft;)Lnet/minecraft/world/InteractionResult;"
            ),
            remap = false
    )
    private static Minecraft checkItemAndTick(Minecraft client) {
        if (!TakeItOutConfigs.isEasyPlaceTakeOutEnabled()) {
            EasyPlaceWaitState.reset("autotakeout_disabled");
            return client;
        }

        BlockState waitingState = EasyPlaceWaitState.getWaitingState();
        if (EasyPlaceWaitState.isWaiting() && client != null && client.player != null && waitingState != null) {
            long nowMs = System.currentTimeMillis();
            if (EasyPlaceWaitState.isWallClockTimedOut(nowMs)) {
                LOGGER.debug(
                        "[RMB_FLOW] checkItemAndTick wall-clock timeout: stale wait state cleared (likely reconnect). waitingState={}, elapsedMs={}",
                        waitingState,
                        nowMs - EasyPlaceWaitState.getRequestTsMs()
                );
                EasyPlaceWaitState.reset("wall_clock_timeout");
                return client;
            }

            ItemStack inHand = client.player.getMainHandItem();
            ItemStack required = MaterialCache.getInstance().getRequiredBuildItemForState(waitingState);
            int inventorySlot = InventoryUtils.findSlotWithItem(client.player.containerMenu, required, true);

            if (!required.isEmpty() && !inHand.is(required.getItem()) && inventorySlot != -1) {
                logVerbose(
                        "[RMB_FLOW] required item arrived in inventory: slot={}, selectedHotbarSlot={}, stack={}",
                        inventorySlot,
                        slotToHotbarHuman(client.player.getInventory().getSelectedSlot()),
                        required
                );
                InventoryUtils.swapItemToMainHand(required, client);
                inHand = client.player.getMainHandItem();
            }

            if (WorldContainerSources.consumeFailedResponse(required.copyWithCount(1))) {
                LOGGER.debug(
                        "[RMB_FLOW] item request failed: required={}, selectedHotbarSlot={}, mainHand={}",
                        required,
                        slotToHotbarHuman(client.player.getInventory().getSelectedSlot()),
                        inHand
                );
                EasyPlaceWaitState.reset("world_container_request_failed");
                return client;
            }

            if (!required.isEmpty() && inHand.is(required.getItem())) {
                BlockPos lastPos = EasyPlaceWaitState.getLastEasyPlacePos();
                BlockState lastTargetState = EasyPlaceWaitState.getLastEasyPlaceTargetState();
                if (!EasyPlaceWaitState.hasAutoPlaceRetriedForCurrentWait()
                        && !EasyPlaceWaitState.isAutoPlaceRetryInProgress()
                        && lastPos != null
                        && lastTargetState != null
                        && !arePlacementEquivalent(client.level.getBlockState(lastPos), lastTargetState)) {
                    EasyPlaceWaitState.setAutoPlaceRetriedForCurrentWait(true);
                    EasyPlaceWaitState.setAutoPlaceRetryInProgress(true);
                    try {
                        InteractionResult retryResult = invokeDoEasyPlaceActionReflective(client);
                        logVerbose("[RMB_FLOW] auto place retry on item arrival: result={}", retryResult);
                    } finally {
                        EasyPlaceWaitState.setAutoPlaceRetryInProgress(false);
                    }
                }

                logVerbose(
                        "[RMB_FLOW] required item arrived in hand: waitedTicks={}, retries={}, selectedHotbarSlot={}, mainHand={}",
                        EasyPlaceWaitState.getWaitTicks(),
                        EasyPlaceWaitState.getRetryCount(),
                        slotToHotbarHuman(client.player.getInventory().getSelectedSlot()),
                        inHand
                );
                EasyPlaceWaitState.reset("item_arrived_in_hand");
            } else {
                int currentWaitTicks = EasyPlaceWaitState.incrementWaitTicks();
                int expectedWaitTicks = EasyPlaceWaitState.getExpectedWaitTicks();
                int retryCount = EasyPlaceWaitState.getRetryCount();

                if (retryCount == 0 && currentWaitTicks >= jitter(expectedWaitTicks / 2, 10)) {
                    logVerbose("[RMB_FLOW] retry pick block #1 at tick {}", currentWaitTicks);
                    retryPickIfSameTarget(client);
                    EasyPlaceWaitState.setRetryCount(1);
                } else if (retryCount == 1 && currentWaitTicks >= jitter(expectedWaitTicks, 10)) {
                    logVerbose("[RMB_FLOW] retry pick block #2 at tick {}", currentWaitTicks);
                    retryPickIfSameTarget(client);
                    EasyPlaceWaitState.setRetryCount(2);
                }

                if (EasyPlaceWaitState.isTickTimedOut()) {
                    LOGGER.debug(
                            "[RMB_FLOW] timeout waiting item from shulker/world container: expectedWaitTicks={}, waitedTicks={}, retries={}, elapsedMs={}",
                            expectedWaitTicks,
                            currentWaitTicks,
                            EasyPlaceWaitState.getRetryCount(),
                            (System.currentTimeMillis() - EasyPlaceWaitState.getRequestTsMs())
                    );
                    EasyPlaceWaitState.reset("tick_timeout");
                }
            }
        }

        return client;
    }

    /**
     * The schematic wants a double slab and the world already has a single slab of the same block:
     * the second slab still has to be fetched (a single slab is not canBeReplaced()).
     */
    @Unique
    private static boolean isDoubleSlabCompletion(BlockState worldState, BlockState schematicState) {
        return schematicState.getBlock() instanceof SlabBlock
                && worldState.is(schematicState.getBlock())
                && schematicState.hasProperty(SlabBlock.TYPE)
                && worldState.hasProperty(SlabBlock.TYPE)
                && schematicState.getValue(SlabBlock.TYPE) == SlabType.DOUBLE
                && worldState.getValue(SlabBlock.TYPE) != SlabType.DOUBLE;
    }

    /**
     * Retry pick only while the crosshair still needs the item we are waiting for. A plain
     * doSchematicWorldPickBlock() picks whatever is under the crosshair now; if the player already
     * looked at another block, it fetched a different item, which then got placed in the wrong spot.
     */
    @Unique
    private static void retryPickIfSameTarget(Minecraft client) {
        BlockState waiting = EasyPlaceWaitState.getWaitingState();
        WorldSchematic schematic = SchematicWorldHandler.getSchematicWorld();
        if (waiting == null || schematic == null || client.level == null || client.player == null) {
            return;
        }
        double range = getValidBlockRange(client);
        RayTraceUtils.RayTraceWrapper trace;
        if (Configs.Generic.EASY_PLACE_FIRST.getBooleanValue()) {
            boolean targetFluids = Configs.InfoOverlays.INFO_OVERLAYS_TARGET_FLUIDS.getBooleanValue();
            trace = RayTraceUtils.getGenericTrace(client.level, client.player, range, true, targetFluids, false);
        } else {
            trace = RayTraceUtils.getFurthestSchematicWorldTraceBeforeVanilla(client.level, client.player, range);
        }
        if (trace == null || trace.getHitType() != RayTraceUtils.RayTraceWrapper.HitType.SCHEMATIC_BLOCK
                || trace.getBlockHitResult() == null) {
            return;
        }
        ItemStack need = MaterialCache.getInstance().getRequiredBuildItemForState(waiting);
        ItemStack now = MaterialCache.getInstance().getRequiredBuildItemForState(
                schematic.getBlockState(trace.getBlockHitResult().getBlockPos()));
        if (!need.isEmpty() && !now.isEmpty() && now.is(need.getItem())) {
            WorldUtils.doSchematicWorldPickBlock(true, client);
        }
    }

    @Unique
    private static InteractionResult invokeDoEasyPlaceActionReflective(Minecraft client) {
        try {
            var method = WorldUtils.class.getDeclaredMethod("doEasyPlaceAction", Minecraft.class);
            method.setAccessible(true);
            Object result = method.invoke(null, client);
            if (result instanceof InteractionResult interactionResult) {
                return interactionResult;
            }
        } catch (Throwable t) {
            LOGGER.debug("[RMB_FLOW] auto place retry reflective call failed", t);
        }

        return InteractionResult.PASS;
    }

    @Inject(method = "doSchematicWorldPickBlock", at = @At("HEAD"), cancellable = true, remap = false)
    private static void doSchematicWorldPickBlockHook(boolean closest, Minecraft mc,
                                                      CallbackInfoReturnable<Boolean> cir) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }

        if (!TakeItOutConfigs.isEasyPlaceTakeOutEnabled()) {
            return;
        }

        final double range = getValidBlockRange(mc);
        BlockPos pos = closest
                ? RayTraceUtils.getSchematicWorldTraceIfClosestNoFluids(mc.level, mc.player, range)
                : RayTraceUtils.getFurthestSchematicWorldBlockBeforeVanilla(mc.level, mc.player, range, true);

        if (pos == null) {
            logVerbose("[RMB_FLOW] pick blocked: no valid schematic hit within range={}", range);
            return;
        }

        WorldSchematic world = SchematicWorldHandler.getSchematicWorld();
        if (world == null) {
            logVerbose("[RMB_FLOW] pick blocked: schematic world null");
            return;
        }

        BlockState state = world.getBlockState(pos);
        BlockState worldState = mc.level.getBlockState(pos);
        ItemStack required = MaterialCache.getInstance().getRequiredBuildItemForState(state, world, pos);

        logVerbose(
                "[RMB_FLOW] pick context: hologramPos={}, hologramState={}, worldState={}, requiredItem={}, mainHand={}, selectedHotbarSlot={}",
                pos,
                state,
                worldState,
                required,
                mc.player.getMainHandItem(),
                slotToHotbarHuman(mc.player.getInventory().getSelectedSlot())
        );

        if (required.isEmpty() || !mc.player.getMainHandItem().is(required.getItem())) {
            if (required.isEmpty()) {
                fi.dy.masa.litematica.util.InventoryUtils.schematicWorldPickBlock(required, pos, world, mc);
                cir.setReturnValue(true);
                cir.cancel();
                return;
            }
            if (!TakeitoutClient.awaitingStack.isEmpty()
                    && TakeitoutClient.awaitingStack.is(required.getItem())) {
                logVerbose(
                        "[RMB_FLOW] duplicate request skipped: required={}, awaiting={}, selectedHotbarSlot={}",
                        required,
                        TakeitoutClient.awaitingStack,
                        slotToHotbarHuman(mc.player.getInventory().getSelectedSlot())
                );
                cir.setReturnValue(true);
                cir.cancel();
                return;
            }

            int slot = InventoryUtils.findSlotWithItem(mc.player.containerMenu, required, true);
            logVerbose("[RMB_FLOW] required item not in hand. direct inventory slot={}", slot);

            if (slot == -1) {
                int shulkerSlot = getShulkerWithStack(mc.player.getInventory(), required, true);
                logVerbose("[RMB_FLOW] searching shulker with required item. shulkerSlot={}", shulkerSlot);

                if (shulkerSlot != -1) {
                    Container shInv = getInventoryFromShulker(mc.player.getInventory().getItem(shulkerSlot));
                    int inner = getSlotWithStack(shInv, required);
                    logVerbose("[RMB_FLOW] shulker lookup result: shulkerSlot={}, innerSlot={}", shulkerSlot, inner);

                    if (inner != -1) {
                        boolean canSend = ClientPlayNetworking.canSend(Takeitout.GetShulkerStackPayload.ID);
                        logVerbose("[RMB_FLOW] shulker extract network available={}", canSend);

                        if (!canSend) {
                            LOGGER.debug("[RMB_FLOW] cannot request shulker extract: payload channel unavailable");
                        } else if (!TakeItOutFilters.ensureSafeSelectedSlot(mc, shulkerSlot)) {
                            LOGGER.debug("[RMB_FLOW] cannot request shulker extract: no usable hotbar slot (protected slots / source shulker)");
                        } else {
                            logVerbose(
                                    "[RMB_FLOW] requesting shulker extract: fromShulkerSlot={}, fromShulkerInnerSlot={}, expectedTargetHotbarSlot={}",
                                    shulkerSlot,
                                    inner,
                                    slotToHotbarHuman(mc.player.getInventory().getSelectedSlot())
                            );
                            TakeitoutClient.awaitingStack = required.copyWithCount(1);
                            ClientPlayNetworking.send(new Takeitout.GetShulkerStackPayload(inner, shulkerSlot, TakeitoutClient.SHULKER_SINGLE_ITEM_MODE));
                        }
                    }
                } else {
                    logVerbose(
                            "[RMB_FLOW] required item not found in inventory/shulkers, trying world containers: required={}, sources={}, selectedHotbarSlot={}",
                            required,
                            WorldContainerSources.size(),
                            slotToHotbarHuman(mc.player.getInventory().getSelectedSlot())
                    );
                    WorldContainerSources.requestStack(mc, required, TakeitoutClient.TAKE_SINGLE_ITEM_MODE);
                }
            }
        }

        fi.dy.masa.litematica.util.InventoryUtils.schematicWorldPickBlock(required, pos, world, mc);
        logVerbose(
                "[RMB_FLOW] schematicWorldPickBlock completed: selectedHotbarSlot={}, mainHandNow={}",
                slotToHotbarHuman(mc.player.getInventory().getSelectedSlot()),
                mc.player.getMainHandItem()
        );

        cir.setReturnValue(true);
        cir.cancel();
    }

    @Inject(method = "doEasyPlaceAction", at = @At("RETURN"), remap = false)
    private static void logPlaceResult(Minecraft mc, CallbackInfoReturnable<InteractionResult> cir) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }

        BlockPos pos = EasyPlaceWaitState.getLastEasyPlacePos();
        BlockState hologramState = EasyPlaceWaitState.getLastEasyPlaceTargetState();
        if (pos == null || hologramState == null) {
            return;
        }

        BlockState worldState = mc.level.getBlockState(pos);
        boolean placed = arePlacementEquivalent(worldState, hologramState);

        if (!placed || cir.getReturnValue() == InteractionResult.FAIL) {
            LOGGER.debug(
                    "[RMB_FLOW] place result: result={}, hologramPos={}, hologramState={}, worldState={}, placedMatchesHologram={}, selectedHotbarSlot={}, mainHand={}",
                    cir.getReturnValue(),
                    pos,
                    hologramState,
                    worldState,
                    placed,
                    slotToHotbarHuman(mc.player.getInventory().getSelectedSlot()),
                    mc.player.getMainHandItem()
            );
        } else {
            logVerbose(
                    "[RMB_FLOW] place result: result={}, hologramPos={}, hologramState={}, worldState={}, placedMatchesHologram={}, selectedHotbarSlot={}, mainHand={}",
                    cir.getReturnValue(),
                    pos,
                    hologramState,
                    worldState,
                    placed,
                    slotToHotbarHuman(mc.player.getInventory().getSelectedSlot()),
                    mc.player.getMainHandItem()
            );
        }

        EasyPlaceWaitState.clearLastEasyPlaceTarget();
    }

    @Unique
    private static boolean shouldIgnorePlacementProperty(BlockState targetState, Property<?> property) {
        String name = property.getName();

        if (PLACE_STATE_IGNORED_PROPERTIES.contains(name)) {
            return true;
        }

        return ((targetState.getBlock() instanceof FenceBlock || targetState.getBlock() instanceof WallBlock)
                && FENCE_WALL_IGNORED_PROPERTIES.contains(name))
                || (targetState.getBlock() instanceof MushroomBlock
                && MUSHROOM_BLOCK_IGNORED_PROPERTIES.contains(name))
                || (targetState.getBlock() instanceof RedstoneWireBlock
                && REDSTONE_WIRE_IGNORED_PROPERTIES.contains(name));
    }

    @Unique
    private static boolean arePlacementEquivalent(BlockState worldState, BlockState targetState) {
        if (worldState.equals(targetState)) {
            return true;
        }

        if (!worldState.is(targetState.getBlock())) {
            return false;
        }

        for (Property<?> property : targetState.getProperties()) {
            if (shouldIgnorePlacementProperty(targetState, property)) {
                continue;
            }

            if (!worldState.hasProperty(property)) {
                return false;
            }

            if (!worldState.getValue(property).equals(targetState.getValue(property))) {
                return false;
            }
        }

        return true;
    }

    @Unique
    private static void logVerbose(String message, Object... args) {
        LOGGER.debug(message, args);
    }
}
