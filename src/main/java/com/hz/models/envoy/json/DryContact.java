package com.hz.models.envoy.json;

import com.fasterxml.jackson.annotation.JsonIgnoreProperties;
import com.fasterxml.jackson.annotation.JsonProperty;
import lombok.Data;

/**
 * A relay of the IQ System Controller. The status and the settings come from different endpoints, so each fills only
 * its own fields.
 */
@Data
@JsonIgnoreProperties(ignoreUnknown = true)
public class DryContact {
	private static final String LOAD = "LOAD";

	private String id;
	private String status;
	private String type;
	@JsonProperty(value="load_name")
	private String loadName;

	// Unused relays and relays that switch solar panels have other types
	public boolean isLoad() {
		return LOAD.equalsIgnoreCase(type);
	}
}
