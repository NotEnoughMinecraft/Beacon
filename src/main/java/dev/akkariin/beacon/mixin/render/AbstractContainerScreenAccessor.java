package dev.akkariin.beacon.mixin.render;

import net.minecraft.client.gui.components.inventory.SlotGroup;
import net.minecraft.client.gui.components.inventory.SlotWidget;
import net.minecraft.client.gui.screens.inventory.AbstractContainerScreen;
import net.minecraft.world.inventory.AbstractContainerMenu;
import net.minecraft.world.inventory.ContainerInput;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.gen.Accessor;
import org.spongepowered.asm.mixin.gen.Invoker;

import java.util.List;

@Mixin(AbstractContainerScreen.class)
public interface AbstractContainerScreenAccessor {

    @Accessor("menu")
    AbstractContainerMenu beacon$getMenu();

    @Accessor("leftPos")
    int beacon$getLeftPos();

    @Accessor("topPos")
    int beacon$getTopPos();

    @Accessor("imageWidth")
    int beacon$getImageWidth();

    @Accessor("imageHeight")
    int beacon$getImageHeight();

    @Accessor("slotGroups")
    List<SlotGroup> beacon$getSlotGroups();

    @Invoker("slotClicked")
    void beacon$invokeSlotClicked(SlotWidget slotWidget, int slotId, int button, ContainerInput inputType);
}
