package com.financeportal.model.dto.tefas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.util.List;

/**
 * TEFAS'ın {@code /api/funds/fonGnlBlgSiraliGetir} ucunun sarmalayıcı yanıtı.
 * Uç hata durumunda da HTTP 200 döner ve hatayı {@code errorMessage} alanına yazar.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TefasFundListResponse {

    private String errorCode;

    private String errorMessage;

    private List<TefasFundRecord> resultList;

    private Integer toplamSayi;

    private Integer toplamSayfa;
}
