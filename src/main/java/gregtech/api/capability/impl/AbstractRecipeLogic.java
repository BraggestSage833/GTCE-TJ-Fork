package gregtech.api.capability.impl;

import gregtech.api.GTValues;
import gregtech.api.capability.GregtechTileCapabilities;
import gregtech.api.capability.IMultipleTankHandler;
import gregtech.api.capability.IWorkable;
import gregtech.api.metatileentity.MTETrait;
import gregtech.api.metatileentity.MetaTileEntity;
import gregtech.api.metatileentity.multiblock.MultiblockWithDisplayBase;
import gregtech.api.recipes.Recipe;
import gregtech.api.recipes.RecipeMap;
import gregtech.api.util.GTUtility;
import gregtech.api.util.RecipeLRUCache;
import gregtech.common.ConfigHolder;
import net.minecraft.item.ItemStack;
import net.minecraft.nbt.NBTTagCompound;
import net.minecraft.nbt.NBTTagList;
import net.minecraft.network.PacketBuffer;
import net.minecraft.util.NonNullList;
import net.minecraftforge.common.capabilities.Capability;
import net.minecraftforge.common.util.Constants;
import net.minecraftforge.fluids.FluidStack;
import net.minecraftforge.fluids.IFluidTank;
import net.minecraftforge.items.IItemHandler;
import net.minecraftforge.items.IItemHandlerModifiable;

import javax.annotation.Nonnull;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import java.util.function.LongSupplier;
import java.math.BigInteger;

import static gregtech.api.capability.GregtechDataCodes.HAS_PROBLEMS;

public abstract class AbstractRecipeLogic extends MTETrait implements IWorkable {

    private static final String ALLOW_OVERCLOCKING = "AllowOverclocking";
    private static final String OVERCLOCK_VOLTAGE = "OverclockVoltage";
    private static final String CHECK_OUTPUTS_FIT = "checkOutputsFitBeforeStarting";

    public final RecipeMap<?> recipeMap;

    protected boolean forceRecipeRecheck;
    protected ItemStack[] lastItemInputs;
    protected FluidStack[] lastFluidInputs;
    public RecipeLRUCache previousRecipe;
    protected Recipe lastRecipe;
    public int recipeCacheSize;
    protected boolean useOptimizedRecipeLookUp = true;
    protected boolean allowOverclocking = true;
    private long overclockVoltage = 0;
    private LongSupplier overclockPolicy = this::getMaxVoltage;

    protected int progressTime;
    protected int maxProgressTime;
    protected long recipeEUt;
    protected List<FluidStack> fluidOutputs;
    protected NonNullList<ItemStack> itemOutputs;
    protected final Random random = new Random();

    protected boolean isActive;
    protected boolean workingEnabled = true;
    protected boolean hasNotEnoughEnergy;
    protected boolean wasActiveAndNeedsUpdate;
    protected boolean checkOutputsFitBeforeStarting;
    protected boolean hasProblems;
    private final long[] V;
    private final String[] VN;
    private int sleepTimer = 0;
    private int sleepTime = 1;
    private int failCount = 0;
    
    private int itemOutputIndex;
    private int fluidOutputIndex;

    @Nonnull
    protected String hasProblemsReason = "";


    private static final int WORKING_ENABLED_ID = 2;
    private static final int NOT_ENOUGH_ENERGY_ID = 3;

    public AbstractRecipeLogic(MetaTileEntity tileEntity, RecipeMap<?> recipeMap) {
        this(tileEntity, recipeMap, 16);
    }

    public AbstractRecipeLogic(MetaTileEntity tileEntity, RecipeMap<?> recipeMap, int recipeCacheSize) {
        super(tileEntity);
        this.recipeCacheSize = recipeCacheSize;
        this.previousRecipe = new RecipeLRUCache(this.recipeCacheSize);
        this.recipeMap = recipeMap;
        if (ConfigHolder.gregicalityOverclocking) {
            V = GTValues.VOC;
            VN = GTValues.VN2;
        } else {
            V = GTValues.V;
            VN = GTValues.VN;
        }
    }

    protected abstract long getEnergyStored();

    protected abstract long getEnergyCapacity();

    protected abstract boolean drawEnergy(long recipeEUt);

    protected abstract long getMaxVoltage();

