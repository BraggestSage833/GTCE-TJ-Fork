package gregtech.integration.jei.recipe;

import gregtech.api.GTValues;
import gregtech.api.recipes.CountableIngredient;
import gregtech.api.recipes.Recipe;
import gregtech.api.recipes.Recipe.ChanceEntry;
import gregtech.api.recipes.RecipeMap;
import gregtech.api.recipes.recipeproperties.RecipeProperty;
import gregtech.api.unification.OreDictUnifier;
import gregtech.api.util.ItemStackHashStrategy;
import gregtech.integration.jei.utils.JEIHelpers;
import it.unimi.dsi.fastutil.Hash;
import it.unimi.dsi.fastutil.ints.Int2BooleanMap;
import it.unimi.dsi.fastutil.ints.Int2BooleanOpenHashMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectMap;
import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;
import it.unimi.dsi.fastutil.objects.Object2ObjectOpenCustomHashMap;
import it.unimi.dsi.fastutil.objects.ObjectOpenCustomHashSet;
import mezz.jei.api.ingredients.IIngredients;
import mezz.jei.api.ingredients.VanillaTypes;
import mezz.jei.api.recipe.IRecipeWrapper;
import net.minecraft.client.Minecraft;
import net.minecraft.client.resources.I18n;
import net.minecraft.item.ItemStack;
import net.minecraft.util.text.TextFormatting;
import net.minecraftforge.fluids.FluidStack;
import org.apache.commons.lang3.ArrayUtils;
import java.math.BigInteger;

import java.util.*;
import java.util.stream.Collectors;

public class GTRecipeWrapper implements IRecipeWrapper {
    private static final int LINE_HEIGHT = 10;

    private final Hash.Strategy<ItemStack> strategy = ItemStackHashStrategy.comparingAllButCount();

    private final Set<ItemStack> notConsumedInput = new ObjectOpenCustomHashSet<>(strategy);
    private final Map<ItemStack, ChanceEntry> chanceOutput = new Object2ObjectOpenCustomHashMap<>(strategy);
    private final Int2BooleanMap ingredientConsumable = new Int2BooleanOpenHashMap();
    private final Int2ObjectMap<int[]> chanceEntries = new Int2ObjectOpenHashMap<>();
    private final List<FluidStack> notConsumedFluidInput = new ArrayList<>();

    private final RecipeMap<?> recipeMap;
    private final Recipe recipe;

    public GTRecipeWrapper(RecipeMap<?> recipeMap, Recipe recipe) {
        this.recipeMap = recipeMap;
        this.recipe = recipe;
    }

    @Override
    public void getIngredients(IIngredients ingredients) {
        if (!recipe.getInputs().isEmpty()) {
            List<CountableIngredient> recipeInputs = recipe.getInputs();
            List<List<ItemStack>> matchingInputs = new ArrayList<>(recipeInputs.size());
            for (int i = 0; i < recipeInputs.size(); i++) {
                CountableIngredient ingredient = recipeInputs.get(i);
                List<ItemStack> ingredientValues = Arrays.stream(ingredient.getIngredient().getMatchingStacks())
                        .map(ItemStack::copy)
                        .sorted(OreDictUnifier.getItemStackComparator())
                        .collect(Collectors.toList());
                for (ItemStack stack : ingredientValues) {
                    if (ingredient.getCount() == 0) {
                        this.notConsumedInput.add(stack);
                        stack.setCount(1);
                    } else stack.setCount(ingredient.getCount());
                }
                if (ingredient.getCount() != 0)
                    this.ingredientConsumable.put(i, true);
                matchingInputs.add(ingredientValues);
            }
            ingredients.setInputLists(VanillaTypes.ITEM, matchingInputs);
        }

        if (!recipe.getFluidInputs().isEmpty()) {
            List<FluidStack> recipeInputs = recipe.getFluidInputs()
                    .stream().map(FluidStack::copy)
                    .collect(Collectors.toList());
            recipeInputs.forEach(stack -> {
                if (stack.amount == 0) {
                    notConsumedFluidInput.add(stack);
                }
            });
            ingredients.setInputs(VanillaTypes.FLUID, recipeInputs);
        }

        if (!recipe.getOutputs().isEmpty() || !recipe.getChancedOutputs().isEmpty()) {
            List<ItemStack> recipeOutputs = recipe.getOutputs()
                    .stream().map(ItemStack::copy)
                    .sorted(Comparator.comparingInt(stack -> {
                        ChanceEntry chanceEntry = chanceOutput.get(stack);
                        if (chanceEntry == null)
                            return 0;
                        return chanceEntry.getChance();
                    })).collect(Collectors.toList());
            List<ChanceEntry> chancedOutputs = recipe.getChancedOutputs();
            for (int i = 0; i < chancedOutputs.size(); i++) {
                ChanceEntry chancedEntry = chancedOutputs.get(i);
                ItemStack chancedStack = chancedEntry.getItemStack();
                chanceOutput.put(chancedStack, chancedEntry);
                recipeOutputs.add(chancedStack);
                this.chanceEntries.put(i + this.recipeMap.getMaxInputs() + this.recipe.getOutputs().size(), ArrayUtils.addAll(new int[0], chancedEntry.getChance(), chancedEntry.getBoostPerTier()));
            }
            ingredients.setOutputs(VanillaTypes.ITEM, recipeOutputs);
        }

        if (!recipe.getFluidOutputs().isEmpty()) {
            List<FluidStack> recipeOutputs = recipe.getFluidOutputs()
                    .stream().map(FluidStack::copy).collect(Collectors.toList());
            ingredients.setOutputs(VanillaTypes.FLUID, recipeOutputs);
        }
    }

