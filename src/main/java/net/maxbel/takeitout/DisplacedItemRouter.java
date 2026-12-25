package net.maxbel.takeitout;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/**
 * Deterministic routing engine for displaced items when a player's inventory is full during a linked
 * world-container extraction.
 *
 * <p>Routing priority:
 * <ol>
 *     <li>If at least one active dump container is configured ({@link RoutingMode#DUMP}):
 *         displaced items are routed strictly to dump containers in their deterministic order.
 *         Source containers and other linked containers are never used. If all dump containers are
 *         full or unavailable, the operation stops with {@link InsertionStatus#DUMP_CONTAINERS_FULL}.</li>
 *     <li>If no active dump container is configured ({@link RoutingMode#RETURN_TO_SOURCE}):
 *         displaced items are routed first to the actual source container from which the stack was
 *         extracted, then to the remaining linked containers in deterministic order. If none has
 *         room, the operation stops with {@link InsertionStatus#NO_DESTINATION_SPACE}.</li>
 * </ol>
 */
public final class DisplacedItemRouter {

    public static final String DUMP_FULL_MESSAGE = "TakeItOut: dump-контейнеры заполнены — операция остановлена.";
    public static final String NO_SPACE_MESSAGE = "TakeItOut: нет свободного места в связанных контейнерах — операция остановлена.";

    private DisplacedItemRouter() {
    }

    public enum RoutingMode {
        DUMP,
        RETURN_TO_SOURCE
    }

    public enum InsertionStatus {
        PENDING,
        INSERTED,
        DUMP_CONTAINERS_FULL,
        NO_DESTINATION_SPACE
    }

    /**
     * Minimal container abstraction so both live Minecraft {@code Container} instances and unit-test
     * fakes execute the exact same routing and insertion code.
     */
    public interface SlotContainer<T> {
        int getSlotCount();

        T getSlot(int slot);

        void setSlot(int slot, T stack);

        int getMaxStackSize();

        boolean canPlaceItem(int slot, T stack);

        void markChanged();
    }

    /**
     * Minimal stack operations abstraction paired with {@link SlotContainer}.
     */
    public interface StackOps<T> {
        boolean isEmpty(T stack);

        T empty();

        T copy(T stack);

        int getCount(T stack);

        int getMaxStackSize(T stack);

        boolean canStackTogether(T existing, T incoming);

        T withCount(T stack, int count);
    }

    @FunctionalInterface
    public interface ContainerResolver<T> {
        /**
         * Resolves a container reference to a loaded, accessible container, or {@code null} if
         * unloaded, blocked, or no longer a valid container.
         */
        SlotContainer<T> resolve(Takeitout.WorldContainerSource source);
    }

    /**
     * Explicit operation context preserved from the moment a source container is chosen through the
     * completion (or rollback) of a full-inventory swap.
     */
    public static final class ExtractionOperationContext<T> {
        private final T requestedStack;
        private final Takeitout.WorldContainerSource sourceContainer;
        private final int sourceSlot;
        private final RoutingMode routingMode;
        private final List<Takeitout.WorldContainerSource> orderedDumps;
        private final List<Takeitout.WorldContainerSource> orderedLinkedContainers;

        private T displacedStack;
        private Takeitout.WorldContainerSource destinationContainer;
        private InsertionStatus insertionStatus = InsertionStatus.PENDING;
        private String stopMessage;

        private ExtractionOperationContext(
                T requestedStack,
                Takeitout.WorldContainerSource sourceContainer,
                int sourceSlot,
                List<Takeitout.WorldContainerSource> orderedDumps,
                List<Takeitout.WorldContainerSource> orderedLinkedContainers
        ) {
            this.requestedStack = requestedStack;
            this.sourceContainer = Objects.requireNonNull(sourceContainer, "sourceContainer");
            this.sourceSlot = sourceSlot;
            this.orderedDumps = normalizeOrderedSources(orderedDumps);
            this.orderedLinkedContainers = normalizeOrderedSources(orderedLinkedContainers);
            this.routingMode = this.orderedDumps.isEmpty() ? RoutingMode.RETURN_TO_SOURCE : RoutingMode.DUMP;
        }

