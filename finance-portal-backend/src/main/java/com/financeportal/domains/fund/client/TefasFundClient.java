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
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * TEFAS platformunun resmi fon verisi ucunu okur.
 *
 * <p>Ucun iki katı kuralı bu sınıfın tasarımını belirliyor: bir istek en fazla
 * <b>1 aylık</b> aralık döndürür ve dakikada yalnızca birkaç isteğe izin verir.
 * Bu yüzden liste tek istekle çekilir, fiyat geçmişi ise aylık parçalara bölünüp
 * hepsi aynı anda istenir (ardışık göndermek grafiği saniyelerce bekletiyordu).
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

    /**
     * Geçmişte en fazla bu kadar aylık parça istenir; yani grafik en çok son
     * 6 ayı gösterir. Sınır ucun hız sınırından geliyor: 12 parça (1 yıl)
     * denendiğinde istekler 429 yiyip yarısı boş dönüyor, 6 parça tek turda
     * geçiyor. Daha uzun geçmiş istenirse doğru çözüm, günlük fiyatları kendi
     * veritabanımızda biriktirmek olur.
     */
    private static final int MAX_HISTORY_CHUNKS = 6;

    /** Parça başına bekleme payı. */
    private static final long CHUNK_TIMEOUT_SEC = 30L;

    /** Hız sınırına takılan parça bu süre sonra bir kez daha denenir. */
    private static final long RATE_LIMIT_RETRY_MS = 1500L;

    /**
     * Parçalar eşzamanlı isteniyor: uç paralel isteklere yanıt veriyor ve
     * 6 parça ardışık gönderildiğinde ~8 saniye, aynı anda gönderildiğinde
     * ~1 saniye sürüyor. Tomcat thread'ini bloklamamak için ayrı havuz.
     */
    private final ExecutorService executor = Executors.newFixedThreadPool(MAX_HISTORY_CHUNKS);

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
     * aralık verdiği için istenen dönem aylık parçalara bölünür ve parçalar
     * eşzamanlı istenir. Bir parça alınamazsa grafik o aralıkta seyrekleşir;
     * tamamen boş kalmasındansa eldeki parçalarla çizilmesi yeğ.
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
        List<LocalDate[]> chunks = monthlyChunks(startDateFor(range, today), today);

        List<HistoricalDataDto> historyList = fetchChunksInParallel(fundCode, chunks).stream()
                .filter(record -> record != null && record.getTarih() != null && record.getFiyat() != null)
                .sorted(Comparator.comparing(TefasFundRecord::getTarih))
                .map(this::toHistoricalPoint)
                .toList();

        log.info("[TEFAS_FUND] {} icin {} gunluk fiyat gecmisi {} parcada cekildi ({} ms).",
                fundCode, historyList.size(), chunks.size(), (System.currentTimeMillis() - startTime));
        return new ArrayList<>(historyList);
    }

    /** İstenen dönemi ucun kabul ettiği aylık pencerelere böler, en yeniden eskiye. */
    private List<LocalDate[]> monthlyChunks(LocalDate start, LocalDate end) {
        List<LocalDate[]> chunks = new ArrayList<>();
        LocalDate chunkEnd = end;
        while (!chunkEnd.isBefore(start) && chunks.size() < MAX_HISTORY_CHUNKS) {
            LocalDate chunkStart = chunkEnd.minusDays(29);
            if (chunkStart.isBefore(start)) chunkStart = start;
            chunks.add(new LocalDate[]{chunkStart, chunkEnd});
            chunkEnd = chunkStart.minusDays(1);
        }
        return chunks;
    }

    /**
     * Parçaları eşzamanlı ister. En yeni parça (grafiğin bugüne uzanan kısmı)
     * tek başına ve önce isteniyor: hepsi birlikte gönderildiğinde hız sınırına
     * takılan parça bu olabiliyor ve grafik bir ay geride bitiyordu.
     */
    private List<TefasFundRecord> fetchChunksInParallel(String fundCode, List<LocalDate[]> chunks) {
        List<TefasFundRecord> collected = new ArrayList<>();
        if (chunks.isEmpty()) return collected;

        collected.addAll(requestChunk(fundCode, chunks.get(0)));

        List<CompletableFuture<List<TefasFundRecord>>> futures = new ArrayList<>(chunks.size());
        for (LocalDate[] window : chunks.subList(1, chunks.size())) {
            futures.add(CompletableFuture.supplyAsync(() -> requestChunk(fundCode, window), executor));
        }

        for (CompletableFuture<List<TefasFundRecord>> future : futures) {
            try {
                collected.addAll(future.get(CHUNK_TIMEOUT_SEC, TimeUnit.SECONDS));
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                log.warn("[TEFAS_FUND] Gecmis cekimi kesildi ({}).", fundCode);
                futures.forEach(f -> f.cancel(true));
                break;
            } catch (Exception e) {
                log.warn("[TEFAS_FUND] Parca beklenirken hata ({}): {}", fundCode, e.getMessage());
            }
        }
        return collected;
    }

    private HistoricalDataDto toHistoricalPoint(TefasFundRecord record) {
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
        return dto;
    }

    /**
     * <b>Bütün</b> fonların son aylara ait fiyat geçmişini fon koduna göre
     * gruplanmış olarak döndürür.
     *
     * <p>Neden tek tek değil de toptan: uç, fon kodu verilmediğinde aynı istek
     * karşılığında piyasadaki her fonun o aralığını gönderiyor. Yani altı istekle
     * tek bir fonun altı ayını da, iki bin fonun altı ayını da alabiliyoruz.
     * Uç dakikada yalnızca birkaç isteğe izin verdiği için fon başına ayrı ayrı
     * istemek bütçeyi ilk grafikte tüketiyor ve ikinci fonun grafiği boş
     * kalıyordu; toptan çekip paylaşmak bu sorunu kökünden kaldırıyor.
     */
    public Map<String, List<HistoricalDataDto>> fetchAllFundHistories() {
        // Kaynak bu ortamda sunulmuyorsa dis cagri hic yapilmaz.
        if (dataSourcePolicy.useDemoData(DataSourceKeys.TEFAS)) return new LinkedHashMap<>();
        dataSourcePolicy.check(DataSourceKeys.TEFAS);

        long startTime = System.currentTimeMillis();
        LocalDate today = LocalDate.now();
        List<LocalDate[]> chunks = monthlyChunks(today.minusMonths(MAX_HISTORY_CHUNKS), today);

        List<TefasFundRecord> collected = new ArrayList<>(fetchChunksInParallel(null, chunks));

        Map<String, List<HistoricalDataDto>> byCode = new LinkedHashMap<>();
        collected.stream()
                .filter(record -> record != null && record.getTarih() != null && record.getFiyat() != null
                        && record.getFonKodu() != null && !record.getFonKodu().isBlank())
                .sorted(Comparator.comparing(TefasFundRecord::getTarih))
                .forEach(record -> byCode
                        .computeIfAbsent(record.getFonKodu().trim().toUpperCase(), key -> new ArrayList<>())
                        .add(toHistoricalPoint(record)));

        log.info("[TEFAS_FUND] {} fonun gecmisi {} parcada cekildi ({} ms).",
                byCode.size(), chunks.size(), (System.currentTimeMillis() - startTime));
        return byCode;
    }

    /**
     * Tek bir aylık parçayı getirir. Uç hız sınırına takılırsa kısa bir bekleme
     * sonrası bir kez daha denenir; sonuç yine alınamazsa boş liste döner ve
     * grafik yalnızca o aralıkta seyrekleşir.
     */
    private List<TefasFundRecord> requestChunk(String fundCode, LocalDate[] window) {
        try {
            return requestRecords(fundCode, window[0], window[1]);
        } catch (TefasRateLimitedException rateLimited) {
            log.debug("[TEFAS_FUND] Hiz siniri ({} {} - {}), {} ms sonra tekrar deneniyor.",
                    fundCode, window[0], window[1], RATE_LIMIT_RETRY_MS);
            try {
                Thread.sleep(RATE_LIMIT_RETRY_MS);
                return requestRecords(fundCode, window[0], window[1]);
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return new ArrayList<>();
            } catch (Exception retryError) {
                log.warn("[TEFAS_FUND] Parca yeniden denemede de alinamadi ({} {} - {}): {}",
                        fundCode, window[0], window[1], retryError.getMessage());
                return new ArrayList<>();
            }
        } catch (InterruptedException ie) {
            Thread.currentThread().interrupt();
            return new ArrayList<>();
        } catch (Exception e) {
            log.warn("[TEFAS_FUND] Parca alinamadi ({} {} - {}): {}", fundCode, window[0], window[1], e.getMessage());
            return new ArrayList<>();
        }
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

}
