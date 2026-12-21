package gregtech.api.metatileentity.multiblock;

import codechicken.lib.raytracer.CuboidRayTraceResult;
import codechicken.lib.render.CCRenderState;
import codechicken.lib.render.pipeline.IVertexOperation;
import codechicken.lib.vec.Matrix4;
import gregtech.api.metatileentity.MetaTileEntity;
import gregtech.api.metatileentity.MetaTileEntityHolder;
import gregtech.api.metatileentity.multiblock.async.asyncPatternLayout;
import gregtech.api.multiblock.BlockPattern;
import gregtech.api.multiblock.BlockWorldState;
import gregtech.api.multiblock.IPatternCenterPredicate;
import gregtech.api.multiblock.PatternMatchContext;
import gregtech.api.render.ICubeRenderer;
import gregtech.api.render.MetaTileEntityRenderer;
import gregtech.api.render.OrientedOverlayRenderer;
import gregtech.api.render.Textures;
import gregtech.api.util.GTUtility;
import gregtech.api.util.world.DummyWorld;
import gregtech.common.ConfigHolder;
import gregtech.common.items.MetaItems;
import gregtech.common.sound.MachineSoundManager;
import net.minecraft.block.Block;
import net.minecraft.block.state.IBlockState;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.entity.player.EntityPlayer;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.network.PacketBuffer;
import net.minecraft.tileentity.TileEntity;
import net.minecraft.util.EnumFacing;
import net.minecraft.util.EnumHand;
import net.minecraft.util.ResourceLocation;
import net.minecraft.util.text.TextComponentString;
import net.minecraftforge.fml.common.FMLCommonHandler;
import net.minecraftforge.fml.relauncher.Side;
import net.minecraftforge.fml.relauncher.SideOnly;
import org.apache.commons.lang3.ArrayUtils;
import org.apache.commons.lang3.tuple.Pair;

import javax.annotation.Nonnull;
import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.BiFunction;
import java.util.function.Predicate;

public abstract class MultiblockControllerBase extends MetaTileEntity {

    protected BlockPattern structurePattern;

    private final Map<MultiblockAbility<Object>, List<Object>> multiblockAbilities = new HashMap<>();
    private final List<IMultiblockPart> multiblockParts = new ArrayList<>();
    private boolean structureFormed;

    protected final int minExtent;
    protected final int maxExtent;
    protected final int minTier; // min tier for machines that might have min voltage tier or tiered block
    protected final int maxTier; // both of these are used for jei previews

    private boolean scanInProgress = false;
    private asyncPatternLayout cachedLayout = null;
    private long scanId = 0;
    //use by default so we better see benefit
    private  boolean useAsync = true;

    public MultiblockControllerBase(ResourceLocation metaTileEntityId) {
        this(metaTileEntityId, 1, 1, 0, 14);
    }

    public MultiblockControllerBase(ResourceLocation metaTileEntityId, int minExtent, int maxExtent, int minTier, int maxTier) {
        super(metaTileEntityId);
        this.minExtent = minExtent;
        this.maxExtent = maxExtent;
        this.minTier = minTier;
        this.maxTier = maxTier;
        reinitializeStructurePattern();
        this.setPaintingColor(0xFFFFFF);
    }

    protected void reinitializeStructurePattern() {
        this.structurePattern = createStructurePattern();
    }

    // I hate it here. use old code for jei use threaded code for in world
    @Override
    public void update() {
        super.update();

        if (!getWorld().isRemote) {


            if (getWorld() instanceof DummyWorld || !useAsync) {

                if (getOffsetTimer() % ConfigHolder.structureCheckOffSetTimer == 0
                        || getTimer() == 0) {

                    checkStructurePattern();
                }

            } else {

                if (getOffsetTimer() % ConfigHolder.structureCheckOffSetTimer == 0) {
                    checkStructurePatternThreaded();
                }
            }

            if (structureFormed) {
                updateFormedValid();
            }
        }
    }

    /**
     * Called when the multiblock is formed and validation predicate is matched
     */
    protected abstract void updateFormedValid();


    /**
     * @return structure pattern of this multiblock
     */
    protected abstract BlockPattern createStructurePattern();

    public abstract ICubeRenderer getBaseTexture(IMultiblockPart sourcePart);

    public boolean shouldRenderOverlay(IMultiblockPart sourcePart) {
        return true;
    }

