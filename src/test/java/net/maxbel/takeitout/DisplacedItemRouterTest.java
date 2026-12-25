package net.maxbel.takeitout;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DisplacedItemRouterTest {

    private static final String OVERWORLD = "minecraft:overworld";

    private record FakeStack(String itemId, int count, int maxStackSize) {
        static final FakeStack EMPTY = new FakeStack("", 0, 64);

        boolean isEmpty() {
            return count <= 0 || itemId.isEmpty();
        }
    }

    private static final DisplacedItemRouter.StackOps<FakeStack> FAKE_OPS = new DisplacedItemRouter.StackOps<>() {
        @Override
        public boolean isEmpty(FakeStack stack) {
            return stack == null || stack.isEmpty();
        }

        @Override
        public FakeStack empty() {
            return FakeStack.EMPTY;
        }

        @Override
        public FakeStack copy(FakeStack stack) {
            return stack == null ? FakeStack.EMPTY : new FakeStack(stack.itemId(), stack.count(), stack.maxStackSize());
        }

        @Override
        public int getCount(FakeStack stack) {
            return isEmpty(stack) ? 0 : stack.count();
        }

        @Override
        public int getMaxStackSize(FakeStack stack) {
            return isEmpty(stack) ? 0 : stack.maxStackSize();
        }

        @Override
        public boolean canStackTogether(FakeStack existing, FakeStack incoming) {
            return !isEmpty(existing) && !isEmpty(incoming)
                    && Objects.equals(existing.itemId(), incoming.itemId())
                    && existing.maxStackSize() == incoming.maxStackSize();
        }

        @Override
        public FakeStack withCount(FakeStack stack, int count) {
            if (isEmpty(stack) || count <= 0) {
                return FakeStack.EMPTY;
            }
            return new FakeStack(stack.itemId(), count, stack.maxStackSize());
        }
    };

    private static final class FakeContainer implements DisplacedItemRouter.SlotContainer<FakeStack> {
        private final List<FakeStack> slots;
        private final int maxStackSize;
        private int changeCount = 0;

        FakeContainer(int size) {
            this(size, 64);
        }

        FakeContainer(int size, int maxStackSize) {
            this.slots = new ArrayList<>(size);
            for (int i = 0; i < size; i++) {
                this.slots.add(FakeStack.EMPTY);
            }
            this.maxStackSize = maxStackSize;
        }

        @Override
        public int getSlotCount() {
            return slots.size();
        }

        @Override
        public FakeStack getSlot(int slot) {
            return slots.get(slot);
        }

        @Override
        public void setSlot(int slot, FakeStack stack) {
            slots.set(slot, stack == null || stack.isEmpty() ? FakeStack.EMPTY : stack);
        }

        @Override
        public int getMaxStackSize() {
            return maxStackSize;
        }

        @Override
        public boolean canPlaceItem(int slot, FakeStack stack) {
            return true;
        }

        @Override
        public void markChanged() {
            changeCount++;
        }

        int totalCountOf(String itemId) {
            int total = 0;
            for (FakeStack s : slots) {
                if (!s.isEmpty() && s.itemId().equals(itemId)) {
                    total += s.count();
                }
            }
            return total;
        }

        int findFirstSlotWith(String itemId) {
            for (int i = 0; i < slots.size(); i++) {
                FakeStack s = slots.get(i);
                if (!s.isEmpty() && s.itemId().equals(itemId)) {
                    return i;
                }
            }
            return -1;
        }

        void fillWith(String itemId, int countPerSlot) {
            for (int i = 0; i < slots.size(); i++) {
                slots.set(i, new FakeStack(itemId, countPerSlot, 64));
            }
        }
    }

    private static Takeitout.WorldContainerSource sourceAt(long pos) {
        return new Takeitout.WorldContainerSource(OVERWORLD, pos);
    }

    /**
     * Test 1: Item taken from container A, no dump container configured.
     * Expected: displaced item returns to container A.
     */
    @Test
    void test1_noDump_displacedReturnsToSourceContainerA() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        FakeContainer containerA = new FakeContainer(2);
        containerA.setSlot(0, FakeStack.EMPTY); // freed by extraction of stone
        containerA.setSlot(1, new FakeStack("minecraft:stone", 64, 64));

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);

        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(),
                List.of(refA)
        );

        FakeStack displaced = new FakeStack("minecraft:cobblestone", 64, 64);
        boolean inserted = DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS);

        assertTrue(inserted);
        assertEquals(DisplacedItemRouter.RoutingMode.RETURN_TO_SOURCE, ctx.routingMode());
        assertEquals(DisplacedItemRouter.InsertionStatus.INSERTED, ctx.insertionStatus());
        assertEquals(refA, ctx.sourceContainer());
        assertEquals(refA, ctx.destinationContainer());
        assertEquals(64, containerA.totalCountOf("minecraft:cobblestone"));
    }

    /**
     * Test 2: Item taken from container A while container B is also linked (even listed BEFORE A).
     * Expected: displaced item goes to A and NOT to B when A has space.
     */
    @Test
    void test2_noDump_prefersSourceContainerAOverOtherLinkedContainerB() {
        Takeitout.WorldContainerSource refB = sourceAt(2L);
        Takeitout.WorldContainerSource refA = sourceAt(1L);

        FakeContainer containerB = new FakeContainer(2); // completely empty
        FakeContainer containerA = new FakeContainer(2);
        containerA.setSlot(0, FakeStack.EMPTY);
        containerA.setSlot(1, new FakeStack("minecraft:stone", 64, 64));

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refB, containerB);
        world.put(refA, containerA);

        // Even though B appears first in the linked list, A is the actual source container.
        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(),
                List.of(refB, refA)
        );

        FakeStack displaced = new FakeStack("minecraft:dirt", 32, 64);
        boolean inserted = DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS);

        assertTrue(inserted);
        assertEquals(refA, ctx.destinationContainer());
        assertEquals(32, containerA.totalCountOf("minecraft:dirt"));
        assertEquals(0, containerB.totalCountOf("minecraft:dirt"));
    }

    /**
     * Test 3: Source container A has no space, container B and C have space.
     * Expected: falls back to B in deterministic linked order (not C).
     */
    @Test
    void test3_noDump_sourceFull_usesDeterministicFallbackOrder() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refB = sourceAt(2L);
        Takeitout.WorldContainerSource refC = sourceAt(3L);

        FakeContainer containerA = new FakeContainer(2);
        containerA.fillWith("minecraft:stone", 64); // full (e.g. single-item take left 63 stone, or full)
        FakeContainer containerB = new FakeContainer(2);
        FakeContainer containerC = new FakeContainer(2);

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refB, containerB);
        world.put(refC, containerC);

        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 1, 64),
                refA,
                0,
                List.of(),
                List.of(refA, refB, refC)
        );

        FakeStack displaced = new FakeStack("minecraft:oak_planks", 64, 64);
        boolean inserted = DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS);

        assertTrue(inserted);
        assertEquals(refB, ctx.destinationContainer());
        assertEquals(0, containerA.totalCountOf("minecraft:oak_planks"));
        assertEquals(64, containerB.totalCountOf("minecraft:oak_planks"));
        assertEquals(0, containerC.totalCountOf("minecraft:oak_planks"));
        assertEquals(List.of(refA, refB, refC), DisplacedItemRouter.buildCandidateDestinations(ctx));
    }

    /**
     * Test 4: Active dump container B exists, item taken from A.
     * Expected: displaced item goes to dump container B, NOT to A and NOT to other linked containers.
     */
    @Test
    void test4_activeDump_displacedGoesOnlyToDumpContainer() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refDumpB = sourceAt(10L);
        Takeitout.WorldContainerSource refOtherC = sourceAt(3L);

        FakeContainer containerA = new FakeContainer(2); // free space available
        FakeContainer dumpB = new FakeContainer(2);      // free space available
        FakeContainer containerC = new FakeContainer(2); // free space available

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refDumpB, dumpB);
        world.put(refOtherC, containerC);

        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refDumpB),
                List.of(refA, refOtherC)
        );

        FakeStack displaced = new FakeStack("minecraft:granite", 48, 64);
        boolean inserted = DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS);

        assertTrue(inserted);
        assertEquals(DisplacedItemRouter.RoutingMode.DUMP, ctx.routingMode());
        assertEquals(refDumpB, ctx.destinationContainer());
        assertEquals(48, dumpB.totalCountOf("minecraft:granite"));
        assertEquals(0, containerA.totalCountOf("minecraft:granite"));
        assertEquals(0, containerC.totalCountOf("minecraft:granite"));
        assertEquals(List.of(refDumpB), DisplacedItemRouter.buildCandidateDestinations(ctx));
    }

    /**
     * Test 5: Dump container is full while regular linked containers are free.
     * Expected: displaced item is NOT sent to any linked container; operation stops with exact message.
     */
    @Test
    void test5_dumpFull_linkedFree_stopsWithoutContaminatingLinkedContainers() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refOtherC = sourceAt(3L);
        Takeitout.WorldContainerSource refDump = sourceAt(10L);

        FakeContainer containerA = new FakeContainer(4); // empty
        FakeContainer containerC = new FakeContainer(4); // empty
        FakeContainer dump = new FakeContainer(2);
        dump.fillWith("minecraft:cobblestone", 64); // completely full

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refOtherC, containerC);
        world.put(refDump, dump);

        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refDump),
                List.of(refA, refOtherC)
        );

        FakeStack displaced = new FakeStack("minecraft:diorite", 64, 64);
        boolean inserted = DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS);

        assertFalse(inserted);
        assertEquals(DisplacedItemRouter.RoutingMode.DUMP, ctx.routingMode());
        assertEquals(DisplacedItemRouter.InsertionStatus.DUMP_CONTAINERS_FULL, ctx.insertionStatus());
        assertNull(ctx.destinationContainer());
        assertEquals("TakeItOut: dump-контейнеры заполнены — операция остановлена.", ctx.stopMessage());
        assertEquals(0, containerA.totalCountOf("minecraft:diorite"));
        assertEquals(0, containerC.totalCountOf("minecraft:diorite"));
        assertEquals(0, dump.totalCountOf("minecraft:diorite"));
    }

    /**
     * Test 6: Multiple dump containers exist.
     * Expected: used in stable deterministic order (Dump1 first including partial stacks, then Dump2).
     */
    @Test
    void test6_twoDumpContainers_usedInStableDeterministicOrder() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refDump1 = sourceAt(10L);
        Takeitout.WorldContainerSource refDump2 = sourceAt(20L);

        FakeContainer containerA = new FakeContainer(2);
        FakeContainer dump1 = new FakeContainer(1);
        dump1.setSlot(0, new FakeStack("minecraft:dirt", 50, 64)); // partial stack: room for 14 more dirt
        FakeContainer dump2 = new FakeContainer(2); // completely empty

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refDump1, dump1);
        world.put(refDump2, dump2);

        // First displaced item (10 dirt) fits into partial stack of dump1 -> must use dump1.
        var ctx1 = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refDump1, refDump2),
                List.of(refA)
        );
        assertTrue(DisplacedItemRouter.tryInsertDisplaced(ctx1, new FakeStack("minecraft:dirt", 10, 64), world::get, FAKE_OPS));
        assertEquals(refDump1, ctx1.destinationContainer());
        assertEquals(60, dump1.totalCountOf("minecraft:dirt"));
        assertEquals(0, dump2.totalCountOf("minecraft:dirt"));

        // Second displaced item (10 dirt) exceeds remaining 4 slots in dump1 -> must fall through to dump2
        // without partial loss in dump1.
        var ctx2 = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refDump1, refDump2),
                List.of(refA)
        );
        assertTrue(DisplacedItemRouter.tryInsertDisplaced(ctx2, new FakeStack("minecraft:dirt", 10, 64), world::get, FAKE_OPS));
        assertEquals(refDump2, ctx2.destinationContainer());
        assertEquals(60, dump1.totalCountOf("minecraft:dirt"));
        assertEquals(10, dump2.totalCountOf("minecraft:dirt"));
    }

    /**
     * Test 7: Same item is available in multiple containers; the actual container from which the stack
     * was extracted must be preserved as sourceContainer and used first for the displaced item.
     */
    @Test
    void test7_itemInMultipleContainers_preservesActualExtractionSource() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refB = sourceAt(2L);
        Takeitout.WorldContainerSource refC = sourceAt(3L);

        // Container A is unloaded (not in map), while both B and C contain stone.
        FakeContainer containerB = new FakeContainer(2);
        containerB.setSlot(0, new FakeStack("minecraft:stone", 64, 64));
        FakeContainer containerC = new FakeContainer(2);
        containerC.setSlot(0, new FakeStack("minecraft:stone", 64, 64));

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refB, containerB);
        world.put(refC, containerC);

        List<Takeitout.WorldContainerSource> orderedSources = DisplacedItemRouter.normalizeOrderedSources(
                List.of(refA, refB, refC)
        );

        // Simulate deterministic scan picking the first loaded container with stone -> refB.
        Takeitout.WorldContainerSource actualSource = null;
        int actualSlot = -1;
        for (Takeitout.WorldContainerSource candidate : orderedSources) {
            FakeContainer inv = world.get(candidate);
            if (inv == null) continue;
            int slot = inv.findFirstSlotWith("minecraft:stone");
            if (slot != -1) {
                actualSource = candidate;
                actualSlot = slot;
                break;
            }
        }

        assertEquals(refB, actualSource);
        assertEquals(0, actualSlot);

        // Extract stone from B, then route displaced item using the preserved operation context.
        containerB.setSlot(actualSlot, FakeStack.EMPTY);
        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                actualSource,
                actualSlot,
                List.of(),
                orderedSources
        );

        FakeStack displaced = new FakeStack("minecraft:andesite", 64, 64);
        assertTrue(DisplacedItemRouter.tryInsertDisplaced(ctx, displaced, world::get, FAKE_OPS));
        assertEquals(refB, ctx.sourceContainer());
        assertEquals(refB, ctx.destinationContainer());
        assertEquals(64, containerB.totalCountOf("minecraft:andesite"));
        assertEquals(0, containerC.totalCountOf("minecraft:andesite"));
    }

    @Test
    void respectsMaxStackSizeAndUnloadedDumpContainers() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refUnloadedDump = sourceAt(10L);
        Takeitout.WorldContainerSource refLoadedDump = sourceAt(20L);

        FakeContainer containerA = new FakeContainer(2);
        FakeContainer loadedDump = new FakeContainer(1);
        loadedDump.setSlot(0, new FakeStack("minecraft:ender_pearl", 10, 16)); // max stack size 16 -> room for 6

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refLoadedDump, loadedDump); // refUnloadedDump intentionally absent (unloaded)

        // 8 ender pearls do not fit in remaining 6 capacity of loadedDump -> must fail cleanly without loss.
        var ctxTooBig = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refUnloadedDump, refLoadedDump),
                List.of(refA)
        );
        assertFalse(DisplacedItemRouter.tryInsertDisplaced(
                ctxTooBig,
                new FakeStack("minecraft:ender_pearl", 8, 16),
                world::get,
                FAKE_OPS
        ));
        assertEquals(DisplacedItemRouter.InsertionStatus.DUMP_CONTAINERS_FULL, ctxTooBig.insertionStatus());
        assertEquals(10, loadedDump.totalCountOf("minecraft:ender_pearl"));

        // 6 ender pearls fit into loadedDump after skipping unloaded dump -> succeeds.
        var ctxFits = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 64, 64),
                refA,
                0,
                List.of(refUnloadedDump, refLoadedDump),
                List.of(refA)
        );
        assertTrue(DisplacedItemRouter.tryInsertDisplaced(
                ctxFits,
                new FakeStack("minecraft:ender_pearl", 6, 16),
                world::get,
                FAKE_OPS
        ));
        assertEquals(refLoadedDump, ctxFits.destinationContainer());
        assertEquals(16, loadedDump.totalCountOf("minecraft:ender_pearl"));
    }

    @Test
    void noDump_allLinkedContainersFull_stopsWithClearMessageAndZeroLoss() {
        Takeitout.WorldContainerSource refA = sourceAt(1L);
        Takeitout.WorldContainerSource refB = sourceAt(2L);

        FakeContainer containerA = new FakeContainer(1);
        containerA.fillWith("minecraft:stone", 64);
        FakeContainer containerB = new FakeContainer(1);
        containerB.fillWith("minecraft:granite", 64);

        Map<Takeitout.WorldContainerSource, FakeContainer> world = new LinkedHashMap<>();
        world.put(refA, containerA);
        world.put(refB, containerB);

        var ctx = DisplacedItemRouter.ExtractionOperationContext.create(
                new FakeStack("minecraft:stone", 1, 64),
                refA,
                0,
                List.of(),
                List.of(refA, refB)
        );

        assertFalse(DisplacedItemRouter.tryInsertDisplaced(
                ctx,
                new FakeStack("minecraft:dirt", 64, 64),
                world::get,
                FAKE_OPS
        ));
        assertEquals(DisplacedItemRouter.InsertionStatus.NO_DESTINATION_SPACE, ctx.insertionStatus());
        assertEquals(DisplacedItemRouter.NO_SPACE_MESSAGE, ctx.stopMessage());
        assertEquals(64, containerA.totalCountOf("minecraft:stone"));
        assertEquals(64, containerB.totalCountOf("minecraft:granite"));
    }
}
