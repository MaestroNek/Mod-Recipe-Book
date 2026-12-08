package com.minemod.modrecipebook.client.jei;

import com.minemod.modrecipebook.client.ClientUnlockedRecipes;
import com.minemod.modrecipebook.client.RecipeCategoryConfig;
import com.minemod.modrecipebook.recipe.ModRecipeIndex;
import com.minemod.modrecipebook.platform.JeiFluids;
import com.minemod.modrecipebook.platform.Platform;
import mezz.jei.api.constants.VanillaTypes;
import mezz.jei.api.gui.IRecipeLayoutDrawable;
import mezz.jei.api.gui.drawable.IScalableDrawable;
import mezz.jei.api.gui.ingredient.IRecipeSlotView;
import mezz.jei.api.ingredients.IIngredientType;
import mezz.jei.api.recipe.IFocus;
import mezz.jei.api.recipe.IFocusFactory;
import mezz.jei.api.recipe.IFocusGroup;
import mezz.jei.api.recipe.IRecipeManager;
import mezz.jei.api.recipe.RecipeIngredientRole;
import mezz.jei.api.recipe.RecipeType;
import mezz.jei.api.recipe.category.IRecipeCategory;
import mezz.jei.api.recipe.vanilla.IJeiBrewingRecipe;
import com.minemod.modrecipebook.recipe.BrewingMixRecipe;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.item.Item;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.item.Items;
import net.minecraft.world.item.crafting.Recipe;
import net.minecraft.world.item.crafting.RecipeHolder;
import net.minecraft.world.level.material.Fluid;
import net.minecraft.world.level.material.Fluids;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

public final class JeiRecipeLookup {
    private static final Map<ResourceLocation, JeiRecipeBinding> CACHE = new HashMap<>();
    private static final IScalableDrawable NO_BACKGROUND = (graphics, x, y, width, height) -> {};

    private JeiRecipeLookup() {}

    public static void clearCache() {
        CACHE.clear();
    }

    public static boolean canResolve(RecipeHolder<?> holder) {
        return resolve(holder).isPresent();
    }

    public record CategoryPage(IRecipeCategory<?> category, List<JeiRecipeBinding> recipes) {}

    public static List<CategoryPage> lookupHolders(List<RecipeHolder<?>> holders) {
        if (!ModJeiPlugin.isAvailable() || holders == null || holders.isEmpty()) {
            return List.of();
        }
        Map<RecipeType<?>, IRecipeCategory<?>> categories = new LinkedHashMap<>();
        Map<RecipeType<?>, List<JeiRecipeBinding>> grouped = new LinkedHashMap<>();
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        for (RecipeHolder<?> holder : holders) {
            for (JeiRecipeBinding binding : resolveAll(holder)) {
                if (!categoryAllowed(holder, binding.category())) {
                    continue;
                }
                RecipeType<?> type = binding.category().getRecipeType();
                categories.putIfAbsent(type, binding.category());
                List<JeiRecipeBinding> list = grouped.computeIfAbsent(type, key -> new ArrayList<>());
                if (!holder.value().isSpecial()) {
                    list.add(binding);
                    continue;
                }
                for (IRecipeLayoutDrawable<?> drawable : variants(recipeManager, binding.category(), binding.recipe(), List.of())) {
                    list.add(new JeiRecipeBinding(binding.category(), binding.recipe(), drawable));
                }
            }
        }
        List<CategoryPage> pages = new ArrayList<>();
        grouped.forEach((type, recipes) -> pages.add(new CategoryPage(categories.get(type), List.copyOf(recipes))));
        return inUnlockOrder(pages);
    }

    public static boolean sameRecipe(JeiRecipeBinding binding, RecipeHolder<?> holder) {
        return matches(holder, binding.category(), binding.recipe());
    }

    public static List<CategoryPage> lookupOutput(ItemStack result) {
        if (result == null || result.isEmpty()) {
            return List.of();
        }
        return lookup(VanillaTypes.ITEM_STACK, result, RecipeIngredientRole.OUTPUT, null);
    }

    public record Uses(List<CategoryPage> pages, int known, int total, boolean anyHidden) {}

