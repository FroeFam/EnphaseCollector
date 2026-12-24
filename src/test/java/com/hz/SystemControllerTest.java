package com.hz;

import com.github.tomakehurst.wiremock.client.ResponseDefinitionBuilder;
import com.github.tomakehurst.wiremock.client.WireMock;
import com.github.tomakehurst.wiremock.stubbing.StubMapping;
import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.EnphaseURLS;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.hz.interfaces.MetricCalculator;
import com.hz.metrics.Metric;
import com.hz.models.envoy.LoadShedCircuit;
import com.hz.models.envoy.json.System;
import com.hz.models.envoy.xml.EnvoyInfo;
import com.hz.services.EnvoyConnectionProxy;
import com.hz.services.EnvoyService;
import com.hz.utils.MetricCalculatorNegativeConsumption;
import com.hz.utils.MetricCalculatorStandard;
import com.hz.utils.MetricCalculatorStandardBattery;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.springframework.web.client.RestTemplate;

import java.io.IOException;
import java.net.URISyntaxException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest
@AutoConfigureWireMock(port = 0,stubs="classpath:/stubs/D8.3.5427")
@Import(TestEnphaseSystemInfoConfig.class)
@ActiveProfiles("testing")
class SystemControllerTest {

	private static final String CIRCUIT_1 = Metric.METRIC_LOAD_SHED_NAME_PREFIX + "NC1";
	private static final String CIRCUIT_2 = Metric.METRIC_LOAD_SHED_NAME_PREFIX + "NC2";

	@TestConfiguration
	static class SystemControllerTestContextConfiguration {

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

	private final EnphaseCollectorProperties properties = new EnphaseCollectorProperties();
	private final List<StubMapping> replacedStubs = new ArrayList<>();
	private EnvoyService enphaseService;

	@BeforeEach
	void createService() throws IOException, URISyntaxException {
		EnvoyConnectionProxy envoyConnectionProxy = Mockito.mock(EnvoyConnectionProxy.class);
		Mockito.when(envoyConnectionProxy.getSecureTemplate()).thenReturn(enphaseSecureRestTemplate);
		this.enphaseService = new EnvoyService(envoyConnectionProxy, new EnvoyInfo("D8.3.5427", "123456789012"), properties);
		WireMock.resetAllRequests();
	}

	@AfterEach
	void restoreEndpoints() {
		replacedStubs.forEach(WireMock::removeStub);
	}

	private void replaceEndpoint(String url, ResponseDefinitionBuilder response) {
		replacedStubs.add(WireMock.stubFor(WireMock.get(url).willReturn(response)));
	}

	private void replaceController(boolean communicating, String mainsState) {
		replaceEndpoint(EnphaseURLS.INVENTORY, WireMock.okJson("[{\"type\":\"ENPOWER\",\"devices\":[{\"serial_num\":\"400000000001\",\"communicating\":" + communicating + mainsState + "}]}]"));
	}

	// Only the metrics of the system controller
	private Map<String, Integer> collect() {
		return collect(new MetricCalculatorStandard());
	}

	private Map<String, Integer> collect(MetricCalculator calculator) {
		System system = this.enphaseService.collectEnphaseData(false).orElseThrow();
		assertTrue(this.enphaseService.isOk());
		List<Metric> metrics = calculator.calculateMetrics(system);
		assertTrue(metrics.stream().anyMatch(metric -> metric.isName(Metric.METRIC_PRODUCTION_CURRENT) && metric.getValue().intValue() == 3000));
		return metrics.stream()
				.filter(metric -> metric.isName(Metric.METRIC_GRID_CONNECTED) || metric.getName().startsWith(Metric.METRIC_LOAD_SHED_NAME_PREFIX))
				.collect(Collectors.toMap(Metric::getName, metric -> metric.getValue().intValue()));
	}

