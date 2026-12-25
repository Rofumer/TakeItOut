package net.maxbel.takeitout;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;
import com.google.gson.JsonArray;
import com.google.gson.JsonElement;
import com.google.gson.JsonObject;
import net.maxbel.takeitout.compat.LedgerCompat;
import net.fabricmc.api.ModInitializer;
import net.fabricmc.loader.api.FabricLoader;
import net.fabricmc.fabric.api.networking.v1.PayloadTypeRegistry;
import net.fabricmc.fabric.api.networking.v1.ServerPlayConnectionEvents;
import net.fabricmc.fabric.api.networking.v1.ServerPlayNetworking;
import net.minecraft.network.chat.Component;
import net.minecraft.core.registries.Registries;
import net.minecraft.core.NonNullList;
import net.minecraft.core.component.DataComponents;
import net.minecraft.network.RegistryFriendlyByteBuf;
import net.minecraft.network.codec.ByteBufCodecs;
import net.minecraft.network.codec.StreamCodec;
import net.minecraft.network.protocol.common.custom.CustomPacketPayload;
import net.minecraft.resources.Identifier;
import net.minecraft.resources.ResourceKey;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.Container;
import net.minecraft.world.InteractionHand;
import net.minecraft.tags.ItemTags;
import net.minecraft.stats.Stats;
import net.minecraft.world.item.BlockItem;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.component.ItemContainerContents;
import net.minecraft.world.level.block.BarrelBlock;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.ChestBlock;
import net.minecraft.world.level.block.EnderChestBlock;
import net.minecraft.world.level.block.ShulkerBoxBlock;
import net.minecraft.world.level.block.entity.BlockEntity;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.core.BlockPos;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

public class Takeitout implements ModInitializer {
    private static final Logger LOGGER = LoggerFactory.getLogger("takeitout/server");
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();
    private static final Path SERVER_CONFIG_PATH = FabricLoader.getInstance().getConfigDir().resolve("takeitout-server.json");
    private static final Path SHARED_GROUPS_PATH = FabricLoader.getInstance().getConfigDir().resolve("takeitout-shared-groups.json");
    private static final int MAX_GROUPS_PER_PLAYER = 10;
    private static final String LINKED_CONTAINER_EXCHANGE_MODE_KEY = "linked_container_exchange_mode";
    private static final String ALLOWED_EXCHANGE_DIMENSIONS_KEY = "allowed_exchange_dimensions";
    private static final String LINKED_CONTAINER_SCAN_LIMIT_KEY = "linked_container_scan_limit";
    private static final String ALLOW_ALL_ITEMS_TAKE_KEY = "allow_all_items_take";
    private static final int DEFAULT_LINKED_CONTAINER_SCAN_LIMIT = 64;
    private static final boolean LEDGER_LOADED = FabricLoader.getInstance().isModLoaded("ledger");
    private static final Set<String> ALLOWED_EXCHANGE_DIMENSIONS = new HashSet<>();
    private static LinkedContainerExchangeMode linkedContainerExchangeMode = LinkedContainerExchangeMode.CROSS_DIMENSION;
    private static int linkedContainerScanLimit = DEFAULT_LINKED_CONTAINER_SCAN_LIMIT;
    private static boolean allowAllItemsTake = true;
    /**
     * Per player, per linked container: items that were not taken from that container but pushed into it to
     * make room for a take (the held stack displaced into the source container). Lets a later return to a
     * container that is full only because of such an item swap it back out. Session-only, dropped on
     * disconnect.
     */
    private static final Map<UUID, Map<String, List<ItemStack>>> DISPLACED_ITEMS = new HashMap<>();
    // Per player: when each block type was last used, measured in TakeItOut shulker requests (see ItemUsageTracker).
    private static final Map<UUID, ItemUsageTracker> ITEM_USAGE = new HashMap<>();

