package com.financeportal.domains.stock.client;

import com.financeportal.client.yahoo.YahooChartClient;
import com.financeportal.config.datasource.DataSourceKeys;
import com.financeportal.config.datasource.DataSourcePolicy;
import com.financeportal.demo.DemoMarketData;
import com.financeportal.domains.stock.dto.StockDto;
import com.financeportal.domains.stock.service.BistIndexService;
import com.financeportal.model.dto.market.HistoricalDataDto;
import com.financeportal.model.dto.tradingview.TradingViewScanResponse;
import com.financeportal.model.dto.tradingview.TradingViewScanRow;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.stereotype.Component;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.math.RoundingMode;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * BIST hisselerinin anlık fiyat listesini TradingView tarayıcı ucundan çeker.
 *
 * <p>Uç tek istekte borsanın tamamını döndürdüğü için hisse başına çağrı yapmaya
 * gerek kalmıyor. Endeks fiyat geçmişi ise Yahoo uçlarından okunur; onun için
 * projede zaten kullanılan {@link YahooChartClient} devreye girer.
 */
@Component
@RequiredArgsConstructor
@Slf4j
public class BistStockClient {

    private final RestTemplate restTemplate;
    private final DataSourcePolicy dataSourcePolicy;
    private final DemoMarketData demoMarketData;
    private final BistIndexService bistIndexService;
    private final TradingViewLogoClient logoClient;
    private final YahooChartClient yahooChartClient;

    @Value("${external-api.tradingview.scanner-url}")
    private String tradingViewScannerUrl;

    /**
     * Uçtan istenen kolonlar. Yanıtta alan adı GELMEZ, değerler bu sırayla
     * dizilir; o yüzden aşağıdaki indeksler bu listeye bağlıdır.
     */
    private static final List<String> COLUMNS = List.of("name", "close", "change", "volume", "description");
    private static final int COL_NAME = 0;
    private static final int COL_CLOSE = 1;
    private static final int COL_CHANGE = 2;
    private static final int COL_VOLUME = 3;
    private static final int COL_DESCRIPTION = 4;

    /** BIST'te yaklaşık 630 hisse işlem görüyor; üst sınırı geniş tutuyoruz. */
    private static final int MAX_ROWS = 1500;

