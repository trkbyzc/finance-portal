package com.financeportal.domains.fund.service;

import com.financeportal.domains.fund.client.TefasFundClient;
import com.financeportal.domains.fund.dto.FundDto;
import com.financeportal.domains.stock.client.TradingViewLogoClient;
import com.financeportal.model.dto.market.HistoricalDataDto;
import com.financeportal.model.dto.market.MarketAssetDto;
import com.financeportal.service.cache.CacheService;
import com.financeportal.client.yahoo.YahooQuoteClient;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.time.LocalDate;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.locks.ReentrantLock;

@Service
@RequiredArgsConstructor
@Slf4j
public class FundService {

    private final TefasFundClient tefasFundClient;
    private final YahooQuoteClient yahooFinanceClient;
    private final CacheService cacheService;
    private final TradingViewLogoClient logoClient;

    private final List<String> GLOBAL_ETF_SYMBOLS = List.of("SPY", "GLD", "TLT", "VNQ", "DIA", "IWM", "VTI", "VOO", "HYG", "LQD", "BND", "AGG", "IEF", "SHY");

    /** Fon pay fiyatı günde bir kez açıklanır; yarım gün önbellek veriyi bayatlatmıyor. */
    private static final long FUND_HISTORY_CACHE_MINUTES = 720L;

    /** Toplu geçmiş çekimi aynı anda birden fazla istekle tekrarlanmasın. */
    private final ReentrantLock historyRefreshLock = new ReentrantLock();

    public List<FundDto> getGlobalFunds() {
        return cacheService.getOrFetch("cache:global_funds", () -> {
            List<MarketAssetDto> raw = yahooFinanceClient.fetchQuotes(GLOBAL_ETF_SYMBOLS.toArray(new String[0]), "YATIRIM FONU (GLOBAL)");
            Map<String, String> etfLogos = logoClient.usLogos(GLOBAL_ETF_SYMBOLS);
            return raw.stream().map(m -> {
                FundDto f = mapToFundDto(m);
                f.setImage(etfLogos.get(f.getSymbol())); // ETF logosu (yoksa null)
                return f;
            }).toList();
        }, 60);
    }

    public List<FundDto> getTrFunds() {
        return cacheService.getOrFetch("cache:tr_funds", tefasFundClient::fetchTefasFunds, 60);
    }

    /**
     * Bir fonun fiyat geçmişini döndürür.
     *
     * <p>TEFAS dakikada yalnızca birkaç isteğe izin verdiği için geçmişi fon fon
     * istemek işe yaramıyor: ilk grafiğin altı isteği bütçeyi bitiriyor, hemen
     * ardından açılan ikinci fonun grafiği bomboş geliyordu. Uç fon kodu
     * verilmediğinde aynı istek karşılığında bütün fonların aralığını gönderdiği
     * için geçmişi <b>bir kez toptan</b> çekip fon başına önbelleğe yazıyoruz:
     * ilk grafik birkaç saniye, sonraki bütün fonlar dış istek olmadan anında.
     */
    public List<HistoricalDataDto> getFundHistory(String fundCode, String range) {
        if (fundCode == null || fundCode.isBlank()) return new ArrayList<>();
        String code = fundCode.trim().toUpperCase();

        List<HistoricalDataDto> cached = cacheService.get(historyKey(code));
        if (cached != null && !cached.isEmpty()) return trimToRange(cached, range);

        // Aynı anda gelen birkaç grafik isteği aynı toplu çekimi tekrarlamasın.
        historyRefreshLock.lock();
        try {
            cached = cacheService.get(historyKey(code));
            if (cached == null || cached.isEmpty()) {
                refreshAllFundHistories();
                cached = cacheService.get(historyKey(code));
            }
        } finally {
            historyRefreshLock.unlock();
        }

        if (cached == null || cached.isEmpty()) {
            // Toplu çekim de boş kaldıysa (kaynak kapalı/hata) tek fonu deneyelim.
            return tefasFundClient.fetchFundHistory(code, range);
        }
        return trimToRange(cached, range);
    }