    public void addTooltip(int slotIndex, boolean input, Object ingredient, List<String> tooltip) {
        boolean notConsumed = false;
        ChanceEntry entry = null;
        if (ingredient instanceof FluidStack) {
            FluidStack fluidStack = ((FluidStack) ingredient);
            if (notConsumedFluidInput.contains(fluidStack))
                notConsumed = true;
        } else if (ingredient instanceof ItemStack) {
            ItemStack itemStack = ((ItemStack) ingredient);
            if (notConsumedInput.contains(itemStack))
                notConsumed = true;
            else entry = chanceOutput.get(itemStack);
        } else {
            throw new IllegalArgumentException("Unknown ingredient type: " + ingredient.getClass());
        }

        if (entry != null && !input) {
            double chance = entry.getChance() / 100.0;
            double boost = entry.getBoostPerTier() / 100.0;
            tooltip.add(I18n.format("gregtech.recipe.chance", chance, boost));
        } else if (notConsumed && input) {
            tooltip.add(I18n.format("gregtech.recipe.not_consumed"));
        }
    }

    @Override
    @SuppressWarnings("java:S1121")
    public void drawInfo(Minecraft minecraft, int recipeWidth, int recipeHeight, int mouseX, int mouseY) {
        long recipeEUt = recipe.getEUt();

        BigInteger absoluteEUt = BigInteger.valueOf(recipeEUt).abs();
        BigInteger totalEU = absoluteEUt.multiply(BigInteger.valueOf(recipe.getDuration()));

        String tier = JEIHelpers.getMinTierForVoltage(recipeEUt);
        String totalText = I18n.format("gregtech.recipe.total", totalEU);
        String usageText = I18n.format(recipeEUt >= 0 ? "gregtech.recipe.eu" : "gregtech.recipe.eu_inverted", absoluteEUt, tier);
        String durationText = I18n.format("gregtech.recipe.duration", recipe.getDuration() / 20f);

        boolean isMaxPlus = tier.contains(GTValues.MAX_PLUS);
        int additionalLines = isMaxPlus ? 1 : 0;
        int yPosition = recipeHeight - getPropertyListHeight() - additionalLines * LINE_HEIGHT;

        minecraft.fontRenderer.drawString(totalText, 0, yPosition, 0x111111);

        if (isMaxPlus) {
            String usageWithoutTier = I18n.format(recipeEUt >= 0 ? "gregtech.recipe.eu" : "gregtech.recipe.eu_inverted", absoluteEUt, "");
            usageWithoutTier = usageWithoutTier.replace("()", "").trim();

            minecraft.fontRenderer.drawString(usageWithoutTier, 0, yPosition += LINE_HEIGHT, 0x111111);
            minecraft.fontRenderer.drawString(TextFormatting.DARK_PURPLE + "(" + tier + TextFormatting.DARK_PURPLE + ")", 0, yPosition += LINE_HEIGHT, 0x111111);
        } else {
            minecraft.fontRenderer.drawString(usageText, 0, yPosition += LINE_HEIGHT, 0x111111);
        }

        minecraft.fontRenderer.drawString(durationText, 0, yPosition += LINE_HEIGHT, 0x111111);

        for (Map.Entry<RecipeProperty<?>, Object> propertyEntry : recipe.getRecipePropertyStorage().getRecipeProperties()) {
            if (!propertyEntry.getKey().isHidden()) {
                propertyEntry.getKey().drawInfo(minecraft, 0, yPosition += LINE_HEIGHT, 0x111111, propertyEntry.getValue());
            }
        }
    }

    private int getPropertyListHeight() {
        return (recipe.getRecipePropertyStorage().getSize() + 3) * LINE_HEIGHT;
    }

    public Int2BooleanMap getIngredientConsumable() {
        return this.ingredientConsumable;
    }

    public Int2ObjectMap<int[]> getChanceEntries() {
        return this.chanceEntries;
    }

    public Recipe getRecipe() {
        return this.recipe;
    }
}