        public static <T> ExtractionOperationContext<T> create(
                T requestedStack,
                Takeitout.WorldContainerSource sourceContainer,
                int sourceSlot,
                List<Takeitout.WorldContainerSource> orderedDumps,
                List<Takeitout.WorldContainerSource> orderedLinkedContainers
        ) {
            return new ExtractionOperationContext<>(
                    requestedStack,
                    sourceContainer,
                    sourceSlot,
                    orderedDumps,
                    orderedLinkedContainers
            );
        }

        public T requestedStack() {
            return requestedStack;
        }

        public Takeitout.WorldContainerSource sourceContainer() {
            return sourceContainer;
        }

        public int sourceSlot() {
            return sourceSlot;
        }

        public RoutingMode routingMode() {
            return routingMode;
        }

        public List<Takeitout.WorldContainerSource> orderedDumps() {
            return orderedDumps;
        }

        public List<Takeitout.WorldContainerSource> orderedLinkedContainers() {
            return orderedLinkedContainers;
        }

        public T displacedStack() {
            return displacedStack;
        }

        public Takeitout.WorldContainerSource destinationContainer() {
            return destinationContainer;
        }

        public InsertionStatus insertionStatus() {
            return insertionStatus;
        }

        public String stopMessage() {
            return stopMessage;
        }

        void markInserted(T displaced, Takeitout.WorldContainerSource destination) {
            this.displacedStack = displaced;
            this.destinationContainer = destination;
            this.insertionStatus = InsertionStatus.INSERTED;
            this.stopMessage = null;
        }

        public void markFailed(T displaced) {
            this.displacedStack = displaced;
            this.destinationContainer = null;
            if (this.routingMode == RoutingMode.DUMP) {
                this.insertionStatus = InsertionStatus.DUMP_CONTAINERS_FULL;
                this.stopMessage = DUMP_FULL_MESSAGE;
            } else {
                this.insertionStatus = InsertionStatus.NO_DESTINATION_SPACE;
                this.stopMessage = NO_SPACE_MESSAGE;
            }
        }
    }

    /**
     * Deduplicates container references while preserving their exact deterministic order.
     */
    public static List<Takeitout.WorldContainerSource> normalizeOrderedSources(List<Takeitout.WorldContainerSource> sources) {
        if (sources == null || sources.isEmpty()) {
            return List.of();
        }
        Map<String, Takeitout.WorldContainerSource> ordered = new LinkedHashMap<>();
        for (Takeitout.WorldContainerSource source : sources) {
            if (source == null || source.dimension() == null || source.dimension().isBlank()) {
                continue;
            }
            ordered.putIfAbsent(sourceKey(source), source);
        }
        return Collections.unmodifiableList(new ArrayList<>(ordered.values()));
    }

    public static String sourceKey(Takeitout.WorldContainerSource source) {
        return source.dimension() + "|" + source.position();
    }

    /**
     * Builds the deterministic, prioritized list of candidate destination containers for a displaced item.
     */
    public static List<Takeitout.WorldContainerSource> buildCandidateDestinations(ExtractionOperationContext<?> ctx) {
        if (ctx.routingMode() == RoutingMode.DUMP) {
            return ctx.orderedDumps();
        }

        List<Takeitout.WorldContainerSource> candidates = new ArrayList<>();
        String sourceId = sourceKey(ctx.sourceContainer());
        candidates.add(ctx.sourceContainer());

        for (Takeitout.WorldContainerSource linked : ctx.orderedLinkedContainers()) {
            if (!sourceId.equals(sourceKey(linked))) {
                candidates.add(linked);
            }
        }
        return Collections.unmodifiableList(candidates);
    }