    protected IItemHandlerModifiable getInputInventory() {
        return metaTileEntity.getImportItems();
    }

    protected IItemHandlerModifiable getOutputInventory() {
        return metaTileEntity.getExportItems();
    }

    protected IMultipleTankHandler getInputTank() {
        return metaTileEntity.getImportFluids();
    }

    protected IMultipleTankHandler getOutputTank() {
        return metaTileEntity.getExportFluids();
    }

    @Override
    public String getName() {
        return "RecipeMapWorkable";
    }

    @Override
    public int getNetworkID() {
        return TraitNetworkIds.TRAIT_ID_WORKABLE;
    }

    @Override
    public <T> T getCapability(Capability<T> capability) {
        if (capability == GregtechTileCapabilities.CAPABILITY_WORKABLE) {
            return GregtechTileCapabilities.CAPABILITY_WORKABLE.cast(this);
        } else if (capability == GregtechTileCapabilities.CAPABILITY_CONTROLLABLE) {
            return GregtechTileCapabilities.CAPABILITY_CONTROLLABLE.cast(this);
        }
        return null;
    }

    @Override
    public void update() {
        if (this.getMetaTileEntity().getWorld().isRemote) {
            return;
        }

        if (this.workingEnabled) {
            if (this.progressTime > 0) {
                this.updateRecipeProgress();
            }
            if (this.progressTime == 0) {
                boolean isNotified = this.metaTileEntity.isInventoryNotified();
                // lastRecipe field is used to bypass this check once a recipe is found so the recipe logic can continue to check for
                // other conditions such as fusion reactor has enough heat or energy to prevent recipe logic from locking up
                // it'll be cleared once recipe is finished
                if (isNotified || this.lastRecipe != null) {
                    this.metaTileEntity.setInventoryNotified(false);
                    if (isNotified || this.sleepTimer == 0) {
                        if (!this.trySearchNewRecipe()) {
                            this.failCount++;
                            if (this.failCount == 5) {
                                this.sleepTime = Math.min(this.sleepTime * 2, (ConfigHolder.maxSleepTime >= 0 && ConfigHolder.maxSleepTime <= 400) ? ConfigHolder.maxSleepTime : 20);
                                this.failCount = 0;
                            }
                            this.sleepTimer = this.sleepTime;
                        } else {
                            this.sleepTime = 1;
                            this.failCount = 0;
                        }
                    }
                    if (this.sleepTimer > 0)
                        this.sleepTimer--;
                }
            }
        }
        if (this.wasActiveAndNeedsUpdate) {
            this.wasActiveAndNeedsUpdate = false;
            this.setActive(false);
        }
    }

    protected void updateRecipeProgress() {
        if (this.recipeEUt < 1 || this.drawEnergy(this.recipeEUt)) {
            //as recipe starts with progress on 1 this has to be > only not => to compensate for it
            setHasNotEnoughEnergy(false);
            if (++progressTime > maxProgressTime) {
                completeRecipe();
            }
        } else if (recipeEUt > 0) {
            //only set hasNotEnoughEnergy if this recipe is consuming recipe
            //generators always have enough energy
            setHasNotEnoughEnergy(true);
            //if current progress value is greater than 2, decrement it by 2
            if (progressTime >= 2) {
                if (ConfigHolder.insufficientEnergySupplyWipesRecipeProgress) {
                    this.progressTime = 1;
                } else {
                    this.progressTime = Math.max(1, progressTime - 2);
                }
            }
        }
    }

    protected boolean trySearchNewRecipe() {
        long maxVoltage = getMaxVoltage();
        Recipe currentRecipe = null;
        IItemHandlerModifiable importInventory = getInputInventory();
        IMultipleTankHandler importFluids = getInputTank();
        Recipe foundRecipe = this.previousRecipe.get(importInventory, importFluids);
        if (foundRecipe != null) {
            //if previous recipe still matches inputs, try to use it
            currentRecipe = foundRecipe;
        } else {
            boolean dirty = checkRecipeInputsDirty(importInventory, importFluids);
            if (dirty || forceRecipeRecheck) {
                this.forceRecipeRecheck = false;
                //else, try searching new recipe for given inputs
                currentRecipe = findRecipe(maxVoltage, importInventory, importFluids, this.useOptimizedRecipeLookUp);
                if (currentRecipe != null) {
                    this.previousRecipe.put(currentRecipe);
                    this.previousRecipe.cacheUnutilized();
                }
            }
        }
        if (currentRecipe != null && setupAndConsumeRecipeInputs(currentRecipe)) {
            if (foundRecipe != null) {
                this.previousRecipe.cacheUtilized();
            }
            setupRecipe(currentRecipe);
            return true;
        }
        return false;
    }

