package com.hz.models.envoy.json;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

/**
 * State of all batteries together. Values are null when the firmware does not report them.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class BatterySummary {
	// Reserve in effect, which the gateway can raise above the configured one
	@JsonProperty(value="adjusted_backup_soc")
	private Integer reservePercent;
	@JsonProperty(value="ENC_agg_avail_energy")
	private Integer availableEnergyWh;
	@JsonProperty(value="ENC_agg_soh")
	private Integer healthPercent;
}
