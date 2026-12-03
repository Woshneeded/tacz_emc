package com.klammeer11.tacz_emc;

import net.minecraftforge.fml.common.Mod;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

@Mod("tacz_emc")
public class TaczEmcMod {
    public static final String MOD_ID = "tacz_emc";
    public static final Logger LOGGER = LoggerFactory.getLogger(MOD_ID);

    public TaczEmcMod() {
        LOGGER.info("TaCZ EMC Compat loaded");
    }
}
