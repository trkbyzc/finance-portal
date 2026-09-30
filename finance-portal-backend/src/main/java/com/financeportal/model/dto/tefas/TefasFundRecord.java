package com.financeportal.model.dto.tefas;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import lombok.Data;

import java.math.BigDecimal;
import java.time.LocalDate;

/** TEFAS'ın bir fon için tek güne ait kaydı: pay fiyatı ve fon büyüklüğü bilgileri. */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class TefasFundRecord {

    private String fonKodu;

    private String fonUnvan;

    private LocalDate tarih;

    private BigDecimal fiyat;

    private Long tedPaySayisi;

    private Long kisiSayisi;

    private BigDecimal portfoyBuyukluk;

    private BigDecimal borsaBultenFiyat;
}