    public void forceRecipeRecheck() {
        this.forceRecipeRecheck = true;
    }

    public boolean getUseOptimizedRecipeLookUp() {
        return this.useOptimizedRecipeLookUp;
    }

    public void setUseOptimizedRecipeLookUp(boolean use) {
        this.useOptimizedRecipeLookUp = use;
    }

    public boolean toggleUseOptimizedRecipeLookUp() {
        setUseOptimizedRecipeLookUp(!this.useOptimizedRecipeLookUp);
        return this.useOptimizedRecipeLookUp;
    }

    protected int getMinTankCapacity(IMultipleTankHandler tanks) {
        if (tanks.getTanks() == 0) {
            return 0;
        }
        int result = Integer.MAX_VALUE;
        for (IFluidTank fluidTank : tanks.getFluidTanks()) {
            result = Math.min(fluidTank.getCapacity(), result);
        }
        return result;
    }

    protected Recipe findRecipe(long maxVoltage, IItemHandlerModifiable inputs, IMultipleTankHandler fluidInputs, boolean useOptimizedRecipeLookUp) {
        return recipeMap.searchRecipe(maxVoltage, inputs, fluidInputs, getMinTankCapacity(getOutputTank()), useOptimizedRecipeLookUp);
    }

    protected boolean checkRecipeInputsDirty(IItemHandler inputs, IMultipleTankHandler fluidInputs) {
        boolean shouldRecheckRecipe = false;
        if (lastItemInputs == null || lastItemInputs.length != inputs.getSlots()) {
            this.lastItemInputs = new ItemStack[inputs.getSlots()];
            Arrays.fill(lastItemInputs, ItemStack.EMPTY);
        }
        if (lastFluidInputs == null || lastFluidInputs.length != fluidInputs.getTanks()) {
            this.lastFluidInputs = new FluidStack[fluidInputs.getTanks()];
        }
        for (int i = 0; i < lastItemInputs.length; i++) {
            ItemStack currentStack = inputs.getStackInSlot(i);
            ItemStack lastStack = lastItemInputs[i];
            if (!areItemStacksEqual(currentStack, lastStack)) {
                this.lastItemInputs[i] = currentStack.isEmpty() ? ItemStack.EMPTY : currentStack.copy();
                shouldRecheckRecipe = true;
            } else if (currentStack.getCount() != lastStack.getCount()) {
                lastStack.setCount(currentStack.getCount());
                shouldRecheckRecipe = true;
            }
        }
        for (int i = 0; i < lastFluidInputs.length; i++) {
            FluidStack currentStack = fluidInputs.getTankAt(i).getFluid();
            FluidStack lastStack = lastFluidInputs[i];
            if ((currentStack == null && lastStack != null) ||
                    (currentStack != null && !currentStack.isFluidEqual(lastStack))) {
                this.lastFluidInputs[i] = currentStack == null ? null : currentStack.copy();
                shouldRecheckRecipe = true;
            } else if (currentStack != null && lastStack != null &&
                    currentStack.amount != lastStack.amount) {
                lastStack.amount = currentStack.amount;
                shouldRecheckRecipe = true;
            }
        }
        return shouldRecheckRecipe;
    }

    protected static boolean areItemStacksEqual(ItemStack stackA, ItemStack stackB) {
        return (stackA.isEmpty() && stackB.isEmpty()) ||
                (ItemStack.areItemsEqual(stackA, stackB) &&
                        ItemStack.areItemStackTagsEqual(stackA, stackB));
    }

