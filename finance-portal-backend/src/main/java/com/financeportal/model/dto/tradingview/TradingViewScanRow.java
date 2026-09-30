package com.financeportal.model.dto.tradingview;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * Tarayıcı ucunun tek satırı. {@code d} listesi, istekte hangi kolonlar
 * istendiyse O SIRAYLA gelir; alan adı taşımaz, bu yüzden sıra kritiktir.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TradingViewScanRow {

    /** Borsa önekli tam sembol, örn. {@code BIST:ASELS}. */
    private String s;

    private List<Object> d;
}
