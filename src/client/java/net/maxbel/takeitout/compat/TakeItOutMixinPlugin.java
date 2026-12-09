package net.maxbel.takeitout.compat;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import org.objectweb.asm.tree.ClassNode;
import org.spongepowered.asm.mixin.extensibility.IMixinConfigPlugin;
import org.spongepowered.asm.mixin.extensibility.IMixinInfo;
import net.fabricmc.loader.api.FabricLoader;

public class TakeItOutMixinPlugin implements IMixinConfigPlugin {
    private static final Supplier<Boolean> TRUE = () -> true;

    private static final Map<String, Supplier<Boolean>> CONDITIONS = Map.of(
            "net.maxbel.takeitout.mixin.client.LitematicaMixin", () -> FabricLoader.getInstance().isModLoaded("litematica"),
            "net.maxbel.takeitout.mixin.client.MaterialListUtilsMixin", () -> FabricLoader.getInstance().isModLoaded("litematica"),
            "net.maxbel.takeitout.mixin.client.GuiMaterialListMixin", () -> FabricLoader.getInstance().isModLoaded("litematica"),
            "net.maxbel.takeitout.mixin.client.MouseMixin", () -> FabricLoader.getInstance().isModLoaded("litematica"),
            "net.maxbel.takeitout.mixin.client.TweakerooMixin", () -> FabricLoader.getInstance().isModLoaded("tweakeroo"),
            "net.maxbel.takeitout.mixin.client.PrinterMixin", () -> FabricLoader.getInstance().isModLoaded("litematica_printer"),
            "net.maxbel.takeitout.mixin.client.NewPrinterMixin", TakeItOutMixinPlugin::isModuleManagerPrinter,
            "net.maxbel.takeitout.mixin.client.FluidRemovalAccessor", TakeItOutMixinPlugin::isModuleManagerPrinter,
            "net.maxbel.takeitout.mixin.client.HanaPrinterMixin", TakeItOutMixinPlugin::isHanaPrinter);

    /**
     * Both the BiliXWhite printer and its Hana fork use the mod id {@code litematica-printer}. Only the
     * BiliXWhite one has {@code ModuleManager}; Hana has {@code TakeItOutAdapter} instead. The class files
     * are looked up as resources so they are not loaded this early.
     */
    public static boolean isModuleManagerPrinter() {
        return FabricLoader.getInstance().isModLoaded("litematica-printer")
                && TakeItOutMixinPlugin.class.getClassLoader()
                .getResource("me/aleksilassila/litematica/printer/handler/ModuleManager.class") != null;
    }

    public static boolean isHanaPrinter() {
        return FabricLoader.getInstance().isModLoaded("litematica-printer")
                && TakeItOutMixinPlugin.class.getClassLoader()
                .getResource("me/aleksilassila/litematica/printer/integration/inventory/TakeItOutAdapter.class") != null;
    }

    @Override
    public boolean shouldApplyMixin(String targetClassName, String mixinClassName) {
        return CONDITIONS.getOrDefault(mixinClassName, TRUE).get();
    }

    // Boilerplate

    @Override
    public void onLoad(String mixinPackage) {

    }

    @Override
    public String getRefMapperConfig() {
        return null;
    }

    @Override
    public void acceptTargets(Set<String> myTargets, Set<String> otherTargets) {

    }

    @Override
    public List<String> getMixins() {
        return null;
    }

    @Override
    public void preApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }

    @Override
    public void postApply(String targetClassName, ClassNode targetClass, String mixinClassName, IMixinInfo mixinInfo) {

    }
}
