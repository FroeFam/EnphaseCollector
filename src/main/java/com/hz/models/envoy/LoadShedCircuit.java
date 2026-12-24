package com.hz.models.envoy;

/**
 * Circuits behind one relay of the IQ System Controller, which can cut their power to save the battery.
 */
public record LoadShedCircuit(String id, String name, boolean powered) {
}
