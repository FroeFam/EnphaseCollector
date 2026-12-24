package com.hz;

import com.hz.configuration.EnphaseCollectorProperties;
import com.hz.configuration.TestEnphaseSystemInfoConfig;
import com.hz.controllers.TemplateController;
import com.hz.controllers.models.Status;
import com.hz.models.database.Event;
import com.hz.models.envoy.LoadShedCircuit;
import com.hz.models.envoy.json.BatterySummary;
import com.hz.services.EnvoyService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.mockito.Mockito;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;

import java.math.BigDecimal;
import java.text.NumberFormat;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertEquals;

@SpringBootTest
@ActiveProfiles("testing")
@Import(TestEnphaseSystemInfoConfig.class)
class BatteryStatusListTest {

	@MockitoBean
	private EnvoyService envoyService;

	@Autowired
	private EnphaseCollectorProperties properties;

	@Autowired
	private TemplateController controller;

	@BeforeEach
	void enableBattery() {
		properties.setSupportBattery(true);
		Mockito.when(envoyService.getLastProductionCollectionTime()).thenReturn(LocalDateTime.now());
	}

	@AfterEach
	void disableBattery() {
		properties.setSupportBattery(false);
	}

	// The page shows a random selection of the list, so read the whole list
	private List<Status> statusList() {
		Event event = new Event();
		event.setPercentFull(BigDecimal.valueOf(65));
		event.setBatteryWatts(BigDecimal.valueOf(4600));
		return ReflectionTestUtils.invokeMethod(controller, "populateMultiStatsStatusList", event);
	}

	private Optional<String> find(List<Status> statusList, String text) {
		return statusList.stream().filter(status -> status.getText().equals(text)).map(Status::getValue).findFirst();
	}

	@Test
	void showsReserveHealthAndEnergy() {
		BatterySummary summary = new BatterySummary();
		summary.setReservePercent(30);
		summary.setHealthPercent(98);
		Mockito.when(envoyService.getLastBatterySummary()).thenReturn(Optional.of(summary));

		List<Status> statusList = statusList();

		assertEquals(Optional.of("30%"), find(statusList, "Battery Reserve"));
		assertEquals(Optional.of("98%"), find(statusList, "Battery Health"));
		assertEquals(Optional.of(NumberFormat.getNumberInstance().format(4.6) + " kWh"), find(statusList, "Battery Energy Available"));
	}

	@Test
	void showsAnOutageAndEachCircuit() {
		Mockito.when(envoyService.getLastGridConnected()).thenReturn(Optional.of(false));
		Mockito.when(envoyService.getLastLoadShedCircuits()).thenReturn(List.of(new LoadShedCircuit("NC1", "Dryer", false), new LoadShedCircuit("NC2", "Oven", true)));

		List<Status> statusList = statusList();

		assertEquals(Optional.of("Off grid"), find(statusList, "Grid"));
		assertEquals(Optional.of("Shed"), find(statusList, "Dryer"));
		assertEquals(Optional.of("Powered"), find(statusList, "Oven"));
	}

	@Test
	void leavesOutValuesTheGatewayDoesNotReport() {
		Mockito.when(envoyService.getLastBatterySummary()).thenReturn(Optional.of(new BatterySummary()));

		List<Status> statusList = statusList();

		assertEquals(Optional.empty(), find(statusList, "Battery Reserve"));
		assertEquals(Optional.empty(), find(statusList, "Battery Health"));
		assertEquals(Optional.of(NumberFormat.getNumberInstance().format(4.6) + " kWh"), find(statusList, "Battery Energy Available"));
	}
}