    private HttpHeaders getHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.setContentType(MediaType.APPLICATION_JSON);
        headers.set("Accept", "application/json");
        headers.set("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36");
        headers.set("Referer", "https://tr.tradingview.com/");
        return headers;
    }

    public List<StockDto> fetchTurkishStocks() {
        // Kaynak bu ortamda sunulmuyorsa dis cagri hic yapilmaz.
        // Canli demoda bu saglayiciya istek atilmaz; yerine uretilmis veri doner.
        if (dataSourcePolicy.useDemoData(DataSourceKeys.TRADINGVIEW_SCANNER)) return demoMarketData.turkishStocks();
        dataSourcePolicy.check(DataSourceKeys.TRADINGVIEW_SCANNER);

        long startTime = System.currentTimeMillis();
        List<StockDto> stocks = new ArrayList<>();
        Set<String> bist30 = bistIndexService.getBist30();
        Set<String> bist50 = bistIndexService.getBist50();
        Set<String> bist100 = bistIndexService.getBist100();

        try {
            HttpEntity<Map<String, Object>> entity = new HttpEntity<>(buildRequest(), getHeaders());
            ResponseEntity<TradingViewScanResponse> response =
                    restTemplate.exchange(tradingViewScannerUrl, HttpMethod.POST, entity, TradingViewScanResponse.class);

            TradingViewScanResponse payload = response.getBody();
            if (payload == null || payload.getData() == null) {
                log.warn("[BIST_STOCK] Tarayici ucu bos yanit dondu; StockService son bilinen cache'e dusecek.");
                return stocks;
            }

            for (TradingViewScanRow row : payload.getData()) {
                List<Object> values = row != null ? row.getD() : null;
                if (values == null || values.size() <= COL_DESCRIPTION) continue;

                String symbol = asText(values.get(COL_NAME));
                BigDecimal price = asDecimal(values.get(COL_CLOSE));
                // Fiyatı olmayan satır (seans öncesi / işlem görmeyen sıra) atlanır,
                // böylece StockService son bilinen fiyatı korur.
                if (symbol == null || price == null || price.compareTo(BigDecimal.ZERO) <= 0) continue;

                String description = asText(values.get(COL_DESCRIPTION));

                StockDto dto = new StockDto();
                dto.setSymbol(symbol + ".IS");
                dto.setYahooSymbol(symbol + ".IS");
                dto.setName(description != null && !description.isBlank() ? description : symbol);
                dto.setImage(logoClient.bistLogo(symbol));
                dto.setAssetType("HİSSE SENEDİ");
                dto.setAssetCategory("STOCK");
                dto.setChartType("CANDLE");

                // BIST30 alt kümesi BIST50, o da BIST100 içindedir; her endeks tam
                // üyelik döndürdüğü için üyelikleri ayrı ayrı işaretliyoruz.
                dto.setInBist30(bist30.contains(symbol));
                dto.setInBist50(bist50.contains(symbol));
                dto.setInBist100(bist100.contains(symbol));

                dto.setPrice(price.setScale(2, RoundingMode.HALF_UP));
                BigDecimal change = asDecimal(values.get(COL_CHANGE));
                dto.setChangePercent(change != null ? change.setScale(2, RoundingMode.HALF_UP) : BigDecimal.ZERO);
                BigDecimal volume = asDecimal(values.get(COL_VOLUME));
                dto.setVolume(volume != null ? volume.longValue() : 0L);

                stocks.add(dto);
            }

            log.info("[BIST_STOCK] Fetched {} Turkish stocks in {} ms.", stocks.size(), (System.currentTimeMillis() - startTime));
        } catch (Exception e) {
            log.error("[BIST_STOCK] Failed to fetch Turkish stocks: {}", e.getMessage());
        }
        return stocks;
    }

    /**
     * BIST endekslerinin fiyat geçmişi. Yahoo bu endeksleri {@code XU100.IS}
     * biçiminde yayımlıyor, bu yüzden sembole borsa soneki eklenerek geçilir.
     */
    public List<HistoricalDataDto> fetchIndexHistory(String symbol, String range) {
        if (symbol == null || symbol.isBlank()) return new ArrayList<>();

        String yahooSymbol = symbol.trim().toUpperCase();
        if (!yahooSymbol.endsWith(".IS")) yahooSymbol = yahooSymbol + ".IS";

        // Kaynak politikası ve demo veri kontrolü Yahoo istemcisinin içinde yapılıyor.
        return yahooChartClient.fetchChartHistory(yahooSymbol, range, "1d", null, null);
    }

    /** Türkiye pazarındaki hisseleri piyasa değerine göre sıralayıp isteyen gövde. */
    private Map<String, Object> buildRequest() {
        Map<String, Object> typeFilter = new LinkedHashMap<>();
        typeFilter.put("left", "type");
        typeFilter.put("operation", "equal");
        typeFilter.put("right", "stock");

        Map<String, Object> sort = new LinkedHashMap<>();
        sort.put("sortBy", "market_cap_basic");
        sort.put("sortOrder", "desc");

        Map<String, Object> body = new LinkedHashMap<>();
        body.put("filter", List.of(typeFilter));
        body.put("options", Map.of("lang", "tr"));
        body.put("markets", List.of("turkey"));
        body.put("symbols", Map.of("query", Map.of("types", List.of())));
        body.put("columns", COLUMNS);
        body.put("sort", sort);
        body.put("range", List.of(0, MAX_ROWS));
        return body;
    }

    private String asText(Object value) {
        if (value == null) return null;
        String text = value.toString().trim();
        return text.isEmpty() ? null : text;
    }

    private BigDecimal asDecimal(Object value) {
        if (!(value instanceof Number number)) return null;
        return new BigDecimal(number.toString());
    }
}