    @SuppressWarnings({"unchecked", "rawtypes"})
    public static Uses lookupUses(ItemStack stack) {
        if (!ModJeiPlugin.isAvailable() || stack == null || stack.isEmpty()) {
            return new Uses(List.of(), 0, 0, false);
        }
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        IFocusFactory focusFactory = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory();
        List<IFocus<?>> focuses = List.of(focusFactory.createFocus(RecipeIngredientRole.INPUT, VanillaTypes.ITEM_STACK, stack));
        List<CategoryPage> pages = new ArrayList<>();
        // The same recipe can sit in several categories (Create reuses crafting recipes), so count each once.
        Set<Object> known = new HashSet<>();
        Set<Object> total = new HashSet<>();
        boolean anyHidden = false;
        for (IRecipeCategory category : recipeManager.createRecipeCategoryLookup().limitFocus(focuses).get().toList()) {
            // JEI's own categories (tags, information) list facts about the item, not crafts.
            if (category.getRecipeType().getUid().getNamespace().equals("jei")
                    || category.getRecipeType().getRecipeClass().getName().startsWith("mezz.jei.library.plugins.jei.")) {
                continue;
            }
            // ponytail: a station that is also an ingredient in its own category loses those uses; check INPUT slots per recipe if that matters.
            List<Item> stations = stations(category);
            if (stations.contains(stack.getItem())) {
                continue;
            }
            boolean requireMethod = RecipeCategoryConfig.requireCraftingMethod();
            boolean methodKnown = !requireMethod || stations.isEmpty() || stations.stream().anyMatch(JeiRecipeLookup::stationKnown);
            List<JeiRecipeBinding> bindings = new ArrayList<>();
            for (Object recipe : recipeManager.createRecipeLookup(category.getRecipeType()).limitFocus(focuses).get().toList()) {
                // Same rule as categoryAllowed: a stationless category only ever shows its own recipe type.
                if (requireMethod && stations.isEmpty() && recipe instanceof RecipeHolder<?> holder && !preferredCategory(holder, category)) {
                    continue;
                }
                // JEI-made entries (anvil repair, firework examples) can't be discovered, so they count only while shown.
                ResourceLocation id = recipeId(category, recipe);
                boolean tracked = id != null && ModRecipeIndex.byId(id)
                        .filter(indexed -> !(recipe instanceof RecipeHolder<?> holder) || holder.value() == indexed.value())
                        .isPresent();
                Object key = tracked ? id : recipe;
                // JEI's focus match is loose (e.g. the plain rocket for a firework star), so check the input slots ourselves.
                List<IRecipeLayoutDrawable<?>> shown = new ArrayList<>();
                // JEI-made samples (firework stars) are already concrete variants; only expand the real recipe.
                List<IRecipeLayoutDrawable<?>> drawables = tracked
                        ? variants(recipeManager, category, recipe, focuses)
                        : createDrawable(recipeManager, category, recipe, focusFactory.createFocusGroup(focuses))
                                .<List<IRecipeLayoutDrawable<?>>>map(List::of).orElse(List.of());
                for (IRecipeLayoutDrawable<?> drawable : drawables) {
                    if (hasInput(drawable, stack)) {
                        shown.add(drawable);
                    }
                }
                boolean visible = methodKnown && unlocked(category, recipe);
                anyHidden |= !visible && !shown.isEmpty();
                for (int i = 0; i < shown.size(); i++) {
                    Object entry = shown.size() == 1 ? key : List.of(key, i);
                    if (tracked) {
                        total.add(entry);
                    }
                    if (visible) {
                        bindings.add(new JeiRecipeBinding(category, recipe, shown.get(i)));
                        known.add(entry);
                        total.add(entry);
                    }
                }
            }
            if (!bindings.isEmpty()) {
                pages.add(new CategoryPage(category, List.copyOf(bindings)));
            }
        }
        return new Uses(inUnlockOrder(pages), known.size(), total.size(), anyHidden);
    }
    public static List<CategoryPage> lookupFluidOutput(BookFluid fluid) {
        List<CategoryPage> pages = fluidSources(fluid);
        if (!RecipeCategoryConfig.requireCraftingMethod()) {
            return pages;
        }
        List<CategoryPage> known = new ArrayList<>();
        for (CategoryPage page : pages) {
            if (catalystKnown(page.category())) {
                known.add(page);
            }
        }
        return known;
    }

    public static boolean anyFluidSource(BookFluid fluid) {
        return !fluidSources(fluid).isEmpty();
    }