    protected boolean setupAndConsumeRecipeInputs(Recipe recipe) {
        this.lastRecipe = recipe;

        long[] resultOverclock = calculateOverclock(recipe.getEUt(), this.overclockPolicy.getAsLong(), recipe.getDuration());

        long overclockEUt = resultOverclock[0];
        long overclockDuration = resultOverclock[1];

        BigInteger totalEU = BigInteger.valueOf(overclockEUt).multiply(BigInteger.valueOf(overclockDuration));

        BigInteger storedEnergy = BigInteger.valueOf(getEnergyStored());
        BigInteger capacity = BigInteger.valueOf(getEnergyCapacity());

        boolean hasEnoughEnergy;

        if (totalEU.signum() >= 0) {
            BigInteger requiredEnergy;

            if (totalEU.compareTo(capacity.divide(BigInteger.valueOf(2L))) > 0) {
                requiredEnergy = BigInteger.valueOf(overclockEUt);
            } else {
                requiredEnergy = totalEU;
            }

            hasEnoughEnergy = storedEnergy.compareTo(requiredEnergy) >= 0;
        } else {
            BigInteger energyAfterGeneration = storedEnergy.subtract(BigInteger.valueOf(overclockEUt));
            hasEnoughEnergy = energyAfterGeneration.compareTo(capacity) <= 0;
        }

        if (!hasEnoughEnergy) {
            return false;
        }

        IItemHandlerModifiable importInventory = getInputInventory();
        IItemHandlerModifiable exportInventory = getOutputInventory();
        IMultipleTankHandler importFluids = getInputTank();
        IMultipleTankHandler exportFluids = getOutputTank();

        boolean canFit = (!this.checkOutputsFitBeforeStarting || (MetaTileEntity.addItemsToItemHandler(exportInventory, true, recipe.getAllItemOutputs(exportInventory.getSlots())) && MetaTileEntity.addFluidsToFluidHandler(exportFluids, true, recipe.getFluidOutputs()))) && recipe.matchesFound(true, importInventory, importFluids);
        if (!canFit) {
            this.lastRecipe = null;
        }
        return canFit;
    }

    protected long[] calculateOverclock(long EUt, long voltage, int duration) {
        if (!allowOverclocking || voltage <= 0 || duration <= 0 || EUt == Long.MIN_VALUE) {
            return new long[]{EUt, Math.max(1, duration)};
        }
        boolean negativeEU = EUt < 0;
        long resultEUt = Math.abs(EUt);
        double resultDuration = duration;

        if (resultEUt > voltage) {
            return new long[]{EUt, duration};
        }
        // Overclock until the next OC would exceed voltage or duration reaches 1 tick.
        while (resultDuration > 1.0 && resultEUt <= voltage / 4L) {
            resultEUt *= 4L;
            resultDuration /= 2.8;
        }
        int finalDuration = Math.max(1, (int) Math.ceil(resultDuration));
        return new long[]{negativeEU ? -resultEUt : resultEUt, finalDuration};
    }

    protected int getOverclockingTier(long voltage) {
        if (ConfigHolder.gregicalityOverclocking) {
            return GTUtility.getOCTierByVoltage(voltage);
        } else {
            return GTUtility.getTierByVoltage(voltage);
        }
    }

    protected long getVoltageByTier(final int tier) {
        if (tier < 0) {
            return V[0];
        }
        if (tier >= V.length) {
            return V[V.length - 1];
        }
        return V[tier];
    }

    public String[] getAvailableOverclockingTiers() {
        int maxTier = Math.max(0, getOverclockingTier(getMaxVoltage()));
        int availableTiers = Math.min(maxTier + 1, Math.min(V.length, VN.length));
        String[] result = new String[availableTiers + 1];
        result[0] = "gregtech.gui.overclock.off";
        for (int i = 0; i < availableTiers; i++) {
            result[i + 1] = VN[i];
        }

        return result;
    }

    protected void setupRecipe(Recipe recipe) {
        long[] resultOverclock = calculateOverclock(recipe.getEUt(), this.overclockPolicy.getAsLong(), recipe.getDuration());
        this.progressTime = 1;
        setMaxProgress((int) resultOverclock[1]);
        this.recipeEUt = resultOverclock[0];
        this.fluidOutputs = GTUtility.copyFluidList(recipe.getFluidOutputs());
        int tier = getMachineTierForRecipe(recipe);
        this.itemOutputs = GTUtility.copyStackList(recipe.getResultItemOutputs(getOutputInventory().getSlots(), random, tier));
        if (this.wasActiveAndNeedsUpdate) {
            this.wasActiveAndNeedsUpdate = false;
        } else {
            this.setActive(true);
        }
    }