    /**
     * Override this method to change the Controller overlay
     *
     * @return The overlay to render on the Multiblock Controller
     */
    @Nonnull
    protected OrientedOverlayRenderer getFrontOverlay() {
        return Textures.MULTIBLOCK_WORKABLE_OVERLAY;
    }

    public int getLightValueForPart(IMultiblockPart sourcePart) {
        return 0;
    }

    protected boolean checkStructureComponents(List<IMultiblockPart> parts, Map<MultiblockAbility<Object>, List<Object>> abilities) {
        return true;
    }

    public int getMinExtent() {
        return minExtent;
    }

    public int getMaxExtent() {
        return maxExtent;
    }

    public int getMinTier() {
        return minTier;
    }

    public int getMaxTier() {
        return maxTier;
    }


    @Override
    public final int getActualLightValue() {
        return getLightValueForPart(null);
    }

    public static Predicate<BlockWorldState> tilePredicate(BiFunction<BlockWorldState, MetaTileEntity, Boolean> predicate) {
        return blockWorldState -> {
            TileEntity tileEntity = blockWorldState.getTileEntity();
            if (!(tileEntity instanceof MetaTileEntityHolder))
                return false;
            MetaTileEntity metaTileEntity = ((MetaTileEntityHolder) tileEntity).getMetaTileEntity();
            if (predicate.apply(blockWorldState, metaTileEntity)) {
                if (metaTileEntity instanceof IMultiblockPart) {
                    Set<IMultiblockPart> partsFound = blockWorldState.getMatchContext().getOrCreate("MultiblockParts", HashSet::new);
                    partsFound.add((IMultiblockPart) metaTileEntity);
                }
                return true;
            }
            return false;
        };
    }



    public static Predicate<BlockWorldState> abilityPartPredicate(MultiblockAbility<?>... allowedAbilities) {
        return tilePredicate((state, tile) -> tile instanceof IMultiblockAbilityPart<?> &&
                ArrayUtils.contains(allowedAbilities, ((IMultiblockAbilityPart<?>) tile).getAbility()));
    }

    public static Predicate<BlockWorldState> partPredicate(Class<? extends IMultiblockPart> baseClass) {
        return tilePredicate((state, tile) -> tile instanceof IMultiblockPart && baseClass.isAssignableFrom(tile.getClass()));
    }

    public static Predicate<BlockWorldState> statePredicate(IBlockState... allowedStates) {
        return blockWorldState -> ArrayUtils.contains(allowedStates, blockWorldState.getBlockState());
    }

    public static Predicate<BlockWorldState> blockPredicate(Block... block) {
        return blockWorldState -> ArrayUtils.contains(block, blockWorldState.getBlockState().getBlock());
    }

    public static Predicate<BlockWorldState> isAirPredicate() {
        return blockWorldState -> blockWorldState.getBlockState().getBlock().isAir(blockWorldState.getBlockState(), blockWorldState.getWorld(), blockWorldState.getPos());
    }

    public IPatternCenterPredicate selfPredicate() {
        return BlockWorldState.wrap(tilePredicate((state, tile) -> tile.metaTileEntityId.equals(metaTileEntityId)));
    }
    public static Predicate<BlockWorldState> multiiPartPredicate() {
        return tilePredicate((state, tile) -> tile instanceof IMultiAbilityProvider );
    }

    public Predicate<BlockWorldState> countMatch(String key, Predicate<BlockWorldState> original) {
        return blockWorldState -> {
            if (original.test(blockWorldState)) {
                blockWorldState.getLayerContext().increment(key, 1);
                return true;
            }
            return false;
        };
    }

    @Override
    public void renderMetaTileEntity(CCRenderState renderState, Matrix4 translation, IVertexOperation[] pipeline) {
        getBaseTexture(null).render(renderState, translation, ArrayUtils.add(pipeline,  MetaTileEntityRenderer.getColourMultiplier(GTUtility.convertRGBtoOpaqueRGBA_CL(getPaintingColorForRendering()))));
    }

    @Override
    public Pair<TextureAtlasSprite, Integer> getParticleTexture() {
        return Pair.of(getBaseTexture(null).getParticleSprite(), getPaintingColor());
    }

    /**
     * if true allows all hatches to share but energy hatches and rotor holders
     * defualt true
     *
     * @return
     */
    public boolean canShare() {
        return true;

    }

    @Override
    @SideOnly(Side.CLIENT)
    public void updateSound() {
        MachineSoundManager.update(this);
    }