    /** Bütün fonların geçmişini tek turda çekip fon başına önbelleğe yazar. */
    private void refreshAllFundHistories() {
        Map<String, List<HistoricalDataDto>> histories = tefasFundClient.fetchAllFundHistories();
        if (histories.isEmpty()) return;

        histories.forEach((code, series) -> {
            if (series != null && !series.isEmpty()) {
                cacheService.save(historyKey(code), series, FUND_HISTORY_CACHE_MINUTES);
            }
        });
        log.info("[FUND-HISTORY] {} fonun gecmisi onbellege yazildi.", histories.size());
    }

    /** Önbellekte tam geçmiş duruyor; kullanıcı hangi aralığı istediyse ona kırpıyoruz. */
    private List<HistoricalDataDto> trimToRange(List<HistoricalDataDto> series, String range) {
        LocalDate start = startDateFor(range);
        if (start == null) return series;
        return series.stream()
                .filter(point -> point.getDate() != null && !point.getDate().isBefore(start))
                .toList();
    }

    private LocalDate startDateFor(String range) {
        String safeRange = (range != null) ? range.toLowerCase() : "";
        LocalDate today = LocalDate.now();
        return switch (safeRange) {
            case "1w" -> today.minusWeeks(1);
            case "1mo" -> today.minusMonths(1);
            case "3mo" -> today.minusMonths(3);
            case "ytd" -> today.withDayOfYear(1);
            // 6 aydan uzun aralıklarda elimizdeki geçmişin tamamı gösterilir;
            // uç daha gerisini makul bir istek sayısıyla vermiyor.
            default -> null;
        };
    }

    private String historyKey(String code) {
        return "cache:fund_history:" + code;
    }

    // Her saat cache'i önceden doldurmak için global ETF fiyatlarını Yahoo'dan çeker.
    @Scheduled(fixedRateString = "${app.sync.fund-rate-ms:3600000}")
    public void syncGlobalFunds() {
        getGlobalFunds();
    }

    // Her saat TEFAS'tan TR fon fiyatlarını çekip cache'e yazar; boş yanıt gelirse mevcut cache korunur.
    @Scheduled(fixedRateString = "${app.sync.fund-rate-ms:3600000}")
    public void syncTrFunds() {
        List<FundDto> list = tefasFundClient.fetchTefasFunds();
        if (list != null && !list.isEmpty()) cacheService.save("cache:tr_funds", list, 60);
    }

    /**
     * Fon geçmişini önbelleğe önceden doldurur. Uygulama açılışında bir kez,
     * sonra yarım günde bir çalışır; böylece ilk grafiği açan kullanıcı toplu
     * çekimi (yaklaşık yirmi saniye) beklemez, veri zaten hazır olur.
     */
    @Scheduled(initialDelayString = "${app.sync.fund-history-initial-delay-ms:15000}",
            fixedRateString = "${app.sync.fund-history-rate-ms:43200000}")
    public void warmUpFundHistories() {
        if (!historyRefreshLock.tryLock()) return;
        try {
            refreshAllFundHistories();
        } catch (Exception e) {
            log.warn("[FUND-HISTORY] Onbellek isitma basarisiz: {}", e.getMessage());
        } finally {
            historyRefreshLock.unlock();
        }
    }

    private FundDto mapToFundDto(MarketAssetDto m) {
        FundDto f = new FundDto();
        f.setSymbol(m.getSymbol()); f.setName(m.getName()); f.setAssetType(m.getAssetType());
        f.setPrice(m.getPrice()); f.setBuyPrice(m.getBuyPrice()); f.setChangePercent(m.getChangePercent());
        f.setVolume(m.getVolume()); f.setYahooSymbol(m.getYahooSymbol()); f.setChartType(m.getChartType());
        f.setAssetCategory(m.getAssetCategory());
        return f;
    }
}