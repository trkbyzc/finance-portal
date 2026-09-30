package com.financeportal.domains.stock.client;

import com.financeportal.client.yahoo.YahooChartClient;
import com.financeportal.config.datasource.DataSourcePolicy;
import com.financeportal.demo.DemoMarketData;
import com.financeportal.domains.stock.dto.StockDto;
import com.financeportal.domains.stock.service.BistIndexService;
import com.financeportal.model.dto.market.HistoricalDataDto;
import com.financeportal.model.dto.tradingview.TradingViewScanResponse;
import com.financeportal.model.dto.tradingview.TradingViewScanRow;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.ArgumentCaptor;
import org.mockito.InjectMocks;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.http.HttpEntity;
import org.springframework.http.HttpMethod;
import org.springframework.http.ResponseEntity;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.math.BigDecimal;
import java.util.Arrays;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.when;

@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class BistStockClientTest {

    // Politika kontrolu istemci girisinde calisir; birim testinde kaynak
    // acik kabul edilir (mock check() bos gecer).
    @Mock private DataSourcePolicy dataSourcePolicy;
    @Mock private RestTemplate restTemplate;
    @Mock private DemoMarketData demoMarketData;
    @Mock private BistIndexService bistIndexService;
    @Mock private TradingViewLogoClient logoClient;
    @Mock private YahooChartClient yahooChartClient;

    @InjectMocks private BistStockClient client;

    @BeforeEach
    void setUp() {
        // Uc adresi application.yaml'dan @Value ile geliyor; birim testinde Spring
        // devrede olmadigi icin elle veriyoruz, yoksa alan null kalir.
        ReflectionTestUtils.setField(client, "tradingViewScannerUrl", "https://scanner.example/turkey/scan");
        when(bistIndexService.getBist30()).thenReturn(Set.of("AKBNK", "GARAN"));
        when(bistIndexService.getBist50()).thenReturn(Set.of("AKBNK", "GARAN", "VAKBN"));
        when(bistIndexService.getBist100()).thenReturn(Set.of("AKBNK", "GARAN", "VAKBN", "TUPRS"));
    }

    /** Kolon sirasi istemcinin istedigi sira ile ayni: name, close, change, volume, description. */
    private TradingViewScanResponse responseWith(List<Object> values) {
        TradingViewScanRow row = new TradingViewScanRow();
        row.setS("BIST:" + (values.isEmpty() ? "?" : values.get(0)));
        row.setD(values);

        TradingViewScanResponse response = new TradingViewScanResponse();
        response.setTotalCount(1);
        response.setData(List.of(row));
        return response;
    }

    private void stubScanner(TradingViewScanResponse response) {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class),
                eq(TradingViewScanResponse.class))).thenReturn(ResponseEntity.ok(response));
    }

    // -------- fetchTurkishStocks --------

    @Test
    void fetchTurkishStocks_validResponse_returnsParsedStocks() {
        stubScanner(responseWith(Arrays.asList("AKBNK", 50.0, 2.5, 1000000L, "AKBANK T.A.S.")));

        List<StockDto> result = client.fetchTurkishStocks();

        assertEquals(1, result.size());
        StockDto stock = result.get(0);
        assertEquals("AKBNK.IS", stock.getSymbol());
        assertEquals("AKBNK.IS", stock.getYahooSymbol());
        assertEquals("AKBANK T.A.S.", stock.getName());
        assertEquals("HİSSE SENEDİ", stock.getAssetType());
        assertEquals("STOCK", stock.getAssetCategory());
        assertEquals(0, new BigDecimal("50.00").compareTo(stock.getPrice()));
        assertEquals(0, new BigDecimal("2.50").compareTo(stock.getChangePercent()));
        assertEquals(1000000L, stock.getVolume());
        assertTrue(stock.isInBist30());
        assertTrue(stock.isInBist50());
        assertTrue(stock.isInBist100());
    }

    @Test
    void fetchTurkishStocks_blankDescription_fallsBackToSymbol() {
        stubScanner(responseWith(Arrays.asList("AKBNK", 50.0, 1.0, 10L, "  ")));

        assertEquals("AKBNK", client.fetchTurkishStocks().get(0).getName());
    }

    @Test
    void fetchTurkishStocks_nullPrice_skipsStock() {
        stubScanner(responseWith(Arrays.asList("X", null, 1.0, 10L, "X A.S.")));

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_zeroPrice_skipsStock() {
        stubScanner(responseWith(Arrays.asList("X", 0.0, 0.0, 0L, "X A.S.")));

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_missingColumns_skipsStock() {
        // Istenen 5 kolondan azi gelirse satir guvenilmezdir, atlanir.
        stubScanner(responseWith(Arrays.asList("X", 50.0)));

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_missingChangeAndVolume_defaultsToZero() {
        stubScanner(responseWith(Arrays.asList("TUPRS", 100.0, null, null, "TUPRAS A.S.")));

        StockDto stock = client.fetchTurkishStocks().get(0);
        assertEquals(0, BigDecimal.ZERO.compareTo(stock.getChangePercent()));
        assertEquals(0L, stock.getVolume());
    }

    @Test
    void fetchTurkishStocks_nonBist30Stock_marksOnlyBist100() {
        stubScanner(responseWith(Arrays.asList("TUPRS", 100.0, 1.0, 500L, "TUPRAS A.S.")));

        StockDto stock = client.fetchTurkishStocks().get(0);
        assertFalse(stock.isInBist30());
        assertFalse(stock.isInBist50());
        assertTrue(stock.isInBist100());
    }

    @Test
    void fetchTurkishStocks_emptyData_returnsEmpty() {
        TradingViewScanResponse response = new TradingViewScanResponse();
        response.setData(List.of());
        stubScanner(response);

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_nullBody_returnsEmpty() {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class),
                eq(TradingViewScanResponse.class))).thenReturn(ResponseEntity.ok().build());

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_apiThrows_returnsEmpty() {
        when(restTemplate.exchange(anyString(), eq(HttpMethod.POST), any(HttpEntity.class),
                eq(TradingViewScanResponse.class))).thenThrow(new RuntimeException("503"));

        assertTrue(client.fetchTurkishStocks().isEmpty());
    }

    @Test
    void fetchTurkishStocks_sourceClosed_returnsDemoData() {
        when(dataSourcePolicy.useDemoData(anyString())).thenReturn(true);
        when(demoMarketData.turkishStocks()).thenReturn(List.of(new StockDto()));

        assertEquals(1, client.fetchTurkishStocks().size());
    }

    // -------- fetchIndexHistory --------

    @Test
    void fetchIndexHistory_addsExchangeSuffixBeforeCallingYahoo() {
        when(yahooChartClient.fetchChartHistory(anyString(), anyString(), anyString(), isNull(), isNull()))
                .thenReturn(List.of(new HistoricalDataDto()));

        List<HistoricalDataDto> result = client.fetchIndexHistory("xu100", "1y");

        ArgumentCaptor<String> symbolCaptor = ArgumentCaptor.forClass(String.class);
        org.mockito.Mockito.verify(yahooChartClient)
                .fetchChartHistory(symbolCaptor.capture(), eq("1y"), eq("1d"), isNull(), isNull());
        assertEquals("XU100.IS", symbolCaptor.getValue());
        assertEquals(1, result.size());
    }

    @Test
    void fetchIndexHistory_symbolAlreadySuffixed_isNotDoubled() {
        when(yahooChartClient.fetchChartHistory(anyString(), anyString(), anyString(), isNull(), isNull()))
                .thenReturn(List.of());

        client.fetchIndexHistory("XU030.IS", "1mo");

        org.mockito.Mockito.verify(yahooChartClient)
                .fetchChartHistory(eq("XU030.IS"), eq("1mo"), eq("1d"), isNull(), isNull());
    }

    @Test
    void fetchIndexHistory_blankSymbol_returnsEmptyWithoutCallingYahoo() {
        assertTrue(client.fetchIndexHistory("  ", "1y").isEmpty());
        assertTrue(client.fetchIndexHistory(null, "1y").isEmpty());

        org.mockito.Mockito.verifyNoInteractions(yahooChartClient);
    }

    @Test
    void fetchIndexHistory_variousRanges_alwaysReturnsList() {
        when(yahooChartClient.fetchChartHistory(anyString(), any(), anyString(), isNull(), isNull()))
                .thenReturn(List.of());

        for (String range : new String[]{"1d", "5d", "1mo", "3mo", "6mo", "ytd", "1y", "5y", "max", null}) {
            assertNotNull(client.fetchIndexHistory("XU100", range));
        }
    }
}
