package org.julclang.vm;

/** Known flat cost-model schemas through PV12. */
public enum CostModelSchema {
    PLUTUS_V1_LEGACY(166),
    PLUTUS_V1_PV11(332),
    PLUTUS_V2_LEGACY(175),
    PLUTUS_V2_PV10(185),
    PLUTUS_V2_PV11(332),
    PLUTUS_V3_PV9(251),
    PLUTUS_V3_PV10(297),
    PLUTUS_V3_PV11(350),
    PLUTUS_V1_PV12(351),
    PLUTUS_V2_PV12(351),
    PLUTUS_V3_PV12(369),
    PLUTUS_V4_PV12(369);

    private final int parameterCount;

    CostModelSchema(int parameterCount) {
        this.parameterCount = parameterCount;
    }

    public int parameterCount() {
        return parameterCount;
    }
}