    protected int getMachineTierForRecipe(Recipe recipe) {
        return GTUtility.getGATierByVoltage(getMaxVoltage());
    }

    protected void completeRecipe() {
        for (int i = this.itemOutputIndex; i < this.itemOutputs.size(); i++) {
            ItemStack stack = this.itemOutputs.get(i);
            if (this.checkOutputsFitBeforeStarting || this.metaTileEntity instanceof MultiblockWithDisplayBase && ((MultiblockWithDisplayBase) this.metaTileEntity).isItemInfSink() || GTUtility.insertIntoItemHandler(this.getOutputInventory(), stack, true).isEmpty()) {
                GTUtility.insertIntoItemHandler(this.getOutputInventory(), stack, false);
                this.itemOutputIndex++;
            } else {
                this.failRecipe();
                return;
            }
        }
        for (int i = this.fluidOutputIndex; i < this.fluidOutputs.size(); i++) {
            FluidStack stack = this.fluidOutputs.get(i);
            if (this.checkOutputsFitBeforeStarting || this.metaTileEntity instanceof MultiblockWithDisplayBase && ((MultiblockWithDisplayBase) this.metaTileEntity).isFluidInfSink() || this.getOutputTank().fill(stack, false) == stack.amount) {
                this.getOutputTank().fill(stack, true);
                this.fluidOutputIndex++;
            } else {
                this.failRecipe();
                return;
            }
        }
        this.itemOutputIndex = 0;
        this.fluidOutputIndex = 0;
        this.progressTime = 0;
        this.setMaxProgress(0);
        this.recipeEUt = 0;
        this.fluidOutputs = null;
        this.itemOutputs = null;
        this.hasNotEnoughEnergy = false;
        this.wasActiveAndNeedsUpdate = true;
        //force recipe recheck because inputs could have changed since last time
        //we checked them before starting our recipe, especially if recipe took long time
        this.forceRecipeRecheck = true;
        this.metaTileEntity.setInventoryNotified(true);
        this.lastRecipe = null;
        if (this.hasProblems) {
            this.hasProblems = false;
            this.hasProblemsReason = "";
            this.writeCustomData(HAS_PROBLEMS, buffer -> {
                buffer.writeBoolean(this.hasProblems);
                buffer.writeString(this.hasProblemsReason);
            });
            this.metaTileEntity.markDirty();
        }
    }

    protected void failRecipe() {
        this.progressTime = 1;
        this.setMaxProgress(ConfigHolder.recipeCooldown);
        this.recipeEUt = 0;
        if (!this.hasProblems) {
            this.hasProblems = true;
            this.hasProblemsReason = "gregtech.universal.not_enough_output_space";
            this.writeCustomData(HAS_PROBLEMS, buffer -> {
                buffer.writeBoolean(this.hasProblems);
                buffer.writeString(this.hasProblemsReason);
            });
            this.metaTileEntity.markDirty();
        }
    }

    public double getProgressPercent() {
        return getMaxProgress() == 0 ? 0.0 : getProgress() / (getMaxProgress() * 1.0);
    }

    public int getTicksTimeLeft() {
        return maxProgressTime == 0 ? 0 : (maxProgressTime - progressTime);
    }

    @Override
    public int getProgress() {
        return progressTime;
    }

    @Override
    public int getMaxProgress() {
        return maxProgressTime;
    }

    public long getRecipeEUt() {
        return recipeEUt;
    }

    public void setMaxProgress(int maxProgress) {
        this.maxProgressTime = maxProgress;
        metaTileEntity.markDirty();
    }

    protected void setActive(boolean active) {
        this.isActive = active;
        metaTileEntity.markDirty();
        if (!metaTileEntity.getWorld().isRemote) {
            writeCustomData(1, buf -> buf.writeBoolean(active));
        }
    }

    @Override
    public void setWorkingEnabled(boolean workingEnabled) {
        this.workingEnabled = workingEnabled;
        metaTileEntity.markDirty();

        if (metaTileEntity.getWorld() != null && !metaTileEntity.getWorld().isRemote) {
            writeCustomData(WORKING_ENABLED_ID, buf -> buf.writeBoolean(workingEnabled));
        }
    }

