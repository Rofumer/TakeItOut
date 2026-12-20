package net.maxbel.takeitout.client;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayNetworking;
import net.maxbel.takeitout.Takeitout;
import net.minecraft.client.Minecraft;
import net.minecraft.world.Container;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import static net.maxbel.takeitout.client.ItemStackInventory.getInventoryFromShulker;
import static net.maxbel.takeitout.client.Util.getShulkerWithStack;
import static net.maxbel.takeitout.client.Util.getSlotWithStack;

/**
 * Initiates TakeItOut shulker / linked world container extractions when Litematica-Printer-Hana's
 * {@code TakeItOutAdapter} handles a {@code MaterialRequest}. Hana's own adapter only observes
 * {@link TakeitoutClient#awaitingStack} and never sends extraction requests itself.
 */
public final class HanaPrinterSupport {

    private static final Logger LOGGER = LoggerFactory.getLogger("takeitout/hana-printer");

    private static volatile boolean reflectionInitialized;
    private static Method tokenMethod;
    private static Method preferredItemMethod;
    private static Method acceptedItemsMethod;
    private static Method emptyShulkerOnlyMethod;

    private HanaPrinterSupport() {
    }

    /**
     * Tries to request one of the accepted items in Hana's {@code MaterialRequest} from a carried shulker
     * box or a linked world container.
     *
     * @param materialRequest Hana's {@code MaterialRequest} instance
     * @param lastRequestedToken token already handled by this adapter, used to ignore {@code status()} re-entries
     * @return the updated {@code lastRequestedToken}
     */
    public static long tryRequest(Object materialRequest, long lastRequestedToken) {
        if (materialRequest == null) {
            return lastRequestedToken;
        }

        if (!ensureReflection(materialRequest.getClass())) {
            return lastRequestedToken;
        }

        long token;
        try {
            token = (long) tokenMethod.invoke(materialRequest);
        } catch (Throwable t) {
            LOGGER.debug("Failed to read MaterialRequest.token()", t);
            return lastRequestedToken;
        }

        // TakeItOutAdapter.status() delegates back to request() for the same MaterialRequest token.
        // Only initiate an extraction once per token so failed/timed-out requests fall through cleanly.
        if (token == lastRequestedToken) {
            return lastRequestedToken;
        }

        if (!TakeitoutClient.AUTOTAKEOUT || !TakeitoutClient.awaitingStack.isEmpty()) {
            return token;
        }

        Minecraft mc = Minecraft.getInstance();
        if (mc == null || mc.player == null || mc.level == null) {
            return token;
        }

        try {
            if (emptyShulkerOnlyMethod != null && Boolean.TRUE.equals(emptyShulkerOnlyMethod.invoke(materialRequest))) {
                return token;
            }

            List<Item> candidates = collectCandidates(materialRequest);
            for (Item item : candidates) {
                if (item == null) {
                    continue;
                }
                if (requestItem(mc, new ItemStack(item))) {
                    return token;
                }
            }
        } catch (Throwable t) {
            LOGGER.debug("Failed to process Hana MaterialRequest", t);
        }

        return token;
    }

    private static boolean ensureReflection(Class<?> requestClass) {
        if (reflectionInitialized) {
            return tokenMethod != null && acceptedItemsMethod != null;
        }
        synchronized (HanaPrinterSupport.class) {
            if (reflectionInitialized) {
                return tokenMethod != null && acceptedItemsMethod != null;
            }
            try {
                tokenMethod = requestClass.getMethod("token");
                preferredItemMethod = requestClass.getMethod("preferredItem");
                acceptedItemsMethod = requestClass.getMethod("acceptedItems");
                try {
                    emptyShulkerOnlyMethod = requestClass.getMethod("emptyShulkerOnly");
                } catch (NoSuchMethodException ignored) {
                    emptyShulkerOnlyMethod = null;
                }
            } catch (Throwable t) {
                LOGGER.warn("Incompatible Hana MaterialRequest class: {}", requestClass.getName(), t);
                tokenMethod = null;
                preferredItemMethod = null;
                acceptedItemsMethod = null;
                emptyShulkerOnlyMethod = null;
            } finally {
                reflectionInitialized = true;
            }
        }
        return tokenMethod != null && acceptedItemsMethod != null;
    }

    private static List<Item> collectCandidates(Object materialRequest) throws ReflectiveOperationException {
        List<Item> candidates = new ArrayList<>();
        Object preferredObj = preferredItemMethod != null ? preferredItemMethod.invoke(materialRequest) : null;
        if (preferredObj instanceof Item preferred) {
            candidates.add(preferred);
        }

        Object acceptedObj = acceptedItemsMethod.invoke(materialRequest);
        if (acceptedObj instanceof List<?> accepted) {
            for (Object entry : accepted) {
                if (entry instanceof Item item && !candidates.contains(item)) {
                    candidates.add(item);
                }
            }
        }
        return candidates;
    }

    private static boolean requestItem(Minecraft mc, ItemStack stack) {
        if (stack.isEmpty()) {
            return false;
        }

        int shulker = getShulkerWithStack(mc.player.getInventory(), stack, true);
        if (shulker != -1 && ClientPlayNetworking.canSend(Takeitout.GetShulkerStackPayload.ID)) {
            Container shInv = getInventoryFromShulker(mc.player.getInventory().getItem(shulker));
            int slot = getSlotWithStack(shInv, stack);
            if (slot != -1) {
                if (!TakeItOutFilters.ensureSafeSelectedSlot(mc, shulker)) {
                    return false;
                }
                TakeitoutClient.awaitingStack = stack.copyWithCount(1);
                ClientPlayNetworking.send(new Takeitout.GetShulkerStackPayload(
                        slot, shulker, TakeitoutClient.SHULKER_SINGLE_ITEM_MODE
                ));
                return true;
            }
        }

        return WorldContainerSources.requestStack(mc, stack, TakeitoutClient.TAKE_SINGLE_ITEM_MODE);
    }
}
