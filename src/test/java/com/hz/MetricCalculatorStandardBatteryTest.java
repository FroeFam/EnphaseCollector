package com.hz;

import com.hz.metrics.Metric;
import com.hz.models.envoy.json.BatteryDevice;
import com.hz.models.envoy.json.MeterReading;
import com.hz.models.envoy.json.MeterReport;
import com.hz.models.envoy.json.Production;
import com.hz.models.envoy.json.System;
import com.hz.utils.MetricCalculatorStandardBattery;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import java.math.BigDecimal;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;

class MetricCalculatorStandardBatteryTest {

	// Battery power is negative when charging. The gateway reports total consumption as net consumption plus production.
	@ParameterizedTest(name = "{0}")
	@CsvSource({
			// scenario,                        production, net,  battery, house, import, export
			"night import with idle battery,    0,    1000,  0,     1000, 1000, 0",
			"import while battery discharges,   0,    400,   600,   1000, 400,  0",
			"import while battery charges,      1000, 500,   -700,  800,  500,  0",
			"export while battery charges,      3000, -500,  -1000, 1500, 0,    500",
			"export while battery discharges,   500,  -700,  1200,  1000, 0,    700",
			"no grid power,                     500,  0,     500,   1000, 0,    0"
	})
	void gridPowerIsSplitIntoImportAndExport(String scenario, int production, int net, int battery, int house, int gridImport, int gridExport) {
		List<Metric> metrics = new MetricCalculatorStandardBattery().calculateMetrics(makeSystem(production, net, battery));

		assertMetrics(metrics, net, house, gridImport, gridExport);
	}

	private void assertMetrics(List<Metric> metrics, int net, int house, int gridImport, int gridExport) {
		assertEquals(net, valueOf(metrics, Metric.METRIC_GRID_TOTAL), "grid total");
		assertEquals(house, valueOf(metrics, Metric.METRIC_CONSUMPTION_CURRENT), "consumption");
		assertEquals(gridImport, valueOf(metrics, Metric.METRIC_GRID_IMPORT), "import");
		assertEquals(gridExport, valueOf(metrics, Metric.METRIC_SOLAR_EXCESS), "export");
	}

	private int valueOf(List<Metric> metrics, String name) {
		return metrics.stream().filter(metric -> metric.isName(name)).findFirst().orElseThrow().getValue().intValue();
	}

	private System makeSystem(int production, int net, int battery) {
		MeterReport productionReport = makeReport("production", production);
		MeterReport netReport = makeReport("net-consumption", net);

		Production productionData = new Production();
		productionData.setInverterList(List.of());
		productionData.setMeterReportList(List.of(productionReport, netReport, makeReport("total-consumption", net + production)));

		BatteryDevice device = new BatteryDevice();
		device.setStateOfCharge(50);
		device.setRealPowerMW(battery * 1000);

		System system = new System();
		system.setProduction(productionData);
		system.setInventoryList(List.of());
		system.setBatteries(List.of(device));
		return system;
	}

	private MeterReport makeReport(String type, int watts) {
		MeterReading reading = new MeterReading();
		reading.setActPower(BigDecimal.valueOf(watts));
		reading.setRmsVoltage(BigDecimal.valueOf(240));

		MeterReport report = new MeterReport();
		report.setReportType(type);
		report.setCreatedAt(1780315200L);
		report.setCumulative(reading);
		return report;
	}
}
