package com.example.configmgr.export.filter;

import com.fasterxml.jackson.annotation.JsonProperty;

public record TaxUnitOption(@JsonProperty("taxCalcCommunityCode") String taxCalcCommunityCode,
                            @JsonProperty("taxCalcCommunityName") String taxCalcCommunityName,
                            @JsonProperty("taxCalcCommunityNameAlias") String taxCalcCommunityNameAlias,
                            @JsonProperty("territoryCode") String territoryCode,
                            @JsonProperty("enableFlag") String enableFlag,
                            @JsonProperty("effectiveDate") String effectiveDate,
                            @JsonProperty("disableDate") String disableDate) {
}
