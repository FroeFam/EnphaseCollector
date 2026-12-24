package com.hz;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.EnphaseURLS;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.hz.metrics.Metric;
import com.hz.models.envoy.json.BatterySummary;
import com.hz.models.envoy.json.System;
import com.hz.models.envoy.xml.EnvoyInfo;
import com.hz.services.EnvoyConnectionProxy;
import com.hz.services.EnvoyService;
import com.hz.utils.MetricCalculatorStandardBattery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.cloud.contract.wiremock.AutoConfigureWireMock;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Primary;
import org.springframework.core.env.Environment;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.math.BigDecimal;
import java.net.URISyntaxException;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@AutoConfigureWireMock(port = 0,stubs="classpath:/stubs/D8.3.5427")
@Import(TestEnphaseSystemInfoConfig.class)
@ActiveProfiles("testing")
class EnphaseServiceV8_3_5427_BatteryTest {

	@TestConfiguration
	static class EnphaseServiceTestContextConfiguration {

		@Autowired
		private Environment environment;

		@Bean
		@Primary
		public String baseUrl() {
			return "http://localhost:" + this.environment.getProperty("wiremock.server.port");
		}

	}

	@Autowired
	private RestTemplate enphaseSecureRestTemplate;

	private EnvoyService enphaseService;
	private StubMapping replacedStub = null;

	@BeforeEach
	void createService() throws IOException, URISyntaxException {
		EnvoyConnectionProxy envoyConnectionProxy = Mockito.mock(EnvoyConnectionProxy.class);
		Mockito.when(envoyConnectionProxy.getSecureTemplate()).thenReturn(enphaseSecureRestTemplate);
		this.enphaseService = new EnvoyService(envoyConnectionProxy, new EnvoyInfo("D8.3.5427", "123456789012"), new EnphaseCollectorProperties());
	}

	@AfterEach
	void restoreBatteryEndpoint() {
		if (replacedStub != null) {
			WireMock.removeStub(replacedStub);
		}
	}

	private void failBatteryEndpoint() {
		replaceEndpoint(EnphaseURLS.BATTERY_POWER, WireMock.serverError());
	}

	private void replaceEndpoint(String url, ResponseDefinitionBuilder response) {
		replacedStub = WireMock.stubFor(WireMock.get(url).willReturn(response));
	}

	private void assertValue(int expected, List<Metric> metrics, String name) {
		BigDecimal value = metrics.stream().filter(metric -> metric.isName(name)).findFirst().orElseThrow().getValue();
		assertEquals(0, BigDecimal.valueOf(expected).compareTo(value), name + " was " + value);
	}

	@Test
	void collectsBatteryMetrics() {
		System system = this.enphaseService.collectEnphaseData(true).orElseThrow();
		assertTrue(this.enphaseService.isOk());

		List<Metric> metrics = new MetricCalculatorStandardBattery().calculateMetrics(system);

		assertValue(1, metrics, Metric.METRIC_BATTERY_AVAILABLE);
		assertValue(65, metrics, Metric.METRIC_BATTERY_PERCENT);
		assertValue(7000, metrics, Metric.METRIC_BATTERY_CAPACITY);
		assertValue(4600, metrics, Metric.METRIC_BATTERY_WATTS_REMAINING);
		assertValue(30, metrics, Metric.METRIC_BATTERY_RESERVE);
		assertValue(98, metrics, Metric.METRIC_BATTERY_HEALTH);
		assertEquals(30, this.enphaseService.getLastBatterySummary().orElseThrow().getReservePercent());
		assertValue(-1000, metrics, Metric.METRIC_BATTERY_POWER);
		assertValue(-1, metrics, Metric.METRIC_BATTERY_STATE);
		assertValue(22, metrics, Metric.METRIC_BATTERY_MAX_TEMPERATURE);
		assertValue(24, metrics, Metric.METRIC_BATTERY_MAX_CELL_TEMPERATURE);
		assertValue(3000, metrics, Metric.METRIC_PRODUCTION_CURRENT);
		assertValue(1500, metrics, Metric.METRIC_CONSUMPTION_CURRENT);
		assertValue(500, metrics, Metric.METRIC_SOLAR_EXCESS);
		assertValue(0, metrics, Metric.METRIC_GRID_IMPORT);
	}

	@Test
	void keepsSolarDataWhenBatteryWasNeverRead() {
		failBatteryEndpoint();

		System system = this.enphaseService.collectEnphaseData(true).orElseThrow();

		assertTrue(this.enphaseService.isOk());
		assertFalse(system.hasBattery());
		List<Metric> metrics = new MetricCalculatorStandardBattery().calculateMetrics(system);
		assertValue(3000, metrics, Metric.METRIC_PRODUCTION_CURRENT);
		assertValue(0, metrics, Metric.METRIC_BATTERY_AVAILABLE);
	}

	@Test
	void bridgesAShortBatteryFailureWithTheLastReading() {
		this.enphaseService.collectEnphaseData(true).orElseThrow();
		failBatteryEndpoint();

		System system = this.enphaseService.collectEnphaseData(true).orElseThrow();

		assertTrue(this.enphaseService.isOk());
		assertEquals(2, system.getBatteries().size());
	}

	@Test
	void dropsTheLastReadingWhenTheBatteryFailureLasts() {
		this.enphaseService.collectEnphaseData(true).orElseThrow();
		ReflectionTestUtils.setField(this.enphaseService, "lastBatteryReadTime", LocalDateTime.now().minusMinutes(6));
		failBatteryEndpoint();

		System system = this.enphaseService.collectEnphaseData(true).orElseThrow();

		assertTrue(this.enphaseService.isOk());
		assertFalse(system.hasBattery());
	}

	@Test
	void dropsTheSummaryOnceItCannotBeRead() {
		this.enphaseService.collectEnphaseData(true).orElseThrow();
		replaceEndpoint(EnphaseURLS.BATTERY_SUMMARY, WireMock.serverError());

		assertBatteryMetricsWithoutSummary();
	}

	@Test
	void collectsBatteryMetricsWhenTheSummaryLacksValues() {
		replaceEndpoint(EnphaseURLS.BATTERY_SUMMARY, WireMock.okJson("{\"agg_soc\":65}"));

		assertBatteryMetricsWithoutSummary();
	}

	private void assertBatteryMetricsWithoutSummary() {
		System system = this.enphaseService.collectEnphaseData(true).orElseThrow();

		assertTrue(this.enphaseService.isOk());
		List<Metric> metrics = new MetricCalculatorStandardBattery().calculateMetrics(system);
		assertValue(65, metrics, Metric.METRIC_BATTERY_PERCENT);
		assertValue(4550, metrics, Metric.METRIC_BATTERY_WATTS_REMAINING);
		assertTrue(this.enphaseService.getLastBatterySummary().map(BatterySummary::getReservePercent).isEmpty());
		assertTrue(metrics.stream().noneMatch(metric -> metric.isName(Metric.METRIC_BATTERY_RESERVE) || metric.isName(Metric.METRIC_BATTERY_HEALTH)));
	}
}