    /**
     * Attempts to insert the entire {@code displacedStack} into the highest-priority valid destination
     * according to {@link #buildCandidateDestinations(ExtractionOperationContext)}.
     *
     * <p>Never performs a partial insertion: if no single allowed container can accept the complete
     * stack, all containers remain untouched and the context is marked failed.
     *
     * @return {@code true} if the entire stack was inserted, {@code false} otherwise
     */
    public static <T> boolean tryInsertDisplaced(
            ExtractionOperationContext<T> ctx,
            T displacedStack,
            ContainerResolver<T> resolver,
            StackOps<T> ops
    ) {
        if (ctx == null || resolver == null || ops == null || displacedStack == null || ops.isEmpty(displacedStack)) {
            return false;
        }

        List<Takeitout.WorldContainerSource> candidates = buildCandidateDestinations(ctx);
        for (Takeitout.WorldContainerSource candidate : candidates) {
            SlotContainer<T> container = resolver.resolve(candidate);
            if (container == null) {
                continue;
            }
            if (!canInsertCompletely(container, displacedStack, ops)) {
                continue;
            }

            T leftover = insertIntoContainer(container, displacedStack, ops);
            if (!ops.isEmpty(leftover)) {
                // Defensive guard: canInsertCompletely already verified capacity, so this should not happen.
                continue;
            }
            container.markChanged();
            ctx.markInserted(ops.copy(displacedStack), candidate);
            return true;
        }

        ctx.markFailed(ops.copy(displacedStack));
        return false;
    }

    /**
     * Checks whether {@code container} can accept the entire {@code toInsert} stack, accounting for
     * partial matching stacks, empty slots, per-item max stack size, and container max stack size.
     */
    public static <T> boolean canInsertCompletely(SlotContainer<T> container, T toInsert, StackOps<T> ops) {
        if (container == null || toInsert == null || ops.isEmpty(toInsert)) {
            return false;
        }

        int remaining = ops.getCount(toInsert);
        int containerMax = container.getMaxStackSize();

        for (int i = 0; i < container.getSlotCount() && remaining > 0; i++) {
            T existing = container.getSlot(i);
            if (existing == null || ops.isEmpty(existing)) {
                continue;
            }
            if (!ops.canStackTogether(existing, toInsert)) {
                continue;
            }
            int max = Math.min(ops.getMaxStackSize(existing), containerMax);
            remaining -= Math.max(0, max - ops.getCount(existing));
        }

        for (int i = 0; i < container.getSlotCount() && remaining > 0; i++) {
            T existing = container.getSlot(i);
            if (existing != null && !ops.isEmpty(existing)) {
                continue;
            }
            if (!container.canPlaceItem(i, toInsert)) {
                continue;
            }
            remaining -= Math.min(ops.getMaxStackSize(toInsert), containerMax);
        }

        return remaining <= 0;
    }

    /**
     * Inserts {@code toInsert} into {@code container} (filling partial stacks first, then empty slots)
     * and returns any leftover stack (empty when fully inserted).
     */
    public static <T> T insertIntoContainer(SlotContainer<T> container, T toInsert, StackOps<T> ops) {
        T remaining = ops.copy(toInsert);
        int containerMax = container.getMaxStackSize();

        for (int i = 0; i < container.getSlotCount() && !ops.isEmpty(remaining); i++) {
            T existing = container.getSlot(i);
            if (existing == null || ops.isEmpty(existing)) {
                continue;
            }
            if (!ops.canStackTogether(existing, remaining)) {
                continue;
            }
            int max = Math.min(ops.getMaxStackSize(existing), containerMax);
            int canMove = Math.min(max - ops.getCount(existing), ops.getCount(remaining));
            if (canMove <= 0) {
                continue;
            }
            container.setSlot(i, ops.withCount(existing, ops.getCount(existing) + canMove));
            int newRemCount = ops.getCount(remaining) - canMove;
            remaining = newRemCount <= 0 ? ops.empty() : ops.withCount(remaining, newRemCount);
        }

        for (int i = 0; i < container.getSlotCount() && !ops.isEmpty(remaining); i++) {
            T existing = container.getSlot(i);
            if (existing != null && !ops.isEmpty(existing)) {
                continue;
            }
            if (!container.canPlaceItem(i, remaining)) {
                continue;
            }
            int move = Math.min(ops.getCount(remaining), Math.min(ops.getMaxStackSize(remaining), containerMax));
            if (move <= 0) {
                continue;
            }
            container.setSlot(i, ops.withCount(remaining, move));
            int newRemCount = ops.getCount(remaining) - move;
            remaining = newRemCount <= 0 ? ops.empty() : ops.withCount(remaining, newRemCount);
        }

        return remaining;
    }

    /**
     * Result of a full-inventory extraction attempt against a specific source container.
     */
    public enum ExtractionOutcome {
        SUCCESS,
        SOURCE_INVALID,
        STOPPED_DUMP_FULL,
        STOPPED_NO_SPACE
    }
}