    public void checkStructurePatternJEI() {
        checkStructurePattern();
    }


    protected void checkStructurePattern() {
        EnumFacing facing = getFrontFacing().getOpposite();
        PatternMatchContext context = structurePattern.checkPatternAt(getWorld(), getPos(), facing);
        if (context != null && !structureFormed) {
            Set<IMultiblockPart> rawPartsSet = context.getOrCreate("MultiblockParts", HashSet::new);
            ArrayList<IMultiblockPart> parts = new ArrayList<>(rawPartsSet);
            parts.sort(Comparator.comparing(it -> ((MetaTileEntity) it).getPos().hashCode()));
            for (IMultiblockPart part : parts) {
                if (part.isAttachedToMultiBlock()) {
                    if (!canShare() || !part.canPartShare()) {
                        return;
                    }
                }
            }
            Map<MultiblockAbility<Object>, List<Object>> abilities = new HashMap<>();
            for (IMultiblockPart multiblockPart : parts) {

                if (multiblockPart instanceof IMultiAbilityProvider dual) {
                    for (MultiblockAbility<?> ability : dual.getAbilities()) {
                        MultiblockAbility<Object> key = cast(ability);
                        List<Object> list = abilities.computeIfAbsent(key, k -> new ArrayList<>());
                        dual.registerAbilityFor(ability, list);
                    }
                    continue;
                }

                if (multiblockPart instanceof IMultiblockAbilityPart) {
                    IMultiblockAbilityPart<Object> abilityPart = (IMultiblockAbilityPart<Object>) multiblockPart;
                    List<Object> list = abilities.computeIfAbsent(abilityPart.getAbility(), k -> new ArrayList<>());
                    abilityPart.registerAbilities(list);
                }

            }
            if (checkStructureComponents(parts, abilities)) {
                parts.forEach(part -> part.addToMultiBlock(this));
                this.multiblockParts.addAll(parts);
                this.multiblockAbilities.putAll(abilities);
                this.structureFormed = true;
                writeCustomData(400, buf -> buf.writeBoolean(true));
                formStructure(context);
            }
        } else if (context == null && structureFormed) {
            invalidateStructure();
        }
    }

    protected void formStructure(PatternMatchContext context) {
        this.setInventoryNotified(true);
    }

    /**
     * Not to be confused with {@link #invalidate()}
     */
    public void invalidateStructure() {
        this.multiblockParts.forEach(part -> part.removeFromMultiBlock(this));
        this.multiblockAbilities.clear();
        this.multiblockParts.clear();
        this.structureFormed = false;
        this.setInventoryNotified(true);
        writeCustomData(400, buf -> buf.writeBoolean(false));
    }

    @Override
    public void onRemoval() {
        super.onRemoval();
        if (!getWorld().isRemote && structureFormed) {
            invalidateStructure();
        }
    }

    @SuppressWarnings("unchecked")
    public <T> List<T> getAbilities(MultiblockAbility<T> ability) {
        List<T> rawList = (List<T>) multiblockAbilities.getOrDefault(ability, Collections.emptyList());
        return Collections.unmodifiableList(rawList);
    }

    public List<IMultiblockPart> getMultiblockParts() {
        return Collections.unmodifiableList(multiblockParts);
    }

    @Override
    public void writeInitialSyncData(PacketBuffer buf) {
        super.writeInitialSyncData(buf);
        buf.writeBoolean(structureFormed);
    }

    @Override
    public void receiveInitialSyncData(PacketBuffer buf) {
        super.receiveInitialSyncData(buf);
        this.structureFormed = buf.readBoolean();
    }

    @Override
    public void receiveCustomData(int dataId, PacketBuffer buf) {
        super.receiveCustomData(dataId, buf);
        if (dataId == 400) {
            this.structureFormed = buf.readBoolean();
        }
    }