    public record GetShulkerStackPayload(int slot, int shulker, boolean singleItemMode) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<GetShulkerStackPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "getstack"));

        public static final StreamCodec<RegistryFriendlyByteBuf, GetShulkerStackPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.INT,
                        GetShulkerStackPayload::slot,
                        ByteBufCodecs.INT,
                        GetShulkerStackPayload::shulker,
                        ByteBufCodecs.BOOL,
                        GetShulkerStackPayload::singleItemMode,
                        GetShulkerStackPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record WorldContainerSource(String dimension, long position) {
        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerSource> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.STRING_UTF8,
                        WorldContainerSource::dimension,
                        ByteBufCodecs.LONG,
                        WorldContainerSource::position,
                        WorldContainerSource::new
                );
    }

    private enum LinkedContainerExchangeMode {
        DISABLED("disabled"),
        SAME_DIMENSION("same_dimension"),
        CROSS_DIMENSION("cross_dimension");

        private final String id;

        LinkedContainerExchangeMode(String id) {
            this.id = id;
        }

        private static LinkedContainerExchangeMode fromString(String value) {
            if (value != null) {
                for (LinkedContainerExchangeMode mode : values()) {
                    if (mode.id.equalsIgnoreCase(value) || mode.name().equalsIgnoreCase(value)) {
                        return mode;
                    }
                }
            }

            LOGGER.warn("Invalid linked container exchange mode '{}', using {}", value, CROSS_DIMENSION.id);
            return CROSS_DIMENSION;
        }
    }

    public record GetWorldContainerStackPayload(List<WorldContainerSource> sources, ItemStack stack, boolean singleItemMode, boolean fromUi, List<WorldContainerSource> dumps)
            implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<GetWorldContainerStackPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "get_world_container_stack"));

        public static final StreamCodec<RegistryFriendlyByteBuf, GetWorldContainerStackPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerStackPayload::sources,
                        ItemStack.STREAM_CODEC,
                        GetWorldContainerStackPayload::stack,
                        ByteBufCodecs.BOOL,
                        GetWorldContainerStackPayload::singleItemMode,
                        ByteBufCodecs.BOOL,
                        GetWorldContainerStackPayload::fromUi,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerStackPayload::dumps,
                        GetWorldContainerStackPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record WorldContainerStackResponsePayload(ItemStack stack, boolean success) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<WorldContainerStackResponsePayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "world_container_stack_response"));

        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerStackResponsePayload> CODEC =
                StreamCodec.composite(
                        ItemStack.STREAM_CODEC,
                        WorldContainerStackResponsePayload::stack,
                        ByteBufCodecs.BOOL,
                        WorldContainerStackResponsePayload::success,
                        WorldContainerStackResponsePayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record WorldContainerItemCount(ItemStack stack, int count) {
        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerItemCount> CODEC =
                StreamCodec.composite(
                        ItemStack.STREAM_CODEC,
                        WorldContainerItemCount::stack,
                        ByteBufCodecs.INT,
                        WorldContainerItemCount::count,
                        WorldContainerItemCount::new
                );
    }

    public record WorldContainerContents(WorldContainerSource source, List<WorldContainerItemCount> items) {
        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerContents> CODEC =
                StreamCodec.composite(
                        WorldContainerSource.CODEC,
                        WorldContainerContents::source,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerItemCount.CODEC),
                        WorldContainerContents::items,
                        WorldContainerContents::new
                );
    }

    public record GetWorldContainerItemsPayload(List<WorldContainerSource> sources) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<GetWorldContainerItemsPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "get_world_container_items"));

        public static final StreamCodec<RegistryFriendlyByteBuf, GetWorldContainerItemsPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerItemsPayload::sources,
                        GetWorldContainerItemsPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record WorldContainerItemsPayload(List<WorldContainerItemCount> items, List<WorldContainerContents> containers)
            implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<WorldContainerItemsPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "world_container_items"));

        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerItemsPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerItemCount.CODEC),
                        WorldContainerItemsPayload::items,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerContents.CODEC),
                        WorldContainerItemsPayload::containers,
                        WorldContainerItemsPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record DumpInventoryPayload(List<WorldContainerSource> dumps) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<DumpInventoryPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "dump_inventory"));

        public static final StreamCodec<RegistryFriendlyByteBuf, DumpInventoryPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        DumpInventoryPayload::dumps,
                        DumpInventoryPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record ServerConfigSyncPayload(int linkedContainerScanLimit) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ServerConfigSyncPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "server_config_sync"));

        public static final StreamCodec<RegistryFriendlyByteBuf, ServerConfigSyncPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.VAR_INT,
                        ServerConfigSyncPayload::linkedContainerScanLimit,
                        ServerConfigSyncPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record SharedSourceEntry(long position, boolean linked) {
        public static final StreamCodec<RegistryFriendlyByteBuf, SharedSourceEntry> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.LONG,
                        SharedSourceEntry::position,
                        ByteBufCodecs.BOOL,
                        SharedSourceEntry::linked,
                        SharedSourceEntry::new
                );
    }

    public record SharedGroupDimension(String dimension, List<SharedSourceEntry> sources) {
        public static final StreamCodec<RegistryFriendlyByteBuf, SharedGroupDimension> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.STRING_UTF8,
                        SharedGroupDimension::dimension,
                        ByteBufCodecs.collection(ArrayList::new, SharedSourceEntry.CODEC),
                        SharedGroupDimension::sources,
                        SharedGroupDimension::new
                );
    }

    public record SharedGroupEntry(String id, String name, String authorName, String authorId, List<SharedGroupDimension> dimensions) {
        public static final StreamCodec<RegistryFriendlyByteBuf, SharedGroupEntry> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.STRING_UTF8,
                        SharedGroupEntry::id,
                        ByteBufCodecs.STRING_UTF8,
                        SharedGroupEntry::name,
                        ByteBufCodecs.STRING_UTF8,
                        SharedGroupEntry::authorName,
                        ByteBufCodecs.STRING_UTF8,
                        SharedGroupEntry::authorId,
                        ByteBufCodecs.collection(ArrayList::new, SharedGroupDimension.CODEC),
                        SharedGroupEntry::dimensions,
                        SharedGroupEntry::new
                );
    }

    public record PublishGroupPayload(String name, List<SharedGroupDimension> dimensions) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<PublishGroupPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "publish_group"));

        public static final StreamCodec<RegistryFriendlyByteBuf, PublishGroupPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.STRING_UTF8,
                        PublishGroupPayload::name,
                        ByteBufCodecs.collection(ArrayList::new, SharedGroupDimension.CODEC),
                        PublishGroupPayload::dimensions,
                        PublishGroupPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record UnpublishGroupPayload(String groupId) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<UnpublishGroupPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "unpublish_group"));

        public static final StreamCodec<RegistryFriendlyByteBuf, UnpublishGroupPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.STRING_UTF8,
                        UnpublishGroupPayload::groupId,
                        UnpublishGroupPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    public record SharedGroupsListPayload(List<SharedGroupEntry> groups) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<SharedGroupsListPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "shared_groups_list"));

        public static final StreamCodec<RegistryFriendlyByteBuf, SharedGroupsListPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, SharedGroupEntry.CODEC),
                        SharedGroupsListPayload::groups,
                        SharedGroupsListPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    /**
     * Extended variant of {@link GetWorldContainerStackPayload} that can ask the server to first put an
     * already-taken item back into the container it originally came from, freeing an inventory slot.
     *
     * <p>This is a separate payload id on purpose: appending fields to the original payload would make
     * old servers fail to decode it. Clients only send this variant after they saw
     * {@link ServerFeaturesPayload}, so an old server never receives it.
     *
     * <p>An empty {@code returnTarget}, an empty {@code returnStack} or a non-positive {@code returnCount}
     * all mean "return nothing"; the request then behaves exactly like the original payload.
     * {@code returnStack} is sent with count 1 so item components survive the trip; the real amount is
     * recomputed server-side and {@code returnCount} is only an upper bound.
     */
    public record GetWorldContainerStackV2Payload(
            List<WorldContainerSource> sources,
            ItemStack stack,
            boolean singleItemMode,
            boolean fromUi,
            List<WorldContainerSource> dumps,
            List<WorldContainerSource> returnTarget,
            ItemStack returnStack,
            int returnCount
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<GetWorldContainerStackV2Payload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "get_world_container_stack_v2"));

        public static final StreamCodec<RegistryFriendlyByteBuf, GetWorldContainerStackV2Payload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerStackV2Payload::sources,
                        ItemStack.STREAM_CODEC,
                        GetWorldContainerStackV2Payload::stack,
                        ByteBufCodecs.BOOL,
                        GetWorldContainerStackV2Payload::singleItemMode,
                        ByteBufCodecs.BOOL,
                        GetWorldContainerStackV2Payload::fromUi,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerStackV2Payload::dumps,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        GetWorldContainerStackV2Payload::returnTarget,
                        ItemStack.OPTIONAL_STREAM_CODEC,
                        GetWorldContainerStackV2Payload::returnStack,
                        ByteBufCodecs.VAR_INT,
                        GetWorldContainerStackV2Payload::returnCount,
                        GetWorldContainerStackV2Payload::new
                );

        public WorldContainerSource returnTargetOrNull() {
            return returnTarget == null || returnTarget.isEmpty() ? null : returnTarget.getFirst();
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    /**
     * Answer to {@link GetWorldContainerStackV2Payload}. Sent only in reply to that payload, so an old
     * client never has to decode it. {@code takenFrom} tells the client which container the item actually
     * came from (needed to track where it has to go back later), {@code returnedCount} is how many items
     * were really put back.
     */
    public record WorldContainerStackResponseV2Payload(
            ItemStack stack,
            boolean success,
            List<WorldContainerSource> takenFrom,
            int returnedCount
    ) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<WorldContainerStackResponseV2Payload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "world_container_stack_response_v2"));

        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerStackResponseV2Payload> CODEC =
                StreamCodec.composite(
                        ItemStack.STREAM_CODEC,
                        WorldContainerStackResponseV2Payload::stack,
                        ByteBufCodecs.BOOL,
                        WorldContainerStackResponseV2Payload::success,
                        ByteBufCodecs.collection(ArrayList::new, WorldContainerSource.CODEC),
                        WorldContainerStackResponseV2Payload::takenFrom,
                        ByteBufCodecs.VAR_INT,
                        WorldContainerStackResponseV2Payload::returnedCount,
                        WorldContainerStackResponseV2Payload::new
                );

        public WorldContainerSource takenFromOrNull() {
            return takenFrom == null || takenFrom.isEmpty() ? null : takenFrom.getFirst();
        }

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    /**
     * Announces optional server-side features to the client on join. Servers running an older TakeItOut
     * simply never send it, and the client then keeps the corresponding features switched off instead of
     * sending payloads the server cannot decode.
     */
    public record ServerFeaturesPayload(boolean containerReturn) implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<ServerFeaturesPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "server_features"));

        public static final StreamCodec<RegistryFriendlyByteBuf, ServerFeaturesPayload> CODEC =
                StreamCodec.composite(
                        ByteBufCodecs.BOOL,
                        ServerFeaturesPayload::containerReturn,
                        ServerFeaturesPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    /**
     * Sent to the client when a full-inventory extraction stops because no allowed destination container
     * (dump containers in DUMP mode, or source + fallback linked containers in RETURN_TO_SOURCE mode)
     * had space. Lets the client show the exact stop notification and pause automatic retries.
     */
    public record WorldContainerRoutingStoppedPayload(ItemStack stack, String reason, String message)
            implements CustomPacketPayload {
        public static final CustomPacketPayload.Type<WorldContainerRoutingStoppedPayload> ID =
                new CustomPacketPayload.Type<>(Identifier.fromNamespaceAndPath("takeitout", "world_container_routing_stopped"));

        public static final StreamCodec<RegistryFriendlyByteBuf, WorldContainerRoutingStoppedPayload> CODEC =
                StreamCodec.composite(
                        ItemStack.STREAM_CODEC,
                        WorldContainerRoutingStoppedPayload::stack,
                        ByteBufCodecs.STRING_UTF8,
                        WorldContainerRoutingStoppedPayload::reason,
                        ByteBufCodecs.STRING_UTF8,
                        WorldContainerRoutingStoppedPayload::message,
                        WorldContainerRoutingStoppedPayload::new
                );

        @Override
        public Type<? extends CustomPacketPayload> type() {
            return ID;
        }
    }

    @Override
    public void onInitialize() {
        loadServerConfig();

        PayloadTypeRegistry.serverboundPlay().register(GetShulkerStackPayload.ID, GetShulkerStackPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(GetWorldContainerStackPayload.ID, GetWorldContainerStackPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(GetWorldContainerStackV2Payload.ID, GetWorldContainerStackV2Payload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(GetWorldContainerItemsPayload.ID, GetWorldContainerItemsPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(DumpInventoryPayload.ID, DumpInventoryPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(PublishGroupPayload.ID, PublishGroupPayload.CODEC);
        PayloadTypeRegistry.serverboundPlay().register(UnpublishGroupPayload.ID, UnpublishGroupPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(WorldContainerStackResponsePayload.ID, WorldContainerStackResponsePayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(WorldContainerStackResponseV2Payload.ID, WorldContainerStackResponseV2Payload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(WorldContainerRoutingStoppedPayload.ID, WorldContainerRoutingStoppedPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ServerFeaturesPayload.ID, ServerFeaturesPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(WorldContainerItemsPayload.ID, WorldContainerItemsPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(ServerConfigSyncPayload.ID, ServerConfigSyncPayload.CODEC);
        PayloadTypeRegistry.clientboundPlay().register(SharedGroupsListPayload.ID, SharedGroupsListPayload.CODEC);

        ServerPlayNetworking.registerGlobalReceiver(GetShulkerStackPayload.ID, (payload, context) ->
                context.server().execute(() -> handleGetShulkerStackPayload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(GetWorldContainerStackPayload.ID, (payload, context) ->
                context.server().execute(() -> handleGetWorldContainerStackPayload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(GetWorldContainerStackV2Payload.ID, (payload, context) ->
                context.server().execute(() -> handleGetWorldContainerStackV2Payload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(GetWorldContainerItemsPayload.ID, (payload, context) ->
                context.server().execute(() -> handleGetWorldContainerItemsPayload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(DumpInventoryPayload.ID, (payload, context) ->
                context.server().execute(() -> handleDumpInventoryPayload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(PublishGroupPayload.ID, (payload, context) ->
                context.server().execute(() -> handlePublishGroupPayload(context.player(), payload))
        );
        ServerPlayNetworking.registerGlobalReceiver(UnpublishGroupPayload.ID, (payload, context) ->
                context.server().execute(() -> handleUnpublishGroupPayload(context.player(), payload))
        );

        ServerPlayConnectionEvents.JOIN.register((handler, sender, server) -> {
            sender.sendPacket(new ServerConfigSyncPayload(linkedContainerScanLimit));
            sender.sendPacket(new ServerFeaturesPayload(true));
            sender.sendPacket(new SharedGroupsListPayload(loadSharedGroups()));
        });
        ServerPlayConnectionEvents.DISCONNECT.register((handler, server) ->
                server.execute(() -> {
                    DISPLACED_ITEMS.remove(handler.getPlayer().getUUID());
                    ITEM_USAGE.remove(handler.getPlayer().getUUID());
                })
        );
    }

    private static void handlePublishGroupPayload(ServerPlayer player, PublishGroupPayload payload) {
        String name = payload.name();
        if (name == null || name.isBlank() || name.length() > 64) return;
        if (payload.dimensions() == null) return;

        String playerId = player.getGameProfile().id().toString();
        String playerName = player.getGameProfile().name();

        List<SharedGroupEntry> groups = loadSharedGroups();
        groups.removeIf(g -> g.authorId().equals(playerId) && g.name().equals(name));

        long playerGroupCount = groups.stream().filter(g -> g.authorId().equals(playerId)).count();
        if (playerGroupCount >= MAX_GROUPS_PER_PLAYER) {
            player.sendSystemMessage(Component.literal("TakeItOut: shared group limit reached (" + MAX_GROUPS_PER_PLAYER + ")"));
            return;
        }

        String groupId = UUID.randomUUID().toString();
        groups.add(new SharedGroupEntry(groupId, name, playerName, playerId, payload.dimensions()));
        saveSharedGroups(groups);
        broadcastSharedGroups(player.level().getServer(), groups);
        player.sendSystemMessage(Component.literal("TakeItOut: group \"" + name + "\" shared on server"));
    }

    private static void handleUnpublishGroupPayload(ServerPlayer player, UnpublishGroupPayload payload) {
        String groupId = payload.groupId();
        if (groupId == null || groupId.isBlank()) return;

        String playerId = player.getGameProfile().id().toString();
        List<SharedGroupEntry> groups = loadSharedGroups();
        boolean removed = groups.removeIf(g -> g.id().equals(groupId) && g.authorId().equals(playerId));

        if (removed) {
            saveSharedGroups(groups);
            broadcastSharedGroups(player.level().getServer(), groups);
            player.sendSystemMessage(Component.literal("TakeItOut: group removed from server"));
        }
    }

    private static List<SharedGroupEntry> loadSharedGroups() {
        if (!Files.exists(SHARED_GROUPS_PATH)) return new ArrayList<>();
        try {
            JsonArray arr = GSON.fromJson(Files.readString(SHARED_GROUPS_PATH), JsonArray.class);
            if (arr == null) return new ArrayList<>();
            List<SharedGroupEntry> groups = new ArrayList<>();
            for (JsonElement el : arr) {
                if (!el.isJsonObject()) continue;
                JsonObject obj = el.getAsJsonObject();
                try {
                    String id = obj.get("id").getAsString();
                    String name = obj.get("name").getAsString();
                    String authorName = obj.get("authorName").getAsString();
                    String authorId = obj.get("authorId").getAsString();
                    List<SharedGroupDimension> dimensions = new ArrayList<>();
                    if (obj.has("dimensions") && obj.get("dimensions").isJsonArray()) {
                        for (JsonElement dimEl : obj.getAsJsonArray("dimensions")) {
                            if (!dimEl.isJsonObject()) continue;
                            JsonObject dimObj = dimEl.getAsJsonObject();
                            String dimension = dimObj.get("dimension").getAsString();
                            List<SharedSourceEntry> sources = new ArrayList<>();
                            if (dimObj.has("sources") && dimObj.get("sources").isJsonArray()) {
                                for (JsonElement srcEl : dimObj.getAsJsonArray("sources")) {
                                    if (!srcEl.isJsonObject()) continue;
                                    JsonObject srcObj = srcEl.getAsJsonObject();
                                    sources.add(new SharedSourceEntry(srcObj.get("pos").getAsLong(), srcObj.get("linked").getAsBoolean()));
                                }
                            }
                            dimensions.add(new SharedGroupDimension(dimension, sources));
                        }
                    }
                    groups.add(new SharedGroupEntry(id, name, authorName, authorId, dimensions));
                } catch (Exception ignored) {}
            }
            return groups;
        } catch (Exception e) {
            LOGGER.warn("Failed to load shared groups", e);
            return new ArrayList<>();
        }
    }

    private static void saveSharedGroups(List<SharedGroupEntry> groups) {
        try {
            Files.createDirectories(SHARED_GROUPS_PATH.getParent());
            JsonArray arr = new JsonArray();
            for (SharedGroupEntry group : groups) {
                JsonObject obj = new JsonObject();
                obj.addProperty("id", group.id());
                obj.addProperty("name", group.name());
                obj.addProperty("authorName", group.authorName());
                obj.addProperty("authorId", group.authorId());
                JsonArray dims = new JsonArray();
                for (SharedGroupDimension dim : group.dimensions()) {
                    JsonObject dimObj = new JsonObject();
                    dimObj.addProperty("dimension", dim.dimension());
                    JsonArray sources = new JsonArray();
                    for (SharedSourceEntry src : dim.sources()) {
                        JsonObject srcObj = new JsonObject();
                        srcObj.addProperty("pos", src.position());
                        srcObj.addProperty("linked", src.linked());
                        sources.add(srcObj);
                    }
                    dimObj.add("sources", sources);
                    dims.add(dimObj);
                }
                obj.add("dimensions", dims);
                arr.add(obj);
            }
            Files.writeString(SHARED_GROUPS_PATH, GSON.toJson(arr));
        } catch (IOException e) {
            LOGGER.warn("Failed to save shared groups", e);
        }
    }

    private static void broadcastSharedGroups(net.minecraft.server.MinecraftServer server, List<SharedGroupEntry> groups) {
        SharedGroupsListPayload packet = new SharedGroupsListPayload(groups);
        for (ServerPlayer p : server.getPlayerList().getPlayers()) {
            ServerPlayNetworking.send(p, packet);
        }
    }

    private static void handleGetShulkerStackPayload(ServerPlayer player, GetShulkerStackPayload payload) {
        int slotInShulker = payload.slot();
        int shulkerSlot = payload.shulker();
        boolean singleItemMode = payload.singleItemMode();

        if (!isValidInventorySlot(player, shulkerSlot)
                || shulkerSlot >= Math.min(36, player.getInventory().getContainerSize())
                || shulkerSlot == player.getInventory().getSelectedSlot()) {
            return;
        }

        ItemStack shulker = player.getInventory().getItem(shulkerSlot);
        if (shulker.isEmpty() || !isShulkerItem(shulker) || shulker.getCount() != 1) {
            return;
        }

        ItemUsageTracker usage = ITEM_USAGE.computeIfAbsent(player.getUUID(), id -> new ItemUsageTracker());
        usage.update(player);

        ItemContainerContents contents = shulker.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
        List<ItemStack> itemStacks = copyContainerContents(contents);

        if (slotInShulker < 0 || slotInShulker >= itemStacks.size()) {
            return;
        }

        ItemStack stackInShulker = itemStacks.get(slotInShulker);
        if (stackInShulker.isEmpty()) {
            return;
        }

        ItemStack extracted = stackInShulker.copy();
        if (singleItemMode) {
            extracted.setCount(1);
        }

        ItemStack remainingInShulker = stackInShulker.copy();
        remainingInShulker.shrink(extracted.getCount());
        ItemStack currentMainHand = player.getItemInHand(InteractionHand.MAIN_HAND).copy();

        if (currentMainHand.isEmpty()) {
            itemStacks.set(slotInShulker, remainingInShulker.isEmpty() ? ItemStack.EMPTY : remainingInShulker);
            shulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(itemStacks));

            usage.markUsed(extracted.getItem());
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            return;
        }

        int freeSlot = findFreeSlotMainInventoryFirst(player);

        if (freeSlot != -1) {
            itemStacks.set(slotInShulker, remainingInShulker.isEmpty() ? ItemStack.EMPTY : remainingInShulker);
            shulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(itemStacks));

            player.getInventory().setItem(freeSlot, currentMainHand);
            usage.markUsed(extracted.getItem());
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            return;
        }

        // Inventory is full: one block has to go into a shulker box to make room.
        // From here on, the source shulker's pending contents (itemStacks) already reflect the extraction.
        itemStacks.set(slotInShulker, remainingInShulker.isEmpty() ? ItemStack.EMPTY : remainingInShulker);
        List<ShulkerTarget> targets = collectShulkerTargets(player, shulkerSlot, itemStacks);

        // Candidates: normal blocks only (never tools, weapons, shulker boxes, ...). Main inventory before
        // hotbar, then least recently used first; ties keep the old order (last inventory slot first).
        int invSize = Math.min(36, player.getInventory().getContainerSize());
        List<Integer> victims = new ArrayList<>();
        for (int i = invSize - 1; i >= 0; --i) {
            if (canReplaceInventoryItem(player.getInventory().getItem(i))) {
                victims.add(i);
            }
        }
        victims.sort(Comparator
                .comparingInt((Integer i) -> i < HOTBAR_SIZE ? 1 : 0)
                .thenComparingLong(i -> usage.lastUsed(player.getInventory().getItem(i).getItem())));

        for (int i : victims) {
            ItemStack item = player.getInventory().getItem(i);
            if (!stashIntoBestShulker(player, shulkerSlot, targets, item.copy())) {
                continue;
            }

            player.getInventory().setItem(i, currentMainHand);
            usage.markUsed(extracted.getItem());
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            return;
        }

        player.sendOverlayMessage(Component.literal("TakeItOut: inventory full and no shulker box has room for a block"));
    }

    private static final int HOTBAR_SIZE = 9;

    /** Like {@code Inventory.getFreeSlot()}, but prefers the main inventory so the hotbar stays as it is. */
    private static int findFreeSlotMainInventoryFirst(ServerPlayer player) {
        int size = Math.min(36, player.getInventory().getContainerSize());
        for (int i = HOTBAR_SIZE; i < size; i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                return i;
            }
        }
        for (int i = 0; i < Math.min(HOTBAR_SIZE, size); i++) {
            if (player.getInventory().getItem(i).isEmpty()) {
                return i;
            }
        }
        return -1;
    }

    /**
     * A shulker box that may receive a stashed block. {@code contents} is a private copy (for the source box:
     * its pending contents after the extraction); it is only written back by {@link #stashIntoBestShulker}.
     */
    private record ShulkerTarget(int slot, List<ItemStack> contents, Set<Item> types) {
    }

    /**
     * Collects the possible target boxes once per request. Excluded: the selected hotbar slot (the main hand
     * is overwritten afterwards, so anything written into a box held there would be lost) and stacked boxes
     * (changing them would change every box of the stack).
     */
    private static List<ShulkerTarget> collectShulkerTargets(ServerPlayer player, int sourceShulkerSlot, List<ItemStack> sourceStacks) {
        int size = Math.min(36, player.getInventory().getContainerSize());
        int selected = player.getInventory().getSelectedSlot();

        // The source box is always among these: the request handler only accepts sources in slots 0-35.
        List<ShulkerTarget> targets = new ArrayList<>();
        for (int i = 0; i < size; i++) {
            if (i == selected) {
                continue;
            }

            List<ItemStack> contents;
            if (i == sourceShulkerSlot) {
                contents = sourceStacks;
            } else {
                ItemStack candidate = player.getInventory().getItem(i);
                if (!isShulkerItem(candidate) || candidate.getCount() != 1) {
                    continue;
                }
                contents = copyContainerContents(candidate.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY));
            }

            Set<Item> types = new HashSet<>();
            for (ItemStack stack : contents) {
                if (!stack.isEmpty()) {
                    types.add(stack.getItem());
                }
            }
            targets.add(new ShulkerTarget(i, contents, types));
        }
        return targets;
    }

    /**
     * Puts {@code toStash} completely into the best of the given shulker boxes and commits both that box and
     * the source box (whose pending contents are {@code sourceStacks}). Nothing is changed if no box can take
     * the whole stack.
     * <p>
     * Order of preference:
     * <ol>
     *     <li>a box that already contains this item (the one with the most of it),</li>
     *     <li>the source box the extracted item came from,</li>
     *     <li>any other box with room (the one with the fewest different item types).</li>
     * </ol>
     */
    private static boolean stashIntoBestShulker(ServerPlayer player, int sourceShulkerSlot, List<ShulkerTarget> targets, ItemStack toStash) {
        if (toStash.isEmpty()) {
            return false;
        }

        ShulkerTarget best = null;
        int bestTier = Integer.MAX_VALUE;
        long bestScore = Long.MIN_VALUE;
        List<ItemStack> bestResult = null;

        for (ShulkerTarget target : targets) {
            int sameItemCount = 0;
            if (target.types().contains(toStash.getItem())) {
                for (ItemStack stack : target.contents()) {
                    if (ItemStack.isSameItem(stack, toStash)) {
                        sameItemCount += stack.getCount();
                    }
                }
            }

            int tier;
            long score;
            if (sameItemCount > 0) {
                tier = 0;
                score = sameItemCount;
            } else if (target.slot() == sourceShulkerSlot) {
                tier = 1;
                score = 0;
            } else {
                tier = 2;
                score = -target.types().size();
            }

            if (tier > bestTier || (tier == bestTier && score <= bestScore)) {
                continue;
            }

            List<ItemStack> simulated = copyStacks(target.contents());
            if (!insertIntoShulker(simulated, toStash).isEmpty()) {
                continue;
            }

            best = target;
            bestTier = tier;
            bestScore = score;
            bestResult = simulated;
        }

        if (best == null) {
            return false;
        }

        ItemStack sourceShulker = player.getInventory().getItem(sourceShulkerSlot);
        if (best.slot() == sourceShulkerSlot) {
            sourceShulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(bestResult));
        } else {
            List<ItemStack> sourceStacks = targets.stream()
                    .filter(t -> t.slot() == sourceShulkerSlot)
                    .map(ShulkerTarget::contents)
                    .findFirst()
                    .orElse(null);
            if (sourceStacks == null) {
                return false; // cannot happen: the source box is never excluded (it is not the selected slot)
            }
            sourceShulker.set(DataComponents.CONTAINER, ItemContainerContents.fromItems(sourceStacks));
            player.getInventory().getItem(best.slot()).set(DataComponents.CONTAINER, ItemContainerContents.fromItems(bestResult));
        }
        return true;
    }

    private static List<ItemStack> copyStacks(List<ItemStack> stacks) {
        List<ItemStack> copy = new ArrayList<>(stacks.size());
        for (ItemStack stack : stacks) {
            copy.add(stack.copy());
        }
        return copy;
    }

    private static void handleGetWorldContainerStackPayload(ServerPlayer player, GetWorldContainerStackPayload payload) {
        handleWorldContainerStackRequest(
                player,
                payload.sources(),
                payload.stack(),
                payload.singleItemMode(),
                payload.fromUi(),
                payload.dumps(),
                null,
                ItemStack.EMPTY,
                0,
                false
        );
    }

    private static void handleGetWorldContainerStackV2Payload(ServerPlayer player, GetWorldContainerStackV2Payload payload) {
        handleWorldContainerStackRequest(
                player,
                payload.sources(),
                payload.stack(),
                payload.singleItemMode(),
                payload.fromUi(),
                payload.dumps(),
                payload.returnTargetOrNull(),
                payload.returnStack(),
                payload.returnCount(),
                true
        );
    }

    private static final DisplacedItemRouter.StackOps<ItemStack> ITEM_STACK_OPS = new DisplacedItemRouter.StackOps<>() {
        @Override
        public boolean isEmpty(ItemStack stack) {
            return stack == null || stack.isEmpty();
        }

        @Override
        public ItemStack empty() {
            return ItemStack.EMPTY;
        }

        @Override
        public ItemStack copy(ItemStack stack) {
            return stack == null ? ItemStack.EMPTY : stack.copy();
        }

        @Override
        public int getCount(ItemStack stack) {
            return stack == null || stack.isEmpty() ? 0 : stack.getCount();
        }

        @Override
        public int getMaxStackSize(ItemStack stack) {
            return stack == null || stack.isEmpty() ? 0 : stack.getMaxStackSize();
        }

        @Override
        public boolean canStackTogether(ItemStack existing, ItemStack incoming) {
            return !isEmpty(existing) && !isEmpty(incoming) && ItemStack.isSameItemSameComponents(existing, incoming);
        }

        @Override
        public ItemStack withCount(ItemStack stack, int count) {
            if (stack == null || stack.isEmpty() || count <= 0) {
                return ItemStack.EMPTY;
            }
            return stack.copyWithCount(count);
        }
    };

    private static DisplacedItemRouter.SlotContainer<ItemStack> wrapContainer(Container container) {
        if (container == null) {
            return null;
        }
        return new DisplacedItemRouter.SlotContainer<>() {
            @Override
            public int getSlotCount() {
                return container.getContainerSize();
            }

            @Override
            public ItemStack getSlot(int slot) {
                return container.getItem(slot);
            }

            @Override
            public void setSlot(int slot, ItemStack stack) {
                container.setItem(slot, stack == null || stack.isEmpty() ? ItemStack.EMPTY : stack);
            }

            @Override
            public int getMaxStackSize() {
                return container.getMaxStackSize();
            }

            @Override
            public boolean canPlaceItem(int slot, ItemStack stack) {
                return container.canPlaceItem(slot, stack);
            }

            @Override
            public void markChanged() {
                container.setChanged();
            }
        };
    }

    private static void handleWorldContainerStackRequest(
            ServerPlayer player,
            List<WorldContainerSource> sources,
            ItemStack requested,
            boolean singleItemMode,
            boolean fromUi,
            List<WorldContainerSource> dumps,
            WorldContainerSource returnTarget,
            ItemStack returnStack,
            int returnCount,
            boolean extendedResponse
    ) {
        if (requested == null || requested.isEmpty() || sources == null) {
            return;
        }

        List<WorldContainerSource> orderedSources = DisplacedItemRouter.normalizeOrderedSources(sources);
        List<WorldContainerSource> orderedDumps = DisplacedItemRouter.normalizeOrderedSources(dumps);

        if (fromUi && !allowAllItemsTake) {
            player.sendSystemMessage(Component.literal("TakeItOut: taking items via All Items tab is disabled on this server"));
            sendStackResponse(player, requested, false, null, 0, extendedResponse);
            return;
        }

        // Scenario 1: When at least one active dump container is configured, displaced items must go ONLY
        // to dump containers, never to regular linked containers or the source container.
        // Scenario 2: Only when no dump container is configured may returnItemsToContainer return a tracked
        // item back to its original source container before extracting.
        int returnedCount = orderedDumps.isEmpty()
                ? returnItemsToContainer(player, returnTarget, returnStack, returnCount, requested)
                : 0;

        int checked = 0;
        int invalidSourceCount = 0;
        int emptySourceCount = 0;
        int failedExtractCount = 0;
        int scanLimit = linkedContainerScanLimit;
        for (WorldContainerSource source : orderedSources) {
            if (checked >= scanLimit) {
                break;
            }
            checked++;

            BlockPos pos = BlockPos.of(source.position());
            Container inventory = getWorldContainerInventory(player, source);
            if (inventory == null) {
                invalidSourceCount++;
                continue;
            }

            int slot = getSlotWithStack(inventory, requested);
            if (slot != -1) {
                DisplacedItemRouter.ExtractionOperationContext<ItemStack> ctx =
                        DisplacedItemRouter.ExtractionOperationContext.create(
                                requested,
                                source,
                                slot,
                                orderedDumps,
                                orderedSources
                        );
                DisplacedItemRouter.ExtractionOutcome outcome =
                        extractFromWorldContainer(player, ctx, inventory, pos, singleItemMode);
                if (outcome == DisplacedItemRouter.ExtractionOutcome.SUCCESS) {
                    sendStackResponse(player, requested, true, ctx.sourceContainer(), returnedCount, extendedResponse);
                    if (returnedCount > 0) {
                        syncPlayerInventory(player);
                    }
                    LOGGER.debug(
                            "GetWorldContainerStack success: player={}, requested={}, pos={}, slot={}, singleItemMode={}, returned={}, mode={}, displacedTo={}",
                            player.getName().getString(),
                            requested,
                            pos,
                            slot,
                            singleItemMode,
                            returnedCount,
                            ctx.routingMode(),
                            ctx.destinationContainer()
                    );
                    return;
                }
                if (outcome == DisplacedItemRouter.ExtractionOutcome.STOPPED_DUMP_FULL
                        || outcome == DisplacedItemRouter.ExtractionOutcome.STOPPED_NO_SPACE) {
                    notifyRoutingStopped(player, requested, ctx.insertionStatus(), ctx.stopMessage());
                    sendStackResponse(player, requested, false, null, returnedCount, extendedResponse);
                    if (returnedCount > 0) {
                        syncPlayerInventory(player);
                    }
                    return;
                }
                failedExtractCount++;
            } else {
                emptySourceCount++;
            }
        }

        // Second pass: item not found directly — find a shulker box containing the most of the requested item
        if (!isShulkerItem(requested)) {
            int bestShulkerSlot = -1;
            int bestShulkerCount = 0;
            Container bestShulkerInventory = null;
            BlockPos bestShulkerPos = null;
            WorldContainerSource bestShulkerSource = null;

            int scanned = 0;
            for (WorldContainerSource source : orderedSources) {
                if (scanned >= scanLimit) break;
                scanned++;

                Container inventory = getWorldContainerInventory(player, source);
                if (inventory == null) continue;

                BlockPos pos = BlockPos.of(source.position());
                for (int i = 0; i < inventory.getContainerSize(); i++) {
                    ItemStack stack = inventory.getItem(i);
                    if (stack == null || stack.isEmpty() || !isShulkerItem(stack)) continue;

                    ItemContainerContents contents = stack.getOrDefault(DataComponents.CONTAINER, ItemContainerContents.EMPTY);
                    int count = 0;
                    for (ItemStack shulkerItem : copyContainerContents(contents)) {
                        if (!shulkerItem.isEmpty() && shulkerItem.is(requested.getItem())) {
                            count += shulkerItem.getCount();
                        }
                    }

                    if (count > bestShulkerCount) {
                        bestShulkerCount = count;
                        bestShulkerSlot = i;
                        bestShulkerInventory = inventory;
                        bestShulkerPos = pos;
                        bestShulkerSource = source;
                    }
                }
            }

            if (bestShulkerSlot != -1) {
                DisplacedItemRouter.ExtractionOperationContext<ItemStack> ctx =
                        DisplacedItemRouter.ExtractionOperationContext.create(
                                requested,
                                bestShulkerSource,
                                bestShulkerSlot,
                                orderedDumps,
                                orderedSources
                        );
                DisplacedItemRouter.ExtractionOutcome outcome =
                        extractFromWorldContainer(player, ctx, bestShulkerInventory, bestShulkerPos, true);
                if (outcome == DisplacedItemRouter.ExtractionOutcome.SUCCESS) {
                    sendStackResponse(player, requested, true, ctx.sourceContainer(), returnedCount, extendedResponse);
                    if (returnedCount > 0) {
                        syncPlayerInventory(player);
                    }
                    LOGGER.debug(
                            "GetWorldContainerStack shulker fallback success: player={}, requested={}, pos={}, slot={}, itemCount={}",
                            player.getName().getString(),
                            requested,
                            bestShulkerPos,
                            bestShulkerSlot,
                            bestShulkerCount
                    );
                    return;
                }
                if (outcome == DisplacedItemRouter.ExtractionOutcome.STOPPED_DUMP_FULL
                        || outcome == DisplacedItemRouter.ExtractionOutcome.STOPPED_NO_SPACE) {
                    notifyRoutingStopped(player, requested, ctx.insertionStatus(), ctx.stopMessage());
                    sendStackResponse(player, requested, false, null, returnedCount, extendedResponse);
                    if (returnedCount > 0) {
                        syncPlayerInventory(player);
                    }
                    return;
                }
            }
        }

        sendStackResponse(player, requested, false, null, returnedCount, extendedResponse);
        if (returnedCount > 0) {
            syncPlayerInventory(player);
        }
        LOGGER.debug(
                "GetWorldContainerStack miss: player={}, requested={}, sources={}, invalidSources={}, noMatchingStack={}, failedExtract={}",
                player.getName().getString(),
                requested,
                Math.min(orderedSources.size(), scanLimit),
                invalidSourceCount,
                emptySourceCount,
                failedExtractCount
        );
    }

    private static void notifyRoutingStopped(
            ServerPlayer player,
            ItemStack requested,
            DisplacedItemRouter.InsertionStatus status,
            String message
    ) {
        String effectiveMessage = (message == null || message.isBlank())
                ? (status == DisplacedItemRouter.InsertionStatus.DUMP_CONTAINERS_FULL
                ? DisplacedItemRouter.DUMP_FULL_MESSAGE
                : DisplacedItemRouter.NO_SPACE_MESSAGE)
                : message;
        String reason = status != null ? status.name() : DisplacedItemRouter.InsertionStatus.NO_DESTINATION_SPACE.name();

        if (ServerPlayNetworking.canSend(player, WorldContainerRoutingStoppedPayload.ID)) {
            ServerPlayNetworking.send(player, new WorldContainerRoutingStoppedPayload(
                    requested.copyWithCount(1),
                    reason,
                    effectiveMessage
            ));
        } else {
            player.sendOverlayMessage(Component.literal(effectiveMessage));
        }
    }

    private static void sendStackResponse(
            ServerPlayer player,
            ItemStack requested,
            boolean success,
            WorldContainerSource takenFrom,
            int returnedCount,
            boolean extendedResponse
    ) {
        if (extendedResponse) {
            ServerPlayNetworking.send(player, new WorldContainerStackResponseV2Payload(
                    requested.copyWithCount(1),
                    success,
                    takenFrom != null ? List.of(takenFrom) : List.of(),
                    returnedCount
            ));
        } else {
            ServerPlayNetworking.send(player, new WorldContainerStackResponsePayload(requested.copyWithCount(1), success));
        }
    }

    /**
     * Puts items matching {@code returnStack} from the player inventory back into {@code target}, freeing
     * inventory slots for the item that is about to be taken. Everything the client sent is re-validated
     * here: the target container goes through the same checks as any other linked source, and the amount
     * is recomputed from the actual inventory - {@code requestedCount} is only an upper bound.
     *
     * @return how many items were actually moved into the container
     */
    private static int returnItemsToContainer(
            ServerPlayer player,
            WorldContainerSource target,
            ItemStack returnStack,
            int requestedCount,
            ItemStack requested
    ) {
        if (target == null || returnStack == null || returnStack.isEmpty() || requestedCount <= 0) {
            return 0;
        }

        ServerLevel world = getSourceWorld(player, target);
        if (world == null) {
            return 0;
        }

        BlockPos targetPos = BlockPos.of(target.position());
        if (!world.hasChunkAt(targetPos)) {
            LOGGER.debug(
                    "Container return skipped: player={}, reason=chunk_not_loaded, pos={}",
                    player.getName().getString(),
                    targetPos
            );
            return 0;
        }

        Container container = getWorldContainerInventory(player, target);
        if (container == null) {
            return 0;
        }

        boolean componentSensitive = isShulkerItem(returnStack) || !returnStack.getComponentsPatch().isEmpty();
        int moved = 0;

        // The held slot is included on purpose: on Pick Block the held material is usually the one being
        // replaced. Returning it leaves the main hand empty, and extractFromWorldContainer then simply puts
        // the new item there instead of pushing the old one into the source container.
        for (int i = 0; i < Math.min(36, player.getInventory().getContainerSize()) && moved < requestedCount; i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (stack == null || stack.isEmpty() || !canReplaceInventoryItem(stack)) {
                continue;
            }

            boolean matches = componentSensitive
                    ? ItemStack.isSameItemSameComponents(stack, returnStack)
                    : stack.is(returnStack.getItem()) && stack.getComponentsPatch().isEmpty();
            if (!matches) {
                continue;
            }

            // Never give away what was just asked for.
            if (isShulkerItem(requested)
                    ? ItemStack.isSameItemSameComponents(stack, requested)
                    : stack.is(requested.getItem())) {
                continue;
            }

            // Only move stacks that fit completely - a partial move would not free the slot.
            if (!canInsertIntoContainer(container, stack)) {
                // The container may be full only because an earlier take pushed a foreign item into it.
                // For the held stack, swap places with that item: the held material goes home, the foreign
                // item lands in the hand and the take below moves it on into the new source container.
                if (i == player.getInventory().getSelectedSlot()
                        && swapWithDisplaced(player, target, container, i, stack, requested)) {
                    moved += stack.getCount();
                }
                continue;
            }

            int before = stack.getCount();
            ItemStack leftover = insertIntoContainer(container, stack.copy());
            int inserted = before - leftover.getCount();
            if (inserted > 0) {
                logLedgerInsert(player, target, stack.copyWithCount(inserted));
            }
            moved += inserted;
            // Whatever did not fit goes straight back into the same inventory slot, never on the ground.
            player.getInventory().setItem(i, leftover.isEmpty() ? ItemStack.EMPTY : leftover);
        }

        if (moved > 0) {
            syncWorldContainer(player, container);
            LOGGER.debug(
                    "Container return: player={}, item={}, moved={}, pos={}",
                    player.getName().getString(),
                    returnStack,
                    moved,
                    targetPos
            );
        }

        return moved;
    }
    private static void recordDisplaced(ServerPlayer player, WorldContainerSource source, ItemStack stack) {
        if (source == null || stack == null || stack.isEmpty()) {
            return;
        }
        List<ItemStack> items = DISPLACED_ITEMS
                .computeIfAbsent(player.getUUID(), uuid -> new LinkedHashMap<>())
                .computeIfAbsent(displacedKey(source), key -> new ArrayList<>());
        for (ItemStack existing : items) {
            if (ItemStack.isSameItemSameComponents(existing, stack)) {
                return;
            }
        }
        items.add(stack.copyWithCount(1));
    }

    private static String displacedKey(WorldContainerSource source) {
        return source.dimension() + "@" + source.position();
    }

    /**
     * Swaps the inventory stack in {@code inventorySlot} with a stack in {@code container} that an earlier take
     * displaced there. Both stacks only change places, so nothing can overflow.
     */
    private static boolean swapWithDisplaced(
            ServerPlayer player,
            WorldContainerSource target,
            Container container,
            int inventorySlot,
            ItemStack stack,
            ItemStack requested
    ) {
        Map<String, List<ItemStack>> perContainer = DISPLACED_ITEMS.get(player.getUUID());
        if (perContainer == null) {
            return false;
        }
        String key = displacedKey(target);
        List<ItemStack> displaced = perContainer.get(key);
        if (displaced == null || displaced.isEmpty()) {
            return false;
        }

        for (int k = 0; k < container.getContainerSize(); k++) {
            ItemStack inContainer = container.getItem(k);
            if (inContainer == null || inContainer.isEmpty() || !canReplaceInventoryItem(inContainer)) {
                continue;
            }
            if (inContainer.is(requested.getItem()) || !container.canPlaceItem(k, stack)) {
                continue;
            }

            ItemStack record = null;
            for (ItemStack candidate : displaced) {
                if (ItemStack.isSameItemSameComponents(candidate, inContainer)) {
                    record = candidate;
                    break;
                }
            }
            if (record == null) {
                continue;
            }

            container.setItem(k, stack.copy());
            player.getInventory().setItem(inventorySlot, inContainer.copy());
            logLedgerRemove(player, target, inContainer);
            logLedgerInsert(player, target, stack);
            // Forget the record only once no stack of that item is left in the container.
            boolean stillThere = false;
            for (int j = 0; j < container.getContainerSize(); j++) {
                if (ItemStack.isSameItemSameComponents(container.getItem(j), record)) {
                    stillThere = true;
                    break;
                }
            }
            if (!stillThere) {
                displaced.remove(record);
                if (displaced.isEmpty()) {
                    perContainer.remove(key);
                }
            }
            LOGGER.debug(
                    "Container return swap: player={}, returned={}, displacedOut={}, pos={}",
                    player.getName().getString(),
                    stack,
                    inContainer,
                    BlockPos.of(target.position())
            );
            return true;
        }
        return false;
    }

    private static void handleGetWorldContainerItemsPayload(ServerPlayer player, GetWorldContainerItemsPayload payload) {
        List<WorldContainerItemCount> items = new ArrayList<>();
        List<WorldContainerContents> containers = new ArrayList<>();

        if (payload.sources() == null) {
            ServerPlayNetworking.send(player, new WorldContainerItemsPayload(items, containers));
            return;
        }

        int checked = 0;
        int scanLimit = linkedContainerScanLimit;
        for (WorldContainerSource source : payload.sources()) {
            if (checked >= scanLimit) {
                break;
            }
            checked++;

            Container inventory = getWorldContainerInventory(player, source);
            List<WorldContainerItemCount> containerItems = new ArrayList<>();

            if (inventory == null) {
                containers.add(new WorldContainerContents(source, containerItems));
                continue;
            }

            for (int slot = 0; slot < inventory.getContainerSize(); slot++) {
                ItemStack stack = inventory.getItem(slot);
                if (stack == null || stack.isEmpty()) {
                    continue;
                }

                addItemCount(items, stack);
                addItemCount(containerItems, stack);
            }

            containers.add(new WorldContainerContents(source, containerItems));
        }

        ServerPlayNetworking.send(player, new WorldContainerItemsPayload(items, containers));
    }

    private static void handleDumpInventoryPayload(ServerPlayer player, DumpInventoryPayload payload) {
        if (payload.dumps() == null || payload.dumps().isEmpty()) {
            return;
        }

        for (int i = 0; i < Math.min(36, player.getInventory().getContainerSize()); i++) {
            ItemStack stack = player.getInventory().getItem(i);
            if (!canReplaceInventoryItem(stack)) {
                continue;
            }

            ItemStack remaining = stack.copy();
            for (WorldContainerSource dump : payload.dumps()) {
                if (remaining.isEmpty()) {
                    break;
                }
                Container dumpInventory = getWorldContainerInventory(player, dump);
                if (dumpInventory == null) {
                    continue;
                }
                ItemStack beforeInsert = remaining.copy();
                remaining = insertIntoContainer(dumpInventory, remaining);
                int insertedCount = beforeInsert.getCount() - remaining.getCount();
                if (insertedCount > 0) {
                    logLedgerInsert(player, dump, beforeInsert.copyWithCount(insertedCount));
                }
                syncWorldContainer(player, dumpInventory);
            }

            if (remaining.getCount() != stack.getCount()) {
                player.getInventory().setItem(i, remaining.isEmpty() ? ItemStack.EMPTY : remaining);
            }
        }

        syncPlayerInventory(player);
        LOGGER.debug("DumpInventory: player={}", player.getName().getString());
    }

    private static void addItemCount(List<WorldContainerItemCount> items, ItemStack stack) {
        ItemStack keyStack = stack.copyWithCount(1);
        boolean shulker = isShulkerItem(stack);

        for (int i = 0; i < items.size(); i++) {
            WorldContainerItemCount existing = items.get(i);
            boolean matches = shulker
                    ? ItemStack.isSameItemSameComponents(existing.stack(), keyStack)
                    : existing.stack().is(keyStack.getItem());
            if (matches) {
                items.set(i, new WorldContainerItemCount(existing.stack(), existing.count() + stack.getCount()));
                return;
            }
        }

        items.add(new WorldContainerItemCount(keyStack, stack.getCount()));
    }

    private static DisplacedItemRouter.ExtractionOutcome extractFromWorldContainer(
            ServerPlayer player,
            DisplacedItemRouter.ExtractionOperationContext<ItemStack> ctx,
            Container inventory,
            BlockPos pos,
            boolean singleItemMode
    ) {
        WorldContainerSource source = ctx.sourceContainer();
        int slot = ctx.sourceSlot();
        if (slot < 0 || slot >= inventory.getContainerSize()) {
            return DisplacedItemRouter.ExtractionOutcome.SOURCE_INVALID;
        }

        ItemStack stackInContainer = inventory.getItem(slot);
        if (stackInContainer == null || stackInContainer.isEmpty()) {
            return DisplacedItemRouter.ExtractionOutcome.SOURCE_INVALID;
        }

        ItemStack extracted = stackInContainer.copy();
        if (singleItemMode) {
            extracted.setCount(1);
        }

        ItemStack remainingInContainer = stackInContainer.copy();
        remainingInContainer.shrink(extracted.getCount());
        ItemStack currentMainHand = player.getItemInHand(InteractionHand.MAIN_HAND).copy();

        if (currentMainHand.isEmpty()) {
            inventory.setItem(slot, remainingInContainer.isEmpty() ? ItemStack.EMPTY : remainingInContainer);
            syncWorldContainer(player, inventory);
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            logLedgerRemove(player, source, extracted);
            return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
        }

        if (ItemStack.isSameItemSameComponents(currentMainHand, extracted)
                && currentMainHand.getCount() < currentMainHand.getMaxStackSize()) {
            int canAdd = Math.min(currentMainHand.getMaxStackSize() - currentMainHand.getCount(), extracted.getCount());
            ItemStack actualRemaining = stackInContainer.copy();
            actualRemaining.shrink(canAdd);
            inventory.setItem(slot, actualRemaining.isEmpty() ? ItemStack.EMPTY : actualRemaining);
            syncWorldContainer(player, inventory);
            currentMainHand.grow(canAdd);
            player.setItemInHand(InteractionHand.MAIN_HAND, currentMainHand);
            syncPlayerInventory(player);
            logLedgerRemove(player, source, extracted.copyWithCount(canAdd));
            return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
        }

        for (int i = 0; i < Math.min(36, player.getInventory().getContainerSize()); i++) {
            ItemStack invStack = player.getInventory().getItem(i);
            if (ItemStack.isSameItemSameComponents(invStack, extracted)
                    && invStack.getCount() < invStack.getMaxStackSize()) {
                int canAdd = Math.min(invStack.getMaxStackSize() - invStack.getCount(), extracted.getCount());
                ItemStack actualRemaining = stackInContainer.copy();
                actualRemaining.shrink(canAdd);
                inventory.setItem(slot, actualRemaining.isEmpty() ? ItemStack.EMPTY : actualRemaining);
                syncWorldContainer(player, inventory);
                invStack.grow(canAdd);
                player.getInventory().setItem(i, invStack);
                syncPlayerInventory(player);
                logLedgerRemove(player, source, extracted.copyWithCount(canAdd));
                return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
            }
        }

        int freeSlot = player.getInventory().getFreeSlot();
        if (freeSlot != -1) {
            inventory.setItem(slot, remainingInContainer.isEmpty() ? ItemStack.EMPTY : remainingInContainer);
            syncWorldContainer(player, inventory);
            player.getInventory().setItem(freeSlot, currentMainHand);
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            logLedgerRemove(player, source, extracted);
            return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
        }

        // Full inventory swap: tentatively reflect the extraction in the source container so that
        // if the extracted slot is now empty, the source container's available space is accurate.
        inventory.setItem(slot, remainingInContainer.isEmpty() ? ItemStack.EMPTY : remainingInContainer);

        Map<String, Container> resolvedContainers = new LinkedHashMap<>();
        String sourceKey = DisplacedItemRouter.sourceKey(source);
        resolvedContainers.put(sourceKey, inventory);

        DisplacedItemRouter.ContainerResolver<ItemStack> resolver = ref -> {
            String key = DisplacedItemRouter.sourceKey(ref);
            Container existing = resolvedContainers.get(key);
            if (existing != null) {
                return wrapContainer(existing);
            }
            Container resolved = getWorldContainerInventory(player, ref);
            if (resolved != null) {
                resolvedContainers.put(key, resolved);
            }
            return wrapContainer(resolved);
        };

        if (canReplaceInventoryItem(currentMainHand)
                && DisplacedItemRouter.tryInsertDisplaced(ctx, currentMainHand, resolver, ITEM_STACK_OPS)) {
            WorldContainerSource destSource = ctx.destinationContainer();
            Container destContainer = resolvedContainers.get(DisplacedItemRouter.sourceKey(destSource));
            syncWorldContainer(player, inventory);
            if (destContainer != null && destContainer != inventory) {
                syncWorldContainer(player, destContainer);
            }
            if (ctx.routingMode() == DisplacedItemRouter.RoutingMode.RETURN_TO_SOURCE
                    && sourceKey.equals(DisplacedItemRouter.sourceKey(destSource))) {
                recordDisplaced(player, source, currentMainHand);
            }
            player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
            syncPlayerInventory(player);
            logLedgerRemove(player, source, extracted);
            logLedgerInsert(player, destSource, currentMainHand);
            return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
        }

        int selectedSlot = player.getInventory().getSelectedSlot();
        for (int i = Math.min(36, player.getInventory().getContainerSize()) - 1; i >= 0; --i) {
            if (i == selectedSlot) {
                continue;
            }
            ItemStack item = player.getInventory().getItem(i);
            if (!canReplaceInventoryItem(item)) {
                continue;
            }

            if (DisplacedItemRouter.tryInsertDisplaced(ctx, item, resolver, ITEM_STACK_OPS)) {
                WorldContainerSource destSource = ctx.destinationContainer();
                Container destContainer = resolvedContainers.get(DisplacedItemRouter.sourceKey(destSource));
                syncWorldContainer(player, inventory);
                if (destContainer != null && destContainer != inventory) {
                    syncWorldContainer(player, destContainer);
                }
                if (ctx.routingMode() == DisplacedItemRouter.RoutingMode.RETURN_TO_SOURCE
                        && sourceKey.equals(DisplacedItemRouter.sourceKey(destSource))) {
                    recordDisplaced(player, source, item);
                }
                player.getInventory().setItem(i, currentMainHand);
                player.setItemInHand(InteractionHand.MAIN_HAND, extracted);
                syncPlayerInventory(player);
                logLedgerRemove(player, source, extracted);
                logLedgerInsert(player, destSource, item);
                return DisplacedItemRouter.ExtractionOutcome.SUCCESS;
            }
        }

        // Roll back the tentative extraction so no item is ever lost.
        inventory.setItem(slot, stackInContainer);
        if (ctx.insertionStatus() == DisplacedItemRouter.InsertionStatus.PENDING) {
            ctx.markFailed(currentMainHand);
        }

        LOGGER.debug(
                "GetWorldContainerStack aborted: player={}, reason={}, mode={}, pos={}, slot={}, currentHand={}, extracted={}",
                player.getName().getString(),
                ctx.insertionStatus(),
                ctx.routingMode(),
                pos,
                slot,
                currentMainHand,
                extracted
        );
        return ctx.routingMode() == DisplacedItemRouter.RoutingMode.DUMP
                ? DisplacedItemRouter.ExtractionOutcome.STOPPED_DUMP_FULL
                : DisplacedItemRouter.ExtractionOutcome.STOPPED_NO_SPACE;
    }

    private static ItemStack insertIntoShulker(List<ItemStack> itemStacks, ItemStack toInsert) {
        ItemStack remaining = toInsert.copy();

        for (int i = 0; i < itemStacks.size() && !remaining.isEmpty(); i++) {
            ItemStack existing = itemStacks.get(i);
            if (existing.isEmpty()) {
                continue;
            }

            if (!ItemStack.isSameItemSameComponents(existing, remaining)) {
                continue;
            }

            int max = existing.getMaxStackSize();
            int canMove = Math.min(max - existing.getCount(), remaining.getCount());
            if (canMove <= 0) {
                continue;
            }

            existing.grow(canMove);
            remaining.shrink(canMove);
        }

        for (int i = 0; i < itemStacks.size() && !remaining.isEmpty(); i++) {
            if (!itemStacks.get(i).isEmpty()) {
                continue;
            }

            int move = Math.min(remaining.getCount(), remaining.getMaxStackSize());
            ItemStack moved = remaining.copy();
            moved.setCount(move);
            itemStacks.set(i, moved);
            remaining.shrink(move);
        }

        return remaining;
    }

    private static boolean canInsertIntoContainer(Container inventory, ItemStack toInsert) {
        int remaining = toInsert.getCount();

        for (int i = 0; i < inventory.getContainerSize() && remaining > 0; i++) {
            ItemStack existing = inventory.getItem(i);
            if (existing == null || existing.isEmpty()) {
                continue;
            }

            if (!ItemStack.isSameItemSameComponents(existing, toInsert)) {
                continue;
            }

            int max = Math.min(existing.getMaxStackSize(), inventory.getMaxStackSize());
            remaining -= Math.max(0, max - existing.getCount());
        }

        for (int i = 0; i < inventory.getContainerSize() && remaining > 0; i++) {
            ItemStack existing = inventory.getItem(i);
            if (existing != null && !existing.isEmpty()) {
                continue;
            }

            if (!inventory.canPlaceItem(i, toInsert)) {
                continue;
            }

            remaining -= Math.min(toInsert.getMaxStackSize(), inventory.getMaxStackSize());
        }

        return remaining <= 0;
    }

    private static ItemStack insertIntoContainer(Container inventory, ItemStack toInsert) {
        ItemStack remaining = toInsert.copy();

        for (int i = 0; i < inventory.getContainerSize() && !remaining.isEmpty(); i++) {
            ItemStack existing = inventory.getItem(i);
            if (existing == null || existing.isEmpty()) {
                continue;
            }

            if (!ItemStack.isSameItemSameComponents(existing, remaining)) {
                continue;
            }

            int max = Math.min(existing.getMaxStackSize(), inventory.getMaxStackSize());
            int canMove = Math.min(max - existing.getCount(), remaining.getCount());
            if (canMove <= 0) {
                continue;
            }

            existing.grow(canMove);
            remaining.shrink(canMove);
        }

        for (int i = 0; i < inventory.getContainerSize() && !remaining.isEmpty(); i++) {
            ItemStack existing = inventory.getItem(i);
            if (existing != null && !existing.isEmpty()) {
                continue;
            }

            if (!inventory.canPlaceItem(i, remaining)) {
                continue;
            }

            int move = Math.min(remaining.getCount(), Math.min(remaining.getMaxStackSize(), inventory.getMaxStackSize()));
            ItemStack moved = remaining.copy();
            moved.setCount(move);
            inventory.setItem(i, moved);
            remaining.shrink(move);
        }

        return remaining;
    }

    private static int getSlotWithStack(Container inventory, ItemStack stackReference) {
        boolean shulker = isShulkerItem(stackReference);
        for (int i = 0; i < inventory.getContainerSize(); ++i) {
            ItemStack stack = inventory.getItem(i);
            if (stack != null && !stack.isEmpty()) {
                boolean matches = shulker
                        ? ItemStack.isSameItemSameComponents(stack, stackReference)
                        : stack.is(stackReference.getItem());
                if (matches) return i;
            }
        }
        return -1;
    }

    private static Container getWorldContainerInventory(ServerPlayer player, WorldContainerSource source) {
        ServerLevel world = getSourceWorld(player, source);
        if (world == null) {
            return null;
        }

        BlockPos pos = BlockPos.of(source.position());
        if (!world.hasChunkAt(pos)) {
            return null;
        }
        BlockState state = world.getBlockState(pos);
        Block block = state.getBlock();
        Container inventory = null;

        if (block instanceof ChestBlock chestBlock) {
            inventory = ChestBlock.getContainer(chestBlock, state, world, pos, true);
        } else if (block instanceof ShulkerBoxBlock || block instanceof BarrelBlock) {
            BlockEntity blockEntity = world.getBlockEntity(pos);
            if (blockEntity instanceof Container container) {
                inventory = container;
            }
        }

        return inventory;
    }

    private static ServerLevel getSourceWorld(ServerPlayer player, WorldContainerSource source) {
        if (source == null || source.dimension() == null || source.dimension().isBlank()) {
            return null;
        }

        String playerDimension = player.level().dimension().identifier().toString();
        if (linkedContainerExchangeMode == LinkedContainerExchangeMode.DISABLED) {
            LOGGER.warn(
                    "World container source blocked by server config: player={}, reason=disabled, playerDimension={}, sourceDimension={}, pos={}",
                    player.getName().getString(),
                    playerDimension,
                    source.dimension(),
                    BlockPos.of(source.position())
            );
            return null;
        }

        if (linkedContainerExchangeMode == LinkedContainerExchangeMode.SAME_DIMENSION && !playerDimension.equals(source.dimension())) {
            LOGGER.warn(
                    "World container source blocked by server config: player={}, reason=same_dimension_only, playerDimension={}, sourceDimension={}, pos={}",
                    player.getName().getString(),
                    playerDimension,
                    source.dimension(),
                    BlockPos.of(source.position())
            );
            return null;
        }

        if (!isDimensionAllowedForExchange(playerDimension) || !isDimensionAllowedForExchange(source.dimension())) {
            LOGGER.warn(
                    "World container source blocked by server config: player={}, playerDimension={}, sourceDimension={}, pos={}",
                    player.getName().getString(),
                    playerDimension,
                    source.dimension(),
                    BlockPos.of(source.position())
            );
            return null;
        }

        Identifier dimensionId;
        try {
            dimensionId = Identifier.parse(source.dimension());
        } catch (Exception ignored) {
            return null;
        }

        ResourceKey<net.minecraft.world.level.Level> worldKey = ResourceKey.create(Registries.DIMENSION, dimensionId);
        return player.level().getServer().getLevel(worldKey);
    }

    private static boolean isDimensionAllowedForExchange(String dimension) {
        return ALLOWED_EXCHANGE_DIMENSIONS.isEmpty() || ALLOWED_EXCHANGE_DIMENSIONS.contains(dimension);
    }

    private static void loadServerConfig() {
        ALLOWED_EXCHANGE_DIMENSIONS.clear();
        linkedContainerExchangeMode = LinkedContainerExchangeMode.CROSS_DIMENSION;
        linkedContainerScanLimit = DEFAULT_LINKED_CONTAINER_SCAN_LIMIT;
        allowAllItemsTake = true;

        if (!Files.exists(SERVER_CONFIG_PATH)) {
            saveDefaultServerConfig();
            LOGGER.info("Server config created: {}", SERVER_CONFIG_PATH);
            return;
        }

        try {
            JsonObject root = GSON.fromJson(Files.readString(SERVER_CONFIG_PATH), JsonObject.class);
            if (root == null || !root.has(ALLOWED_EXCHANGE_DIMENSIONS_KEY) || !root.get(ALLOWED_EXCHANGE_DIMENSIONS_KEY).isJsonArray()) {
                saveDefaultServerConfig();
                return;
            }

            if (root.has(LINKED_CONTAINER_EXCHANGE_MODE_KEY)) {
                linkedContainerExchangeMode = LinkedContainerExchangeMode.fromString(root.get(LINKED_CONTAINER_EXCHANGE_MODE_KEY).getAsString());
            }

            if (root.has(LINKED_CONTAINER_SCAN_LIMIT_KEY)) {
                linkedContainerScanLimit = parseLinkedContainerScanLimit(root.get(LINKED_CONTAINER_SCAN_LIMIT_KEY));
            } else {
                root.addProperty(LINKED_CONTAINER_SCAN_LIMIT_KEY, linkedContainerScanLimit);
                saveServerConfig(root);
            }

            if (root.has(ALLOW_ALL_ITEMS_TAKE_KEY)) {
                allowAllItemsTake = root.get(ALLOW_ALL_ITEMS_TAKE_KEY).getAsBoolean();
            } else {
                root.addProperty(ALLOW_ALL_ITEMS_TAKE_KEY, allowAllItemsTake);
                saveServerConfig(root);
            }

            JsonArray allowedDimensions = root.getAsJsonArray(ALLOWED_EXCHANGE_DIMENSIONS_KEY);
            for (JsonElement element : allowedDimensions) {
                if (!element.isJsonPrimitive()) {
                    continue;
                }

                String dimension = element.getAsString();
                if (dimension == null || dimension.isBlank()) {
                    continue;
                }

                try {
                    Identifier.parse(dimension);
                    ALLOWED_EXCHANGE_DIMENSIONS.add(dimension);
                } catch (Exception e) {
                    LOGGER.warn("Ignoring invalid TakeItOut exchange dimension in server config: {}", dimension);
                }
            }

            LOGGER.info(
                    "Server config loaded: linkedContainerExchangeMode={}, linkedContainerScanLimit={}, allowAllItemsTake={}, allowedExchangeDimensions={}",
                    linkedContainerExchangeMode.id,
                    linkedContainerScanLimit,
                    allowAllItemsTake,
                    ALLOWED_EXCHANGE_DIMENSIONS.isEmpty() ? "all" : ALLOWED_EXCHANGE_DIMENSIONS
            );
        } catch (Exception e) {
            LOGGER.warn("Failed to load TakeItOut server config, using defaults", e);
        }
    }

    private static int parseLinkedContainerScanLimit(JsonElement element) {
        if (element == null || !element.isJsonPrimitive()) {
            LOGGER.warn(
                    "Invalid TakeItOut linked container scan limit '{}', using {}",
                    element,
                    DEFAULT_LINKED_CONTAINER_SCAN_LIMIT
            );
            return DEFAULT_LINKED_CONTAINER_SCAN_LIMIT;
        }

        int limit;
        try {
            limit = element.getAsInt();
        } catch (Exception e) {
            LOGGER.warn(
                    "Invalid TakeItOut linked container scan limit '{}', using {}",
                    element,
                    DEFAULT_LINKED_CONTAINER_SCAN_LIMIT
            );
            return DEFAULT_LINKED_CONTAINER_SCAN_LIMIT;
        }

        if (limit < 1) {
            LOGGER.warn(
                    "Invalid TakeItOut linked container scan limit '{}', using {}",
                    limit,
                    DEFAULT_LINKED_CONTAINER_SCAN_LIMIT
            );
            return DEFAULT_LINKED_CONTAINER_SCAN_LIMIT;
        }

        return limit;
    }

    private static void saveDefaultServerConfig() {
        JsonObject root = new JsonObject();
        root.addProperty(LINKED_CONTAINER_EXCHANGE_MODE_KEY, linkedContainerExchangeMode.id);
        root.addProperty(LINKED_CONTAINER_SCAN_LIMIT_KEY, linkedContainerScanLimit);
        root.addProperty(ALLOW_ALL_ITEMS_TAKE_KEY, allowAllItemsTake);
        root.add(ALLOWED_EXCHANGE_DIMENSIONS_KEY, new JsonArray());

        saveServerConfig(root);
    }

    private static void saveServerConfig(JsonObject root) {
        try {
            Files.createDirectories(SERVER_CONFIG_PATH.getParent());
            Files.writeString(SERVER_CONFIG_PATH, GSON.toJson(root));
        } catch (IOException e) {
            LOGGER.warn("Failed to write TakeItOut server config", e);
        }
    }

    private static boolean isValidInventorySlot(ServerPlayer player, int slot) {
        return slot >= 0 && slot < player.getInventory().getContainerSize();
    }

    private static List<ItemStack> copyContainerContents(ItemContainerContents contents) {
        NonNullList<ItemStack> stacks = NonNullList.withSize(27, ItemStack.EMPTY);
        contents.copyInto(stacks);
        return stacks;
    }

    private static boolean isShulkerItem(ItemStack item) {
        return !item.isEmpty()
                && item.getItem() instanceof BlockItem blockItem
                && blockItem.getBlock() instanceof ShulkerBoxBlock;
    }

    private static boolean canReplaceInventoryItem(ItemStack item) {
        if (item == null || item.isEmpty()) {
            return false;
        }

        if (item.is(ItemTags.HOES)
                || item.is(ItemTags.AXES)
                || item.is(ItemTags.SHOVELS)) {
            return false;
        }

        if (!(item.getItem() instanceof BlockItem blockItem)) {
            return false;
        }

        return !(blockItem.getBlock() instanceof ShulkerBoxBlock)
                && !(blockItem.getBlock() instanceof EnderChestBlock);
    }

    private static void syncPlayerInventory(ServerPlayer player) {
        player.getInventory().setChanged();
        player.inventoryMenu.broadcastChanges();
        player.containerMenu.broadcastChanges();
        // broadcastChanges() only sends slots whose server value changed. If the client mispredicted
        // a slot (e.g. it showed a block as consumed but the server rejected the placement), the server
        // value is unchanged and the client keeps an "invisible" item. Force a full resync.
        player.inventoryMenu.sendAllDataToRemote();
    }

    private static void syncWorldContainer(ServerPlayer player, Container inventory) {
        inventory.setChanged();
        player.containerMenu.broadcastChanges();
    }

    private static void logLedgerRemove(ServerPlayer player, WorldContainerSource source, ItemStack stack) {
        if (!LEDGER_LOADED || source == null || stack == null || stack.isEmpty()) {
            return;
        }

        ServerLevel world = getSourceWorld(player, source);
        if (world == null) {
            return;
        }

        try {
            LedgerCompat.logItemRemove(player, world, BlockPos.of(source.position()), stack);
        } catch (RuntimeException | LinkageError e) {
            LOGGER.warn("Failed to log a TakeItOut item removal to Ledger", e);
        }
    }

    private static void logLedgerInsert(ServerPlayer player, WorldContainerSource source, ItemStack stack) {
        if (!LEDGER_LOADED || source == null || stack == null || stack.isEmpty()) {
            return;
        }

        ServerLevel world = getSourceWorld(player, source);
        if (world == null) {
            return;
        }

        try {
            LedgerCompat.logItemInsert(player, world, BlockPos.of(source.position()), stack);
        } catch (RuntimeException | LinkageError e) {
            LOGGER.warn("Failed to log a TakeItOut item insertion to Ledger", e);
        }
    }

    /**
     * Approximates "when was this block last used" without any mixin: Minecraft already counts per player how
     * often each item was used (placing a block counts). At every TakeItOut shulker request the counts of the
     * blocks in the inventory are compared with the previous request; a changed count means "used since then".
     * Time is measured in requests, which is precise enough to tell often-used from long-unused blocks.
     */
    private static final class ItemUsageTracker {
        private long requestNumber = 0;
        private final Map<Item, Integer> lastCount = new HashMap<>();
        private final Map<Item, Long> lastUsedAt = new HashMap<>();

        void update(ServerPlayer player) {
            requestNumber++;
            int size = Math.min(36, player.getInventory().getContainerSize());
            for (int i = 0; i < size; i++) {
                ItemStack stack = player.getInventory().getItem(i);
                if (stack.isEmpty() || !(stack.getItem() instanceof BlockItem)) {
                    continue;
                }

                Item item = stack.getItem();
                int count = player.getStats().getValue(Stats.ITEM_USED.get(item));
                Integer previous = lastCount.put(item, count);
                // New in the inventory, or used since the last request: counts as "just used".
                if (previous == null || previous != count) {
                    lastUsedAt.put(item, requestNumber);
                }
            }
        }

        /** Taken out by TakeItOut: treat as just used so it is not stashed again right away. */
        void markUsed(Item item) {
            lastUsedAt.put(item, requestNumber);
        }

        /** Higher = used (or taken, or first seen) more recently. */
        long lastUsed(Item item) {
            return lastUsedAt.getOrDefault(item, 0L);
        }
    }
}