    private static List<CategoryPage> fluidSources(BookFluid fluid) {
        if (fluid == null || fluid.isEmpty()) {
            return List.of();
        }
        List<CategoryPage> pages = lookupFluid(fluid.fluid(), fluid.amount());
        if (pages.isEmpty() && fluid.amount() != Platform.bucketVolume()) {
            pages = lookupFluid(fluid.fluid(), Platform.bucketVolume());
        }
        if (pages.isEmpty()) {
            pages = lookupEmptying(fluid.fluid());
        }
        return pages;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<CategoryPage> lookupFluid(Fluid fluid, int amount) {
        return lookup((IIngredientType) JeiFluids.type(), JeiFluids.stack(fluid, amount), RecipeIngredientRole.OUTPUT, null);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static <T> List<CategoryPage> lookup(IIngredientType<T> type, T ingredient,
                                                 RecipeIngredientRole role, Fluid requiredOutput) {
        if (!ModJeiPlugin.isAvailable() || ingredient == null) {
            return List.of();
        }
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        IFocusFactory focusFactory = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory();
        IFocus<T> focus = focusFactory.createFocus(role, type, ingredient);
        List<IFocus<?>> focuses = List.of(focus);
        IFocusGroup emptyFocus = focusFactory.getEmptyFocusGroup();

        List<CategoryPage> pages = new ArrayList<>();
        List<IRecipeCategory<?>> categories = recipeManager.createRecipeCategoryLookup()
                .limitFocus(focuses)
                .get()
                .toList();
        for (IRecipeCategory category : categories) {
            List<?> recipes = recipeManager.createRecipeLookup(category.getRecipeType())
                    .limitFocus(focuses)
                    .get()
                    .toList();
            List<JeiRecipeBinding> bindings = new ArrayList<>();
            for (Object recipe : recipes) {
                if (!unlocked(category, recipe)) {
                    continue;
                }
                Optional<? extends IRecipeLayoutDrawable<?>> drawable =
                        createDrawable(recipeManager, category, recipe, emptyFocus);
                if (drawable.isEmpty()) {
                    com.minemod.modrecipebook.ModRecipeBook.LOGGER.info(
                            "[mrb-diag] no drawable for category {}", category.getRecipeType().getUid());
                    continue;
                }
                if (requiredOutput != null && !hasFluid(drawable.get(), requiredOutput)) {
                    continue;
                }
                bindings.add(new JeiRecipeBinding(category, recipe, drawable.get()));
            }
            if (!bindings.isEmpty()) {
                pages.add(new CategoryPage(category, List.copyOf(bindings)));
            }
        }
        return inUnlockOrder(pages);
    }

    private static List<CategoryPage> lookupEmptying(Fluid fluid) {
        Item bucket = fluid.getBucket();
        if (bucket != Items.AIR) {
            List<CategoryPage> fromBucket = lookup(
                    VanillaTypes.ITEM_STACK, new ItemStack(bucket), RecipeIngredientRole.INPUT, fluid);
            if (!fromBucket.isEmpty()) {
                return fromBucket;
            }
        }
        if (!ModJeiPlugin.isAvailable()) {
            return List.of();
        }
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        IFocusGroup emptyFocus = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory().getEmptyFocusGroup();
        List<CategoryPage> pages = new ArrayList<>();
        for (IRecipeCategory<?> category : recipeManager.createRecipeCategoryLookup().get().toList()) {
            String path = category.getRecipeType().getUid().getPath();
            if (!path.contains("drain") && !path.contains("emptying")) {
                continue;
            }
            List<JeiRecipeBinding> bindings = new ArrayList<>();
            for (Object recipe : recipeManager.createRecipeLookup(category.getRecipeType()).get().toList()) {
                if (!unlocked(category, recipe)) {
                    continue;
                }
                Optional<? extends IRecipeLayoutDrawable<?>> drawable =
                        createDrawable(recipeManager, category, recipe, emptyFocus);
                if (drawable.isPresent() && hasFluid(drawable.get(), fluid)) {
                    bindings.add(new JeiRecipeBinding(category, recipe, drawable.get()));
                }
            }
            if (!bindings.isEmpty()) {
                pages.add(new CategoryPage(category, List.copyOf(bindings)));
            }
        }
        return inUnlockOrder(pages);
    }

    private static List<CategoryPage> inUnlockOrder(List<CategoryPage> pages) {
        for (CategoryPage page : pages) {
            ClientUnlockedRecipes.rememberMethod(page.category().getRecipeType().getUid());
        }
        pages.sort(java.util.Comparator.comparingInt(page ->
                ClientUnlockedRecipes.methodOrder(page.category().getRecipeType().getUid())));
        return pages;
    }

    private static final int MAX_VARIANTS = 64;

    // Special recipes (fireworks etc.) draw a different craft for each focused output; JEI lists those outputs as stacks.
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static List<IRecipeLayoutDrawable<?>> variants(IRecipeManager recipeManager, IRecipeCategory category,
                                                           Object recipe, List<IFocus<?>> focuses) {
        IFocusFactory focusFactory = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory();
        Optional<? extends IRecipeLayoutDrawable<?>> base =
                createDrawable(recipeManager, category, recipe, focusFactory.createFocusGroup(focuses));
        if (base.isEmpty()) {
            return List.of();
        }
        ItemStack out = output(base.get());
        if (!(recipe instanceof RecipeHolder<?> holder) || !holder.value().isSpecial() || out.isEmpty()) {
            return List.of(base.get());
        }
        List<IRecipeLayoutDrawable<?>> found = new ArrayList<>();
        for (ItemStack variant : ModJeiPlugin.runtime().getIngredientManager().getAllIngredients(VanillaTypes.ITEM_STACK)) {
            // ponytail: capped so an item with hundreds of JEI subtypes can't flood the panel.
            if (found.size() >= MAX_VARIANTS) {
                break;
            }
            if (!variant.is(out.getItem())) {
                continue;
            }
            List<IFocus<?>> withOutput = new ArrayList<>(focuses);
            withOutput.add(focusFactory.createFocus(RecipeIngredientRole.OUTPUT, VanillaTypes.ITEM_STACK, variant));
            createDrawable(recipeManager, category, recipe, focusFactory.createFocusGroup(withOutput))
                    .filter(drawable -> ItemStack.isSameItemSameComponents(output(drawable), variant))
                    .ifPresent(found::add);
        }
        return found.isEmpty() ? List.of(base.get()) : found;
    }

    public static ItemStack output(IRecipeLayoutDrawable<?> drawable) {
        return drawable.getRecipeSlotsView().getSlotViews(RecipeIngredientRole.OUTPUT).stream()
                .flatMap(slot -> slot.getDisplayedItemStack().or(() -> slot.getItemStacks().findFirst()).stream())
                .filter(stack -> !stack.isEmpty())
                .findFirst()
                .orElse(ItemStack.EMPTY);
    }

    private static boolean hasInput(IRecipeLayoutDrawable<?> drawable, ItemStack stack) {
        return drawable.getRecipeSlotsView().getSlotViews(RecipeIngredientRole.INPUT).stream()
                .anyMatch(slot -> slot.getItemStacks().anyMatch(shown -> shown.is(stack.getItem())));
    }

    private static boolean hasFluid(IRecipeLayoutDrawable<?> drawable, Fluid fluid) {
        for (IRecipeSlotView slot : drawable.getRecipeSlotsView().getSlotViews()) {
            if (slot.getDisplayedIngredient(JeiFluids.type()).map(shown -> JeiFluids.same(shown, fluid)).orElse(false)) {
                return true;
            }
            if (slot.getAllIngredients().anyMatch(ingredient -> JeiFluids.same(ingredient.getIngredient(), fluid))) {
                return true;
            }
        }
        return false;
    }

    private static boolean unlocked(IRecipeCategory<?> category, Object recipe) {
        ResourceLocation id = recipeId(category, recipe);
        return id == null || ModRecipeIndex.byId(id).isEmpty() || ClientUnlockedRecipes.isUnlocked(id);
    }

    private static ResourceLocation recipeId(IRecipeCategory<?> category, Object recipe) {
        if (recipe instanceof RecipeHolder<?> holder) {
            return holder.id();
        }
        if (recipe instanceof IJeiBrewingRecipe brewing) {
            ResourceLocation id = brewingId(brewing);
            if (id != null) {
                return id;
            }
        }
        return registryName(category, recipe);
    }

    // The book indexes brewing as its own BrewingMixRecipe, while JEI draws a separate copy of each mix.
    private static ResourceLocation brewingId(IJeiBrewingRecipe brewing) {
        ItemStack output = brewing.getPotionOutput();
        for (ItemStack reagent : brewing.getIngredients()) {
            for (RecipeHolder<?> holder : ModRecipeIndex.byIngredient(reagent.getItem())) {
                if (holder.value() instanceof BrewingMixRecipe mix
                        && ItemStack.isSameItemSameComponents(mix.getResultItem(null), output)
                        && mix.reagent().test(reagent)
                        && brewing.getPotionInputs().stream().anyMatch(in -> ItemStack.isSameItemSameComponents(mix.input(), in))) {
                    return holder.id();
                }
            }
        }
        return null;
    }

    private static List<JeiRecipeBinding> resolveAll(RecipeHolder<?> holder) {
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        IFocusGroup focusGroup = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory().getEmptyFocusGroup();
        List<JeiRecipeBinding> found = new ArrayList<>();
        for (IRecipeCategory<?> category : recipeManager.createRecipeCategoryLookup().get().toList()) {
            for (Object recipe : recipeManager.createRecipeLookup(category.getRecipeType()).get().toList()) {
                if (!matches(holder, category, recipe)) {
                    continue;
                }
                Optional<? extends IRecipeLayoutDrawable<?>> drawable =
                        createDrawable(recipeManager, category, recipe, focusGroup);
                if (drawable.isPresent()) {
                    found.add(new JeiRecipeBinding(category, recipe, drawable.get()));
                }
                break;
            }
        }
        return found;
    }

    private static boolean categoryAllowed(RecipeHolder<?> holder, IRecipeCategory<?> category) {
        if (!RecipeCategoryConfig.requireCraftingMethod()) {
            return true;
        }
        List<Item> stations = stations(category);
        return stations.isEmpty() ? preferredCategory(holder, category)
                : stations.stream().anyMatch(JeiRecipeLookup::stationKnown);
    }

    private static boolean catalystKnown(IRecipeCategory<?> category) {
        return stations(category).stream().anyMatch(JeiRecipeLookup::stationKnown);
    }

    private static boolean stationKnown(Item item) {
        return item == Items.CRAFTING_TABLE || ClientUnlockedRecipes.isItemKnown(item);
    }

    private static List<Item> stations(IRecipeCategory<?> category) {
        return ModJeiPlugin.runtime().getRecipeManager()
                .createRecipeCatalystLookup(category.getRecipeType()).getItemStack()
                .filter(stack -> stack != null && !stack.isEmpty())
                .map(ItemStack::getItem)
                .toList();
    }

    public static Optional<JeiRecipeBinding> resolve(RecipeHolder<?> holder) {
        if (!ModJeiPlugin.isAvailable()) {
            return Optional.empty();
        }
        JeiRecipeBinding cached = CACHE.get(holder.id());
        if (cached != null) {
            return Optional.of(cached);
        }
        Optional<JeiRecipeBinding> found = findBinding(holder);
        found.ifPresent(binding -> CACHE.put(holder.id(), binding));
        return found;
    }

    private static Optional<JeiRecipeBinding> findBinding(RecipeHolder<?> holder) {
        IRecipeManager recipeManager = ModJeiPlugin.runtime().getRecipeManager();
        IFocusGroup focusGroup = ModJeiPlugin.runtime().getJeiHelpers().getFocusFactory().getEmptyFocusGroup();
        List<IRecipeCategory<?>> categories = recipeManager.createRecipeCategoryLookup().get().toList();
        Optional<JeiRecipeBinding> fallback = Optional.empty();
        for (IRecipeCategory<?> category : categories) {
            boolean preferred = preferredCategory(holder, category);
            if (!preferred && fallback.isPresent()) {
                continue;
            }
            RecipeType<?> type = category.getRecipeType();
            List<?> recipes = recipeManager.createRecipeLookup(type).get().toList();
            for (Object recipe : recipes) {
                if (!matches(holder, category, recipe)) {
                    continue;
                }
                Optional<? extends IRecipeLayoutDrawable<?>> drawable =
                        createDrawable(recipeManager, category, recipe, focusGroup);
                if (drawable.isEmpty()) {
                    continue;
                }
                JeiRecipeBinding binding = new JeiRecipeBinding(category, recipe, drawable.get());
                if (preferred) {
                    return Optional.of(binding);
                }
                if (fallback.isEmpty()) {
                    fallback = Optional.of(binding);
                }
                break;
            }
        }
        return fallback;
    }

    private static boolean preferredCategory(RecipeHolder<?> holder, IRecipeCategory<?> category) {
        ResourceLocation vanillaId = BuiltInRegistries.RECIPE_TYPE.getKey(holder.value().getType());
        return vanillaId != null && vanillaId.equals(category.getRecipeType().getUid());
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static Optional<? extends IRecipeLayoutDrawable<?>> createDrawable(
            IRecipeManager recipeManager,
            IRecipeCategory category,
            Object recipe,
            IFocusGroup focusGroup
    ) {
        return recipeManager.createRecipeLayoutDrawable(category, recipe, focusGroup, NO_BACKGROUND, 0);
    }

    private static boolean matches(RecipeHolder<?> holder, IRecipeCategory<?> category, Object recipe) {
        ResourceLocation id = holder.id();
        ResourceLocation registryName = registryName(category, recipe);
        if (registryName != null && registryName.equals(id)) {
            return true;
        }
        if (recipe instanceof RecipeHolder<?> recipeHolder) {
            return recipeHolder.id().equals(id);
        }
        if (recipe instanceof Recipe vanillaRecipe && holder.value() == vanillaRecipe) {
            return true;
        }
        return holder.value().equals(recipe);
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private static ResourceLocation registryName(IRecipeCategory category, Object recipe) {
        return category.getRegistryName(recipe);
    }
}