    @Override
    public boolean onRightClick(EntityPlayer playerIn, EnumHand hand, EnumFacing facing, CuboidRayTraceResult hitResult) {
        if (hand != EnumHand.OFF_HAND) {

            if (playerIn != null && playerIn.getHeldItemMainhand().isItemEqual(MetaItems.HARD_HAMMER.getStackForm())) {
                if (!getWorld().isRemote) {checkStructurePattern();}
                return false;
            }

            if (playerIn != null && playerIn.getHeldItemMainhand().isItemEqual(MetaItems.WIRE_CUTTER.getStackForm()) && playerIn.isSneaking()) {
                if (!getWorld().isRemote) {
                    useAsync = !useAsync;

                    cachedLayout = null;
                    scanInProgress = false;

                    if (structureFormed) {
                        invalidateStructure();
                        markDirty();
                    }
                    playerIn.sendMessage(new TextComponentString("Structure Checker: " + (useAsync ? "Threaded" : "Classic")));
                    return false;
                }
            }
        }
        return super.onRightClick(playerIn, hand, facing, hitResult);
    }
    public boolean isStructureFormed() {
        return structureFormed;
    }
    @SuppressWarnings("unchecked")
    private static <T> MultiblockAbility<Object> cast(MultiblockAbility<T> ability) {
        return (MultiblockAbility<Object>) (Object) ability;
    }

    public void setUseAsync(boolean async){
        this.useAsync = async;
    }
//in case we want it in gui's
    public boolean isUseAsync() {
        return useAsync;
    }

    //async helpers. seperates the parts that have to be done on thread from what can be done off thread


    protected void checkStructurePatternThreaded() {
        //todo add support for repeatable
        if (structurePattern.hasRepeatableAisles()) {
            checkStructurePattern();
            this.useAsync = false;
            return;
        }

        if (scanInProgress) return;

        scanInProgress = true;

        long thisScan = ++scanId;

        EnumFacing facing = getFrontFacing().getOpposite();

        CompletableFuture.supplyAsync(() -> structurePattern.buildLayout(facing)).thenAccept(layout -> {
            FMLCommonHandler.instance().getMinecraftServerInstance().addScheduledTask(() -> {

                if (thisScan != scanId) {
                    scanInProgress = false;
                    return;
                }

                cachedLayout = layout;

                PatternMatchContext ctx = structurePattern.checkPatternHybrid(getWorld(), getPos(), cachedLayout);

                if (ctx != null && !structureFormed) {

                    Set<IMultiblockPart> rawPartsSet = ctx.getOrCreate("MultiblockParts", HashSet::new);

                    ArrayList<IMultiblockPart> parts = new ArrayList<>(rawPartsSet);

                    parts.sort(Comparator.comparing(it -> ((MetaTileEntity) it).getPos().hashCode()));

                    for (IMultiblockPart part : parts) {
                        if (part.isAttachedToMultiBlock()) {
                            if (!canShare() || !part.canPartShare()) {
                                scanInProgress = false;
                                return;
                            }
                        }
                    }

                    Map<MultiblockAbility<Object>, List<Object>> abilities = new HashMap<>();

                    for (IMultiblockPart multiblockPart : parts) {

                        // Multi ability hatch copy
                        if (multiblockPart instanceof IMultiAbilityProvider dual) {

                            for (MultiblockAbility<?> ability : dual.getAbilities()) {

                                MultiblockAbility<Object> key = cast(ability);

                                List<Object> list = abilities.computeIfAbsent(key, k -> new ArrayList<>());

                                dual.registerAbilityFor(ability, list);
                            }

                            continue;
                        }

                        if (multiblockPart instanceof IMultiblockAbilityPart) {
                            IMultiblockAbilityPart<Object> abilityPart =
                                    (IMultiblockAbilityPart<Object>) multiblockPart;

                            List<Object> list = abilities.computeIfAbsent(abilityPart.getAbility(), k -> new ArrayList<>());

                            abilityPart.registerAbilities(list);
                        }
                    }

                    if (checkStructureComponents(parts, abilities)) {
                        parts.forEach(part -> part.addToMultiBlock(this));

                        this.multiblockParts.addAll(parts);
                        this.multiblockAbilities.putAll(abilities);

                        this.structureFormed = true;

                        writeCustomData(400, buf -> buf.writeBoolean(true));

                        formStructure(ctx);
                    }

                } else if (ctx == null && structureFormed) {

                    invalidateStructure();
                }

                scanInProgress = false;
            });
        });
    }

    @Override
    public NBTTagCompound writeToNBT(NBTTagCompound data) {
        super.writeToNBT(data);
        data.setBoolean("UseAsync", useAsync);

        return data;
    }

    @Override
    public void readFromNBT(NBTTagCompound data) {
        super.readFromNBT(data);
        if (data.hasKey("UseAsync")) {
            this.useAsync = data.getBoolean("UseAsync");
        }
    }


}