    protected void setHasNotEnoughEnergy(boolean value) {
        if (this.hasNotEnoughEnergy == value) {
            return;
        }

        this.hasNotEnoughEnergy = value;
        if (!metaTileEntity.getWorld().isRemote) {
            writeCustomData(NOT_ENOUGH_ENERGY_ID, buf -> buf.writeBoolean(value));
        }
    }

    public void setAllowOverclocking(boolean allowOverclocking) {
        this.allowOverclocking = allowOverclocking;
        this.overclockVoltage = allowOverclocking ? getMaxVoltage() : 0;
        metaTileEntity.markDirty();
    }

    public boolean isHasNotEnoughEnergy() {
        return hasNotEnoughEnergy;
    }

    @Override
    public boolean isWorkingEnabled() {
        return workingEnabled;
    }

    @Override
    public boolean isActive() {
        return isActive;
    }

    public boolean isAllowOverclocking() {
        return allowOverclocking;
    }

    public long getOverclockVoltage() {
        return overclockVoltage;
    }

    public void setOverclockVoltage(final long overclockVoltage) {
        this.overclockPolicy = this::getOverclockVoltage;
        this.overclockVoltage = overclockVoltage;
        this.allowOverclocking = (overclockVoltage != 0);
        metaTileEntity.markDirty();
    }

    @Override
    public boolean isHasProblems() {
        return this.hasProblems;
    }

    @Nonnull
    public String getHasProblemsReason() {
        return this.hasProblemsReason;
    }

    /**
     * Sets the overclocking policy to use getOverclockVoltage() instead of getMaxVoltage()
     * and initialises the overclock voltage to max voltage.
     * The actual value will come from the saved tag when the tile is loaded for pre-existing machines.
     * <p>
     * NOTE: This should only be used directly after construction of the workable.
     * Use setOverclockVoltage() or setOverclockTier() for a more dynamic use case.
     */
    public void enableOverclockVoltage() {
        setOverclockVoltage(getMaxVoltage());
    }

    // The overclocking tier
    // it is 1 greater than the index into GTValues.V since here the "0 tier" represents 0 EU or no overclock
    public int getOverclockTier() {
        if (this.overclockVoltage == 0) {
            return 0;
        }
        return 1 + getOverclockingTier(this.overclockVoltage);
    }

    public void setOverclockTier(final int tier) {
        if (tier <= 0) {
            setOverclockVoltage(0);
            return;
        }
        int maxTier = Math.min(V.length, VN.length);
        int clampedTier = Math.min(tier, maxTier);
        setOverclockVoltage(getVoltageByTier(clampedTier - 1));
    }

    @Override
    public void receiveCustomData(int dataId, PacketBuffer buf) {
        if (dataId == 1) {
            this.isActive = buf.readBoolean();
            getMetaTileEntity().getHolder().scheduleChunkForRenderUpdate();
        } else if (dataId == HAS_PROBLEMS) {
            this.hasProblems = buf.readBoolean();
            this.hasProblemsReason = buf.readString(Short.MAX_VALUE);
        } else if (dataId == WORKING_ENABLED_ID) {
            this.workingEnabled = buf.readBoolean();
        } else if (dataId == NOT_ENOUGH_ENERGY_ID) {
            this.hasNotEnoughEnergy = buf.readBoolean();
        }
    }

    @Override
    public void writeInitialData(PacketBuffer buf) {
        buf.writeBoolean(this.isActive);
        buf.writeBoolean(this.hasProblems);
        buf.writeString(this.hasProblemsReason);
        buf.writeBoolean(this.workingEnabled);
        buf.writeBoolean(this.hasNotEnoughEnergy);
    }

    @Override
    public void receiveInitialData(PacketBuffer buf) {
        this.isActive = buf.readBoolean();
        this.hasProblems = buf.readBoolean();
        this.hasProblemsReason = buf.readString(Short.MAX_VALUE);
        this.workingEnabled = buf.readBoolean();
        this.hasNotEnoughEnergy = buf.readBoolean();
    }

