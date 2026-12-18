package com.yuzhanggui.controller.dto;

import lombok.Data;

/** Imports a product already listed by one connected account into the reusable material library. */
@Data
public class ProductMaterialImportReqDTO {
    private Long xianyuAccountId;
    private String xyGoodsId;
    /** Only an explicit online refresh may request platform detail. */
    private Boolean refreshDetail = false;
}
