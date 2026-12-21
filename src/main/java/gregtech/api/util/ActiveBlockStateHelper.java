package gregtech.api.util;

import net.minecraft.block.state.IBlockState;
import net.minecraft.block.properties.PropertyBool;
import net.minecraft.util.math.BlockPos;
import net.minecraft.world.World;

import java.util.Collection;
import java.util.function.Predicate;

public final class ActiveBlockStateHelper {

    private static final int UPDATE_CLIENTS = 2;

    private ActiveBlockStateHelper() {
    }

    public static void setActive(World world, Collection<BlockPos> positions, PropertyBool activeProperty,
                                 boolean active, Predicate<IBlockState> validator) {
        if (world == null || world.isRemote || positions == null || activeProperty == null || validator == null) {
            return;
        }

        for (BlockPos pos : positions) {
            if (pos == null || !world.isBlockLoaded(pos)) {
                continue;
            }

            IBlockState state = world.getBlockState(pos);

            if (!validator.test(state) || !state.getPropertyKeys().contains(activeProperty)) {
                continue;
            }

            if (state.getValue(activeProperty) != active) {
                world.setBlockState(pos, state.withProperty(activeProperty, active), UPDATE_CLIENTS);
            }
        }
    }

    public static void setActive(World world, Collection<BlockPos> positions, PropertyBool activeProperty,
                                 boolean active, IBlockState expectedState) {
        setActive(world, positions, activeProperty, active, state ->
                state.getBlock() == expectedState.getBlock() &&
                        state.getPropertyKeys().containsAll(expectedState.getPropertyKeys()) &&
                        expectedState.getPropertyKeys().stream()
                                .filter(property -> property != activeProperty)
                                .allMatch(property -> sameProperty(state, expectedState, property)));
    }

    private static <T extends Comparable<T>> boolean sameProperty(IBlockState current, IBlockState expected,
                                                                  net.minecraft.block.properties.IProperty<T> property) {
        return current.getValue(property).equals(expected.getValue(property));
    }
}