    @Override
    public NBTTagCompound serializeNBT() {
        NBTTagCompound compound = new NBTTagCompound();
        compound.setBoolean("WorkEnabled", workingEnabled);
        compound.setBoolean("hasProblems", this.hasProblems);
        compound.setBoolean(ALLOW_OVERCLOCKING, allowOverclocking);
        compound.setBoolean(CHECK_OUTPUTS_FIT, this.checkOutputsFitBeforeStarting);
        compound.setString("hasProblemsReason", this.hasProblemsReason);
        compound.setLong(OVERCLOCK_VOLTAGE, this.overclockVoltage);
        compound.setInteger("itemOutputIndex", this.itemOutputIndex);
        compound.setInteger("fluidOutputIndex", this.fluidOutputIndex);
        if (progressTime > 0) {
            compound.setInteger("Progress", progressTime);
            compound.setInteger("MaxProgress", maxProgressTime);
            compound.setLong("RecipeEUt", this.recipeEUt);
            NBTTagList itemOutputsList = new NBTTagList();
            for (ItemStack itemOutput : itemOutputs) {
                itemOutputsList.appendTag(itemOutput.writeToNBT(new NBTTagCompound()));
            }
            NBTTagList fluidOutputsList = new NBTTagList();
            for (FluidStack fluidOutput : fluidOutputs) {
                fluidOutputsList.appendTag(fluidOutput.writeToNBT(new NBTTagCompound()));
            }
            compound.setTag("ItemOutputs", itemOutputsList);
            compound.setTag("FluidOutputs", fluidOutputsList);
        }
        return compound;
    }

    @Override
    public void deserializeNBT(NBTTagCompound compound) {
        this.workingEnabled = compound.getBoolean("WorkEnabled");
        this.hasProblems = compound.getBoolean("hasProblems");
        this.checkOutputsFitBeforeStarting = compound.getBoolean(CHECK_OUTPUTS_FIT);
        this.hasProblemsReason = compound.getString("hasProblemsReason");
        this.progressTime = compound.getInteger("Progress");
        this.itemOutputIndex = compound.getInteger("itemOutputIndex");
        this.fluidOutputIndex = compound.getInteger("fluidOutputIndex");
        if (compound.hasKey(ALLOW_OVERCLOCKING)) {
            this.allowOverclocking = compound.getBoolean(ALLOW_OVERCLOCKING);
        }
        if (compound.hasKey("RecipeEUt", Constants.NBT.TAG_INT)) {
            // Legacy worlds using int EUt
            this.recipeEUt = compound.getInteger("RecipeEUt");
        } else if (compound.hasKey("RecipeEUt", Constants.NBT.TAG_LONG)) {
            // New worlds using long EUt
            this.recipeEUt = compound.getLong("RecipeEUt");
        } else {
            this.recipeEUt = 0L;
        }
        this.isActive = false;
        if (progressTime > 0) {
            this.isActive = true;
            this.maxProgressTime = compound.getInteger("MaxProgress");

            if(compound.getInteger("RecipeEUt") != 0){
                this.recipeEUt = compound.getInteger("RecipeEUt");
            }
            else{
                this.recipeEUt =  compound.getLong("RecipeEUt");
            }
            NBTTagList itemOutputsList = compound.getTagList("ItemOutputs", Constants.NBT.TAG_COMPOUND);
            this.itemOutputs = NonNullList.create();
            for (int i = 0; i < itemOutputsList.tagCount(); i++) {
                this.itemOutputs.add(new ItemStack(itemOutputsList.getCompoundTagAt(i)));
            }
            NBTTagList fluidOutputsList = compound.getTagList("FluidOutputs", Constants.NBT.TAG_COMPOUND);
            this.fluidOutputs = new ArrayList<>();
            for (int i = 0; i < fluidOutputsList.tagCount(); i++) {
                this.fluidOutputs.add(FluidStack.loadFluidStackFromNBT(fluidOutputsList.getCompoundTagAt(i)));
            }
        }
    }

    public void setCheckOutputsFitBeforeStarting(boolean checkOutputsFitBeforeStarting) {
        if (this.isActive) return; // don't toggle while machine is running.
        this.checkOutputsFitBeforeStarting = checkOutputsFitBeforeStarting;
        this.metaTileEntity.markDirty();
    }

    public boolean isCheckOutputsFitBeforeStarting() {
        return this.checkOutputsFitBeforeStarting;
    }
}
