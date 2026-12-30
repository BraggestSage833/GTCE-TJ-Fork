package gregtech.integration.jei.utils;

import gregtech.api.GTValues;

public class JEIHelpers {

    /**
     * Returns the short name for the minimum required power tier for a specified voltage
     */
    public static String getMinTierForVoltage(long voltage) {
        long absoluteVoltage = voltage == Long.MIN_VALUE ? Long.MAX_VALUE : Math.abs(voltage);

        for (int i = 0; i < GTValues.VOC.length; i++) {
            if (absoluteVoltage <= GTValues.VOC[i]) {
                return GTValues.VN2[i];
            }
        }

        return GTValues.VN2[GTValues.VN2.length - 1];
    }

}
