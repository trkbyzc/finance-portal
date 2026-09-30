package com.financeportal.model.dto.tradingview;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/** TradingView tarayıcı ucunun yanıtı: eşleşen toplam sembol sayısı ve satırlar. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TradingViewScanResponse {

    private Integer totalCount;

    private List<TradingViewScanRow> data;
}
