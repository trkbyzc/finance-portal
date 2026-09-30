package com.financeportal.domains.fund.client;

import com.financeportal.config.datasource.DataSourceKeys;
import com.financeportal.config.datasource.DataSourcePolicy;
import com.financeportal.demo.DemoMarketData;
import com.financeportal.domains.fund.dto.FundDto;
import com.financeportal.model.dto.market.HistoricalDataDto;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.financeportal.model.dto.tefas.TefasFundListResponse;
import com.financeportal.model.dto.tefas.TefasFundRecord;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.math.BigDecimal;
import java.math.RoundingMode;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * TEFAS platformunun resmi fon verisi ucunu okur.
 *
 * <p>Ucun iki katı kuralı bu sınıfın tasarımını belirliyor: bir istek en fazla
 * <b>1 aylık</b> aralık döndürür ve dakikada yalnızca birkaç istek kabul edilir.
 * Bu yüzden liste tek istekle çekilir, fiyat geçmişi ise aylık parçalara bölünüp
 * sırayla istenir.
 *
 * <p>Uygulamanın paylaşılan {@code RestTemplate} nesnesi yerine burada Java'nın
 * kendi HTTP istemcisi kullanılıyor: Spring 6.1 istek gövdesini parçalı
 * (chunked) yazıyor, TEFAS'ın önündeki ara sunucu ise parçalı gövdeli isteği
 * okumadan "Proxy request failed" diye 500 döndürüyor. Java istemcisi gövdeyi
 * tek parça, uzunluğu bildirilmiş olarak gönderdiği için uç sorunsuz yanıtlıyor.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class TefasFundClient {

    private final DataSourcePolicy dataSourcePolicy;
    private final DemoMarketData demoMarketData;
    private final ObjectMapper objectMapper;

    private final HttpClient httpClient = HttpClient.newBuilder()
            .connectTimeout(Duration.ofSeconds(15))
            .followRedirects(HttpClient.Redirect.NORMAL)
            .build();

    /** Tüm fonların çok günlük listesi birkaç MB tutabiliyor; okuma payı geniş. */
    private static final Duration REQUEST_TIMEOUT = Duration.ofSeconds(60);

    @Value("${external-api.tefas.api-url}")
    private String tefasApiUrl;

    /** Uç tarihleri ayıraç olmadan bekler: 20260930. */
    private static final DateTimeFormatter TEFAS_DATE = DateTimeFormatter.ofPattern("yyyyMMdd");

    /** Yatırım fonları. Diğer türler: EMK (emeklilik), BYF (borsa yatırım), GYF, GSYF. */
    private static final String FUND_KIND_MUTUAL = "YAT";

    /**
     * Listede 7 günlük pencere isteniyor: son işlem günü ile ondan önceki günü
     * hafta sonu ve resmi tatil üst üste gelse bile yakalar, günlük değişimi
     * hesaplamaya yeter.
     */
    private static final int LIST_WINDOW_DAYS = 7;

    /** Geçmişte en fazla bu kadar aylık parça istenir (1 yıl) — hız sınırı koruması. */
    private static final int MAX_HISTORY_CHUNKS = 12;

    /** Parçalar arası bekleme; uç dakikada birkaç isteği geçince 429 döndürüyor. */
    private static final long CHUNK_PAUSE_MS = 1200L;

    /** 429 sonrası geri çekilme süresi. */
    private static final long RATE_LIMIT_BACKOFF_MS = 5000L;

    /** Uç, tarayıcıdan geliyormuş gibi görünen isteklere yanıt veriyor. */
    private static final String USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36";

    /**
     * Tüm TEFAS yatırım fonlarının son fiyatını ve günlük değişimini döndürür.
     * Tek istek yeter: uç, verilen aralıktaki her fonun her günü için kayıt verir.
     */
    public List<FundDto> fetchTefasFunds() {
        // Kaynak bu ortamda sunulmuyorsa dis cagri hic yapilmaz.
        // Canli demoda bu saglayiciya istek atilmaz; yerine uretilmis veri doner.
        if (dataSourcePolicy.useDemoData(DataSourceKeys.TEFAS)) return demoMarketData.turkishFunds();
        dataSourcePolicy.check(DataSourceKeys.TEFAS);

        long startTime = System.currentTimeMillis();
        LocalDate today = LocalDate.now();

        try {
            List<TefasFundRecord> records = requestRecords(null, today.minusDays(LIST_WINDOW_DAYS), today);
            if (records.isEmpty()) {
                log.warn("[TEFAS_FUND] Fon listesi bos dondu; mevcut cache korunuyor.");
                return new ArrayList<>();
            }

            // Fon kodu başına kayıtları topluyoruz: en yeni gün listede gösterilecek
            // fiyatı, ondan önceki gün de günlük değişimi verir.
            Map<String, List<TefasFundRecord>> byCode = new LinkedHashMap<>();
            for (TefasFundRecord record : records) {
                if (record == null || record.getFonKodu() == null || record.getFonKodu().isBlank()) continue;
                if (record.getFiyat() == null || record.getFiyat().compareTo(BigDecimal.ZERO) <= 0) continue;
                byCode.computeIfAbsent(record.getFonKodu().trim(), key -> new ArrayList<>()).add(record);
            }

            List<FundDto> funds = new ArrayList<>(byCode.size());
            for (Map.Entry<String, List<TefasFundRecord>> entry : byCode.entrySet()) {
                List<TefasFundRecord> history = entry.getValue();
                history.sort(Comparator.comparing(TefasFundRecord::getTarih, Comparator.nullsFirst(Comparator.naturalOrder())));

                TefasFundRecord latest = history.get(history.size() - 1);
                BigDecimal previousPrice = history.size() > 1 ? history.get(history.size() - 2).getFiyat() : null;

                FundDto dto = new FundDto();
                dto.setSymbol(entry.getKey());
                dto.setYahooSymbol(entry.getKey());
                dto.setName(latest.getFonUnvan() != null ? latest.getFonUnvan() : entry.getKey());
                dto.setAssetType("YATIRIM FONU (TEFAS)");
                dto.setPrice(latest.getFiyat());
                dto.setChangePercent(changePercent(latest.getFiyat(), previousPrice));
                dto.setVolume(0L);
                dto.setAssetCategory("FUND");
                dto.setChartType("LINE");
                funds.add(dto);
            }

            log.info("[TEFAS_FUND] Fetched {} funds in {} ms.", funds.size(), (System.currentTimeMillis() - startTime));
            return funds;
        } catch (Exception e) {
            log.error("[TEFAS_FUND] Failed to fetch TEFAS funds: {}", e.getMessage());
        }
        return new ArrayList<>();
    }

    /**
     * Bir fonun pay fiyatı geçmişini döndürür. Uç bir istekte yalnızca 1 aylık
     * aralık verdiği için istenen dönem aylık parçalara bölünüp sırayla çekilir;
     * uç hız sınırına takılırsa o ana kadar toplanan kısım döndürülür ki grafik
     * tamamen boş kalmasın.
     */
    public List<HistoricalDataDto> fetchFundHistory(String symbol, String range) {
        // Kaynak bu ortamda sunulmuyorsa dis cagri hic yapilmaz.
        // Canli demoda bu saglayiciya istek atilmaz; yerine uretilmis veri doner.
        if (dataSourcePolicy.useDemoData(DataSourceKeys.TEFAS)) return demoMarketData.history(symbol, range);
        dataSourcePolicy.check(DataSourceKeys.TEFAS);

        if (symbol == null || symbol.isBlank()) return new ArrayList<>();

        long startTime = System.currentTimeMillis();
        String fundCode = symbol.trim().toUpperCase();
        LocalDate today = LocalDate.now();
        LocalDate start = startDateFor(range, today);

        List<TefasFundRecord> collected = new ArrayList<>();
        LocalDate chunkEnd = today;
        int chunk = 0;

        while (!chunkEnd.isBefore(start) && chunk < MAX_HISTORY_CHUNKS) {
            LocalDate chunkStart = chunkEnd.minusDays(29);
            if (chunkStart.isBefore(start)) chunkStart = start;

            try {
                collected.addAll(requestRecords(fundCode, chunkStart, chunkEnd));
            } catch (TefasRateLimitedException e) {
                // Uç bizi yavaşlatıyor: bir kez geri çekilip aynı parçayı tekrar deniyoruz.
                log.warn("[TEFAS_FUND] Hiz sinirina takildi ({}), {} ms bekleniyor.", fundCode, RATE_LIMIT_BACKOFF_MS);
                if (!pause(RATE_LIMIT_BACKOFF_MS)) break;
                try {
                    collected.addAll(requestRecords(fundCode, chunkStart, chunkEnd));
                } catch (Exception retryError) {
                    if (retryError instanceof InterruptedException) Thread.currentThread().interrupt();
                    log.warn("[TEFAS_FUND] Parca yeniden denemede de alinamadi ({}): {}", fundCode, retryError.getMessage());
                    break;
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                log.warn("[TEFAS_FUND] Gecmis cekimi kesildi ({}).", fundCode);
                break;
            } catch (Exception e) {
                log.warn("[TEFAS_FUND] Gecmis parcasi alinamadi ({}): {}", fundCode, e.getMessage());
                break;
            }

            chunkEnd = chunkStart.minusDays(1);
            chunk++;
            if (!chunkEnd.isBefore(start) && chunk < MAX_HISTORY_CHUNKS && !pause(CHUNK_PAUSE_MS)) break;
        }

        List<HistoricalDataDto> historyList = new ArrayList<>(collected.size());
        collected.stream()
                .filter(record -> record != null && record.getTarih() != null && record.getFiyat() != null)
                .sorted(Comparator.comparing(TefasFundRecord::getTarih))
                .forEach(record -> {
                    HistoricalDataDto dto = new HistoricalDataDto();
                    dto.setDate(record.getTarih());
                    dto.setTimestamp(record.getTarih().atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli());
                    // Fonun tek bir pay fiyatı vardır; mum grafiği için dört değer de aynı.
                    dto.setClose(record.getFiyat());
                    dto.setPrice(record.getFiyat());
                    dto.setOpen(record.getFiyat());
                    dto.setHigh(record.getFiyat());
                    dto.setLow(record.getFiyat());
                    dto.setVolume(0L);
                    historyList.add(dto);
                });

        log.info("[TEFAS_FUND] {} icin {} gunluk fiyat gecmisi {} parcada cekildi ({} ms).",
                fundCode, historyList.size(), chunk, (System.currentTimeMillis() - startTime));
        return historyList;
    }

    /** Tek istek: fon kodu null ise tüm fonlar, doluysa yalnızca o fon döner. */
    private List<TefasFundRecord> requestRecords(String fundCode, LocalDate start, LocalDate end) throws IOException, InterruptedException {
        Map<String, Object> body = new LinkedHashMap<>();
        body.put("fonTipi", FUND_KIND_MUTUAL);
        body.put("fonKodu", fundCode);
        body.put("basTarih", start.format(TEFAS_DATE));
        body.put("bitTarih", end.format(TEFAS_DATE));
        body.put("basSira", 1);
        body.put("bitSira", 100000);
        body.put("dil", "TR");

        HttpRequest request = HttpRequest.newBuilder()
                .uri(URI.create(tefasApiUrl + "/api/funds/fonGnlBlgSiraliGetir"))
                .timeout(REQUEST_TIMEOUT)
                .header("Content-Type", "application/json")
                .header("Accept", "*/*")
                .header("Referer", "https://www.tefas.gov.tr/tr/fon-verileri")
                .header("User-Agent", USER_AGENT)
                .POST(HttpRequest.BodyPublishers.ofString(objectMapper.writeValueAsString(body)))
                .build();

        HttpResponse<String> response = httpClient.send(request, HttpResponse.BodyHandlers.ofString());
        if (response.statusCode() == 429) throw new TefasRateLimitedException();
        if (response.statusCode() >= 400) {
            log.warn("[TEFAS_FUND] Uc HTTP {} dondu: {}", response.statusCode(), trim(response.body()));
            return new ArrayList<>();
        }

        TefasFundListResponse payload = objectMapper.readValue(response.body(), TefasFundListResponse.class);

        // Uç, hatalı istekte de HTTP 200 dönüp hatayı gövdeye yazıyor.
        if (payload.getErrorMessage() != null && !payload.getErrorMessage().isBlank()) {
            log.warn("[TEFAS_FUND] Uc hata bildirdi: {}", payload.getErrorMessage());
            return new ArrayList<>();
        }
        return payload.getResultList() != null ? payload.getResultList() : new ArrayList<>();
    }

    private String trim(String text) {
        if (text == null) return "";
        return text.length() > 200 ? text.substring(0, 200) : text;
    }

    /** Uç dakikada yalnızca birkaç isteğe izin veriyor; geri çekilmeyi tetikler. */
    private static class TefasRateLimitedException extends IOException {
        TefasRateLimitedException() {
            super("TEFAS hiz siniri (429)");
        }
    }

    private BigDecimal changePercent(BigDecimal latest, BigDecimal previous) {
        if (latest == null || previous == null || previous.compareTo(BigDecimal.ZERO) <= 0) return BigDecimal.ZERO;
        return latest.subtract(previous)
                .divide(previous, 6, RoundingMode.HALF_UP)
                .multiply(new BigDecimal("100"))
                .setScale(2, RoundingMode.HALF_UP);
    }

    private LocalDate startDateFor(String range, LocalDate today) {
        String safeRange = (range != null) ? range.toLowerCase() : "1y";
        return switch (safeRange) {
            case "1w" -> today.minusDays(7);
            case "1mo" -> today.minusMonths(1);
            case "3mo" -> today.minusMonths(3);
            case "6mo" -> today.minusMonths(6);
            case "ytd" -> today.withDayOfYear(1);
            // Uç istek başına 1 ay verdiği için daha uzun dönemler MAX_HISTORY_CHUNKS
            // ile zaten kırpılır; burada da 1 yıla sabitliyoruz.
            default -> today.minusYears(1);
        };
    }

    /** Bekleme kesilirse false döner ve çağıran döngüyü bırakır. */
    private boolean pause(long millis) {
        try {
            Thread.sleep(millis);
            return true;
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            log.warn("[TEFAS_FUND] Bekleme kesildi, gecmis cekimi yarida birakildi.");
            return false;
        }
    }
}
