package com.hz.utils;

import com.hz.metrics.Metric;
import com.hz.models.envoy.json.System;

import java.util.ArrayList;
import java.util.List;

/**
 * Metrics of the IQ System Controller. Unknown values give no metric, because a zero would look like an outage.
 */
public class SystemControllerMetrics {

	private SystemControllerMetrics() {}

	public static List<Metric> calculate(System system) {
		List<Metric> metricList = new ArrayList<>();
		if (system.getGridConnected() != null) {
			metricList.add(new Metric(Metric.METRIC_GRID_CONNECTED, system.getGridConnected() ? 1 : 0));
		}
		system.getLoadShedCircuits().forEach(circuit -> metricList.add(Metric.createLoadShedMetric(circuit.id(), circuit.powered())));
		return metricList;
	}
}