	@Test
	void collectsOnlyTheGridByDefault() {
		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1), collect());
		assertEquals(Optional.of(true), this.enphaseService.getLastGridConnected());
		WireMock.verify(0, WireMock.getRequestedFor(WireMock.urlEqualTo(EnphaseURLS.DRY_CONTACTS)));
	}

	@Test
	void collectsNothingWhenBothAreOff() {
		properties.setSupportGrid(false);

		assertEquals(Map.of(), collect());
		assertEquals(Optional.empty(), this.enphaseService.getLastGridConnected());
	}

	@Test
	void recordsAnOutageAfterTheGridWasConnected() {
		collect();
		replaceController(true, ",\"mains_oper_state\":\"open\"");

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 0), collect());
	}

	@ParameterizedTest
	@ValueSource(strings = {"", ",\"mains_oper_state\":\"unknown\""})
	void recordsNoGridStatusWhenTheStateIsUnclear(String mainsState) {
		collect();
		replaceController(true, mainsState);

		assertEquals(Map.of(), collect());
		assertEquals(Optional.empty(), this.enphaseService.getLastGridConnected());
	}

	@Test
	void collectsNothingWhileTheControllerIsOutOfReach() {
		properties.setSupportLoadShed(true);
		collect();
		replaceController(false, ",\"mains_oper_state\":\"closed\"");

		assertEquals(Map.of(), collect());
		assertEquals(Optional.empty(), this.enphaseService.getLastGridConnected());
		assertEquals(List.of(), this.enphaseService.getLastLoadShedCircuits());
	}

	@Test
	void collectsOnlyRelaysThatSwitchLoads() {
		properties.setSupportGrid(false);
		properties.setSupportLoadShed(true);

		assertEquals(Map.of(CIRCUIT_1, 1, CIRCUIT_2, 0), collect());
		assertEquals(List.of(new LoadShedCircuit("NC1", "Air Conditioner", true), new LoadShedCircuit("NC2", "Load shed circuit NC2", false)),
				this.enphaseService.getLastLoadShedCircuits());
	}

	@Test
	void collectsNoCircuitsWhenNoRelayIsInUse() {
		properties.setSupportLoadShed(true);
		replaceEndpoint(EnphaseURLS.DRY_CONTACT_SETTINGS, WireMock.okJson("{\"dry_contacts\":[{\"id\":\"NC1\",\"type\":\"NONE\",\"load_name\":\"\"},{\"id\":\"NC2\",\"type\":\"NONE\",\"load_name\":\"\"}]}"));

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1), collect());
	}

	@Test
	void collectsEveryRelayWhenAllSwitchLoads() {
		properties.setSupportGrid(false);
		properties.setSupportLoadShed(true);
		replaceEndpoint(EnphaseURLS.DRY_CONTACT_SETTINGS, WireMock.okJson("{\"dry_contacts\":[{\"id\":\"NC1\",\"type\":\"LOAD\"},{\"id\":\"NC2\",\"type\":\"LOAD\"},{\"id\":\"NO1\",\"type\":\"LOAD\"},{\"id\":\"NO2\",\"type\":\"LOAD\"}]}"));

		assertEquals(Map.of(CIRCUIT_1, 1, CIRCUIT_2, 0, Metric.METRIC_LOAD_SHED_NAME_PREFIX + "NO1", 1, Metric.METRIC_LOAD_SHED_NAME_PREFIX + "NO2", 1), collect());
	}

	@Test
	void everyCalculatorIncludesTheSystemController() {
		properties.setSupportLoadShed(true);
		Map<String, Integer> expected = Map.of(Metric.METRIC_GRID_CONNECTED, 1, CIRCUIT_1, 1, CIRCUIT_2, 0);

		assertEquals(expected, collect(new MetricCalculatorStandardBattery()));
		assertEquals(expected, collect(new MetricCalculatorNegativeConsumption()));
	}

	@Test
	void collectsNothingWithoutASystemController() {
		properties.setSupportLoadShed(true);
		replaceEndpoint(EnphaseURLS.INVENTORY, WireMock.okJson("[]"));

		assertEquals(Map.of(), collect());
		WireMock.verify(0, WireMock.getRequestedFor(WireMock.urlEqualTo(EnphaseURLS.DRY_CONTACTS)));
	}

	@Test
	void dropsTheCircuitsWhenTheRelaysCannotBeRead() {
		properties.setSupportLoadShed(true);
		collect();
		replaceEndpoint(EnphaseURLS.DRY_CONTACTS, WireMock.serverError());

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1), collect());
		assertEquals(List.of(), this.enphaseService.getLastLoadShedCircuits());
	}

	@Test
	void leavesOutARelayInAnUnknownState() {
		properties.setSupportLoadShed(true);
		replaceEndpoint(EnphaseURLS.DRY_CONTACTS, WireMock.okJson("{\"dry_contacts\":[{\"id\":\"NC1\",\"status\":\"fault\"},{\"id\":\"NC2\",\"status\":\"closed\"}]}"));

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1, CIRCUIT_2, 1), collect());
	}

	@Test
	void usesTheLastSettingsWhenTheyCannotBeRead() {
		properties.setSupportLoadShed(true);
		collect();
		replaceEndpoint(EnphaseURLS.DRY_CONTACT_SETTINGS, WireMock.serverError());

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1, CIRCUIT_1, 1, CIRCUIT_2, 0), collect());
	}

	@Test
	void collectsNoCircuitsUntilTheSettingsWereRead() {
		properties.setSupportLoadShed(true);
		replaceEndpoint(EnphaseURLS.DRY_CONTACT_SETTINGS, WireMock.serverError());

		assertEquals(Map.of(Metric.METRIC_GRID_CONNECTED, 1), collect());
	}

	@Test
	void forgetsTheLastStateWhenTheCollectionFails() {
		properties.setSupportLoadShed(true);
		collect();
		replaceEndpoint(EnphaseURLS.INVENTORY, WireMock.serverError());

		assertTrue(this.enphaseService.collectEnphaseData(false).isEmpty());
		assertEquals(Optional.empty(), this.enphaseService.getLastGridConnected());
		assertEquals(List.of(), this.enphaseService.getLastLoadShedCircuits());
	}
}
